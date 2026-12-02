package com.ekyc.worker.audit;

import static org.assertj.core.api.Assertions.assertThat;

import com.ekyc.worker.common.TenantContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.MountableFile;

/**
 * The shared scaffolding for the audit chain's integration tests.
 *
 * <p><strong>Why this exists as a separate class.</strong> The chain's tests fall into two
 * groups: the tamper cases, which prove the chain detects an altered row, and the
 * concurrency and grants cases, which prove the sequence allocation is safe and the
 * application role cannot tamper at all. The second group needs the same container, the
 * same roles, the same tenant-context wiring and the same helpers as the first. Copying
 * all of that into a second file would mean two copies of the setup that could drift —
 * and a test whose setup has drifted from the code under test proves nothing.
 *
 * <p><strong>One container, two test classes.</strong> The container is a static field
 * here, so both subclasses share the SAME Postgres instance and the SAME migrated
 * schema. A second container would mean a second migration run for no benefit.
 *
 * <p><strong>The DataSource is ONE shared instance, and that is not a style choice.</strong>
 * Spring binds a transaction's connection to the DataSource INSTANCE, so a template built
 * on a different instance than the transaction manager would use a different connection —
 * and the tenant context, which is set through {@code set_config} on the connection it
 * runs on, would land on a connection the INSERT never uses. The INSERT would then be
 * denied by the RLS policy with "new row violates row-level security policy", and the
 * failure would look like a policy problem rather than a wiring one. This exact trap was
 * hit while writing these tests.
 */
abstract class AuditChainTestSupport {

    protected static final String APP_ROLE_PASSWORD = "ekyc_local_dev";
    protected static final ObjectMapper MAPPER = new ObjectMapper();

    /**
     * The schema owner — the privileged path a tamperer would use.
     */
    protected static DataSource ownerDataSource() {
        var dataSource = new DriverManagerDataSource();
        dataSource.setDriverClassName("org.postgresql.Driver");
        dataSource.setUrl(postgres().getJdbcUrl());
        dataSource.setUsername(postgres().getUsername());
        dataSource.setPassword(postgres().getPassword());
        return dataSource;
    }

    protected static Connection ownerConnection() throws SQLException {
        return DriverManager.getConnection(
                postgres().getJdbcUrl(), postgres().getUsername(), postgres().getPassword());
    }

    protected static Connection auditConsumerConnection() throws SQLException {
        return DriverManager.getConnection(
                postgres().getJdbcUrl(), "ekyc_audit_consumer", APP_ROLE_PASSWORD);
    }

    /**
     * The audit consumer's DataSource — ONE instance, shared by everything in the class.
     *
     * <p>The instance cache is per-class, because each class has its own container: a
     * DataSource built against the first class's container would point at a database that
     * no longer exists by the time the second class runs.
     */
    private static DataSource auditConsumerDataSource;

    protected static synchronized DataSource auditConsumerDataSource() {
        if (auditConsumerDataSource == null) {
            var dataSource = new DriverManagerDataSource();
            dataSource.setDriverClassName("org.postgresql.Driver");
            dataSource.setUrl(postgres().getJdbcUrl());
            dataSource.setUsername("ekyc_audit_consumer");
            dataSource.setPassword(APP_ROLE_PASSWORD);
            auditConsumerDataSource = dataSource;
        }
        return auditConsumerDataSource;
    }

    protected static JdbcTemplate auditConsumerJdbcTemplate() {
        return new JdbcTemplate(auditConsumerDataSource());
    }

    protected static TransactionTemplate transactionTemplate() {
        return new TransactionTemplate(new DataSourceTransactionManager(auditConsumerDataSource()));
    }

    protected static AuditService auditService() {
        return new AuditService(auditConsumerJdbcTemplate(), new AuditHashChain(MAPPER));
    }

