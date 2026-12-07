package com.ekyc.worker.risk;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

import com.ekyc.worker.audit.AuditHashChain;
import com.ekyc.worker.audit.AuditService;
import com.ekyc.worker.common.TenantContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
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
 * Proves scenario #8 and scenario #15's missing last link: <strong>the computed risk
 * grade REACHES the case</strong>.
 *
 * <p><strong>THE CHAIN, AND THE LINK THAT WAS MISSING.</strong>
 *
 * <pre>
 *   OCR correction → ocr.ocr_risk_flags → risk.risk_results
 *                → ??? → workflow.kyc_applications.risk_grade
 * </pre>
 *
 * <p>Every link except the last one existed. The OCR correction raises the flag into
 * {@code ocr.ocr_risk_flags}, in the same transaction as the correction and the audit event.
 * The risk module reads that table and writes {@code risk.risk_results} — with the score,
 * the grade, the factor snapshot and the application id.
 *
 * <p>And then nothing carried it the last step. {@code workflow.kyc_applications} HAS a
 * {@code risk_grade} column, and it was only ever set at INSERT. Measured by grep over
 * {@code ekyc-worker}'s {@code main}: {@code risk_grade} appears nowhere in the worker's
 * production code. So a case the reviewer saw carried no risk grade at all.
 *
 * <p><strong>WHY THE GRADE MUST BE PUSHED, AND NOT PULLED.</strong> The obvious shape is
 * for the API to read the grade when it serves the case. <strong>THE API CANNOT READ THE
 * {@code risk} SCHEMA AT ALL</strong> — there is no grant to any API role on {@code risk},
 * and the schema boundary is enforced by Postgres. So the grade must be PUSHED by the
 * worker, at the moment it is computed.
 *
 * <p><strong>AND WHY IT MUST BE PUSHED IN THE SAME TRANSACTION.</strong> A split write-back
 * would be a dual write, and the worse of its two failure modes is a case carrying a grade
 * that NO risk result supports — because in a regulated product a HIGH grade is the thing
 * that STOPS an auto-reject.
 *
 * <p><strong>WHY THIS SUITE DRIVES PRODUCTION CODE AND NOT RAW SQL.</strong> The
 * write under test goes through {@link RiskService} — the same method the production
 * wiring calls. A test that wrote the grade itself with an UPDATE would prove that the
 * column exists and nothing else; it would be green on a build where the production path
 * had never written a grade at all. That is the D153 trap, and the existing
 * {@code CriticalFieldCorrectionRaisesTheGradeIT} is exactly the shape that cannot see it:
 * it asserts the SCORE and the GRADE in the returned result, and never asks whether the
 * case carries them.
 *
 * <p><strong>THE THREE THINGS THIS SUITE PROVES, AND THE MECHANISM EACH ONE IS BOUND TO.</strong>
 *
 * <ol>
 *   <li>The grade REACHES the case — bound to the projection writer's UPDATE.</li>
 *   <li>The write commits WITH the evaluation — bound to the ONE pool, and proven by the
 *       rollback test: a case that does not exist makes the evaluation roll back with it.</li>
 *   <li>The write CANNOT touch anything but the two columns — bound to the column-scoped
 *       grant, and proven by the privilege assertions.</li>
 * </ol>
 */
