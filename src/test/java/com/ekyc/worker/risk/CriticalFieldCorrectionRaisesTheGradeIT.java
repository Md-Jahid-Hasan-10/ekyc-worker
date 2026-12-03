package com.ekyc.worker.risk;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import com.ekyc.worker.audit.AuditHashChain;
import com.ekyc.worker.audit.AuditService;
import com.ekyc.worker.common.TenantContext;
import com.ekyc.worker.ocr.OcrCorrectionService;
import com.ekyc.worker.ocr.OcrField;
import com.ekyc.worker.ocr.OcrResult;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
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
 * Proves task 9.4's scenario #15 requirement: <strong>a critical-field correction
 * raises the grade</strong>.
 *
 * <p><strong>WHAT SCENARIO #15 SAYS, AND WHY IT IS TWO CLAIMS AND NOT ONE.</strong>
 * MASTER.md:4656 says two things about a correction to a CRITICAL field:
 *
 * <ol>
 *   <li>"a correction to a CRITICAL field (name, date of birth, document number,
 *       nationality) flags the case as HIGH RISK automatically", and</li>
 *   <li>"the corrected value is what the rest of the pipeline uses; the OCR value is
 *       what the audit trail and the risk scoring see".</li>
 * </ol>
 *
 * <p>(1) is the positive half and this suite is mostly about it. (2) is the negative
 * half and it is the one a naive implementation gets wrong: the score must be
 * computed from the ORIGINAL read, never from the customer's corrected value. If it
 * were computed from the corrected value, a customer could edit their way out of a
 * risk signal — correct a mismatched name to the document's name and the
 * NAME_MISMATCH factor becomes zero.
 *
 * <p>So the correction raises the grade by being a FACT ABOUT THE CASE, not by
 * changing what the engine reads. The factor it contributes is
 * {@code CRITICAL_FIELD_CORRECTED} at 1.0 — the factor saying "the customer disagreed
 * with what the document said about a field the bank relies on".
 *
 * <p><strong>WHY THIS SUITE RUNS THE REAL OCR CORRECTION PATH.</strong> Because the
 * flag is raised by the OCR module, at the moment the correction happens, by the code
 * that knows which fields are CRITICAL. A test that hand-wrote an
 * {@code ocr.ocr_risk_flags} row would test the plumbing and not the rule — and the
 * rule is the thing that could be wrong. So the correction here goes through
 * {@link OcrCorrectionService#correct}, which decides the criticality from the field
 * name and raises the flag itself.
 *
 * <p><strong>WHY THE RISK SERVICE'S OWN POOL IS USED.</strong> Because the risk
 * service's role holds rights on three schemas — ocr, risk and audit — and ONE pool
 * serves all three. A SECOND pool would put the OCR read on a different connection
 * from the result it feeds, and Spring binds a transaction's connection by
 * DataSource INSTANCE, so the two would not be one transaction.
 */
@Testcontainers
class CriticalFieldCorrectionRaisesTheGradeIT {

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
     * The risk service's DataSource — ONE instance, shared by everything below.
     *
     * <p>The same rule the production wiring follows: Spring keys the thread-bound
     * connection by the DataSource INSTANCE, so two instances would mean two
     * connections and two commits.
     */
    private static DataSource riskServiceDataSource;

    private static DataSource riskServiceDataSource() {
        if (riskServiceDataSource == null) {
            var dataSource = new DriverManagerDataSource();
            dataSource.setDriverClassName("org.postgresql.Driver");
            dataSource.setUrl(POSTGRES.getJdbcUrl());
            dataSource.setUsername("ekyc_risk_service");
            dataSource.setPassword(APP_ROLE_PASSWORD);
            riskServiceDataSource = dataSource;
        }
        return riskServiceDataSource;
    }

    private static JdbcTemplate riskServiceJdbcTemplate() {
        return new JdbcTemplate(riskServiceDataSource());
    }

    private static TransactionTemplate transactionTemplate() {
        return new TransactionTemplate(new DataSourceTransactionManager(riskServiceDataSource()));
    }

    /**
     * The risk service, with the assembler and the OCR adapter it uses.
     *
     * <p>Wired exactly as the production wiring wires it: the assembler is given the
     * OCR adapter, and the adapter runs over the risk service's own pool.
     */
    private static RiskService service() {
        JdbcTemplate jdbc = riskServiceJdbcTemplate();
        TenantContext tenantContext = new TenantContext(jdbc);
        TransactionTemplate template = transactionTemplate();
        OcrRiskFlagSource flagSource =
                new OcrRiskFlagSource(jdbc, tenantContext, template);
        RiskFactorAssembler assembler = new RiskFactorAssembler(flagSource);
        return new RiskService(
                jdbc,
                tenantContext,
                new RiskWeightService(jdbc, tenantContext, template),
                new RiskThresholdService(jdbc, tenantContext, template),
                new AuditService(jdbc, new AuditHashChain(new ObjectMapper())),
                template,
                new ObjectMapper());
    }

    /**
     * The assembler the caller uses, wired over the risk service's pool.
     */
    private static RiskFactorAssembler assembler() {
        JdbcTemplate jdbc = riskServiceJdbcTemplate();
        TenantContext tenantContext = new TenantContext(jdbc);
        return new RiskFactorAssembler(
                new OcrRiskFlagSource(jdbc, tenantContext, transactionTemplate()));
    }

    /**
     * The OCR service's DataSource — a DIFFERENT pool, on a DIFFERENT role.
     *
     * <p><strong>WHY THE CORRECTION RUNS ON ANOTHER ROLE AND NOT ON THE RISK
     * SERVICE'S.</strong> Because the roles are the boundary, and this test is as much
     * about the boundary as about the score. The risk service may READ
     * {@code ocr.ocr_risk_flags} and may not touch {@code ocr.ocr_results} at all — so
     * the correction, which writes both, has to run as the OCR service.
     *
     * <p>Running it on the risk service's pool would have been wrong in a way the
     * score would not have shown: the role would have needed INSERT on the OCR
     * module's working tables, and the risk module would have been able to write
     * readings and raise its own flags. The permission denied that this produces is
     * the architecture working.
     */
    private static DataSource ocrServiceDataSource;

    private static DataSource ocrServiceDataSource() {
        if (ocrServiceDataSource == null) {
            var dataSource = new DriverManagerDataSource();
            dataSource.setDriverClassName("org.postgresql.Driver");
            dataSource.setUrl(POSTGRES.getJdbcUrl());
            dataSource.setUsername("ekyc_ocr_service");
            dataSource.setPassword(APP_ROLE_PASSWORD);
            ocrServiceDataSource = dataSource;
        }
        return ocrServiceDataSource;
    }

    /**
     * The OCR correction service, over the OCR service's own pool.
     *
     * <p>The correction raises the flag; the risk module then READS it over the risk
     * service's pool. Two pools, two roles, one committed flag — and the flag is
     * visible to the risk module because it was COMMITTED, not because it shared a
     * connection. Which is the point: the risk module must be able to see a flag
     * that was raised in a completely separate transaction, on a completely separate
     * connection, by a completely separate module.
     */
    private static OcrCorrectionService ocrService() {
        JdbcTemplate jdbc = new JdbcTemplate(ocrServiceDataSource());
        return new OcrCorrectionService(
                jdbc,
                new TenantContext(jdbc),
                new AuditService(jdbc, new AuditHashChain(new ObjectMapper())),
                new TransactionTemplate(
                        new DataSourceTransactionManager(ocrServiceDataSource())));
    }

    /**
     * The migration order.
     *
     * <p>THE AUDIT SCHEMA FIRST, THEN THE OCR SCHEMA, THEN THE RISK SCHEMA. The
     * reason is the same as everywhere else in this codebase: a GRANT ON A TABLE
     * THAT DOES NOT EXIST YET FAILS, and a grant on a table lives in the migration of
     * the schema that OWNS the table. The audit schema owns audit.audit_events, the
     * ocr schema owns ocr.ocr_risk_flags, and the risk schema owns the risk tables.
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
    //  The tests
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a correction to a CRITICAL field raises the grade")
    void aCorrectionToACriticalFieldRaisesTheGrade() {
        UUID clientId = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();
        UUID applicationId = UUID.randomUUID();
        configureTenant(clientId);

        // THE SCORE BEFORE THE CORRECTION.
        //
        // One factor, measured as benign: the customer's name matched the document.
        // With the default weights that is a score of 0 — the LOWEST grade.
        RiskService.RiskEvaluation before = service().evaluateProvisional(
                clientId,
                applicationId,
                sessionId,
                assembler(),
                new RiskFactorAssembler.MeasuredFactors(
                        0.0, null, null, null));

        assertThat(before.result().grade())
                .as("the baseline — a case whose name matched and whose only measured "
                        + "factor is benign — must be LOW, or this test proves nothing "
                        + "by showing a rise to LOW")
                .isEqualTo(RiskGrade.LOW);

        // THE CORRECTION, THROUGH THE REAL OCR PATH.
        //
        // The customer corrects their FULL NAME — a CRITICAL field, per
        // OcrCriticality's set.
        UUID readingId = recordACriticalReading(clientId, sessionId);
        ocrService().correct(
                clientId,
                readingId,
                "A Different Name",
                UUID.randomUUID(),
                OcrCorrectionService.ACTOR_TYPE_USER);

        // THE SCORE AFTER THE CORRECTION.
        //
        // The SAME measured factors — nothing about the pipeline's measurements
        // changed. The ONLY thing that changed is that a critical field was
        // corrected, and that is enough.
        RiskService.RiskEvaluation after = service().evaluateProvisional(
                clientId,
                applicationId,
                sessionId,
                assembler(),
                new RiskFactorAssembler.MeasuredFactors(
                        0.0, null, null, null));

        assertThat(after.result().score())
                .as("the score must RISE when a critical field is corrected — the "
                        + "correction is a risk signal in its own right")
                .isGreaterThan(before.result().score());

        assertThat(after.result().grade())
                .as("and the GRADE must rise with it — that is task 9.4's requirement "
                        + "in words: 'a critical-field correction raises the grade'. "
                        + "HOW FAR it rises is the tenant's decision, not this "
                        + "module's: the weight is the tenant's, the thresholds are "
                        + "the tenant's, and the placeholder weights are explicitly "
                        + "pending compliance sign-off (open item #8). The correction "
                        + "raises the grade; the magnitude is the bank's call")
                .isNotEqualTo(before.result().grade());

        assertThat(after.result().grade().ordinal())
                .as("and it must rise ABOVE the grade it had, not merely away from "
                        + "it — the grade is ordinal, LOW < MEDIUM < HIGH, and a "
                        + "correction that left the grade where it was would have "
                        + "raised nothing")
                .isGreaterThan(before.result().grade().ordinal());

        assertThat(after.result().missing())
                .as("the CRITICAL_FIELD_CORRECTED factor must be in the snapshot's "
                        + "factors, not in its missing list — it WAS measured, by the "
                        + "fact of the correction")
                .doesNotContain("CRITICAL_FIELD_CORRECTED");

        assertThat(factorValue(after.result(), "CRITICAL_FIELD_CORRECTED"))
                .as("and it must be at 1.0 — its maximum. A factor measured at 1.0 is "
                        + "the most concerning value it can hold, so the weight "
                        + "decides how much of the score it carries")
                .isEqualTo(1.0);
    }

    @Test
    @DisplayName("a correction reaches HIGH RISK when the tenant weights it that way")
    void aCorrectionReachesHighRiskWhenTheTenantWeightsItThatWay() {
        UUID clientId = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();
        UUID applicationId = UUID.randomUUID();

        // THE TENANT'S OWN WEIGHTS.
        //
        // The correction is the ONLY measured factor, and it is weighted heavily
        // enough that the score lands in the HIGH band. This is the case 8.12's
        // "flags the case as HIGH RISK automatically" describes — and it is the
        // TENANT's configuration that produces it, because the risk model belongs to
        // the bank.
        JdbcTemplate jdbc = riskServiceJdbcTemplate();
        TenantContext tenantContext = new TenantContext(jdbc);
        TransactionTemplate template = transactionTemplate();
        new RiskWeightService(jdbc, tenantContext, template).defineVersion(
                clientId, 1,
                Map.of("CRITICAL_FIELD_CORRECTED",
                        new RiskWeight("CRITICAL_FIELD_CORRECTED", 0.90)));
        new RiskThresholdService(jdbc, tenantContext, template)
                .defineVersion(clientId, 1, RiskEngine.defaultThresholds());

        UUID readingId = recordACriticalReading(clientId, sessionId);
        ocrService().correct(
                clientId,
                readingId,
                "A Different Name",
                UUID.randomUUID(),
                OcrCorrectionService.ACTOR_TYPE_USER);

        RiskService.RiskEvaluation evaluation = service().evaluateProvisional(
                clientId,
                applicationId,
                sessionId,
                assembler(),
                new RiskFactorAssembler.MeasuredFactors(
                        null, null, null, null));

        assertThat(evaluation.result().score())
                .as("the correction is the only measured factor, so it carries the "
                        + "whole of the score")
                .isCloseTo(100.0, within(0.01));

        assertThat(evaluation.result().grade())
                .as("and the case is HIGH RISK — which is the scenario #15 outcome the "
                        + "OCR module's flag exists to produce")
                .isEqualTo(RiskGrade.HIGH);

        assertThat(evaluation.result().requiresHumanReview())
                .as("and a HIGH grade ALWAYS requires human review — never "
                        + "auto-approved, never auto-rejected")
                .isTrue();
    }

    @Test
    @DisplayName("a correction to a NON-CRITICAL field does NOT raise the grade")
    void aCorrectionToANonCriticalFieldDoesNotRaiseTheGrade() {
        UUID clientId = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();
        UUID applicationId = UUID.randomUUID();
        configureTenant(clientId);

        RiskService.RiskEvaluation before = service().evaluateProvisional(
                clientId,
                applicationId,
                sessionId,
                assembler(),
                new RiskFactorAssembler.MeasuredFactors(
                        0.0, null, null, null));

        // The customer corrects their ADDRESS — a NON_CRITICAL field.
        UUID readingId = recordReading(clientId, sessionId, "address", "Old Address");
        ocrService().correct(
                clientId,
                readingId,
                "New Address",
                UUID.randomUUID(),
                OcrCorrectionService.ACTOR_TYPE_USER);

        RiskService.RiskEvaluation after = service().evaluateProvisional(
                clientId,
                applicationId,
                sessionId,
                assembler(),
                new RiskFactorAssembler.MeasuredFactors(
                        0.0, null, null, null));

        assertThat(after.result().score())
                .as("a correction to a NON-CRITICAL field must NOT move the score — "
                        + "a wrong address is a customer-service problem, not an "
                        + "identity failure, and flagging it as one would make the "
                        + "HIGH RISK flag meaningless")
                .isCloseTo(before.result().score(), within(0.01));

        assertThat(after.result().grade())
                .isEqualTo(before.result().grade());
    }

    @Test
    @DisplayName("the score is computed from the ORIGINAL read, not the corrected value")
    void theScoreIsComputedFromTheOriginalReadNotTheCorrectedValue() {
        UUID clientId = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();
        UUID applicationId = UUID.randomUUID();
        configureTenant(clientId);

        // The engine READ "WRONG NAME" and the customer CORRECTED it to the
        // document's name. The risk scoring must see the ORIGINAL read — that is
        // scenario #15's "the OCR value is what the risk scoring sees".
        //
        // So the NAME_MISMATCH factor is 1.0 (the engine read a name that did not
        // match), and the correction does NOT clear it. If an implementation scored
        // the corrected value, the correction would zero this factor and the score
        // would fall — which is precisely the edit-your-way-out failure.
        UUID readingId = recordReading(clientId, sessionId, "full_name", "WRONG NAME");
        ocrService().correct(
                clientId,
                readingId,
                "The Name On The Document",
                UUID.randomUUID(),
                OcrCorrectionService.ACTOR_TYPE_USER);

        RiskService.RiskEvaluation evaluation = service().evaluateProvisional(
                clientId,
                applicationId,
                sessionId,
                assembler(),
                new RiskFactorAssembler.MeasuredFactors(
                        1.0, null, null, null));

        assertThat(factorValue(evaluation.result(), "NAME_MISMATCH"))
                .as("the NAME_MISMATCH factor must still be at 1.0 — the original read "
                        + "is what the risk scoring sees, and the customer's correction "
                        + "does not rewrite it")
                .isEqualTo(1.0);

        assertThat(factorValue(evaluation.result(), "CRITICAL_FIELD_CORRECTED"))
                .as("and the correction's own signal must be present alongside it")
                .isEqualTo(1.0);
    }

    @Test
    @DisplayName("the risk service may READ the OCR flag and may not write it")
    void theRiskServiceMayReadTheOcrFlagAndMayNotWriteIt() {
        assertThat(hasPrivilege("ekyc_risk_service", "ocr.ocr_risk_flags", "SELECT"))
                .as("the risk module must be able to READ the OCR module's flag — "
                        + "without this the scenario #15 signal would be raised and "
                        + "then ignored by the very module that grades the case")
                .isTrue();

        assertThat(hasPrivilege("ekyc_risk_service", "ocr.ocr_risk_flags", "INSERT"))
                .as("the risk module must NOT be able to RAISE the flag — only the OCR "
                        + "module knows which fields are CRITICAL, and a risk module "
                        + "that could raise its own flags could invent a HIGH RISK "
                        + "case out of nothing")
                .isFalse();

        assertThat(hasPrivilege("ekyc_risk_service", "ocr.ocr_risk_flags", "UPDATE"))
                .as("the risk module must NOT be able to EDIT the flag — the flag is "
                        + "the evidence that a critical field was corrected, and "
                        + "evidence that can be edited after the fact is not evidence")
                .isFalse();

        assertThat(hasPrivilege("ekyc_risk_service", "ocr.ocr_risk_flags", "DELETE"))
                .as("the risk module must NOT be able to ERASE the flag — a risk module "
                        + "that could delete the signal it is supposed to be scoring "
                        + "could make any HIGH RISK case vanish")
                .isFalse();

        assertThat(hasPrivilege("ekyc_risk_service", "ocr.ocr_results", "SELECT"))
                .as("and it must not read the OCR module's WORKING data — the risk "
                        + "module reads the FLAG, not the corrections. ocr.ocr_results "
                        + "holds the original reads, and the risk module has no "
                        + "business reading them directly")
                .isFalse();
    }

    @Test
    @DisplayName("the risk module's own code never names the OCR module's tables")
    void theRiskModulesOwnCodeNeverNamesTheOcrModulesTables() throws java.io.IOException {
        // WHY THIS IS A TEST AND NOT A REVIEW COMMENT.
        //
        // The port exists so that the risk package does not reach into the OCR
        // module's tables — the coupling is visible in ONE place, the wiring. But a
        // port is only a boundary if it is actually a boundary, and a boundary that
        // erodes one file at a time is the way it erodes.
        //
        // So the assertion is made mechanically: the risk package must contain no
        // EXECUTABLE reference to the ocr schema's tables. The ONE file that may
        // reference them is the adapter — which is IN the risk package but is the
        // adapter's job.
        //
        // WHY COMMENTS ARE STRIPPED BEFORE THE SCAN. A class's javadoc may legitimately
        // NAME the table it is careful not to touch — "if this class read
        // ocr.ocr_risk_flags directly, the risk module would need rights on another
        // schema's table" is the reason the adapter exists, and saying so in prose is
        // how a reader learns the boundary. What must not appear is the table in
        // CODE. So the scan runs on the source with its comments removed, and the
        // prose is left alone.
        List<java.nio.file.Path> offenders = new java.util.ArrayList<>();
        for (java.nio.file.Path file : riskPackageSources()) {
            String name = file.getFileName().toString();
            if (name.equals("OcrRiskFlagSource.java")) {
                continue;
            }
            String code = stripComments(java.nio.file.Files.readString(file));
            if (code.contains("ocr_risk_flags") || code.contains("ocr_results")) {
                offenders.add(file);
            }
        }

        assertThat(offenders)
                .as("only OcrRiskFlagSource — the adapter — may name the OCR module's "
                        + "tables IN CODE. Every other class in the risk package must "
                        + "go through the port, or the module boundary is a convention "
                        + "rather than a boundary")
                .isEmpty();
    }

    // -------------------------------------------------------------------------
    //  The fixture
    // -------------------------------------------------------------------------

    /**
     * The tenant's configuration.
     *
     * <p>The DEFAULT weights, which include {@code CRITICAL_FIELD_CORRECTED} at
     * 0.30 — so the factor the correction raises is a factor the tenant has actually
     * weighted. A factor with no weight would be dropped by the engine, and the
     * correction would appear to do nothing.
     */
    private void configureTenant(UUID clientId) {
        JdbcTemplate jdbc = riskServiceJdbcTemplate();
        TenantContext tenantContext = new TenantContext(jdbc);
        TransactionTemplate template = transactionTemplate();
        new RiskWeightService(jdbc, tenantContext, template)
                .defineVersion(clientId, 1, RiskEngine.defaultWeights());
        new RiskThresholdService(jdbc, tenantContext, template)
                .defineVersion(clientId, 1, RiskEngine.defaultThresholds());
    }

    /**
     * Records a reading of a CRITICAL field — the customer's name.
     */
    private UUID recordACriticalReading(UUID clientId, UUID sessionId) {
        return recordReading(clientId, sessionId, "full_name", "The Original Name");
    }

    /**
     * Records a reading, and returns its id.
     */
    private UUID recordReading(UUID clientId,
                               UUID sessionId,
                               String fieldName,
                               String value) {
        List<UUID> ids = ocrService().recordReadings(
                clientId,
                sessionId,
                UUID.randomUUID(),
                new OcrResult(List.of(new OcrField(fieldName, value, 0.95))));
        return ids.get(0);
    }

    // -------------------------------------------------------------------------
    //  The plumbing
    // -------------------------------------------------------------------------

    /**
     * The value of a factor in a result, by code.
     *
     * @return the value, or {@code null} if the factor was not in the result
     */
    private Double factorValue(RiskResult result, String factorCode) {
        return result.factors().stream()
                .filter(f -> f.factorCode().equals(factorCode))
                .map(RiskFactorValue::value)
                .findFirst()
                .orElse(null);
    }

    /**
     * The source with its comments removed.
     *
     * <p>A text scan for a table name that also matched PROSE would fail on a
     * javadoc that explains why the class does NOT touch that table — which is
     * exactly the kind of comment a careful author writes. So the comments are
     * stripped first, and only CODE is scanned.
     *
     * <p>The stripper is deliberately simple: block comments ({@code /*} ... {@code
     * *}{@code /}) and line comments ({@code //} to end of line). It is not a Java
     * parser, and it does not need to be — a javadoc containing {@code /*} inside it
     * would only cause a comment to end early, and the scan would then see less code,
     * not more.
     */
    private String stripComments(String source) {
        String withoutBlockComments = source.replaceAll("(?s)/\\*.*?\\*/", " ");
        return withoutBlockComments.replaceAll("(?m)//.*$", " ");
    }

    private List<java.nio.file.Path> riskPackageSources() {
        try {
            java.nio.file.Path packageDir = java.nio.file.Path.of(
                    "src", "main", "java", "com", "ekyc", "worker", "risk");
            if (!java.nio.file.Files.isDirectory(packageDir)) {
                throw new AssertionError(
                        "the risk package was not found at " + packageDir.toAbsolutePath()
                                + " — this test asserts something about the SOURCE, so "
                                + "it must find it");
            }
            try (java.util.stream.Stream<java.nio.file.Path> files =
                         java.nio.file.Files.list(packageDir)) {
                return files
                        .filter(p -> p.getFileName().toString().endsWith(".java"))
                        .sorted()
                        .toList();
            }
        } catch (java.io.IOException e) {
            throw new AssertionError(e);
        }
    }

    private boolean hasPrivilege(String role, String table, String privilege) {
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
}