    /**
     * Sets the tenant context on the transaction's own connection.
     *
     * <p><strong>This is not optional.</strong> The audit table has FORCE ROW LEVEL
     * SECURITY with the canonical tenant policy, so an INSERT without the tenant context
     * is DENIED by the database: "new row violates row-level security policy". The listener
     * sets the context before it writes (see {@link AuditEventListener#store}), and the
     * test must do the same — otherwise the test would be exercising a write that the
     * product is not allowed to make.
     */
    protected void setTenantContext(UUID clientId) {
        new TenantContext(auditConsumerJdbcTemplate()).setClientId(clientId);
    }

    /**
     * Verifies a tenant's chain, with the tenant context set.
     *
     * <p><strong>The verification needs the tenant context too.</strong> The audit table's
     * policy is default-deny, so a verification that did not establish the tenant would
     * read NO rows — and would report "valid" over an empty chain. That is the worst
     * possible failure for a verification: a silent false pass. So the context is set
     * first, exactly as the writer sets it.
     */
    protected AuditService.VerificationResult verify(UUID clientId, long from, long to) {
        return transactionTemplate().execute(status -> {
            status.setRollbackOnly();
            setTenantContext(clientId);
            return auditService().verify(clientId, from, to);
        });
    }

    /**
     * Appends ten events for one tenant, in one transaction.
     */
    protected void appendTenEvents(UUID clientId) {
        transactionTemplate().executeWithoutResult(status -> {
            setTenantContext(clientId);
            for (int i = 0; i < 10; i++) {
                auditService().append(event(clientId, i));
            }
        });
    }

    /**
     * Appends one event in its own transaction.
     */
    protected void appendEvent(UUID clientId) {
        transactionTemplate().executeWithoutResult(status -> {
            setTenantContext(clientId);
            auditService().append(event(clientId, 0));
        });
    }

    /**
     * An event to write.
     *
     * <p>The payload's keys are inserted in a NON-sorted order on purpose, and in a
     * different order each time — so that a writer which hashed the payload's RAW key
     * order would produce a different hash than the canonical form, and the verification
     * would fail. The canonicalisation is what makes the hash stable.
     */
    protected AuditEvent event(UUID clientId, int index) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("zeta", "last");
        payload.put("alpha", index);
        payload.put("middle", Map.of("nested", "value"));

