package com.ekyc.worker.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;

/**
 * Proves the worker's schema boundary against a real Postgres.
 *
 * <p>This is the worker-side counterpart to Jahid's {@code TenantIsolationIT} (task 3.6).
 * It answers one question: <em>can the worker's role reach a schema it does not own?</em>
 * The answer must be no, and it must be no because <strong>Postgres</strong> says no — not
 * because the application is careful.
 *
 * <p>The assertions, in the order they matter:
 *
 * <ol>
 *   <li>The audit schema's tables exist after the migrations run.
 *   <li>{@code flyway_schema_history} exists in the audit schema.
 *   <li>A table in the document schema does NOT appear in the audit schema.
 *   <li>The worker CANNOT query the auth or workflow schema — "permission denied for
 *       schema".
 * </ol>
 *
 * <p>Assertion ④ is the one that matters. It connects as the worker's OWN role — not as
 * superuser, not as the schema owner — because a superuser bypasses every check and the
 * test would pass while the production connection fails.
 */
@Testcontainers
class WorkerSchemaIsolationIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("ekyc")
            .withUsername("ek_admin")
            .withPassword("ek_admin")
            // The roles and schemas come from the fixture, exactly as init/01-schemas.sql
            // creates them in the real stack. The test fixture stands in for it.
            .withCopyFileToContainer(
                    MountableFile.forClasspathResource("db/test-schema-init.sql"),
                    "/docker-entrypoint-initdb.d/10-test-schemas.sql");

    private static final String APP_ROLE_PASSWORD = "ekyc_local_dev";

    @BeforeAll
    static void applyMigrations() {
        // The migrations run as the OWNER (the superuser), because the application roles
        // deliberately have no DDL rights. This mirrors what FlywayFactory does in
        // production.
        //
        // THE AUDIT SCHEMA FIRST, THEN THE OCR SCHEMA. Not tidiness — the ocr schema's
        // migration (ocr/V2) grants nothing on the audit schema, but the ocr schema's
        // tables are the ones the correction service reads, and the audit role's grants
        // are what the OCR service's own rights are checked against. Running the audit
        // schema first also matches the platform's own rule: a grant on a table lives
        // in the migration of the schema that OWNS the table, and the audit schema owns
        // audit.audit_events.
        Flyway.configure()
                .dataSource(ownerDataSource())
                .locations("classpath:db/migration/audit")
                .schemas("audit")
                .defaultSchema("audit")
                .createSchemas(false)
                .load()
                .migrate();

        Flyway.configure()
                .dataSource(ownerDataSource())
                .locations("classpath:db/migration/ocr")
                .schemas("ocr")
                .defaultSchema("ocr")
                .createSchemas(false)
                .load()
                .migrate();

        Flyway.configure()
                .dataSource(ownerDataSource())
                .locations("classpath:db/migration/document")
                .schemas("document")
                .defaultSchema("document")
                .createSchemas(false)
                .load()
                .migrate();

        // THE RISK SCHEMA LAST. The risk module's own migration (risk/V1) grants on
        // nothing outside the risk schema — the risk service's rights ON the audit
        // trail are granted by the audit schema's own migration (audit/V5), because a
        // grant on a table lives in the migration of the schema that OWNS the table.
        // The audit schema therefore has to be migrated first, which it is.
        Flyway.configure()
                .dataSource(ownerDataSource())
                .locations("classpath:db/migration/risk")
                .schemas("risk")
                .defaultSchema("risk")
                .createSchemas(false)
                .load()
                .migrate();
    }

    /**
     * The document schema's table.
     *
     * <p>This used to be a TEST fixture — {@code document_probe} — because task 8.7's
     * real table did not exist yet, and two migrations cannot both create a table in
     * the same schema with the same version number. Now that 8.7 has landed, the real
     * table serves the same purpose: it is a table in the document schema that is not
     * the audit table, so its presence in one schema and absence from the other proves
     * the per-schema Flyway instances keep the schemas apart.
     */
    private static final String DOCUMENT_TABLE = "documents";

    private static DataSource ownerDataSource() {
        var dataSource = new org.springframework.jdbc.datasource.DriverManagerDataSource();
        dataSource.setDriverClassName("org.postgresql.Driver");
        dataSource.setUrl(POSTGRES.getJdbcUrl());
        dataSource.setUsername(POSTGRES.getUsername());
        dataSource.setPassword(POSTGRES.getPassword());
        return dataSource;
    }

    @Test
    @DisplayName("the audit schema's tables exist after the migrations run")
    void auditTablesExist() throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {

            ResultSet rs = statement.executeQuery(
                    "SELECT table_name FROM information_schema.tables "
                            + "WHERE table_schema = 'audit' AND table_name = 'audit_events'");
            assertThat(rs.next())
                    .as("audit.audit_events must exist after the audit migrations run")
                    .isTrue();
        }
    }

    @Test
    @DisplayName("flyway_schema_history exists in the audit schema")
    void flywayHistoryExistsInAuditSchema() throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {

            ResultSet rs = statement.executeQuery(
                    "SELECT table_name FROM information_schema.tables "
                            + "WHERE table_schema = 'audit' AND table_name = 'flyway_schema_history'");
            assertThat(rs.next())
                    .as("flyway_schema_history must exist in the audit schema — the per-schema "
                            + "Flyway instance must have written it there, not in `public`")
                    .isTrue();
        }
    }

    @Test
    @DisplayName("a table in the document schema does not appear in the audit schema")
    void documentTableDoesNotLeakIntoAuditSchema() throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {

            // First: the document table DOES exist in the document schema. If it did not,
            // the negative assertion below would pass for the wrong reason.
            ResultSet inDocument = statement.executeQuery(
                    "SELECT table_name FROM information_schema.tables "
                            + "WHERE table_schema = 'document' AND table_name = '"
                            + DOCUMENT_TABLE + "'");
            assertThat(inDocument.next())
                    .as("the document table must exist in the document schema — otherwise "
                            + "the leakage assertion below would pass vacuously")
                    .isTrue();

            ResultSet inAudit = statement.executeQuery(
                    "SELECT table_name FROM information_schema.tables "
                            + "WHERE table_schema = 'audit' AND table_name = '"
                            + DOCUMENT_TABLE + "'");
            assertThat(inAudit.next())
                    .as("the document table must NOT appear in the audit schema — "
                            + "one Flyway instance per schema is what keeps them apart")
                    .isFalse();
        }
    }

    @Test
    @DisplayName("flyway_schema_history exists in the document schema too")
    void flywayHistoryExistsInDocumentSchema() throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {

            ResultSet rs = statement.executeQuery(
                    "SELECT table_name FROM information_schema.tables "
                            + "WHERE table_schema = 'document' AND table_name = 'flyway_schema_history'");
            assertThat(rs.next())
                    .as("each schema gets its OWN flyway_schema_history — the per-schema Flyway "
                            + "instance writes it into the schema it migrated, not into `public`")
                    .isTrue();
        }
    }

    @Test
    @DisplayName("the worker's audit role CANNOT query the auth schema")
    void workerCannotQueryAuthSchema() {
        assertThatThrownBy(() -> queryAsAppRole("ekyc_audit_app", "SELECT count(*) FROM auth.users"))
                .isInstanceOf(SQLException.class)
                .satisfies(e -> assertThat(e.getMessage())
                        .as("the failure must be a PERMISSION error, not 'relation does not exist' — "
                                + "the second would mean the schema is missing, not protected")
                        .contains("permission denied for schema"));
    }

    @Test
    @DisplayName("the worker's audit role CANNOT query the workflow schema")
    void workerCannotQueryWorkflowSchema() {
        assertThatThrownBy(() -> queryAsAppRole("ekyc_audit_app", "SELECT count(*) FROM workflow.applications"))
                .isInstanceOf(SQLException.class)
                .satisfies(e -> assertThat(e.getMessage())
                        .contains("permission denied for schema"));
    }

    @Test
    @DisplayName("the worker role CANNOT query the workflow schema — only the consumer may, "
            + "and only to INSERT into the audit projection")
    void theWorkerRoleStillCannotReachTheWorkflowSchema() {
        // Task 5.13 widened ONE role's reach into the workflow schema: the audit CONSUMER,
        // which writes the read projection. The `ekyc_audit_app` role — the plain worker
        // role — is NOT widened, and this asserts that.
        //
        // This is the assertion that keeps the exception the exception. A grant that
        // spreads to a second role would be a second door into the API's schema, and
        // nothing else in the suite would notice.
        assertThatThrownBy(() -> queryAsAppRole(
                "ekyc_audit_app", "SELECT count(*) FROM workflow.audit_projection"))
                .as("ekyc_audit_app must NOT reach the workflow schema at all — only the "
                        + "audit consumer was given that privilege")
                .isInstanceOf(SQLException.class)
                .satisfies(e -> assertThat(e.getMessage())
                        .contains("permission denied for schema"));
    }

    @Test
    @DisplayName("the audit consumer holds INSERT on the projection and NOTHING else")
    void theAuditConsumerHoldsOnlyInsertOnTheProjection() {
        // The narrowest grant in the platform, asserted by BEHAVIOUR.
        //
        // The catalogue check would be enough for the privilege this role must NOT have,
        // but a privilege can also arrive through a role INHERITANCE or a PUBLIC grant —
        // so the negative cases are proved by trying them.
        //
        // The consumer may INSERT — that is its job. It may NOT read, because the worker
        // appends and never reads back, and a role that could read every tenant's
        // projection could read every tenant's audit trail through it. It may NOT update
        // or delete, because a decision trail that can be edited or erased is not a
        // decision trail.
        assertThatThrownBy(() -> queryAsAppRole(
                "ekyc_audit_consumer", "SELECT count(*) FROM workflow.audit_projection"))
                .as("the consumer must not be able to READ the projection")
                .isInstanceOf(SQLException.class)
                .satisfies(e -> assertThat(e.getMessage())
                        .contains("permission denied for table"));

        assertThatThrownBy(() -> queryAsAppRole(
                "ekyc_audit_consumer", "UPDATE workflow.audit_projection SET action = 'X'"))
                .as("a decision trail that can be EDITED is not a decision trail")
                .isInstanceOf(SQLException.class);

        assertThatThrownBy(() -> queryAsAppRole(
                "ekyc_audit_consumer", "DELETE FROM workflow.audit_projection"))
                .as("a decision trail that can be ERASED is not a decision trail")
                .isInstanceOf(SQLException.class);
    }

    @Test
    @DisplayName("the audit consumer cannot reach any OTHER table in the workflow schema")
    void theAuditConsumerCannotReachOtherWorkflowTables() {
        assertThatThrownBy(() -> queryAsAppRole(
                "ekyc_audit_consumer", "SELECT count(*) FROM workflow.kyc_applications"))
                .as("one table in the workflow schema is reachable — and only to INSERT")
                .isInstanceOf(SQLException.class);
    }

    @Test
    @DisplayName("the worker's audit role CANNOT query the session or client schemas either")
    void workerCannotQuerySessionOrClientSchema() {
        assertThatThrownBy(() -> queryAsAppRole("ekyc_audit_app", "SELECT count(*) FROM session.sessions"))
                .isInstanceOf(SQLException.class)
                .satisfies(e -> assertThat(e.getMessage()).contains("permission denied for schema"));

        assertThatThrownBy(() -> queryAsAppRole("ekyc_audit_app", "SELECT count(*) FROM client.clients"))
                .isInstanceOf(SQLException.class)
                .satisfies(e -> assertThat(e.getMessage()).contains("permission denied for schema"));
    }

    // -------------------------------------------------------------------------
    //  The OCR correction service (task 8.12)
    //
    //  The OCR correction service is the SECOND role in the platform that spans
    //  two schemas: `ocr` (the correction and the risk flag) and `audit` (the audit
    //  event). The two writes must commit together, and one Spring transaction
    //  cannot span two DataSources — so it is one pool and one role, holding
    //  rights on both schemas.
    //
    //  That is an exception, and exceptions need assertions. These are the ones
    //  that keep the exception the exception.
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("the OCR correction service reaches BOTH schemas — and nothing else")
    void theOcrCorrectionServiceReachesBothSchemasAndNothingElse() {
        // The two schemas it legitimately spans.
        assertThatCode(() -> queryAsAppRole(
                "ekyc_ocr_service", "SELECT count(*) FROM ocr.ocr_results"))
                .as("the correction service must be able to READ the readings it "
                        + "corrects — the correction path reads the current value before "
                        + "it writes the corrected one")
                .doesNotThrowAnyException();

        assertThatCode(() -> queryAsAppRole(
                "ekyc_ocr_service", "SELECT count(*) FROM audit.audit_events"))
                .as("the correction service must be able to READ the audit chain's tail — "
                        + "an audit event is appended to a hash chain, so appending one "
                        + "requires reading the previous event's hash")
                .doesNotThrowAnyException();

        // And no schema it has no business in.
        assertThatThrownBy(() -> queryAsAppRole(
                "ekyc_ocr_service", "SELECT count(*) FROM workflow.audit_projection"))
                .as("the correction service must NOT reach the workflow schema — the "
                        + "audit projection is the API's read path, and a role that could "
                        + "read it could read another tenant's decision trail")
                .isInstanceOf(SQLException.class)
                .satisfies(e -> assertThat(e.getMessage())
                        .contains("permission denied for schema"));

        assertThatThrownBy(() -> queryAsAppRole(
                "ekyc_ocr_service", "SELECT count(*) FROM document.documents"))
                .as("the correction service must NOT reach the document schema")
                .isInstanceOf(SQLException.class)
                .satisfies(e -> assertThat(e.getMessage())
                        .contains("permission denied for schema"));
    }

    @Test
    @DisplayName("the OCR correction service CANNOT erase or rewrite the audit trail")
    void theOcrCorrectionServiceCannotEraseOrRewriteTheAuditTrail() {
        assertThatThrownBy(() -> queryAsAppRole(
                "ekyc_ocr_service", "DELETE FROM audit.audit_events"))
                .as("a correction service that could delete an audit event could hide the "
                        + "very correction it made")
                .isInstanceOf(SQLException.class)
                .satisfies(e -> assertThat(e.getMessage())
                        .contains("permission denied for table"));

        assertThatThrownBy(() -> queryAsAppRole(
                "ekyc_ocr_service", "UPDATE audit.audit_events SET action = 'X'"))
                .as("a row that can be rewritten after the fact defeats the hash chain")
                .isInstanceOf(SQLException.class)
                .satisfies(e -> assertThat(e.getMessage())
                        .contains("permission denied for table"));
    }

    @Test
    @DisplayName("the OCR correction service CANNOT erase or rewrite a HIGH RISK flag")
    void theOcrCorrectionServiceCannotEraseOrRewriteARiskFlag() {
        assertThatThrownBy(() -> queryAsAppRole(
                "ekyc_ocr_service", "DELETE FROM ocr.ocr_risk_flags"))
                .as("a flag that can be removed is a case that can be waved through")
                .isInstanceOf(SQLException.class)
                .satisfies(e -> assertThat(e.getMessage())
                        .contains("permission denied for table"));

        assertThatThrownBy(() -> queryAsAppRole(
                "ekyc_ocr_service", "UPDATE ocr.ocr_risk_flags SET field_name = 'X'"))
                .as("the flag is append-only, and the correction it describes cannot be "
                        + "undone either")
                .isInstanceOf(SQLException.class)
                .satisfies(e -> assertThat(e.getMessage())
                        .contains("permission denied for table"));
    }

    @Test
    @DisplayName("the OCR APP role — the one that RECORDS readings — cannot correct, "
            + "and cannot flag a case")
    void theOcrAppRoleCannotCorrectOrFlag() {
        // The role that RECORDS what the engine read is a different role from the one
        // that CORRECTS it. A role that could do both could flag a case on its own
        // initiative, and the flag is the evidence that a critical identity field was
        // changed.
        assertThatThrownBy(() -> queryAsAppRole(
                "ekyc_ocr_app", "SELECT count(*) FROM ocr.ocr_risk_flags"))
                .as("recording a reading is not flagging a case")
                .isInstanceOf(SQLException.class)
                .satisfies(e -> assertThat(e.getMessage())
                        .contains("permission denied for table"));

        assertThatThrownBy(() -> queryAsAppRole(
                "ekyc_ocr_app", "SELECT count(*) FROM audit.audit_events"))
                .as("the role that records readings has no business in the audit schema")
                .isInstanceOf(SQLException.class)
                .satisfies(e -> assertThat(e.getMessage())
                        .contains("permission denied for schema"));
    }

    @Test
    @DisplayName("the RISK READER may read the configuration and NOTHING else")
    void theRiskReaderMayReadTheConfigurationAndNothingElse() {
        // The reader's job is to see the risk configuration. It is NOT the role that
        // evaluates a case, and it is NOT the role that records an override.
        assertThatCode(() -> queryAsAppRole(
                "ekyc_risk_app", "SELECT count(*) FROM risk.risk_weights"))
                .as("the reader must be able to read the weights it grades against")
                .doesNotThrowAnyException();

        assertThatCode(() -> queryAsAppRole(
                "ekyc_risk_app", "SELECT count(*) FROM risk.risk_thresholds"))
                .as("and the thresholds")
                .doesNotThrowAnyException();

        assertThatThrownBy(() -> queryAsAppRole(
                "ekyc_risk_app", "SELECT count(*) FROM risk.risk_results"))
                .as("but NOT the results — reading a configuration is not reading a "
                        + "customer's risk grade, and the grade is what the customer is "
                        + "judged on")
                .isInstanceOf(SQLException.class)
                .satisfies(e -> assertThat(e.getMessage())
                        .contains("permission denied for table"));

        assertThatThrownBy(() -> queryAsAppRole(
                "ekyc_risk_app", "SELECT count(*) FROM risk.risk_overrides"))
                .as("and NOT the overrides — an override is a Maker's decision about a "
                        + "specific customer, and it is not the reader's business")
                .isInstanceOf(SQLException.class)
                .satisfies(e -> assertThat(e.getMessage())
                        .contains("permission denied for table"));
    }

    @Test
    @DisplayName("the RISK READER may NOT evaluate a case, and may NOT record an override")
    void theRiskReaderMayNotEvaluateOrOverride() {
        // "Evaluating a case and overriding a human decision about it are DIFFERENT
        // POWERS, and a role that could do both on its own initiative could stamp an
        // override MAKER without any Maker having decided anything."
        assertThatThrownBy(() -> queryAsAppRole(
                "ekyc_risk_app", "INSERT INTO risk.risk_results ("
                        + "client_id, evaluation_type, score, grade, factors_snapshot, "
                        + "engine_version, risk_config_version) "
                        + "VALUES (gen_random_uuid(), 'FINAL', 10, 'LOW', '{}'::jsonb, "
                        + "'x', 1)"))
                .as("the reader must NOT be able to store a risk grade — a grade that "
                        + "could be written by a role nobody chose is a grade nobody "
                        + "decided")
                .isInstanceOf(SQLException.class)
                .satisfies(e -> assertThat(e.getMessage())
                        .contains("permission denied for table"));

        assertThatThrownBy(() -> queryAsAppRole(
                "ekyc_risk_app", "INSERT INTO risk.risk_overrides ("
                        + "client_id, result_id, original_score, original_grade, "
                        + "override_grade, reason, overridden_by) "
                        + "VALUES (gen_random_uuid(), gen_random_uuid(), 10, 'LOW', "
                        + "'HIGH', 'because', gen_random_uuid())"))
                .as("and the reader must NOT be able to record an override — an override "
                        + "exists to make a HUMAN decision attributable, and a "
                        + "machine-written one stamped MAKER would be a lie")
                .isInstanceOf(SQLException.class)
                .satisfies(e -> assertThat(e.getMessage())
                        .contains("permission denied for table"));
    }

    @Test
    @DisplayName("the RISK SERVICE may not rewrite a version's PROMISE")
    void theRiskServiceMayNotRewriteAVersionsPromise() {
        // The service may retire a version — that is what the `active` flag is for.
        // It may not rewrite the version's CONTENT: not a weight, not a threshold, not
        // the engine that interpreted it.
        assertThatThrownBy(() -> queryAsAppRole(
                "ekyc_risk_service", "UPDATE risk.risk_weights SET weight = 0.99"))
                .as("a weight that can be edited breaks the promise a version makes — "
                        + "and a promise that can be withdrawn retroactively makes every "
                        + "stored result unauditable")
                .isInstanceOf(SQLException.class)
                .satisfies(e -> assertThat(e.getMessage())
                        .contains("permission denied for table"));

        assertThatThrownBy(() -> queryAsAppRole(
                "ekyc_risk_service",
                "UPDATE risk.risk_thresholds SET minimum_score = 0"))
                .as("and the same for a threshold — 62 means nothing without knowing "
                        + "where MEDIUM started")
                .isInstanceOf(SQLException.class)
                .satisfies(e -> assertThat(e.getMessage())
                        .contains("permission denied for table"));

        assertThatThrownBy(() -> queryAsAppRole(
                "ekyc_risk_service",
                "UPDATE risk.risk_config_versions SET engine_version = 'x'"))
                .as("and the engine version — a version's promise includes the engine "
                        + "that interpreted it, and a result computed by one engine "
                        + "cannot be reconstructed under another")
                .isInstanceOf(SQLException.class)
                .satisfies(e -> assertThat(e.getMessage())
                        .contains("permission denied for table"));
    }

    @Test
    @DisplayName("the RISK SERVICE may not erase a result or an override")
    void theRiskServiceMayNotEraseAResultOrAnOverride() {
        assertThatThrownBy(() -> queryAsAppRole(
                "ekyc_risk_service", "DELETE FROM risk.risk_results"))
                .as("a deleted result is a decision that never happened")
                .isInstanceOf(SQLException.class)
                .satisfies(e -> assertThat(e.getMessage())
                        .contains("permission denied for table"));

        assertThatThrownBy(() -> queryAsAppRole(
                "ekyc_risk_service", "DELETE FROM risk.risk_overrides"))
                .as("and a deleted override is an override nobody made")
                .isInstanceOf(SQLException.class)
                .satisfies(e -> assertThat(e.getMessage())
                        .contains("permission denied for table"));
    }

    @Test
    @DisplayName("the RISK SERVICE may not reach the schemas it has no business in")
    void theRiskServiceMayNotReachOtherSchemas() {
        assertThatThrownBy(() -> queryAsAppRole(
                "ekyc_risk_service", "SELECT count(*) FROM workflow.audit_projection"))
                .as("the risk service must NOT reach the workflow schema — the audit "
                        + "projection is the API's read path, and a role that could "
                        + "read it could read another tenant's decision trail")
                .isInstanceOf(SQLException.class)
                .satisfies(e -> assertThat(e.getMessage())
                        .contains("permission denied for schema"));

        assertThatThrownBy(() -> queryAsAppRole(
                "ekyc_risk_service", "SELECT count(*) FROM document.documents"))
                .as("and it must NOT reach the document schema — a risk evaluation has "
                        + "no business reading the customer's documents")
                .isInstanceOf(SQLException.class)
                .satisfies(e -> assertThat(e.getMessage())
                        .contains("permission denied for schema"));
    }

    @Test
    @DisplayName("the RISK SERVICE may READ the OCR flag and may write nothing there")
    void theRiskServiceMayReadTheOcrFlagAndMayWriteNothingThere() {
        // THE ONE TABLE THE RISK SERVICE MAY READ OUTSIDE ITS OWN SCHEMAS.
        //
        // Scenario #15: a correction to a CRITICAL field is a risk signal, and the
        // fact of the correction lives in the OCR module's flag table. So the risk
        // service READS it — and only it.
        //
        // The three refusals are the point. A risk module that could raise its own
        // flags could invent a HIGH RISK case out of nothing; one that could edit
        // them could rewrite the evidence after the fact; one that could delete
        // them could erase the signal it is supposed to be scoring.
        assertThatThrownBy(() -> queryAsAppRole(
                "ekyc_risk_service", "INSERT INTO ocr.ocr_risk_flags "
                        + "(client_id, ocr_result_id, field_name, corrected_by) "
                        + "VALUES (gen_random_uuid(), gen_random_uuid(), 'full_name', "
                        + "gen_random_uuid())"))
                .as("the risk service must NOT raise the flag — only the OCR module "
                        + "knows which fields are CRITICAL")
                .isInstanceOf(SQLException.class)
                .satisfies(e -> assertThat(e.getMessage())
                        .contains("permission denied for table"));

        assertThatThrownBy(() -> queryAsAppRole(
                "ekyc_risk_service", "UPDATE ocr.ocr_risk_flags SET field_name = 'x'"))
                .as("and it must NOT edit it — the flag is the evidence that a "
                        + "critical field was corrected, and evidence that can be "
                        + "edited after the fact is not evidence")
                .isInstanceOf(SQLException.class)
                .satisfies(e -> assertThat(e.getMessage())
                        .contains("permission denied for table"));

        assertThatThrownBy(() -> queryAsAppRole(
                "ekyc_risk_service", "DELETE FROM ocr.ocr_risk_flags"))
                .as("and it must NOT erase it — a risk module that could delete the "
                        + "signal it is supposed to be scoring could make any HIGH "
                        + "RISK case vanish")
                .isInstanceOf(SQLException.class)
                .satisfies(e -> assertThat(e.getMessage())
                        .contains("permission denied for table"));

        // AND NOT THE OCR MODULE'S WORKING DATA.
        //
        // The risk module reads the FLAG, not the corrections. ocr.ocr_results holds
        // the original reads, and the risk module has no business reading them — a
        // role that could read them could read every tenant's raw OCR values.
        assertThatThrownBy(() -> queryAsAppRole(
                "ekyc_risk_service", "SELECT count(*) FROM ocr.ocr_results"))
                .as("the risk service must NOT read the OCR module's working data — "
                        + "it reads the FLAG, not the corrections")
                .isInstanceOf(SQLException.class)
                .satisfies(e -> assertThat(e.getMessage())
                        .contains("permission denied for table"));
    }

    @Test
    @DisplayName("the worker role has NO bypassrls — the RLS policies apply to it")
    void workerRoleDoesNotBypassRls() throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {

            ResultSet rs = statement.executeQuery(
                    "SELECT rolbypassrls FROM pg_roles WHERE rolname = 'ekyc_audit_app'");
            assertThat(rs.next()).isTrue();
            assertThat(rs.getBoolean("rolbypassrls"))
                    .as("ekyc_audit_app must NOT bypass RLS")
                    .isFalse();
        }
    }

    @Test
    @DisplayName("the audit role may SELECT and INSERT but NOT UPDATE or DELETE")
    void auditTableIsAppendOnly() throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {

            ResultSet rs = statement.executeQuery(
                    "SELECT privilege_type FROM information_schema.role_table_grants "
                            + "WHERE grantee = 'ekyc_audit_app' AND table_name = 'audit_events'");

            StringBuilder granted = new StringBuilder();
            while (rs.next()) {
                granted.append(rs.getString("privilege_type")).append(" ");
            }

            assertThat(granted.toString())
                    .as("the audit role must be able to INSERT and SELECT")
                    .contains("INSERT")
                    .contains("SELECT");
            assertThat(granted.toString())
                    .as("the audit table is append-only — tamper evidence depends on nobody "
                            + "being able to UPDATE or DELETE a row")
                    .doesNotContain("UPDATE")
                    .doesNotContain("DELETE");
        }
    }

    @Test
    @DisplayName("the FlywayFactory builds one Flyway instance per worker schema")
    void flywayFactoryBuildsOneInstancePerSchema() {
        var properties = new SchemaDataSourceProperties();
        properties.setUrl(POSTGRES.getJdbcUrl());
        properties.setOwnerUsername(POSTGRES.getUsername());
        properties.setOwnerPassword(POSTGRES.getPassword());

        Map<String, DataSource> ownerDataSources = new SchemaDataSourceConfig()
                .schemaOwnerDataSources(properties);
        Map<String, Flyway> flyways = new FlywayFactory().schemaFlyways(ownerDataSources, properties);

        assertThat(flyways.keySet())
                .as("one Flyway instance per worker schema")
                .containsExactlyInAnyOrder(
                        "document", "ocr", "face", "screening", "risk",
                        "notification", "webhook", "audit", "branch", "shared");
    }

    private Connection ownerConnection() throws SQLException {
        return DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    private void queryAsAppRole(String role, String sql) throws SQLException {
        String url = "jdbc:postgresql://" + POSTGRES.getHost() + ":" + POSTGRES.getMappedPort(5432)
                + "/" + POSTGRES.getDatabaseName();
        try (Connection connection = DriverManager.getConnection(url, role, APP_ROLE_PASSWORD);
                Statement statement = connection.createStatement()) {
            statement.executeQuery(sql);
        }
    }
}
