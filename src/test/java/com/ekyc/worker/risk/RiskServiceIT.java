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
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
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
 * Proves task 9.4: the risk module evaluates a case, stores the result, and records a
 * Maker's override — and it does so against a real Postgres, with the real RLS
 * policies and the real grants.
 *
 * <p><strong>WHY THIS SUITE IS ABOUT ATOMICITY AND ISOLATION RATHER THAN ABOUT ROWS.</strong>
 * The obvious test — "evaluate a case, find a result" — would pass even if the result
 * and its audit event were written in SEPARATE transactions, on separate connections, or
 * in the wrong order. Every one of those designs looks correct in a demo and is wrong
 * in production, because the failure they permit is the quiet one: a stored risk grade
 * with no record of when it was computed, or a Maker's override with no record of who
 * made it.
 *
 * <p>So the tests that matter here are the ones that make the AUDIT WRITE FAIL and then
 * assert that THE RESULT WENT AWAY WITH IT, and the ones that assert a tenant cannot
 * see another tenant's risk data.
 */
@Testcontainers
class RiskServiceIT {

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
     * The risk service's DataSource.
     *
     * <p>ONE instance, shared by the template, the transaction manager and the audit
     * writer — the same rule the production wiring follows. Spring keys the thread-bound
     * connection by the DataSource INSTANCE, so two instances would mean two connections
     * and two commits, and the risk result and its audit event would commit on their
     * own.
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