        return new AuditEvent(
                UUID.randomUUID(),
                "DOCUMENT_UPLOADED",
                clientId,
                "USER",
                "user-42",
                "corr-" + UUID.randomUUID(),
                Instant.parse("2026-12-01T10:15:00Z").plusSeconds(index),
                payload);
    }

    /**
     * Runs a statement as the schema OWNER — the privileged path a tamperer would use.
     */
    protected void tamper(String sql) {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            statement.executeUpdate(sql);
        } catch (SQLException e) {
            throw new AssertionError("the tamper statement failed: " + sql, e);
        }
    }

    /**
     * Recomputes one event's own hash over its (altered) contents.
     *
     * <p>This is the forgery of case 5: the row is made internally consistent. The
     * {@code previous_hash} is deliberately left alone — a tamperer who recomputed the
     * whole chain would be rewriting every subsequent event too, which is a different
     * (and much larger) operation than the one the chain is designed to catch.
     *
     * <p><strong>The timestamp must be read the way the VERIFIER reads it</strong> — as an
     * Instant and then rendered by {@code Instant.toString()}. A timestamptz column's TEXT
     * form is Postgres's rendering ("2026-12-01 10:15:01+00"), which is a DIFFERENT string
     * from {@code Instant.toString()} ("2026-12-01T10:15:01Z"). A forger who computed the
     * hash over the column's text form would produce a hash that does not match what the
     * verifier computes — so the forgery would be detected as a broken OWN hash rather
     * than as a broken LINK, and the test would be proving something weaker than it
     * claims. The forger is assumed to know the hash formula exactly.
     */
    protected void recomputeEventHash(UUID clientId, long sequenceNumber) {
        AuditHashChain chain = new AuditHashChain(MAPPER);

        String[] row = ownerQueryForRow(
                "SELECT sequence_number, client_id, event_type, actor_type, actor_id, "
                        + "payload::text, to_char(occurred_at AT TIME ZONE 'UTC', "
                        + "'YYYY-MM-DD\"T\"HH24:MI:SS\"Z\"'), previous_hash "
                        + "FROM audit.audit_events "
                        + "WHERE client_id = '" + clientId + "' AND sequence_number = "
                        + sequenceNumber);

        Instant occurredAt = Instant.parse(row[6]);

        String recomputed = chain.eventHash(
                row[7],
                UUID.fromString(row[1]),
                Long.parseLong(row[0]),
                row[2],
                row[3],
                row[4],
                // The stored payload is re-canonicalised, exactly as the verifier does it.
                // The forger is assumed to know how the hash is computed — otherwise the
                // case proves nothing.
                chain.canonicaliseStoredPayload(row[5]),
                occurredAt.toString());

        tamper("UPDATE audit.audit_events SET event_hash = '" + recomputed
                + "' WHERE client_id = '" + clientId + "' AND sequence_number = " + sequenceNumber);
    }

    protected List<Long> ownerQueryForList(String sql) {
        List<Long> values = new ArrayList<>();
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement();
                var rs = statement.executeQuery(sql)) {
            while (rs.next()) {
                values.add(rs.getLong(1));
            }
        } catch (SQLException e) {
            throw new AssertionError(e);
        }
        return values;
    }

    protected String[] ownerQueryForRow(String sql) {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement();
                var rs = statement.executeQuery(sql)) {
            if (!rs.next()) {
                throw new AssertionError("no row for: " + sql);
            }
            String[] values = new String[8];
            for (int i = 0; i < 8; i++) {
                values[i] = rs.getString(i + 1);
            }
            return values;
        } catch (SQLException e) {
            throw new AssertionError(e);
        }
    }

    /**
     * The container the running test class uses.
     *
     * <p>Set by {@link #useContainer} from each subclass's {@code @BeforeAll}. It is static
     * because the helpers around it are static, and because the helpers must all talk to
     * the SAME database.
     */
    private static PostgreSQLContainer<?> postgres;

    /**
     * Points this class's helpers at the container the subclass owns.
     *
     * <p>Each concrete test class declares its own {@code @Container} field, because
     * Testcontainers stops a static container when the class that DECLARED it finishes. A
     * container declared in a shared superclass would be shut down by the first subclass
     * that finished, and the second subclass would then fail to connect — surfacing as
     * "Could not open JDBC Connection" on the first append, which reads like a
     * configuration problem rather than a container lifecycle one.
     */
    protected static void useContainer(PostgreSQLContainer<?> container) {
        postgres = container;
        auditConsumerDataSource = null;
        migrate();
    }

    /**
     * Applies the audit migrations.
     *
     * <p>Called from {@link #useContainer} rather than from a {@code @BeforeAll} of its
     * own. JUnit 5 runs a superclass's {@code @BeforeAll} methods BEFORE the subclass's,
     * so a migration method on this class would run before the subclass had pointed the
     * helpers at its container — and would have no database to migrate.
     */
    private static void migrate() {
        Flyway.configure()
                .dataSource(ownerDataSource())
                .locations("classpath:db/migration/audit")
                .schemas("audit")
                .defaultSchema("audit")
                .createSchemas(false)
                .load()
                .migrate();
    }

    protected static PostgreSQLContainer<?> postgres() {
        return postgres;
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

    /**
     * A guard that the chain is not silently empty.
     *
     * <p>Used by the concurrency tests: a verification over an empty chain reports "valid",
     * so a test that forgot to write anything would pass for the wrong reason.
     */
    protected void assertNotEmpty(AuditService.VerificationResult result) {
        assertThat(result.verifiedCount())
                .as("the verification must have actually verified some events — a "
                        + "verification over an EMPTY chain reports valid, so a test that "
                        + "wrote nothing would pass for the wrong reason")
                .isGreaterThan(0);
    }
}
