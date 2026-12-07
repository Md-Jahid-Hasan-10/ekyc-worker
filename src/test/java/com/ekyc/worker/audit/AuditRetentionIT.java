package com.ekyc.worker.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ekyc.worker.common.TenantContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;

/**
 * Proves the retention job deletes what it should, keeps what it should, and never goes
 * below the regulatory floor.
 *
 * <p><strong>The two cases MASTER.md names are here</strong>: a tenant configured at the
 * 1825-day floor keeps its events, and a tenant configured BELOW the floor has the floor
 * applied instead.
 *
 * <p><strong>Why the floor test is the one that matters most.</strong> A retention job
 * that deletes too much is a compliance incident; a job that deletes too little is a
 * storage cost. The floor is the guard against the first, and it is the one thing in
 * this task that a misconfiguration must not be able to defeat. So the test does not
 * merely assert the effective number — it asserts that a tenant configured at 30 days
 * still has its 31-day-old events after a pass.
 *
 * <p><strong>The job runs as a different role from the writer.</strong> The rows are
 * written by the audit consumer (SELECT, INSERT) and deleted by the retention role
 * (SELECT, DELETE). Both are exercised here, so the test proves the two roles work
 * together — and that the consumer still cannot delete.
 */
@Testcontainers
class AuditRetentionIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("ekyc")
            .withUsername("ek_admin")
            .withPassword("ek_admin")
            .withCopyFileToContainer(
                    MountableFile.forClasspathResource("db/test-schema-init.sql"),
                    "/docker-entrypoint-initdb.d/10-test-schemas.sql");

    private static final String APP_ROLE_PASSWORD = "ekyc_local_dev";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static DataSource retentionDataSource;

    /**
     * The retention role's DataSource — ONE instance, shared by everything.
     *
     * <p>Spring binds a transaction's connection to the DataSource INSTANCE. A template
     * on a different instance than the transaction manager would use a different
     * connection — and the tenant context, set through {@code set_config} on the
     * connection it runs on, would land on a connection the DELETE never uses. The
     * DELETE would then be refused by the RLS policy, and the failure would look like a
     * policy problem rather than a wiring one.
     */
    private static synchronized DataSource retentionDataSource() {
        if (retentionDataSource == null) {
            var dataSource = new DriverManagerDataSource();
            dataSource.setDriverClassName("org.postgresql.Driver");
            dataSource.setUrl(POSTGRES.getJdbcUrl());
            dataSource.setUsername("ekyc_audit_retention");
            dataSource.setPassword(APP_ROLE_PASSWORD);
            retentionDataSource = dataSource;
        }
        return retentionDataSource;
    }

    private static JdbcTemplate retentionJdbc() {
        return new JdbcTemplate(retentionDataSource());
    }

    private static TransactionTemplate transactionTemplate() {
        return new TransactionTemplate(new DataSourceTransactionManager(retentionDataSource()));
    }

    private static DataSource ownerDataSource() {
        var dataSource = new DriverManagerDataSource();
        dataSource.setDriverClassName("org.postgresql.Driver");
        dataSource.setUrl(POSTGRES.getJdbcUrl());
        dataSource.setUsername(POSTGRES.getUsername());
        dataSource.setPassword(POSTGRES.getPassword());
        return dataSource;
    }

    private static Connection ownerConnection() throws SQLException {
        return DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    @BeforeAll
    static void applyMigrations() {
        Flyway.configure()
                .dataSource(ownerDataSource())
                .locations("classpath:db/migration/audit")
                .schemas("audit")
                .defaultSchema("audit")
                .createSchemas(false)
                .load()
                .migrate();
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
    // The floor.
    // ---------------------------------------------------------------------

    @Test
    @DisplayName("a tenant configured BELOW the 1825-day floor has the floor applied")
    void aConfiguredValueBelowTheFloorIsRaisedToTheFloor() {
        // 30 days. A plausible misconfiguration — someone sets "30 days" thinking it
        // means 30 months, or copies a document retention value, or types 30 where
        // they meant 3650.
        var provider = new RetentionPolicyProvider() {
            @Override
            public int retentionDays(UUID clientId) {
                return 30;
            }
        };

        var service = new AuditRetentionService(retentionJdbc(), provider);

        assertThat(service.effectiveRetentionDays(UUID.randomUUID()))
                .as("a configured value below the regulatory floor MUST be raised to the "
                        + "floor. A data misconfiguration must not be able to shorten a "
                        + "retention period")
                .isEqualTo(AuditRetentionService.MINIMUM_RETENTION_DAYS);
    }

    @Test
    @DisplayName("a tenant configured ABOVE the floor keeps its longer period")
    void aConfiguredValueAboveTheFloorIsKept() {
        var provider = new RetentionPolicyProvider() {
            @Override
            public int retentionDays(UUID clientId) {
                return 3650;
            }
        };

        var service = new AuditRetentionService(retentionJdbc(), provider);

        assertThat(service.effectiveRetentionDays(UUID.randomUUID()))
                .as("the floor is a MINIMUM, not a fixed value. A tenant that has agreed to "
                        + "keep audit records for ten years keeps them for ten years")
                .isEqualTo(3650);
    }

    @Test
    @DisplayName("a tenant at the floor KEEPS its events, and one below the floor also keeps "
            + "them — the floor is applied in both cases")
    void aTenantAtOrBelowTheFloorKeepsItsEvents() {
        UUID clientId = UUID.randomUUID();

        // 100 days old. Older than the configured 30 days, younger than the floor —
        // so it survives ONLY because the floor was applied. This is the event the
        // test exists for.
        writeEvent(clientId, Instant.now().minus(Duration.ofDays(100)));
        // 1824 days old. ONE DAY younger than the floor — the tightest case that must
        // survive.
        writeEvent(clientId, Instant.now().minus(Duration.ofDays(1824)));
        // 1826 days old. ONE DAY older than the floor — the tightest case that must go.
        writeEvent(clientId, Instant.now().minus(Duration.ofDays(1826)));

        assertThat(countRows(clientId)).isEqualTo(3);

        // The provider says 30 days — below the floor. The floor must win.
        var service = new AuditRetentionService(retentionJdbc(), ignored -> 30);
        int deleted = service.purgeExpiredEvents(clientId);

        assertThat(deleted)
                .as("ONLY the event older than the floor may be deleted. The 100-day and "
                        + "1824-day events are inside the floor and must survive, even "
                        + "though the configured value was 30 days")
                .isEqualTo(1);
        assertThat(countRows(clientId)).isEqualTo(2);
    }

    // ---------------------------------------------------------------------
    // The deletion itself.
    // ---------------------------------------------------------------------

    @Test
    @DisplayName("events older than the retention period are deleted, and newer ones are kept")
    void expiredEventsAreDeletedAndCurrentOnesAreKept() {
        UUID clientId = UUID.randomUUID();

        writeEvent(clientId, Instant.now().minus(Duration.ofDays(4000)));
        writeEvent(clientId, Instant.now().minus(Duration.ofDays(2000)));
        writeEvent(clientId, Instant.now().minus(Duration.ofDays(100)));
        writeEvent(clientId, Instant.now().minus(Duration.ofDays(1)));

        var service = new AuditRetentionService(retentionJdbc(), ignored -> 1825);
        int deleted = service.purgeExpiredEvents(clientId);

        assertThat(deleted)
                .as("exactly the two events older than 1825 days must be deleted")
                .isEqualTo(2);
        assertThat(countRows(clientId)).isEqualTo(2);

        // And the RIGHT two survived — the recent ones, not just any two.
        List<Long> ages = new java.util.ArrayList<>();
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement();
                var rs = statement.executeQuery(
                        "SELECT EXTRACT(EPOCH FROM (now() - occurred_at))::bigint / 86400 "
                                + "FROM audit.audit_events WHERE client_id = '"
                                + clientId + "' ORDER BY occurred_at ASC")) {
            while (rs.next()) {
                ages.add(rs.getLong(1));
            }
        } catch (SQLException e) {
            throw new AssertionError(e);
        }

        assertThat(ages)
                .as("the SURVIVING events must be the recent ones. A delete that removed the "
                        + "wrong rows would still delete two and leave two")
                .allSatisfy(age -> assertThat(age).isLessThan(1825L));
    }

    @Test
    @DisplayName("the delete is per tenant — one tenant's expiry never touches another's")
    void theDeleteIsPerTenant() {
        UUID expiredTenant = UUID.randomUUID();
        UUID keptTenant = UUID.randomUUID();

        writeEvent(expiredTenant, Instant.now().minus(Duration.ofDays(4000)));
        writeEvent(keptTenant, Instant.now().minus(Duration.ofDays(4000)));

        var service = new AuditRetentionService(retentionJdbc(), ignored -> 1825);
        int deleted = service.purgeExpiredEvents(expiredTenant);

        assertThat(deleted).isEqualTo(1);
        assertThat(countRows(expiredTenant))
                .as("the expired tenant's row must be gone")
                .isZero();
        assertThat(countRows(keptTenant))
                .as("the other tenant's row must NOT be touched. Retention is per tenant, "
                        + "and a tenant's period says nothing about anyone else's")
                .isEqualTo(1);
    }

    @Test
    @DisplayName("the job deletes in batches, and every batch is deleted")
    void theDeleteIsBatchedAndEveryBatchIsDeleted() {
        UUID clientId = UUID.randomUUID();

        // 25 expired events, with a batch size of 10. The job must loop: 10, 10, 5.
        for (int i = 0; i < 25; i++) {
            writeEvent(clientId, Instant.now().minus(Duration.ofDays(4000 + i)));
        }

        var service = new AuditRetentionService(retentionJdbc(), ignored -> 1825, 10);
        int deleted = service.purgeExpiredEvents(clientId);

        assertThat(deleted)
                .as("every expired row must be deleted, not just the first batch. A job "
                        + "that stopped after one batch would leave the rest for ever")
                .isEqualTo(25);
        assertThat(countRows(clientId)).isZero();
    }

    @Test
    @DisplayName("the job is idempotent — a second pass deletes nothing")
    void aSecondPassDeletesNothing() {
        UUID clientId = UUID.randomUUID();
        writeEvent(clientId, Instant.now().minus(Duration.ofDays(4000)));

        var service = new AuditRetentionService(retentionJdbc(), ignored -> 1825);

        assertThat(service.purgeExpiredEvents(clientId)).isEqualTo(1);
        assertThat(service.purgeExpiredEvents(clientId))
                .as("the job runs on a timer and must be safe to run again immediately. A "
                        + "second pass over an already-purged tenant must delete nothing")
                .isZero();
    }

    // ---------------------------------------------------------------------
    // The tenant discovery.
    // ---------------------------------------------------------------------

    @Test
    @DisplayName("the job finds the tenants that have audit rows")
    void theJobFindsTheTenantsWithAuditRows() {
        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();

        writeEvent(first, Instant.now().minus(Duration.ofDays(1)));
        writeEvent(second, Instant.now().minus(Duration.ofDays(1)));
        writeEvent(second, Instant.now().minus(Duration.ofDays(2)));

        var service = new AuditRetentionService(retentionJdbc(), ignored -> 1825);

        assertThat(service.tenantsWithAuditEvents())
                .as("the job's work list comes from the audit table. The retention role is "
                        + "subject to the table's tenant policy, so this SELECT runs "
                        + "WITHOUT a tenant context — and it must still return the "
                        + "tenants, or the job would silently find nothing and purge "
                        + "nothing while looking perfectly healthy")
                .containsExactlyInAnyOrder(first, second);
    }

    @Test
    @DisplayName("the discovery role CANNOT log in — the tenant list is reachable only "
            + "through the function")
    void theDiscoveryRoleCannotLogIn() {
        // The role must be NOLOGIN. It holds SELECT on the audit table (its
        // function's body needs it), so if it could also LOG IN, the function's
        // narrowness would be a promise rather than a fact.
        assertThat(new JdbcTemplate(ownerDataSource()).queryForObject(
                "SELECT rolcanlogin FROM pg_roles WHERE rolname = 'ekyc_audit_discovery'",
                Boolean.class))
                .as("the discovery role must be NOLOGIN. It can read the audit table, so "
                        + "if it could also connect, every tenant's audit rows would be "
                        + "reachable with that one credential")
                .isFalse();

        // And a connection attempt is refused. The role has no password, so Postgres
        // reports the password failure first — but the connection does not succeed,
        // and that is the property.
        assertThatThrownBy(() -> {
            try (Connection connection = DriverManager.getConnection(
                    POSTGRES.getJdbcUrl(), "ekyc_audit_discovery", APP_ROLE_PASSWORD);
                    Statement statement = connection.createStatement()) {
                statement.execute("SELECT 1");
            }
        })
                .isInstanceOf(SQLException.class);
    }

    @Test
    @DisplayName("the discovery role can SELECT but canNOT write — the exception stays narrow")
    void theDiscoveryRoleCanReadButNotWrite() {
        // It CAN read — its function's body needs it.
        assertThat(new JdbcTemplate(ownerDataSource()).queryForObject(
                "SELECT has_table_privilege('ekyc_audit_discovery', 'audit.audit_events', "
                        + "'SELECT')", Boolean.class))
                .as("the discovery role must hold SELECT — its function body executes "
                        + "with the owner's privileges")
                .isTrue();

        // It CANNOT write. A BYPASSRLS role that could INSERT, UPDATE or DELETE
        // audit rows could forge or erase evidence — the exact thing the whole
        // append-only design exists to prevent. The V2 migration asserts this too,
        // but a test that fails at runtime says it where a developer is looking.
        assertThat(new JdbcTemplate(ownerDataSource()).queryForObject(
                "SELECT has_table_privilege('ekyc_audit_discovery', 'audit.audit_events', "
                        + "'INSERT') OR has_table_privilege('ekyc_audit_discovery', "
                        + "'audit.audit_events', 'UPDATE') OR "
                        + "has_table_privilege('ekyc_audit_discovery', 'audit.audit_events', "
                        + "'DELETE')", Boolean.class))
                .as("the discovery role must hold NO write privilege on audit.audit_events. "
                        + "A BYPASSRLS role that could write could forge or erase the very "
                        + "evidence the audit trail exists to keep")
                .isFalse();
    }

    @Test
    @DisplayName("the retention role still cannot READ an audit row — the function gives "
            + "it a tenant LIST, not access to their data")
    void theRetentionRoleStillCannotReadRows() {
        UUID clientId = UUID.randomUUID();
        writeEvent(clientId, Instant.now().minus(Duration.ofDays(1)));

        // It CAN call the function.
        assertThat(new AuditRetentionService(retentionJdbc(), ignored -> 1825)
                .tenantsWithAuditEvents())
                .contains(clientId);

        // But it CANNOT read a row directly. Its SELECT is filtered by the tenant
        // policy, and with no tenant context that matches nothing.
        assertThat(new JdbcTemplate(retentionDataSource()).queryForObject(
                "SELECT count(*) FROM audit.audit_events", Integer.class))
                .as("the retention role must still be unable to read audit rows. If it "
                        + "could, the tenant-discovery function would have handed it more "
                        + "than a list of ids")
                .isZero();
    }

    // ---------------------------------------------------------------------
    // The grants.
    // ---------------------------------------------------------------------

    @Test
    @DisplayName("the retention role can DELETE but cannot INSERT or UPDATE an audit row")
    void theRetentionRoleCanDeleteButNotWrite() {
        UUID clientId = UUID.randomUUID();
        writeEvent(clientId, Instant.now().minus(Duration.ofDays(4000)));

        // It CAN delete — that is its job.
        var service = new AuditRetentionService(retentionJdbc(), ignored -> 1825);
        assertThat(service.purgeExpiredEvents(clientId)).isEqualTo(1);

        // It CANNOT insert. A role that could write audit rows could forge them, and
        // the whole tamper-evidence design rests on the writer and the deleter being
        // different roles.
        assertThatThrownBy(() -> {
            try (Connection connection = retentionConnection();
                    Statement statement = connection.createStatement()) {
                statement.executeUpdate(
                        "INSERT INTO audit.audit_events (event_id, client_id, sequence_number, "
                                + "event_type, action, actor_type, payload, payload_hash, "
                                + "occurred_at, event_hash) VALUES (gen_random_uuid(), '"
                                + clientId + "', 1, 'FORGED', 'FORGED', 'SYSTEM', '{}', 'x', "
                                + "now(), 'x')");
            }
        })
                .isInstanceOf(SQLException.class)
                .satisfies(e -> assertThat(e.getMessage()).containsIgnoringCase("permission denied"));

        // It CANNOT update. It may remove expired rows; it may never rewrite a live one.
        writeEvent(clientId, Instant.now().minus(Duration.ofDays(1)));
        assertThatThrownBy(() -> {
            try (Connection connection = retentionConnection();
                    Statement statement = connection.createStatement()) {
                statement.executeUpdate(
                        "UPDATE audit.audit_events SET event_type = 'TAMPERED' WHERE client_id = '"
                                + clientId + "'");
            }
        })
                .isInstanceOf(SQLException.class)
                .satisfies(e -> assertThat(e.getMessage()).containsIgnoringCase("permission denied"));
    }

    @Test
    @DisplayName("the audit CONSUMER still cannot DELETE — the trail stays append-only")
    void theAuditConsumerStillCannotDelete() {
        UUID clientId = UUID.randomUUID();
        writeEvent(clientId, Instant.now().minus(Duration.ofDays(1)));

        assertThatThrownBy(() -> {
            try (Connection connection = DriverManager.getConnection(
                    POSTGRES.getJdbcUrl(), "ekyc_audit_consumer", APP_ROLE_PASSWORD);
                    Statement statement = connection.createStatement()) {
                statement.executeUpdate(
                        "DELETE FROM audit.audit_events WHERE client_id = '" + clientId + "'");
            }
        })
                .isInstanceOf(SQLException.class)
                .satisfies(e -> assertThat(e.getMessage()).containsIgnoringCase("permission denied"));
    }

    // ---------------------------------------------------------------------
    // Helpers.
    // ---------------------------------------------------------------------

    private static Connection retentionConnection() throws SQLException {
        return DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), "ekyc_audit_retention", APP_ROLE_PASSWORD);
    }

    /**
     * Writes an audit row as the schema owner, with a given age.
     *
     * <p>Written as the owner rather than through the writer, because the test needs to
     * control the row's age exactly, and the hash chain is not what this test is about.
     *
     * <p>**THE SEQUENCE NUMBER IS DETERMINISTIC AND MONOTONIC PER CLIENT, AND THAT
     * IS NOT COSMETIC.** The schema says so: `sequence_number` is unique and monotonic
     * per `client_id`, and the production writer computes it with a LOCKED counter —
     * {@code AuditService.append} takes a lock rather than doing
     * {@code max(sequence_number) + 1}. This helper used to draw a RANDOM number in
     * [0, 1,000,000) instead, which:
     *
     * <ul>
     *   <li>breaks the schema's own contract — the column is meant to be monotonic, and
     *       a random draw is not;</li>
     *   <li>and made the test FLAKY: the unique constraint
     *       {@code idx_audit_chain (client_id, sequence_number)} could be violated by a
     *       collision, and the test that writes 25 events for one client has a
     *       birthday-collision probability of about 0.03% — small, but it fails a CI
     *       run every few hundred. Measured: this exact failure was seen in the full
     *       suite, as {@code duplicate key value violates unique constraint
     *       "idx_audit_chain"}, and the test passed when run alone.</li>
     * </ul>
     *
     * <p>A test that fails a few runs in a hundred is a test that costs a team's
     * afternoon, so the sequence is now a per-client counter — which is also what the
     * production column means.
     */
    private void writeEvent(UUID clientId, Instant occurredAt) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("documentType", "FRONT");

        String canonicalPayload;
        try {
            canonicalPayload = new ObjectMapper()
                    .writer()
                    .with(com.fasterxml.jackson.databind.SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
                    .writeValueAsString(payload);
        } catch (Exception e) {
            throw new AssertionError(e);
        }

        long sequence = nextSequenceNumber(clientId);

        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            statement.executeUpdate(
                    "INSERT INTO audit.audit_events (event_id, client_id, sequence_number, "
                            + "event_type, action, actor_type, actor_id, payload, payload_hash, "
                            + "occurred_at, previous_hash, event_hash) VALUES ("
                            + "gen_random_uuid(), '" + clientId + "', " + sequence
                            + ", 'DOCUMENT_UPLOADED', 'DOCUMENT_UPLOADED', 'USER', 'user-42', "
                            + "'" + canonicalPayload + "'::jsonb, '"
                            + sha256(canonicalPayload) + "', "
                            + "TIMESTAMPTZ '" + occurredAt + "', '"
                            + "0".repeat(64) + "', 'hash')");
        } catch (SQLException e) {
            throw new AssertionError(e);
        }
    }

    /**
     * The next sequence number for a client — monotonic, per client, and never reused.
     *
     * <p>Computed from the rows already written for that client, so it matches what the
     * production column means: the chain continues where it left off. Two clients have
     * two independent chains, exactly as the schema's unique constraint says — the key
     * is {@code (client_id, sequence_number)}, so the same number for two clients is
     * not a collision.
     */
    private long nextSequenceNumber(UUID clientId) {
        return sequenceNumbers.computeIfAbsent(clientId, key -> new AtomicLong())
                .incrementAndGet();
    }

    /** The per-client sequence counter. One per client, and monotonic within it. */
    private final Map<UUID, AtomicLong> sequenceNumbers = new ConcurrentHashMap<>();

    private static String sha256(String value) {
        try {
            byte[] hash = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                hex.append(Character.forDigit((b >> 4) & 0xF, 16));
                hex.append(Character.forDigit(b & 0xF, 16));
            }
            return hex.toString();
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private int countRows(UUID clientId) {
        return new JdbcTemplate(ownerDataSource()).queryForObject(
                "SELECT count(*) FROM audit.audit_events WHERE client_id = ?",
                Integer.class,
                clientId);
    }
}