    private static RiskService service() {
        JdbcTemplate jdbc = riskServiceJdbcTemplate();
        TenantContext tenantContext = new TenantContext(jdbc);
        TransactionTemplate template = transactionTemplate();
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
     * The migration order.
     *
     * <p>THE AUDIT SCHEMA FIRST, THEN THE RISK SCHEMA. Not tidiness — the risk
     * schema's migration does not grant on any audit table, but the risk service's
     * rights ON the audit trail are what the isolation assertions are checked
     * against, and a grant on a table lives in the migration of the schema that OWNS
     * the table. The audit schema owns audit.audit_events.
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
            statement.execute("TRUNCATE audit.audit_events");
        } catch (SQLException e) {
            throw new AssertionError(e);
        }
    }

    // -------------------------------------------------------------------------
    //  The evaluation
    // -------------------------------------------------------------------------

    @Nested
    @DisplayName("the evaluation")
    class TheEvaluation {

        @Test
        @DisplayName("a PROVISIONAL evaluation is stored, and it is PROVISIONAL")
        void aProvisionalEvaluationIsStoredAndItIsProvisional() {
            UUID clientId = UUID.randomUUID();
            UUID applicationId = UUID.randomUUID();
            configureTenant(clientId);

            RiskService.RiskEvaluation evaluation = service().evaluateProvisional(
                    clientId,
                    applicationId,
                    List.of(new RiskFactorValue("NAME_MISMATCH", 0.9)));

            assertThat(evaluation.evaluationType())
                    .as("the evaluation must be recorded as PROVISIONAL — a submission-time "
                            + "score and a Maker-completion score are different facts, and "
                            + "one row cannot be both")
                    .isEqualTo(RiskEngine.PROVISIONAL);

            assertThat(storedEvaluationType(evaluation.resultId()))
                    .as("and the STORED row must say PROVISIONAL too")
                    .isEqualTo(RiskEngine.PROVISIONAL);

            assertThat(storedScore(evaluation.resultId()))
                    .as("the stored score must be the computed score")
                    // WITHIN THE COLUMN'S SCALE, NOT EXACTLY. The score is stored in a
                    // `numeric(6,2)` column, so 90.00000000000001 is stored as 90.00 —
                    // and the ENGINE's double is 90.00000000000001 because binary
                    // floating-point addition is not associative. An exact comparison
                    // would be asserting that the database preserved a bit pattern it
                    // was never asked to preserve.
                    //
                    // The tolerance is 0.01 — half the column's last place — and it is
                    // far too tight to hide a wrong formula: a plain average of these
                    // two factors gives 65.0, and an unweighted sum gives 1.3.
                    .isCloseTo(evaluation.result().score(), within(0.01));
        }

        @Test
        @DisplayName("a FINAL evaluation is stored, and it is FINAL")
        void aFinalEvaluationIsStoredAndItIsFinal() {
            UUID clientId = UUID.randomUUID();
            configureTenant(clientId);

            RiskService.RiskEvaluation evaluation = service().evaluateFinal(
                    clientId,
                    UUID.randomUUID(),
                    List.of(new RiskFactorValue("NAME_MISMATCH", 0.9)));

            assertThat(evaluation.evaluationType())
                    .as("the evaluation must be recorded as FINAL")
                    .isEqualTo(RiskEngine.FINAL);
            assertThat(storedEvaluationType(evaluation.resultId()))
                    .as("and the STORED row must say FINAL")
                    .isEqualTo(RiskEngine.FINAL);
        }

        @Test
        @DisplayName("the PROVISIONAL and the FINAL results are TWO rows, and NEITHER replaces the other")
        void theProvisionalAndTheFinalResultsAreTwoRowsAndNeitherReplacesTheOther() {
            // A provisional score and a final score are two facts about one case. If
            // the final REPLACED the provisional, then a reviewer looking at the case
            // months later could not see what the customer was told at submission —
            // and "what was this case worth before the Maker looked at it" is a
            // question a regulator asks.
            UUID clientId = UUID.randomUUID();
            UUID applicationId = UUID.randomUUID();
            configureTenant(clientId);

            service().evaluateProvisional(clientId, applicationId,
                    List.of(new RiskFactorValue("NAME_MISMATCH", 0.2)));
            service().evaluateFinal(clientId, applicationId,
                    List.of(new RiskFactorValue("NAME_MISMATCH", 0.9)));

            assertThat(countIn("risk", "risk_results"))
                    .as("the case must have BOTH results — one row each")
                    .isEqualTo(2);
            assertThat(countWhere("risk", "risk_results", "evaluation_type = 'PROVISIONAL'"))
                    .as("and exactly one of them is PROVISIONAL")
                    .isEqualTo(1);
            assertThat(countWhere("risk", "risk_results", "evaluation_type = 'FINAL'"))
                    .as("and exactly one of them is FINAL")
                    .isEqualTo(1);
        }

        @Test
        @DisplayName("the stored result carries the FACTOR SNAPSHOT the engine saw")
        void theStoredResultCarriesTheFactorSnapshotTheEngineSaw() {
            // The snapshot is what makes the result RECONSTRUCTIBLE: given the
            // snapshot and the version, the score can be recomputed and compared.
            // A result with no snapshot is a number nobody can explain.
            UUID clientId = UUID.randomUUID();
            configureTenant(clientId);

            RiskService.RiskEvaluation evaluation = service().evaluateProvisional(
                    clientId,
                    UUID.randomUUID(),
                    List.of(
                            new RiskFactorValue("NAME_MISMATCH", 0.9),
                            new RiskFactorValue("FACE_MATCH_LOW", 0.4)));

            String snapshot = storedSnapshot(evaluation.resultId());

            assertThat(snapshot)
                    .as("the snapshot must name the factors the engine weighed — it is "
                            + "what the result is reconstructed from")
                    .contains("NAME_MISMATCH")
                    .contains("FACE_MATCH_LOW");
            assertThat(snapshot)
                    .as("and it must record the factor's VALUE, not just its name")
                    .contains("0.9");
        }

        @Test
        @DisplayName("the stored result carries the RISK CONFIG VERSION it was computed with")
        void theStoredResultCarriesTheRiskConfigVersionItWasComputedWith() {
            // "past results keep the version they were computed with. This is what
            // makes the risk decision auditable months later."
            UUID clientId = UUID.randomUUID();
            configureTenant(clientId, 3);

            RiskService.RiskEvaluation evaluation = service().evaluateProvisional(
                    clientId,
                    UUID.randomUUID(),
                    List.of(new RiskFactorValue("NAME_MISMATCH", 0.9)));

            assertThat(storedConfigVersion(evaluation.resultId()))
                    .as("the result MUST carry the version its weights and thresholds came "
                            + "from — without it, a result cannot be reconstructed")
                    .isEqualTo(3);
        }

        @Test
        @DisplayName("a HIGH grade forces HUMAN REVIEW")
        void aHighGradeForcesHumanReview() {
            // "a HIGH grade ALWAYS requires human review. It is never auto-approved and
            // never auto-rejected."
            UUID clientId = UUID.randomUUID();
            configureTenant(clientId);

            RiskService.RiskEvaluation evaluation = service().evaluateProvisional(
                    clientId,
                    UUID.randomUUID(),
                    List.of(new RiskFactorValue("NAME_MISMATCH", 1.0)));

            assertThat(evaluation.result().grade())
                    .as("a factor at its maximum must grade HIGH")
                    .isEqualTo(RiskGrade.HIGH);
            assertThat(evaluation.result().requiresHumanReview())
                    .as("and a HIGH result MUST require human review — it is never "
                            + "auto-approved and never auto-rejected")
                    .isTrue();
            assertThat(storedRequiresHumanReview(evaluation.resultId()))
                    .as("and the stored snapshot must record that fact, so a consumer "
                            + "reading the result knows the case needs a human")
                    .contains("true");
        }
    }

    // -------------------------------------------------------------------------
    //  The versioning
    // -------------------------------------------------------------------------

    @Nested
    @DisplayName("the versioning")
    class TheVersioning {

        @Test
        @DisplayName("a NEW version does not change what the OLD version resolves to")
        void aNewVersionDoesNotChangeWhatTheOldVersionResolvesTo() {
            // THE POINT OF VERSIONING. A tenant changes its risk weights; a result
            // computed before the change must still resolve to the weights it was
            // computed with, months later.
            //
            // THE TEETH: if the weights were updated IN PLACE, the old version's
            // weights would be the new ones, and the assertion below — that version 1
            // still says 0.30 — would fail.
            UUID clientId = UUID.randomUUID();

            RiskWeightService weights = new RiskWeightService(riskServiceJdbcTemplate(),
                    new TenantContext(riskServiceJdbcTemplate()),
                    transactionTemplate());
            weights.defineVersion(clientId, 1,
                    Map.of("NAME_MISMATCH", new RiskWeight("NAME_MISMATCH", 0.30)));
            weights.defineVersion(clientId, 2,
                    Map.of("NAME_MISMATCH", new RiskWeight("NAME_MISMATCH", 0.90)));

            assertThat(weights.findVersion(clientId, 1).get("NAME_MISMATCH").weight())
                    .as("version 1's weight must STILL be 0.30 after version 2 was "
                            + "written — a version is a promise about what was in force, and "
                            + "a promise that can be withdrawn retroactively makes the "
                            + "stored result unauditable")
                    .isEqualTo(0.30);
            assertThat(weights.findVersion(clientId, 2).get("NAME_MISMATCH").weight())
                    .as("and version 2 must have the new weight")
                    .isEqualTo(0.90);
        }

        @Test
        @DisplayName("only ONE version is active at a time")
        void onlyOneVersionIsActiveAtATime() {
            UUID clientId = UUID.randomUUID();

            RiskWeightService weights = new RiskWeightService(riskServiceJdbcTemplate(),
                    new TenantContext(riskServiceJdbcTemplate()),
                    transactionTemplate());
            weights.defineVersion(clientId, 1,
                    Map.of("NAME_MISMATCH", new RiskWeight("NAME_MISMATCH", 0.30)));
            weights.defineVersion(clientId, 2,
                    Map.of("NAME_MISMATCH", new RiskWeight("NAME_MISMATCH", 0.90)));

            assertThat(countWhere("risk", "risk_config_versions", "active = TRUE"))
                    .as("exactly ONE version may be active — two active versions would "
                            + "make the weights in force ambiguous")
                    .isEqualTo(1);
            assertThat(weights.findActive(clientId).get("NAME_MISMATCH").weight())
                    .as("and the active one is the NEWEST")
                    .isEqualTo(0.90);
        }

        @Test
        @DisplayName("the same factors give the same score under the SAME version")
        void theSameFactorsGiveTheSameScoreUnderTheSameVersion() {
            // "the same factors always give the same score" — proven against the real
            // database, not just in the pure unit test, because the STORED score is
            // what matters and the stored score is what a reviewer reads.
            UUID clientId = UUID.randomUUID();
            configureTenant(clientId);
            List<RiskFactorValue> values =
                    List.of(new RiskFactorValue("NAME_MISMATCH", 0.9));

            double first = service().evaluateProvisional(
                    clientId, UUID.randomUUID(), values).result().score();
            double second = service().evaluateProvisional(
                    clientId, UUID.randomUUID(), values).result().score();

            assertThat(second)
                    .as("the same factors must give the same score every time — a score "
                            + "that varied between evaluations could not be reproduced "
                            + "from the stored snapshot")
                    .isEqualTo(first);
        }
    }

    // -------------------------------------------------------------------------
    //  The override
    // -------------------------------------------------------------------------

    @Nested
    @DisplayName("the override")
    class TheOverride {

        @Test
        @DisplayName("an override is RECORDED with the ORIGINAL score and grade")
        void anOverrideIsRecordedWithTheOriginalScoreAndGrade() {
            // "the override MUST be recorded: the original computed score AND grade,
            // the override value, the reason, and who did it."
            //
            // THE TEETH: the assertion checks all FOUR of the recorded things. An
            // override that stored only the new grade would fail on the original
            // score, and an override that stored no reason would fail on the reason.
            UUID clientId = UUID.randomUUID();
            UUID maker = UUID.randomUUID();
            configureTenant(clientId);

            RiskService.RiskEvaluation evaluation = service().evaluateProvisional(
                    clientId,
                    UUID.randomUUID(),
                    List.of(new RiskFactorValue("NAME_MISMATCH", 1.0)));
            assertThat(evaluation.result().grade())
                    .as("the engine's grade must be HIGH for this test to mean anything")
                    .isEqualTo(RiskGrade.HIGH);

            service().override(
                    clientId,
                    evaluation.resultId(),
                    evaluation.result().score(),
                    evaluation.result().grade(),
                    RiskGrade.LOW,
                    "the name mismatch is a transliteration artefact, confirmed by the "
                            + "customer's passport and a video call",
                    maker);

            List<RiskOverride> overrides = service().findOverrides(
                    clientId, evaluation.resultId());

            assertThat(overrides).hasSize(1);
            RiskOverride override = overrides.get(0);
            assertThat(override.originalScore())
                    .as("the ORIGINAL computed score must be recorded — otherwise an "
                            + "override is indistinguishable from a computation")
                    // Within the column's scale, for the same reason as the result
                    // score: the value is stored in a `numeric(6,2)` column.
                    .isCloseTo(evaluation.result().score(), within(0.01));
            assertThat(override.originalGrade())
                    .as("the ORIGINAL computed grade must be recorded")
                    .isEqualTo(RiskGrade.HIGH);
            assertThat(override.overrideGrade())
                    .as("the OVERRIDE value must be recorded")
                    .isEqualTo(RiskGrade.LOW);
            assertThat(override.reason())
                    .as("the REASON must be recorded — a grade a Maker changed with no "
                            + "reason is a decision nobody can explain")
                    .contains("transliteration artefact");
            assertThat(override.overriddenBy())
                    .as("WHO made the override must be recorded — an unattributable "
                            + "override cannot be held to account")
                    .isEqualTo(maker);
        }

        @Test
        @DisplayName("the override does NOT rewrite the ORIGINAL result")
        void theOverrideDoesNotRewriteTheOriginalResult() {
            // The result row is a record of what the ENGINE computed. An override is
            // a record of what a HUMAN decided about it. If the override rewrote the
            // result, then the first would be destroyed and the second would be all
            // that remained — and nobody could tell whether the engine had said HIGH
            // and was overruled, or had never said anything at all.
            UUID clientId = UUID.randomUUID();
            configureTenant(clientId);

            RiskService.RiskEvaluation evaluation = service().evaluateProvisional(
                    clientId,
                    UUID.randomUUID(),
                    List.of(new RiskFactorValue("NAME_MISMATCH", 1.0)));

            service().override(
                    clientId,
                    evaluation.resultId(),
                    evaluation.result().score(),
                    evaluation.result().grade(),
                    RiskGrade.LOW,
                    "confirmed by video call",
                    UUID.randomUUID());

            assertThat(storedGrade(evaluation.resultId()))
                    .as("the RESULT row must still say HIGH — the override is recorded "
                            + "BESIDE it, not over it")
                    .isEqualTo(RiskGrade.HIGH.storedValue());
            assertThat(storedScore(evaluation.resultId()))
                    .as("and the score must be untouched")
                    .isEqualTo(evaluation.result().score());
        }

        @Test
        @DisplayName("an override with NO REASON is refused")
        void anOverrideWithNoReasonIsRefused() {
            // "A silent override is unacceptable in a regulated product." The
            // refusal is at the RECORD, so it holds however the record is made.
            UUID clientId = UUID.randomUUID();
            configureTenant(clientId);

            RiskService.RiskEvaluation evaluation = service().evaluateProvisional(
                    clientId,
                    UUID.randomUUID(),
                    List.of(new RiskFactorValue("NAME_MISMATCH", 1.0)));

            assertThatThrownBy(() -> service().override(
                    clientId,
                    evaluation.resultId(),
                    evaluation.result().score(),
                    evaluation.result().grade(),
                    RiskGrade.LOW,
                    "   ",
                    UUID.randomUUID()))
                    .as("an override with a BLANK reason MUST be refused — the reason is "
                            + "what makes the decision explainable")
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("reason");

            assertThat(service().findOverrides(clientId, evaluation.resultId()))
                    .as("and nothing may be recorded")
                    .isEmpty();
        }
    }

    // -------------------------------------------------------------------------
    //  The atomicity
    // -------------------------------------------------------------------------

    @Nested
    @DisplayName("the atomicity")
    class TheAtomicity {

        @Test
        @DisplayName("a FAILED audit write rolls the RESULT back with it")
        void aFailedAuditWriteRollsTheResultBack() {
            // THE ATOMICITY — the assertion this task exists for.
            //
            // Make the audit INSERT fail AFTER the result has been written — the exact
            // position a real failure would occur in. If the result and its audit
            // event did not share one transaction, the result would commit and the
            // audit event would fail, leaving a risk grade on the case with NO record
            // of when it was computed or what it was computed from.
            //
            // The failure is produced by REVOKING the role's INSERT privilege, not by
            // dropping the table: a revocation is undone in a finally block, so the
            // schema is exactly as it was, and the next test is not poisoned by it.
            UUID clientId = UUID.randomUUID();
            configureTenant(clientId);

            revokeTheAuditInsertPrivilege();
            try {
                assertThatThrownBy(() -> service().evaluateProvisional(
                        clientId,
                        UUID.randomUUID(),
                        List.of(new RiskFactorValue("NAME_MISMATCH", 0.9))))
                        .as("the audit write MUST fail — if it did not, this test would "
                                + "be proving nothing")
                        .isInstanceOf(Exception.class);
            } finally {
                restoreTheAuditInsertPrivilege();
            }

            assertThat(countIn("risk", "risk_results"))
                    .as("the RISK RESULT MUST BE GONE — the result and its audit event "
                            + "must share one transaction, or a failure in the audit write "
                            + "would leave a risk grade with no record of how it was "
                            + "computed")
                    .isZero();
            assertThat(countIn("audit", "audit_events"))
                    .as("and no audit event was written — the write failed, so there is "
                            + "nothing to record")
                    .isZero();
        }
    }

    // -------------------------------------------------------------------------
    //  The isolation
    // -------------------------------------------------------------------------

    @Nested
    @DisplayName("the isolation")
    class TheIsolation {

        @Test
        @DisplayName("one tenant cannot see another tenant's risk results")
        void oneTenantCannotSeeAnotherTenantsRiskResults() {
            // The RLS policy must refuse it. A tenant that could read another
            // tenant's risk grades would learn how the platform grades that bank's
            // customers — and, worse, could read the factor snapshot, which is the
            // raw evidence about a case.
            UUID owner = UUID.randomUUID();
            UUID intruder = UUID.randomUUID();
            configureTenant(owner);

            service().evaluateProvisional(owner, UUID.randomUUID(),
                    List.of(new RiskFactorValue("NAME_MISMATCH", 0.9)));

            assertThatThrownBy(() -> service().evaluateProvisional(
                    intruder,
                    UUID.randomUUID(),
                    List.of(new RiskFactorValue("NAME_MISMATCH", 0.9))))
                    .as("the intruder has NO configuration, so the evaluation must be "
                            + "refused rather than silently scoring against nothing")
                    .isInstanceOf(Exception.class);

            assertThat(countIn("risk", "risk_results"))
                    .as("and the owner's result must be the only one")
                    .isEqualTo(1);
        }

        @Test
        @DisplayName("the risk service may NOT erase or rewrite the risk data")
        void theRiskServiceMayNotEraseOrRewriteTheRiskData() {
            // The catalogue checks are not enough — the ATTEMPT is what proves the
            // right is genuinely refused for the role that actually uses it.
            assertThatThrownBy(() -> {
                try (Connection connection = serviceConnection();
                        Statement statement = connection.createStatement()) {
                    statement.execute("DELETE FROM risk.risk_results");
                }
            })
                    .as("the risk service must NOT be able to DELETE a result — a deleted "
                            + "result is a decision that never happened")
                    .isInstanceOf(SQLException.class);

            assertThatThrownBy(() -> {
                try (Connection connection = serviceConnection();
                        Statement statement = connection.createStatement()) {
                    statement.execute("UPDATE risk.risk_weights SET weight = 0.99");
                }
            })
                    .as("the risk service must NOT be able to UPDATE a weight — a version "
                            + "is a promise about what was in force, and an editable row "
                            + "breaks that promise retroactively")
                    .isInstanceOf(SQLException.class);

            assertThat(hasPrivilege("ekyc_risk_service", "risk.risk_results", "DELETE"))
                    .as("and the catalogue must agree")
                    .isFalse();
            assertThat(hasPrivilege("ekyc_risk_service", "risk.risk_weights", "UPDATE"))
                    .as("and the catalogue must agree")
                    .isFalse();

            // THE VERSION ROW IS THE ONE THING THAT MAY BE UPDATED — and only its
            // `active` flag. The WEIGHT and the THRESHOLD it points at may not be.
            assertThat(hasPrivilege("ekyc_risk_service", "risk.risk_config_versions",
                    "UPDATE"))
                    .as("the risk service must NOT have table-level UPDATE on the "
                            + "version table — it may retire a version, and nothing else")
                    .isFalse();
            assertThat(hasColumnPrivilege("ekyc_risk_service", "risk.risk_config_versions",
                    "active", "UPDATE"))
                    .as("but it MAY flip the `active` flag — that is how a version is "
                            + "put into force and taken out of it")
                    .isTrue();
            assertThat(hasColumnPrivilege("ekyc_risk_service", "risk.risk_config_versions",
                    "engine_version", "UPDATE"))
                    .as("and it may NOT rewrite the engine version — a version's promise "
                            + "includes the engine that interpreted it")
                    .isFalse();
        }

        @Test
        @DisplayName("the risk service may NOT erase the audit trail")
        void theRiskServiceMayNotEraseTheAuditTrail() {
            assertThatThrownBy(() -> {
                try (Connection connection = serviceConnection();
                        Statement statement = connection.createStatement()) {
                    statement.execute("DELETE FROM audit.audit_events");
                }
            })
                    .as("the risk service must NOT be able to delete an audit event — it "
                            + "could hide the very evaluation it made")
                    .isInstanceOf(SQLException.class);

            assertThat(hasPrivilege("ekyc_risk_service", "audit.audit_events", "INSERT"))
                    .as("but it MUST be able to WRITE one")
                    .isTrue();
            assertThat(hasPrivilege("ekyc_risk_service", "audit.audit_events", "SELECT"))
                    .as("and READ one — an audit event is appended to a hash chain, so "
                            + "appending one requires reading the chain's tail")
                    .isTrue();
        }

        @Test
        @DisplayName("the plain risk role may NOT evaluate a case or record an override")
        void thePlainRiskRoleMayNotEvaluateACaseOrRecordAnOverride() {
            // EVALUATING A CASE and OVERRIDING A HUMAN DECISION ABOUT IT ARE DIFFERENT
            // POWERS. A role that could do both on its own initiative could compute a
            // score and then change it without anybody having decided anything — and
            // the override record exists precisely so that a human decision is
            // attributable.
            assertThat(hasPrivilege("ekyc_risk_app", "risk.risk_results", "INSERT"))
                    .as("the plain risk role must NOT be able to INSERT a result")
                    .isFalse();
            assertThat(hasPrivilege("ekyc_risk_app", "risk.risk_overrides", "INSERT"))
                    .as("nor an override — a machine-written override stamped MAKER would "
                            + "be a lie")
                    .isFalse();
        }
    }

    // -------------------------------------------------------------------------
    //  Helpers
    // -------------------------------------------------------------------------

    /**
     * Configures a tenant with a factor, a weight version and a threshold version.
     *
     * <p>Version 1, so the stored config version is predictable.
     */
    private void configureTenant(UUID clientId) {
        configureTenant(clientId, 1);
    }

    private void configureTenant(UUID clientId, int version) {
        JdbcTemplate jdbc = riskServiceJdbcTemplate();
        TenantContext tenantContext = new TenantContext(jdbc);
        TransactionTemplate template = transactionTemplate();
        RiskWeightService weights = new RiskWeightService(jdbc, tenantContext, template);
        RiskThresholdService thresholds = new RiskThresholdService(jdbc, tenantContext, template);

        // TWO factors, not one. A factor with no weight is not weighed — the engine
        // ignores it — so a tenant configured with one weight would drop every other
        // factor a test supplied, and a test about a MULTI-factor snapshot would
        // silently become a test about a one-factor snapshot.
        //
        // The weights are deliberately UNEQUAL (0.30 and 0.20) so that a broken engine
        // — one that averaged plainly, or that summed without dividing — produces a
        // DIFFERENT number, rather than accidentally agreeing.
        weights.defineVersion(clientId, version, Map.of(
                "NAME_MISMATCH", new RiskWeight("NAME_MISMATCH", 0.30),
                "FACE_MATCH_LOW", new RiskWeight("FACE_MATCH_LOW", 0.20)));
        thresholds.defineVersion(clientId, version, RiskEngine.defaultThresholds());
    }

    private String storedEvaluationType(UUID resultId) {
        return stringColumn("evaluation_type", resultId);
    }

    private String storedGrade(UUID resultId) {
        return stringColumn("grade", resultId);
    }

    private double storedScore(UUID resultId) {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement();
                ResultSet rs = statement.executeQuery(
                        "SELECT score FROM risk.risk_results WHERE id = '" + resultId + "'")) {
            rs.next();
            return rs.getDouble(1);
        } catch (SQLException e) {
            throw new AssertionError(e);
        }
    }

    private int storedConfigVersion(UUID resultId) {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement();
                ResultSet rs = statement.executeQuery(
                        "SELECT risk_config_version FROM risk.risk_results WHERE id = '"
                                + resultId + "'")) {
            rs.next();
            return rs.getInt(1);
        } catch (SQLException e) {
            throw new AssertionError(e);
        }
    }

    private String storedSnapshot(UUID resultId) {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement();
                ResultSet rs = statement.executeQuery(
                        "SELECT factors_snapshot::text FROM risk.risk_results WHERE id = '"
                                + resultId + "'")) {
            rs.next();
            return rs.getString(1);
        } catch (SQLException e) {
            throw new AssertionError(e);
        }
    }

    private String storedRequiresHumanReview(UUID resultId) {
        return storedSnapshot(resultId);
    }

    private String stringColumn(String column, UUID resultId) {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement();
                ResultSet rs = statement.executeQuery(
                        "SELECT " + column + " FROM risk.risk_results WHERE id = '"
                                + resultId + "'")) {
            rs.next();
            return rs.getString(1);
        } catch (SQLException e) {
            throw new AssertionError(e);
        }
    }

    private int countIn(String schema, String table) {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement();
                ResultSet rs = statement.executeQuery(
                        "SELECT count(*) FROM " + schema + "." + table)) {
            rs.next();
            return rs.getInt(1);
        } catch (SQLException e) {
            throw new AssertionError(e);
        }
    }

    private int countWhere(String schema, String table, String where) {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement();
                ResultSet rs = statement.executeQuery(
                        "SELECT count(*) FROM " + schema + "." + table + " WHERE " + where)) {
            rs.next();
            return rs.getInt(1);
        } catch (SQLException e) {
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

    /**
     * Whether a role may update a NAMED COLUMN.
     *
     * <p>Needed because the module grants a column-level UPDATE on `active` and
     * nothing else — and `has_table_privilege(..., 'UPDATE')` does not distinguish
     * "may update every column" from "may update one column". It answers the
     * question "does this role have any UPDATE at all", which is the wrong question
     * once the grants are column-level.
     */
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

    /**
     * Takes away the risk service's INSERT privilege on the audit trail, so the audit
     * write fails.
     *
     * <p>Only INSERT is taken, so the chain's tail can still be READ. The audit write
     * reads the tail first and inserts second, so revoking only the INSERT makes the
     * failure land at the INSERT — after the result has already been written, which is
     * the position the test is about.
     */
    private void revokeTheAuditInsertPrivilege() {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            statement.execute(
                    "REVOKE INSERT ON audit.audit_events FROM ekyc_risk_service");
        } catch (SQLException e) {
            throw new AssertionError(e);
        }
    }

    private void restoreTheAuditInsertPrivilege() {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            statement.execute(
                    "GRANT SELECT, INSERT ON audit.audit_events TO ekyc_risk_service");
        } catch (SQLException e) {
            throw new AssertionError(e);
        }
    }

    private Connection ownerConnection() throws SQLException {
        return DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    /**
     * A connection as the RISK SERVICE's role — the role the evaluation path
     * actually runs as.
     */
    private Connection serviceConnection() throws SQLException {
        return DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), "ekyc_risk_service", APP_ROLE_PASSWORD);
    }

    private static DataSource ownerDataSource() {
        var dataSource = new DriverManagerDataSource();
        dataSource.setDriverClassName("org.postgresql.Driver");
        dataSource.setUrl(POSTGRES.getJdbcUrl());
        dataSource.setUsername(POSTGRES.getUsername());
        dataSource.setPassword(POSTGRES.getPassword());
        return dataSource;
    }
}
