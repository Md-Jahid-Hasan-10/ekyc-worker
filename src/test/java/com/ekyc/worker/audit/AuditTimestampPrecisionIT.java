package com.ekyc.worker.audit;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

/**
 * Proves that an event whose timestamp carries MORE precision than the database stores
 * still verifies.
 *
 * <p><strong>WHY THIS TEST EXISTS.</strong> The chain covers the event's timestamp, and
 * the verifier recomputes the hash from the values it READS BACK FROM THE TABLE. The
 * writer, meanwhile, hashes the value it has IN MEMORY. Those two are the same string
 * only if the database preserves the timestamp's precision — and it does not.
 *
 * <p>Postgres's {@code timestamptz} holds MICROSECONDS. A JSON envelope can carry
 * NANOSECONDS: {@code "2026-12-09T16:33:28.449144046Z"}. The writer hashed that, the
 * column stored {@code 2026-12-09 16:33:28.449144+00}, and the verifier recomputed the
 * hash over the microsecond form — which is a different string, so the hash did not
 * match, and the event was reported as TAMPERED WITH.
 *
 * <p>Measured on 09 Dec 2026 against the running platform: 366 consecutive events
 * written by the API's session-abandonment sweep were intact, and every one of them was
 * reported as broken. The verification stops at the first break, so it reported ONE broken
 * row and hid the other 365.
 *
 * <p><strong>WHY THIS IS NOT THE SAME TEST AS THE TAMPER CASES.</strong> Those prove the
 * chain DETECTS a changed row. This proves the chain does not REPORT a change that was
 * never made. A control that cries wolf is not a control: once the false alarms are
 * routine, the one real alarm is ignored.
 *
 * <p><strong>WHY THE PRECISION IS EXPLICIT HERE.</strong> {@code Instant.now()} on most
 * JVMs has millisecond precision, so a test that used it would never reach the defect.
 * The nanosecond value is written out in full, so the test fails on the OLD code for the
 * real reason rather than passing by luck.
 */
@Testcontainers
class AuditTimestampPrecisionIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("ekyc")
            .withUsername("ek_admin")
            .withPassword("ek_admin")
            .withCopyFileToContainer(
                    MountableFile.forClasspathResource("db/test-schema-init.sql"),
                    "/docker-entrypoint-initdb.d/10-test-schemas.sql");

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /**
     * A timestamp with NANOsecond precision — 9 fractional digits.
     *
     * <p>Exactly the shape the API's outbox publisher produced on 09 Dec 2026:
     * {@code "2026-12-09T16:33:28.449144046Z"}. Postgres keeps 6 of those digits.
     */
    private static final Instant NANOSECOND_INSTANT = Instant.parse("2026-12-09T16:33:28.449144046Z");

    private static DataSource auditConsumerDataSource;
    private static JdbcTemplate auditConsumerJdbcTemplate;
    private static TransactionTemplate transactionTemplate;
    private static AuditService auditService;

    @BeforeAll
    static void setUp() throws SQLException {
        auditConsumerDataSource = new DriverManagerDataSource(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        auditConsumerJdbcTemplate = new JdbcTemplate(auditConsumerDataSource);
        transactionTemplate = new TransactionTemplate(
                new org.springframework.jdbc.datasource.DataSourceTransactionManager(
                        auditConsumerDataSource));
        auditService = new AuditService(auditConsumerJdbcTemplate, new AuditHashChain(MAPPER), null);

        applyMigrations();
    }

    @BeforeEach
    void clearTheTable() {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            statement.execute("TRUNCATE audit.audit_events");
        } catch (SQLException e) {
            throw new AssertionError(e);
        }
    }

    // ---------------------------------------------------------------------
    // The case.
    // ---------------------------------------------------------------------

    @Test
    @DisplayName("an event whose timestamp is more precise than the column stores still verifies")
    void anEventWithSubMicrosecondPrecisionStillVerifies() {
        UUID clientId = UUID.randomUUID();

        appendEvent(clientId);

        // The control: what the column actually holds. If Postgres silently kept all nine
        // digits, the test would be testing nothing, so this is asserted rather than
        // assumed.
        String storedTimestamp = ownerQueryForRow(
                "SELECT to_char(occurred_at, 'YYYY-MM-DD HH24:MI:SS.US') "
                        + "FROM audit.audit_events WHERE client_id = '" + clientId + "'");

        assertThat(storedTimestamp)
                .as("the column must have truncated the nanoseconds — if it did not, this "
                        + "test would not be exercising the defect it is named for")
                .endsWith(".449144");

        AuditService.VerificationResult result = verify(clientId, 1, 1);

        assertThat(result.valid())
                .as("an intact event whose timestamp was more precise than the column stores "
                        + "must still verify. If it does not, the WRITER hashed a timestamp the "
                        + "DATABASE cannot hold, and every such event is reported as tampered "
                        + "with. The reason was: %s", result.reason())
                .isTrue();
    }

    /**
     * The same event, written at millisecond precision, for contrast.
     *
     * <p>Millisecond precision survives the round trip unchanged, which is why the defect
     * stayed hidden until an event with sub-millisecond precision was published. This test
     * is the control that says the failure above is about PRECISION and not about the
     * event, the tenant, or the chain itself.
     */
    @Test
    @DisplayName("an event at millisecond precision verifies — the control case")
    void anEventWithMillisecondPrecisionVerifies() {
        UUID clientId = UUID.randomUUID();

        appendEvent(clientId, Instant.parse("2026-12-09T16:33:28.449Z"));

        AuditService.VerificationResult result = verify(clientId, 1, 1);

        assertThat(result.valid())
                .as("the millisecond-precision control must verify; if it does not, the "
                        + "failure is in the chain and not in the timestamp's precision. "
                        + "The reason was: %s", result.reason())
                .isTrue();
    }

    // ---------------------------------------------------------------------
    // Helpers.
    // ---------------------------------------------------------------------

    private void appendEvent(UUID clientId) {
        appendEvent(clientId, NANOSECOND_INSTANT);
    }

    private void appendEvent(UUID clientId, Instant occurredAt) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("sessionId", "89f2335e-ff62-498d-8c4f-12f87b75ecda");
        payload.put("customerReference", "CUST-DEMO-001");

        AuditEvent event = new AuditEvent(
                UUID.randomUUID(),
                "session.abandoned",
                clientId,
                "SYSTEM",
                null,
                "corr-" + UUID.randomUUID(),
                occurredAt,
                payload);

        transactionTemplate.execute(status -> {
            setTenantContext(clientId);
            auditService.append(event);
            return null;
        });
    }

    private AuditService.VerificationResult verify(UUID clientId, long from, long to) {
        return transactionTemplate.execute(status -> {
            setTenantContext(clientId);
            return auditService.verify(clientId, from, to);
        });
    }

    private void setTenantContext(UUID clientId) {
        auditConsumerJdbcTemplate.queryForObject(
                "SELECT set_config('app.client_id', ?, false)", String.class, clientId.toString());
    }

    private String ownerQueryForRow(String sql) {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement();
                java.sql.ResultSet rs = statement.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : null;
        } catch (SQLException e) {
            throw new AssertionError(e);
        }
    }

    private static Connection ownerConnection() throws SQLException {
        return DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    static void applyMigrations() {
        Flyway.configure()
                .dataSource(auditConsumerDataSource)
                .locations("classpath:db/migration/audit")
                .schemas("audit")
                .defaultSchema("audit")
                .createSchemas(false)
                .validateOnMigrate(true)
                .load()
                .migrate();
    }
}
