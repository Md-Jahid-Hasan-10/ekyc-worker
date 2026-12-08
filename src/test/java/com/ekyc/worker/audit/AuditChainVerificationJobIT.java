package com.ekyc.worker.audit;

import static org.assertj.core.api.Assertions.assertThat;

import com.ekyc.worker.common.TenantContext;
import com.ekyc.worker.observability.WorkerMetrics;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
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
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;

/**
 * Proves the audit chain verification JOB works, and that the gauge it feeds can
 * report a failure.
 *
 * <p><strong>WHAT THIS TEST IS FOR.</strong> The finding this closes (F-4) was not that
 * the verification was wrong — 10.7 proved the verification itself works against real
 * rows. It was that <em>nothing called it</em>, and that the gauge it would have fed
 * started at "verified". So this test is about the JOB and the GAUGE, not about the hash
 * formula:
 *
 * <ol>
 *   <li>the job runs, finds the tenants, and verifies their chains;
 *   <li>a TAMPERED chain is found and the gauge goes to 0 — the alert's condition;
 *   <li>an UNTAMPERED chain leaves the gauge at 1;
 *   <li>the gauge starts at 0, before anything has been verified.
 * </ol>
 *
 * <p><strong>WHY THIS RUNS AS THE {@code ekyc_audit_app} ROLE.</strong> That is the role
 * the production job runs as, and the role's inability to see rows without a tenant
 * context is the thing that makes the false pass possible. A test that ran the
 * verification as the schema owner would pass whether or not the job's tenant-context
 * wiring was correct — because the owner bypasses RLS. So the test uses the SAME
 * restricted role the job uses, and the tamper is done through a separate owner
 * connection, exactly as a real tamperer with database access would.
 *
 * <p><strong>THE CONTROL CASE.</strong> The test that matters most is the tampered one.
 * If the job silently verified nothing and reported success, the gauge would read 1 and
 * the alert would never fire — a green suite over a control that does not work. So the
 * tampered case asserts the gauge goes to 0, and the untampered case asserts it goes
 * back to 1. The pair distinguishes "the job verifies" from "the job reports a number".
 */
@Testcontainers
class AuditChainVerificationJobIT {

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

    /**
     * The verification role's DataSource — {@code ekyc_audit_app}.
     *
     * <p><strong>ONE instance, shared by everything.</strong> Spring binds a
     * transaction's connection to the DataSource INSTANCE, so a template built on a
     * different instance than the transaction manager would use a different connection —
     * and the tenant context, which is set through {@code set_config} on the connection it
     * runs on, would land on a connection the verification never reads. The verification
     * would then see ZERO rows and report "valid" over an empty chain: the silent false
     * pass. This exact trap is why the instance is shared.
     */
    private static DataSource auditAppDataSource;

    private static synchronized DataSource auditAppDataSource() {
        if (auditAppDataSource == null) {
            var dataSource = new DriverManagerDataSource();
            dataSource.setDriverClassName("org.postgresql.Driver");
            dataSource.setUrl(POSTGRES.getJdbcUrl());
            dataSource.setUsername("ekyc_audit_app");
            dataSource.setPassword(APP_ROLE_PASSWORD);
            auditAppDataSource = dataSource;
        }
        return auditAppDataSource;
    }

    private static JdbcTemplate auditAppJdbcTemplate() {
        return new JdbcTemplate(auditAppDataSource());
    }