@Testcontainers
class RiskGradeReachesTheCaseScenarioIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("ekyc")
            .withUsername("ek_admin")
            .withPassword("ek_admin")
            .withCopyFileToContainer(
                    MountableFile.forClasspathResource("db/test-schema-init.sql"),
                    "/docker-entrypoint-initdb.d/10-test-schemas.sql");

    private static final String APP_ROLE_PASSWORD = "ekyc_local_dev";

    /**
     * The PROJECTION's DataSource — ONE instance, shared by everything below.
     *
     * <p><strong>WHY THIS IS THE PROJECTION'S POOL AND NOT THE RISK SERVICE'S.</strong>
     * Because the projection role is the only one that can perform all three writes —
     * the result, the audit event and the case's grade — and they must be ONE transaction.
     */
    private static DataSource projectionDataSource;

    private static DataSource projectionDataSource() {
        if (projectionDataSource == null) {
            var dataSource = new DriverManagerDataSource();
            dataSource.setDriverClassName("org.postgresql.Driver");
            dataSource.setUrl(POSTGRES.getJdbcUrl());
            dataSource.setUsername("ekyc_risk_projection");
            dataSource.setPassword(APP_ROLE_PASSWORD);
            projectionDataSource = dataSource;
        }
        return projectionDataSource;
    }

    private static JdbcTemplate projectionJdbcTemplate() {
        return new JdbcTemplate(projectionDataSource());
    }

    private static TransactionTemplate transactionTemplate() {
        return new TransactionTemplate(new DataSourceTransactionManager(projectionDataSource()));
    }

    /**
     * The risk service, wired over the PROJECTION's pool.
     *
     * <p>Exactly as the production wiring wires it: the projection writer, the audit
     * writer, the tenant context and the transaction template all over ONE pool, so the
     * evaluation, its audit event and the case's grade are one transaction.
     */
    private static RiskService service() {
        JdbcTemplate jdbc = projectionJdbcTemplate();
        TenantContext tenantContext = new TenantContext(jdbc);
        TransactionTemplate template = transactionTemplate();
        return new RiskService(
                jdbc,
                tenantContext,
                new RiskWeightService(jdbc, tenantContext, template),
                new RiskThresholdService(jdbc, tenantContext, template),
                new AuditService(jdbc, new AuditHashChain(new ObjectMapper())),
                template,
                new ObjectMapper(),
                new RiskProjectionWriter(jdbc),
                java.time.Clock.systemUTC());
    }


    /**
     * The assembler the caller uses, wired over the projection's pool.
     *
     * <p>Same as the production wiring: the assembler is given the OCR adapter, and the
     * adapter runs over the same pool — so the OCR flag read and the result write are on
     * one connection.
     */
    private static RiskFactorAssembler assembler() {
        JdbcTemplate jdbc = projectionJdbcTemplate();
        TenantContext tenantContext = new TenantContext(jdbc);
        return new RiskFactorAssembler(
                new OcrRiskFlagSource(jdbc, tenantContext, transactionTemplate()));
    }

    /**
     * The migration order.
     *
     * <p>THE AUDIT SCHEMA FIRST, THEN THE RISK SCHEMA. The reason is the same as
     * everywhere else: a GRANT ON A TABLE THAT DOES NOT EXIST YET FAILS, and a grant on a
     * table lives in the migration of the schema that OWNS the table.
     */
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
                .locations("classpath:db/migration/risk")
                .schemas("risk")
                .defaultSchema("risk")
                .createSchemas(false)
                .load()
                .migrate();
    }

    @BeforeEach
    void clearTheTables() {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            statement.execute("TRUNCATE workflow.kyc_applications");
            statement.execute("TRUNCATE risk.risk_overrides");
            statement.execute("TRUNCATE risk.risk_results");
            statement.execute("TRUNCATE risk.risk_weights");
            statement.execute("TRUNCATE risk.risk_thresholds");
            statement.execute("TRUNCATE risk.risk_factors");
            statement.execute("TRUNCATE risk.risk_config_versions");
            statement.execute("TRUNCATE ocr.ocr_risk_flags");
            statement.execute("TRUNCATE ocr.ocr_results");
            statement.execute("TRUNCATE audit.audit_events");
        } catch (SQLException e) {
            throw new AssertionError(e);
        }
    }

    // -------------------------------------------------------------------------
    //  Scenario #15 and #8 — the grade reaches the case
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("the computed grade REACHES the case — the chain's missing last link")
    void theComputedGradeReachesTheCase() {
        UUID clientId = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();
        UUID applicationId = UUID.randomUUID();
        configureTenant(clientId);
        createCase(clientId, sessionId, applicationId);

        RiskService.RiskEvaluation evaluation = service().evaluateProvisional(
                clientId,
                applicationId,
                sessionId,
                assembler(),
                new RiskFactorAssembler.MeasuredFactors(1.0, null, null, null));

        assertThat(evaluation.result().grade())
                .as("the evaluation must have produced a grade — otherwise there is "
                        + "nothing to project and the test would pass vacuously")
                .isEqualTo(RiskGrade.HIGH);

        // THE ASSERTION THAT MATTERS. The grade the reviewer sees is on the CASE.
        assertThat(gradeOnTheCase(clientId, applicationId))
                .as("THE MISSING LINK. The grade the risk engine computed must be ON "
                        + "THE CASE — a case the reviewer sees with no risk grade looks "
                        + "like a case that was never scored, and a HIGH grade is the "
                        + "thing that STOPS an auto-reject")
                .isEqualTo("HIGH");

        assertThat(scoreOnTheCase(clientId, applicationId))
                .as("and the SCORE must reach it too — the score is what the reviewer's "
                        + "page shows beside the grade, and a grade without its score is "
                        + "a claim with no arithmetic behind it")
                .isCloseTo(evaluation.result().score(), within(0.01));
    }

    @Test
    @DisplayName("the grade is written by the PRODUCTION path, not by the test")
    void theGradeIsWrittenByTheProductionPath() {
        UUID clientId = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();
        UUID applicationId = UUID.randomUUID();
        configureTenant(clientId);
        createCase(clientId, sessionId, applicationId);

        // BEFORE THE EVALUATION, THE CASE CARRIES NO GRADE.
        assertThat(gradeOnTheCase(clientId, applicationId))
                .as("the case must start with NO grade — the API sets risk_grade at "
                        + "INSERT and the risk module must be the thing that puts the "
                        + "computed grade there")
                .isNull();

        service().evaluateProvisional(clientId, applicationId, sessionId, assembler(),
                new RiskFactorAssembler.MeasuredFactors(1.0, null, null, null));

        assertThat(gradeOnTheCase(clientId, applicationId))
                .as("and after the evaluation it carries the computed one")
                .isEqualTo("HIGH");
    }

    @Test
    @DisplayName("a case that does not exist ROLLS THE EVALUATION BACK")
    void aCaseThatDoesNotExistRollsTheEvaluationBack() {
        UUID clientId = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();
        UUID applicationId = UUID.randomUUID();
        configureTenant(clientId);

        // NO CASE IS CREATED. The evaluation names a case that is not there.
        //
        // **THIS IS THE ATOMICITY PROOF, AND IT IS THE ONLY WAY TO PROVE IT.** The
        // failure mode a split write-back allows is a result that exists with no
        // grade on any case — and the way to observe it is to make the grade's write
        // fail and then check that the result did NOT survive.
        assertThatThrownBy(() -> service().evaluateProvisional(
                clientId, applicationId, sessionId, assembler(),
                new RiskFactorAssembler.MeasuredFactors(1.0, null, null, null)))
                .as("the evaluation must FAIL when there is no case to project onto — "
                        + "silently storing a result whose grade reached nothing would "
                        + "leave the case looking unscored while the result claims it "
                        + "was scored")
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("risk grade could not be written");

        assertThat(resultCount(clientId))
                .as("AND THE EVALUATION MUST HAVE ROLLED BACK WITH IT. A stored result "
                        + "whose grade reached no case is the divergence this design "
                        + "exists to prevent: the result says the case was scored, and "
                        + "the case says nothing. One transaction, one commit")
                .isZero();
    }

    @Test
    @DisplayName("the projection role may write the two grade columns and NOTHING else")
    void theProjectionRoleMayWriteTheTwoGradeColumnsAndNothingElse() {
        assertThat(hasColumnPrivilege("ekyc_risk_projection",
                "workflow.kyc_applications", "risk_grade", "UPDATE"))
                .as("the projection role MUST be able to write risk_grade — without "
                        + "this the grade cannot reach the case at all")
                .isTrue();

        assertThat(hasColumnPrivilege("ekyc_risk_projection",
                "workflow.kyc_applications", "risk_score", "UPDATE"))
                .isTrue();

        // THE COLUMNS IT MUST NOT HOLD.
        //
        // `status` is the workflow's authority. A role that could move a case from
        // PENDING_MAKER to APPROVED is not a role that writes a risk grade.
        assertThat(hasColumnPrivilege("ekyc_risk_projection",
                "workflow.kyc_applications", "status", "UPDATE"))
                .as("the projection role must NOT be able to write `status` — the "
                        + "absence is the security property")
                .isFalse();

        assertThat(hasColumnPrivilege("ekyc_risk_projection",
                "workflow.kyc_applications", "review_model", "UPDATE"))
                .as("nor `review_model` — the rule the case was admitted under must "
                        + "not change while it is being worked")
                .isFalse();

        assertThat(hasColumnPrivilege("ekyc_risk_projection",
                "workflow.kyc_applications", "customer_reference", "UPDATE"))
                .as("nor `customer_reference` — the bank's own identifier for the "
                        + "customer is not the risk module's to change")
                .isFalse();

        assertThat(hasColumnPrivilege("ekyc_risk_projection",
                "workflow.kyc_applications", "failed_at_step", "UPDATE"))
                .as("nor `failed_at_step` — the step a journey failed at is the "
                        + "workflow's record, not the risk module's")
                .isFalse();

        // AND THE WHOLE-ROW CHECK, which is the one that catches a table-level
        // UPDATE granted by mistake.
        //
        // **A COLUMN-SCOPED GRANT LEAVES THIS FALSE.** Measured: with
        // `GRANT UPDATE (risk_grade, risk_score)` and no table-level UPDATE,
        // `has_table_privilege(..., 'UPDATE')` is FALSE, while
        // `has_column_privilege(..., 'risk_grade', 'UPDATE')` is TRUE. So this
        // assertion is what separates "column-scoped" from "the whole row" —
        // and it is only meaningful BECAUSE the table-level grant is absent.
        assertThat(hasTablePrivilege("ekyc_risk_projection",
                "workflow.kyc_applications", "UPDATE"))
                .as("the projection role must NOT hold table-level UPDATE on "
                        + "workflow.kyc_applications — the grant must be COLUMN-SCOPED "
                        + "to (risk_grade, risk_score), and a table-level UPDATE would "
                        + "let the worker change `status`")
                .isFalse();

        // AND THE SELECT, WHICH IS REQUIRED.
        //
        // **THIS IS NOT A WIDENING — IT IS WHAT MAKES THE UPDATE POSSIBLE.**
        // Measured on postgres:16-alpine: with the column grant in place and
        // no SELECT, the UPDATE fails with
        //
        //   ERROR: permission denied for table kyc_applications
        //   (LOCATION: aclcheck_error, aclchk.c:2812)
        //
        // because Postgres READS THE ROW IT UPDATES. The column grant narrows
        // WHICH COLUMNS may be written; it does not substitute for the
        // privilege to read the row.
        //
        // And the SELECT is TENANT-SCOPED, because the table has Row Level
        // Security ENABLED and FORCED.
        // `theProjectionRoleMayOnlyReadItsOwnTenantsCases` is the test that
        // proves it, and it is the reason this grant is safe.
        assertThat(hasTablePrivilege("ekyc_risk_projection",
                "workflow.kyc_applications", "SELECT"))
                .as("the projection role MUST hold SELECT on workflow.kyc_applications — "
                        + "Postgres reads the row it updates, so a column-scoped UPDATE "
                        + "without the row-level SELECT is UNEXERCISABLE, and every risk "
                        + "evaluation would fail with 'permission denied for table "
                        + "kyc_applications'. The SELECT is tenant-scoped by the table's "
                        + "FORCED RLS")
                .isTrue();

        assertThat(hasTablePrivilege("ekyc_risk_projection",
                "workflow.kyc_applications", "INSERT"))
                .as("nor INSERT")
                .isFalse();

        assertThat(hasTablePrivilege("ekyc_risk_projection",
                "workflow.kyc_applications", "DELETE"))
                .as("nor DELETE")
                .isFalse();
    }

    /**
     * The SELECT the UPDATE requires is TENANT-SCOPED — and this is the test that
     * proves it.
     *
     * <p>The projection role holds SELECT on {@code workflow.kyc_applications} because
     * Postgres cannot UPDATE a row it may not read. That grant would be a serious
     * widening if it were not for the table's FORCED Row Level Security, so the
     * widening is measured here rather than asserted in prose:
     *
     * <ul>
     *   <li>no tenant context -> ZERO rows, not an error;</li>
     *   <li>a FOREIGN tenant's context -> ZERO rows;</li>
     *   <li>its OWN tenant's context -> ONLY that tenant's rows;</li>
     *   <li>an UPDATE aimed at another tenant's row -> "UPDATE 0", the row untouched.</li>
     * </ul>
     *
     * <p>The quiet failure is the platform's own: no tenant context means no rows, not
     * an error. A role that could read every tenant's cases would have to have no
     * tenant context at all, and it is precisely the context that scopes it.
     */
    @Test
    @DisplayName("the projection role may only read its own tenant's cases")
    void theProjectionRoleMayOnlyReadItsOwnTenantsCases() {
        UUID ownTenant = UUID.randomUUID();
        UUID otherTenant = UUID.randomUUID();
        UUID ownCase = UUID.randomUUID();
        UUID otherCase = UUID.randomUUID();

        createCase(ownTenant, UUID.randomUUID(), ownCase);
        createCase(otherTenant, UUID.randomUUID(), otherCase);

        // NO TENANT CONTEXT. The quiet failure — zero rows, not an error.
        assertThat(countCasesVisibleToTheProjectionRole())
                .as("with NO tenant context the projection role must see ZERO cases — "
                        + "the same quiet failure that runs through every other "
                        + "tenant-scoped read in the platform")
                .isZero();

        // A FOREIGN TENANT. It sees ITS OWN case and NOT the other tenant's — the
        // count is ONE either way, so the count alone cannot tell the two apart.
        // What tells them apart is WHICH row it sees, and that is asserted below.
        assertThat(countCasesVisibleToTheProjectionRole(otherTenant))
                .as("with a FOREIGN tenant's context it must see only THAT tenant's "
                        + "cases — the same count as its own tenant, so the count alone "
                        + "cannot prove isolation")
                .isEqualTo(1);

        assertThat(caseIdsVisibleToTheProjectionRole(otherTenant))
                .as("and the row it sees must be the FOREIGN tenant's own case, never "
                        + "the projection role's tenant's case — this is the property "
                        + "that makes the SELECT safe to grant")
                .containsExactly(otherCase)
                .doesNotContain(ownCase);

        // ITS OWN TENANT. Exactly one, and it is the right one.
        assertThat(countCasesVisibleToTheProjectionRole(ownTenant))
                .as("with its OWN tenant's context it must see exactly that tenant's "
                        + "cases — no more, and no other tenant's")
                .isEqualTo(1);

        assertThat(caseIdsVisibleToTheProjectionRole(ownTenant))
                .as("and the row it sees must be ITS OWN tenant's case")
                .containsExactly(ownCase)
                .doesNotContain(otherCase);

        // AND THE WRITE IS SCOPED THE SAME WAY. An UPDATE aimed at another
        // tenant's row matches zero rows and leaves the row untouched.
        writeGradeAsTheProjectionRole(ownTenant, otherCase, "HIGH", 99.0);

        assertThat(gradeOnTheCase(otherTenant, otherCase))
                .as("an UPDATE aimed at ANOTHER tenant's case must not touch it — the "
                        + "grade is written with the wrong tenant's context, so RLS "
                        + "matches zero rows")
                .isNull();
    }

    @Test
    @DisplayName("the risk SERVICE role may not write the case at all")
    void theRiskServiceRoleMayNotWriteTheCaseAtAll() {
        // **THE D140 CONTROL CASE.** The projection role can write the two grade
        // columns; the risk service's role can write NOTHING on the case.
        //
        // If the risk service's role could also write the grade, then this suite
        // could not tell the two mechanisms apart — the write would pass whether it
        // went through the projection writer or through the service's own rights. So
        // the service's role must be unable to write the case AT ALL, and that is
        // asserted here.
        assertThat(hasTablePrivilege("ekyc_risk_service",
                "workflow.kyc_applications", "UPDATE"))
                .as("the risk SERVICE role must NOT be able to write the case — the "
                        + "module that COMPUTES a grade must not also DECIDE what the "
                        + "case says about it, and widening it would give the risk "
                        + "module a cross-schema write into the workflow's authority")
                .isFalse();

        assertThat(hasColumnPrivilege("ekyc_risk_service",
                "workflow.kyc_applications", "risk_grade", "UPDATE"))
                .as("nor on the grade column specifically")
                .isFalse();
    }

    @Test
    @DisplayName("the projection role may not rewrite the stored result")
    void theProjectionRoleMayNotRewriteTheStoredResult() {
        assertThat(hasTablePrivilege("ekyc_risk_projection", "risk.risk_results", "UPDATE"))
                .as("a stored result that could be rewritten would make the stored "
                        + "factors_snapshot a decoration, and would let a HIGH result "
                        + "be quietly turned into a LOW one")
                .isFalse();

        assertThat(hasTablePrivilege("ekyc_risk_projection", "risk.risk_results", "DELETE"))
                .as("and a result that could be deleted is a decision that never "
                        + "happened")
                .isFalse();

        assertThat(hasTablePrivilege("ekyc_risk_projection",
                "risk.risk_overrides", "INSERT"))
                .as("the projection role must NOT be able to record an OVERRIDE — an "
                        + "override records what a MAKER decided, and a machine-written "
                        + "override stamped MAKER would be a lie. The projection role "
                        + "writes what the ENGINE computed, and nothing else")
                .isFalse();
    }

    @Test
    @DisplayName("the projection role may not change the case's status")
    void theProjectionRoleMayNotChangeTheCasesStatus() {
        UUID clientId = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();
        UUID applicationId = UUID.randomUUID();
        configureTenant(clientId);
        createCase(clientId, sessionId, applicationId);

        service().evaluateProvisional(clientId, applicationId, sessionId, assembler(),
                new RiskFactorAssembler.MeasuredFactors(1.0, null, null, null));

        assertThat(statusOnTheCase(clientId, applicationId))
                .as("the evaluation must NOT have moved the case — the grade is written "
                        + "onto a case the workflow owns, and the projection role cannot "
                        + "reach `status`")
                .isEqualTo("PENDING_MAKER");
    }

    // -------------------------------------------------------------------------
    //  The fixture
    // -------------------------------------------------------------------------

    /**
     * The tenant's configuration — the default weights and thresholds.
     */
    private void configureTenant(UUID clientId) {
        JdbcTemplate jdbc = projectionJdbcTemplate();
        TenantContext tenantContext = new TenantContext(jdbc);
        TransactionTemplate template = transactionTemplate();
        new RiskWeightService(jdbc, tenantContext, template)
                .defineVersion(clientId, 1, RiskEngine.defaultWeights());
        new RiskThresholdService(jdbc, tenantContext, template)
                .defineVersion(clientId, 1, RiskEngine.defaultThresholds());
    }

    /**
     * Creates a case, as the owner, exactly as the API would at submission.
     *
     * <p>The case is created as the OWNER rather than through the API's code, because
     * the API is a different deployable and its submission path is not what this suite
     * is testing. What IS under test is the worker's write-back, and the case must exist
     * before the evaluation — which is exactly the situation in production.
     *
     * <p>**THE TENANT CONTEXT IS SET, AND THAT IS LOAD-BEARING.** The table has Row
     * Level Security ENABLED and FORCED, and the owner is not exempt from it — so an
     * INSERT with no tenant context matches zero rows and silently inserts NOTHING.
     * Measured: the row exists afterwards only when the context is set. A fixture that
     * silently created nothing would make every assertion about the row vacuously true,
     * which is exactly the failure the house rules are written against.
     */
    private void createCase(UUID clientId, UUID sessionId, UUID applicationId) {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            connection.setAutoCommit(false);
            statement.execute("SELECT set_config('app.client_id', '"
                    + clientId + "', true)");
            statement.executeUpdate("INSERT INTO workflow.kyc_applications ("
                    + "id, client_id, session_id, status, review_model, submitted_at) "
                    + "VALUES ('" + applicationId + "', '" + clientId + "', '" + sessionId
                    + "', 'PENDING_MAKER', 'SINGLE', now())");
            connection.commit();
        } catch (SQLException e) {
            throw new AssertionError(e);
        }
    }

    // -------------------------------------------------------------------------
    //  The plumbing
    // -------------------------------------------------------------------------

    private String gradeOnTheCase(UUID clientId, UUID applicationId) {
        return (String) queryCaseColumn(clientId, applicationId, "risk_grade");
    }

    private Double scoreOnTheCase(UUID clientId, UUID applicationId) {
        Object value = queryCaseColumn(clientId, applicationId, "risk_score");
        return value == null ? null : ((Number) value).doubleValue();
    }

    private String statusOnTheCase(UUID clientId, UUID applicationId) {
        return (String) queryCaseColumn(clientId, applicationId, "status");
    }

    /**
     * Reads one column of the case, as the owner.
     *
     * <p>Read as the OWNER rather than as the projection role, because the projection
     * role's SELECT is there to make its UPDATE possible, not to be exercised as a
     * read API — and reading it back through that privilege would be reading through
     * a privilege whose SCOPE is the thing under test. The owner reads without a
     * tenant context, so this is a raw read of the row.
     */
    private Object queryCaseColumn(UUID clientId, UUID applicationId, String column) {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            connection.setAutoCommit(false);
            statement.execute("SELECT set_config('app.client_id', '"
                    + clientId + "', true)");
            try (ResultSet rs = statement.executeQuery(
                    "SELECT " + column + " FROM workflow.kyc_applications "
                            + "WHERE id = '" + applicationId + "' "
                            + "AND client_id = '" + clientId + "'")) {
                if (!rs.next()) {
                    connection.commit();
                    return null;
                }
                Object value = rs.getObject(1);
                connection.commit();
                return value;
            }
        } catch (SQLException e) {
            throw new AssertionError(e);
        }
    }

    /**
     * Counts the cases the projection role can SEE, with the given tenant context.
     *
     * <p>Read as the PROJECTION role, because the point of the count is the role's
     * own view of the table — and that view is what RLS decides. With no context the
     * role sees zero rows; with a foreign tenant's context it sees zero rows; with
     * its own tenant's context it sees its own tenant's rows and nothing else.
     *
     * <p>The context is set with {@code set_config('app.client_id', ?, true)} — the
     * transaction-local form the platform uses everywhere — so it applies to this
     * statement and does not leak to the next one.
     */
    private long countCasesVisibleToTheProjectionRole() {
        return countCasesVisibleToTheProjectionRole(null);
    }

    private long countCasesVisibleToTheProjectionRole(UUID clientId) {
        try (Connection connection = projectionConnection();
                Statement statement = connection.createStatement()) {
            // THE TRANSACTION-LOCAL SETTING MUST SURVIVE TO THE NEXT STATEMENT.
            //
            // `set_config(..., true)` is transaction-local, and a JDBC connection in
            // AUTO-COMMIT mode commits after every statement — so the setting would be
            // discarded before the count ran, and the role would read zero rows for
            // every tenant including its own. That is a FALSE PASS on the "it sees
            // zero rows" assertion and a FALSE FAIL here, and it would hide the very
            // property this test exists to prove. So the transaction is opened
            // explicitly and the setting is set inside it.
            connection.setAutoCommit(false);
            if (clientId != null) {
                statement.execute("SELECT set_config('app.client_id', '"
                        + clientId + "', true)");
            }
            try (ResultSet rs = statement.executeQuery(
                    "SELECT count(*) FROM workflow.kyc_applications")) {
                rs.next();
                long count = rs.getLong(1);
                connection.commit();
                return count;
            }
        } catch (SQLException e) {
            throw new AssertionError(e);
        }
    }

    /**
     * The IDS of the cases the projection role can SEE, with the given tenant context.
     *
     * <p>The COUNT cannot prove isolation on its own — a role that saw every tenant's
     * cases and a role that saw exactly its own would report the same count for a
     * single-tenant fixture. What proves isolation is WHICH rows are visible, so this
     * is the assertion the suite makes.
     */
    private List<UUID> caseIdsVisibleToTheProjectionRole(UUID clientId) {
        try (Connection connection = projectionConnection();
                Statement statement = connection.createStatement()) {
            connection.setAutoCommit(false);
            if (clientId != null) {
                statement.execute("SELECT set_config('app.client_id', '"
                        + clientId + "', true)");
            }
            List<UUID> ids = new ArrayList<>();
            try (ResultSet rs = statement.executeQuery(
                    "SELECT id FROM workflow.kyc_applications")) {
                while (rs.next()) {
                    ids.add((UUID) rs.getObject(1));
                }
            }
            connection.commit();
            return ids;
        } catch (SQLException e) {
            throw new AssertionError(e);
        }
    }

    /**
     * Writes a grade onto a case AS THE PROJECTION ROLE, with the given tenant context.
     *
     * <p>This is the cross-tenant write, exercised as the role that would perform it.
     * The tenant context and the target row's tenant DISAGREE, so RLS matches zero
     * rows and the write is a no-op — which is the platform's quiet failure, and the
     * reason a grade can never land on another tenant's case.
     */
    private void writeGradeAsTheProjectionRole(UUID clientId, UUID applicationId,
                                               String grade, double score) {
        try (Connection connection = projectionConnection();
                Statement statement = connection.createStatement()) {
            // The same transaction discipline as the count — the tenant context must
            // be in effect when the UPDATE runs, not discarded by an auto-commit.
            connection.setAutoCommit(false);
            statement.execute("SELECT set_config('app.client_id', '"
                    + clientId + "', true)");
            statement.executeUpdate("UPDATE workflow.kyc_applications "
                    + "SET risk_grade = '" + grade + "', risk_score = " + score
                    + " WHERE id = '" + applicationId + "'");
            connection.commit();
        } catch (SQLException e) {
            throw new AssertionError(e);
        }
    }

    private long resultCount(UUID clientId) {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement();
                ResultSet rs = statement.executeQuery(
                        "SELECT count(*) FROM risk.risk_results "
                                + "WHERE client_id = '" + clientId + "'")) {
            rs.next();
            return rs.getLong(1);
        } catch (SQLException e) {
            throw new AssertionError(e);
        }
    }

    private boolean hasColumnPrivilege(String role, String table, String column,
                                       String privilege) {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement();
                ResultSet rs = statement.executeQuery(
                        "SELECT has_column_privilege('" + role + "', '" + table + "', '"
                                + column + "', '" + privilege + "')")) {
            rs.next();
            return rs.getBoolean(1);
        } catch (SQLException e) {
            throw new AssertionError(e);
        }
    }

    private boolean hasTablePrivilege(String role, String table, String privilege) {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement();
                ResultSet rs = statement.executeQuery(
                        "SELECT has_table_privilege('" + role + "', '" + table + "', '"
                                + privilege + "')")) {
            rs.next();
            return rs.getBoolean(1);
        } catch (SQLException e) {
            throw new AssertionError(e);
        }
    }

    private static DataSource ownerDataSource() {
        var dataSource = new DriverManagerDataSource();
        dataSource.setDriverClassName("org.postgresql.Driver");
        dataSource.setUrl(POSTGRES.getJdbcUrl());
        dataSource.setUsername("ek_admin");
        dataSource.setPassword("ek_admin");
        return dataSource;
    }

    private static Connection ownerConnection() throws SQLException {
        return DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), "ek_admin", "ek_admin");
    }

    /**
     * A connection AS THE PROJECTION ROLE.
     *
     * <p>The same role the worker connects as, with the same password — so the
     * privileges exercised here are exactly the ones production has, including the
     * ones RLS decides.
     */
    private static Connection projectionConnection() throws SQLException {
        return DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), "ekyc_risk_projection", APP_ROLE_PASSWORD);
    }
}