    private static TransactionTemplate auditAppTransactionTemplate() {
        return new TransactionTemplate(new DataSourceTransactionManager(auditAppDataSource()));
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

    private PrometheusMeterRegistry registry;
    private WorkerMetrics metrics;
    private AuditChainVerificationService service;
    private AuditChainVerificationJob job;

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
    void setUp() {
        clearTheTable();

        registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        metrics = new WorkerMetrics(registry);

        JdbcTemplate jdbc = auditAppJdbcTemplate();
        TenantContext tenantContext = new TenantContext(jdbc);

        // The verifier is built WITH the metrics — deliberately.
        //
        // The production config builds it WITHOUT them, so the per-tenant gauge write
        // in AuditService.verify() cannot happen. But if it could, the pass over many
        // tenants would leave the LAST tenant's verdict standing: a broken tenant
        // verified first and a healthy one verified second would leave the gauge at 1,
        // and the alert would not fire. A test with a metrics-free verifier cannot
        // see that, because the write is impossible — so the test's verifier is
        // given the metrics, and the SERVICE's use of verifyQuietly is what stops it.
        //
        // That is the shape where only one mechanism can fire.
        AuditService verifier = new AuditService(jdbc, new AuditHashChain(MAPPER), metrics);

        service = new AuditChainVerificationService(jdbc, verifier, tenantContext);

        // A lock that always succeeds. The lock's own behaviour is proved against Redis
        // by RedisRetentionLockIT; what matters HERE is that the job reaches the pass.
        job = new AuditChainVerificationJob(service, new AlwaysAcquiringLock(), metrics);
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
    // The gauge's starting state.
    // ---------------------------------------------------------------------

    @Test
    @DisplayName("the audit chain gauge starts at 0 — 'not verified', not 'verified'")
    void theGaugeStartsAtZero() {
        assertThat(registry.get("ekyc.audit.chain.verified").gauge().value())
                .as("the gauge must read 0 before anything has been verified. It used to "
                        + "start at 1, which meant the alert (expr: ekyc:audit_chain_verified "
                        + "== 0) could never fire — a guard that can never fire is not a guard")
                .isZero();
    }

    // ---------------------------------------------------------------------
    // The control case: a tampered chain must be found.
    // ---------------------------------------------------------------------

    @Test
    @DisplayName("a TAMPERED chain is found by the job and the gauge goes to 0")
    void aTamperedChainIsFoundAndTheGaugeGoesToZero() {
        UUID clientId = UUID.randomUUID();
        appendTenEvents(clientId);

        // The tamper, as the schema OWNER — the privileged path a tamperer with
        // database access would take. The verification role cannot do this itself,
        // which is the point.
        tamper("UPDATE audit.audit_events SET payload = '{\"documentType\":\"BACK\"}' "
                + "WHERE client_id = '" + clientId + "' AND sequence_number = 5");

        job.runUnderLock();

        assertThat(registry.get("ekyc.audit.chain.verified").gauge().value())
                .as("a tampered chain MUST drive the gauge to 0. This is the alert's "
                        + "condition — ekyc:audit_chain_verified == 0 — and it is the whole "
                        + "reason the job exists. If the gauge were still 1 here, the job "
                        + "would be reporting a number it did not earn")
                .isZero();
    }

    @Test
    @DisplayName("the job reports the tampered tenant as BROKEN, with the sequence number")
    void theJobReportsTheBrokenTenant() {
        UUID clientId = UUID.randomUUID();
        appendTenEvents(clientId);

        tamper("UPDATE audit.audit_events SET payload = '{\"documentType\":\"BACK\"}' "
                + "WHERE client_id = '" + clientId + "' AND sequence_number = 5");

        AuditChainVerificationService.PassResult result = service.verifyAllChains();

        assertThat(result.broken())
                .as("the pass must count the tampered chain as broken")
                .isEqualTo(1);
        assertThat(result.verified()).isZero();
        assertThat(result.allVerified())
                .as("a pass with a broken chain is not a clean pass")
                .isFalse();
    }

    // ---------------------------------------------------------------------
    // The clean case.
    // ---------------------------------------------------------------------

    @Test
    @DisplayName("an UNTAMPERED chain verifies and the gauge goes to 1")
    void anUntamperedChainVerifiesAndTheGaugeGoesToOne() {
        UUID clientId = UUID.randomUUID();
        appendTenEvents(clientId);

        job.runUnderLock();

        assertThat(registry.get("ekyc.audit.chain.verified").gauge().value())
                .as("an untampered chain MUST drive the gauge to 1 — otherwise the alert "
                        + "would fire forever on a healthy platform and the operators would "
                        + "learn to ignore it")
                .isEqualTo(1.0);
    }

    @Test
    @DisplayName("the job verifies EVERY tenant, not just one")
    void theJobVerifiesEveryTenant() {
        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();
        appendTenEvents(first);
        appendTenEvents(second);

        AuditChainVerificationService.PassResult result = service.verifyAllChains();

        assertThat(result.tenants())
                .as("both tenants must be in the pass's work list")
                .isEqualTo(2);
        assertThat(result.verified()).isEqualTo(2);
        assertThat(result.allVerified()).isTrue();
    }

    @Test
    @DisplayName("one broken tenant does not hide another one")
    void oneBrokenTenantDoesNotHideAnother() {
        UUID healthy = UUID.randomUUID();
        UUID broken = UUID.randomUUID();
        appendTenEvents(healthy);
        appendTenEvents(broken);

        tamper("UPDATE audit.audit_events SET payload = '{\"documentType\":\"BACK\"}' "
                + "WHERE client_id = '" + broken + "' AND sequence_number = 5");

        AuditChainVerificationService.PassResult result = service.verifyAllChains();

        assertThat(result.verified())
                .as("the healthy tenant must still be verified — a pass that stopped at the "
                        + "first break would leave the healthy tenant unchecked")
                .isEqualTo(1);
        assertThat(result.broken()).isEqualTo(1);
    }

    @Test
    @DisplayName("the gauge is 0 when one tenant is broken, even if another is verified last")
    void theGaugeIsZeroWhenOneTenantIsBrokenAndAnotherIsVerifiedLast() {
        // The broken tenant is visited FIRST, so a per-tenant gauge write would be
        // OVERWRITTEN by the healthy tenant's verdict and the gauge would end at 1.
        // The tenants are visited in the order the discovery function returns them,
        // which is ORDER BY client_id — so the ids are chosen to put the broken one
        // first.
        UUID broken = UUID.fromString("00000000-0000-0000-0000-000000000001");
        UUID healthy = UUID.fromString("ffffffff-ffff-ffff-ffff-ffffffffffff");
        appendTenEvents(broken);
        appendTenEvents(healthy);

        tamper("UPDATE audit.audit_events SET payload = '{\"documentType\":\"BACK\"}' "
                + "WHERE client_id = '" + broken + "' AND sequence_number = 5");

        job.runUnderLock();

        assertThat(registry.get("ekyc.audit.chain.verified").gauge().value())
                .as("the gauge must be 0. The broken tenant is verified FIRST and the "
                        + "healthy one SECOND, so a per-tenant gauge write would leave the "
                        + "gauge reading 1 — the healthy tenant's verdict overwriting the "
                        + "broken one, and a broken audit trail reported as intact")
                .isZero();
    }

    // ---------------------------------------------------------------------
    // The false pass — the failure mode this whole design exists to prevent.
    // ---------------------------------------------------------------------

    @Test
    @DisplayName("a tenant with NO visible rows is reported as BROKEN, not as valid")
    void aTenantWithNoVisibleRowsIsReportedAsBroken() {
        UUID clientId = UUID.randomUUID();
        appendTenEvents(clientId);

        // Take the tenant context away: the discovery function still lists the tenant
        // (it is SECURITY DEFINER), but the verification cannot see its rows. This is
        // the shape of a misconfigured role, a changed policy, or a lost grant — and it
        // must NOT produce "valid over 0 links".
        AuditChainVerificationService blindService = new AuditChainVerificationService(
                auditAppJdbcTemplate(),
                new AuditService(auditAppJdbcTemplate(), new AuditHashChain(MAPPER)),
                new TenantContext(auditAppJdbcTemplate()) {
                    @Override
                    public void setClientId(UUID clientId) {
                        // Deliberately sets NOTHING. The policy then denies every row.
                    }
                });

        AuditChainVerificationService.PassResult result = blindService.verifyAllChains();

        assertThat(result.broken() + result.errored())
                .as("a tenant the verifier could not read must be counted as NOT verified. "
                        + "Reporting it as valid would be the silent false pass — the "
                        + "compliance report saying the record is intact when it was never "
                        + "read")
                .isGreaterThan(0);
        assertThat(result.allVerified()).isFalse();
    }

    @Test
    @DisplayName("a pass that could not run leaves the gauge at 0")
    void aPassThatCouldNotRunLeavesTheGaugeAtZero() {
        AuditChainVerificationJob failingJob = new AuditChainVerificationJob(
                new FailingService(),
                new AlwaysAcquiringLock(),
                metrics);

        failingJob.runUnderLock();

        assertThat(registry.get("ekyc.audit.chain.verified").gauge().value())
                .as("a pass that ERRORED must not be recorded as a pass. The alternative is "
                        + "a compliance control that reports success without having run")
                .isZero();
    }

    // ---------------------------------------------------------------------
    // Helpers.
    // ---------------------------------------------------------------------

    private void appendTenEvents(UUID clientId) {
        auditAppTransactionTemplate().executeWithoutResult(status -> {
            new TenantContext(auditAppJdbcTemplate()).setClientId(clientId);
            AuditService writer = new AuditService(
                    auditAppJdbcTemplate(), new AuditHashChain(MAPPER));
            for (int i = 0; i < 10; i++) {
                writer.append(event(clientId, i));
            }
        });
    }

    private AuditEvent event(UUID clientId, int index) {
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

    private void tamper(String sql) {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            statement.executeUpdate(sql);
        } catch (SQLException e) {
            throw new AssertionError(e);
        }
    }

    /**
     * A lock that always succeeds, so the job reaches the pass.
     */
    private static final class AlwaysAcquiringLock extends RedisRetentionLock {

        AlwaysAcquiringLock() {
            super(null, java.time.Duration.ofMinutes(1), "test:lock:audit-chain-verification");
        }

        @Override
        public boolean tryAcquire() {
            return true;
        }

        @Override
        public boolean renew() {
            return true;
        }

        @Override
        public void release() {
            // nothing to release
        }
    }

    /**
     * A service whose pass always throws, so the job's error path can be proved.
     */
    private static final class FailingService extends AuditChainVerificationService {

        FailingService() {
            super(
                    auditAppJdbcTemplate(),
                    new AuditService(auditAppJdbcTemplate(), new AuditHashChain(MAPPER)),
                    new TenantContext(auditAppJdbcTemplate()));
        }

        @Override
        public AuditChainVerificationService.PassResult verifyAllChains() {
            throw new IllegalStateException("the database is unreachable");
        }
    }
}
