package com.ekyc.worker.ocr;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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
 * Proves task 8.12: the OCR value is preserved, a critical correction flags the case
 * HIGH RISK, and every correction is audited.
 *
 * <p><strong>WHY THIS SUITE EXISTS, AND WHY IT IS ABOUT ATOMICITY RATHER THAN ABOUT A
 * ROW.</strong> The obvious test — "correct a field, find a corrected value" — would pass
 * even if the correction and its audit event were written in SEPARATE transactions, or on
 * separate connections, or in the wrong order. Every one of those designs looks correct in
 * a demo and is wrong in production, because the failure they permit is the quiet one: a
 * crash between the two writes leaves a changed critical identity field with no record of
 * who changed it, and nothing reports it.
 *
 * <p>So the test that matters here is the one that makes the AUDIT WRITE FAIL and then
 * asserts that THE CORRECTION WENT AWAY WITH IT. That is the assertion that can only pass
 * if the two writes shared one transaction.
 *
 * <p><strong>WHY THE FAILURE IS FORCED BY DROPPING THE AUDIT TABLE.</strong> The
 * correction's audit write is a single {@code INSERT INTO audit.audit_events}. Dropping
 * that table makes the statement fail with "relation does not exist" — a failure that
 * happens AFTER the correction has already run, which is exactly the position the real
 * failure would occur in.
 *
 * <p><strong>AND WHY THE OCR VALUE'S IMMUTABILITY IS TESTED AGAINST THE DATABASE, NOT
 * AGAINST THE SERVICE.</strong> The service's SQL never mentions {@code ocr_value}, so a
 * test that only exercised the service would pass even if the trigger were gone. The
 * trigger is the real control, and it has to be shown refusing a direct {@code UPDATE}.
 */
@Testcontainers
class OcrCorrectionServiceIT {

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
     * The correction service's DataSource.
     *
     * <p>ONE instance, shared by the template, the transaction manager and the audit
     * writer — the same rule the production wiring follows. Spring keys the thread-bound
     * connection by the DataSource INSTANCE, so two instances would mean two connections,
     * and the correction and its audit event would commit on their own.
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

    private static JdbcTemplate ocrServiceJdbcTemplate() {
        return new JdbcTemplate(ocrServiceDataSource());
    }

    private static TransactionTemplate transactionTemplate() {
        return new TransactionTemplate(new DataSourceTransactionManager(ocrServiceDataSource()));
    }

    private static OcrCorrectionService service() {
        JdbcTemplate jdbc = ocrServiceJdbcTemplate();
        return new OcrCorrectionService(
                jdbc,
                new TenantContext(jdbc),
                new AuditService(jdbc, new AuditHashChain(new ObjectMapper())),
                transactionTemplate());
    }

    @BeforeAll
    static void applyMigrations() {
        // THE AUDIT SCHEMA FIRST, THEN THE OCR SCHEMA.
        //
        // The worker's own Flyway instances run in the order of
        // SchemaDataSourceProperties.WORKER_SCHEMAS, and "ocr" comes BEFORE
        // "audit". But the ocr schema's migrations do not depend on the audit
        // schema's — the grant on audit.audit_events lives in the AUDIT schema's
        // own migration (audit/V4), because a GRANT on a table that does not
        // exist yet fails.
        //
        // So this order works: the audit schema is complete before the ocr
        // schema's migration runs, and nothing in the ocr schema depends on
        // the audit schema being there. The reverse order would also work, but
        // this one matches the deployment order more closely and keeps the
        // audit table's lifecycle (it is dropped and recreated by one of the
        // tests) inside one migration run.
        Flyway.configure()
                .dataSource(ownerDataSource())
                .locations("classpath:db/migration/audit")
                .schemas("audit")
                .defaultSchema("audit")
                .createSchemas(false)
                .load()
                .migrate();

        // The OCR schema's DDL is the WORKER's — these are the production
        // migrations, applied as the owner because the application roles have no
        // DDL rights.
        Flyway.configure()
                .dataSource(ownerDataSource())
                .locations("classpath:db/migration/ocr")
                .schemas("ocr")
                .defaultSchema("ocr")
                .createSchemas(false)
                .load()
                .migrate();
    }

    @BeforeEach
    void clearTheTables() {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            statement.execute("TRUNCATE ocr.ocr_risk_flags");
            statement.execute("TRUNCATE ocr.ocr_results");
            statement.execute("TRUNCATE audit.audit_events");
        } catch (SQLException e) {
            throw new AssertionError(e);
        }
    }

    // -------------------------------------------------------------------------
    //  The dual field
    // -------------------------------------------------------------------------

    @Nested
    @DisplayName("the dual field")
    class TheDualField {

        @Test
        @DisplayName("a correction PRESERVES the OCR value")
        void aCorrectionPreservesTheOcrValue() {
            UUID clientId = UUID.randomUUID();
            UUID sessionId = UUID.randomUUID();
            UUID resultId = recordOneReading(clientId, sessionId, "full_name", "Rahim Uddin");

            service().correct(
                    clientId, resultId, "Rahim Uddin Khan", UUID.randomUUID(),
                    OcrCorrectionService.ACTOR_TYPE_USER);

            OcrCorrectionService.Reading reading =
                    service().findReading(clientId, resultId);

            assertThat(reading.ocrValue())
                    .as("the OCR value must be EXACTLY what the engine read — the whole "
                            + "point of the dual field is that a bank auditor can see what "
                            + "the document actually said")
                    .isEqualTo("Rahim Uddin");
            assertThat(reading.correctedValue())
                    .as("the correction must be recorded in its own field")
                    .isEqualTo("Rahim Uddin Khan");
        }

        @Test
        @DisplayName("the DATABASE refuses to overwrite the OCR value")
        void theDatabaseRefusesToOverwriteTheOcrValue() {
            // THE TRIGGER IS THE REAL CONTROL.
            //
            // The service's SQL never mentions ocr_value, so a test that only
            // exercised the service would pass even with the trigger removed. The
            // trigger is what stops a direct UPDATE — from another service, from a
            // migration, from a hand-written statement in psql.
            UUID clientId = UUID.randomUUID();
            UUID resultId = recordOneReading(clientId, UUID.randomUUID(), "full_name", "Rahim");

            assertThatThrownBy(() -> {
                try (Connection connection = ownerConnection();
                        Statement statement = connection.createStatement()) {
                    statement.execute(
                            "UPDATE ocr.ocr_results SET ocr_value = 'Someone Else' "
                                    + "WHERE id = '" + resultId + "'");
                }
            })
                    .as("the trigger MUST refuse to change ocr_value — a correction is "
                            + "written to corrected_value, and the evidence that the "
                            + "document said what it said must survive every writer")
                    .isInstanceOf(SQLException.class);

            OcrCorrectionService.Reading reading =
                    service().findReading(clientId, resultId);
            assertThat(reading.ocrValue())
                    .as("the OCR value must be unchanged after the refused update")
                    .isEqualTo("Rahim");
        }

        @Test
        @DisplayName("a correction to NOTHING is refused")
        void aCorrectionToNothingIsRefused() {
            // The trigger refuses to CLEAR corrected_value, because an un-correction is
            // not an operation the platform offers: the audit trail must show that a
            // correction happened, and a correction that can be undone is a correction
            // that can be hidden.
            //
            // THE CORRECTION HAS TO HAVE BEEN MADE FIRST. The trigger's guard is
            //
            //   IF NEW.corrected_value IS DISTINCT FROM OLD.corrected_value
            //
            // so it refuses a change, not a statement. Clearing a value that is
            // already NULL is not a change, and the database is right to allow it.
            // A test that tried to clear an UNCORRECTED row would be asserting that
            // the trigger rejects a no-op — which is not what the trigger does, and
            // not what it is for.
            UUID clientId = UUID.randomUUID();
            UUID resultId = recordOneReading(clientId, UUID.randomUUID(), "full_name", "Rahim");

            service().correct(clientId, resultId, "Karim", UUID.randomUUID(),
                    OcrCorrectionService.ACTOR_TYPE_USER);

            assertThat(correctedValueOf(resultId))
                    .as("the correction must be in place before the un-correction is "
                            + "attempted — otherwise the test would be asserting that the "
                            + "trigger rejects a no-op")
                    .isEqualTo("Karim");

            assertThatThrownBy(() -> {
                try (Connection connection = ownerConnection();
                        Statement statement = connection.createStatement()) {
                    statement.execute(
                            "UPDATE ocr.ocr_results SET corrected_value = NULL "
                                    + "WHERE id = '" + resultId + "'");
                }
            })
                    .as("the trigger MUST refuse to clear corrected_value")
                    .isInstanceOf(SQLException.class);

            assertThat(correctedValueOf(resultId))
                    .as("the correction must SURVIVE the refused un-correction")
                    .isEqualTo("Karim");
        }
    }

    // -------------------------------------------------------------------------
    //  The HIGH RISK flag
    // -------------------------------------------------------------------------

    @Nested
    @DisplayName("the HIGH RISK flag")
    class TheHighRiskFlag {

        @Test
        @DisplayName("a correction to a CRITICAL field flags the case HIGH RISK")
        void aCorrectionToACriticalFieldFlagsTheCaseHighRisk() {
            UUID clientId = UUID.randomUUID();
            UUID sessionId = UUID.randomUUID();
            UUID resultId = recordOneReading(clientId, sessionId, "full_name", "Rahim Uddin");

            OcrCorrectionService.CorrectionOutcome outcome = service().correct(
                    clientId, resultId, "Karim Uddin", UUID.randomUUID(),
                    OcrCorrectionService.ACTOR_TYPE_USER);

            assertThat(outcome.criticality())
                    .as("the name is a CRITICAL field — the requirement names it")
                    .isEqualTo(OcrCriticality.CRITICAL);
            assertThat(outcome.riskFlagId())
                    .as("a critical correction MUST raise a HIGH RISK flag")
                    .isNotNull();

            assertThat(service().isHighRisk(clientId, sessionId))
                    .as("the case must be flagged HIGH RISK — this is scenario #15")
                    .isTrue();

            List<OcrCorrectionService.RiskFlag> flags =
                    service().findRiskFlags(clientId, sessionId);
            assertThat(flags).hasSize(1);
            assertThat(flags.get(0).fieldName()).isEqualTo("full_name");
            assertThat(flags.get(0).fromValue())
                    .as("the flag must record what the engine read")
                    .isEqualTo("Rahim Uddin");
            assertThat(flags.get(0).toValue())
                    .as("the flag must record what the customer claimed instead")
                    .isEqualTo("Karim Uddin");
        }

        @Test
        @DisplayName("a correction to a NON-CRITICAL field does NOT flag the case")
        void aCorrectionToANonCriticalFieldDoesNotFlagTheCase() {
            // The other half of the rule, and the one that is easy to get wrong in the
            // other direction: flagging every correction would make the flag
            // meaningless, and a review queue where everything is HIGH RISK is a
            // review queue where nothing is.
            UUID clientId = UUID.randomUUID();
            UUID sessionId = UUID.randomUUID();
            UUID resultId = recordOneReading(clientId, sessionId, "address", "Dhaka");

            OcrCorrectionService.CorrectionOutcome outcome = service().correct(
                    clientId, resultId, "Chattogram", UUID.randomUUID(),
                    OcrCorrectionService.ACTOR_TYPE_USER);

            assertThat(outcome.criticality()).isEqualTo(OcrCriticality.NON_CRITICAL);
            assertThat(outcome.riskFlagId())
                    .as("an address correction must NOT raise a HIGH RISK flag")
                    .isNull();
            assertThat(service().isHighRisk(clientId, sessionId))
                    .as("the case must not be flagged HIGH RISK")
                    .isFalse();
            assertThat(service().findRiskFlags(clientId, sessionId)).isEmpty();
        }

        @Test
        @DisplayName("EVERY one of the four critical fields flags the case")
        void everyOneOfTheFourCriticalFieldsFlagsTheCase() {
            // The requirement names four fields. Naming three of them would leave a
            // gap, and the gap would be silent — a correction to the unnamed field
            // would be recorded and would not flag anything.
            for (String field : List.of(
                    "full_name", "date_of_birth", "document_number", "nationality")) {
                UUID clientId = UUID.randomUUID();
                UUID sessionId = UUID.randomUUID();
                UUID resultId =
                        recordOneReading(clientId, sessionId, field, "original");

                OcrCorrectionService.CorrectionOutcome outcome = service().correct(
                        clientId, resultId, "corrected", UUID.randomUUID(),
                        OcrCorrectionService.ACTOR_TYPE_USER);

                assertThat(outcome.riskFlagId())
                        .as("a correction to the CRITICAL field '%s' MUST flag the case",
                                field)
                        .isNotNull();
                assertThat(service().isHighRisk(clientId, sessionId)).isTrue();
            }
        }

        @Test
        @DisplayName("the flag is APPEND-ONLY — the service role cannot delete it")
        void theFlagIsAppendOnly() {
            // A flag that can be removed is a case that can be waved through.
            //
            // The check that matters is BEHAVIOURAL: the correction service's own
            // role actually attempts the DELETE and the database refuses it. A
            // catalogue check alone would pass even if the grant were in place but
            // shadowed by something else — the attempt is what proves the table is
            // append-only for the role that actually uses it.
            //
            // (The schema's OWNER can of course delete: it created the table. That
            // is not the guarantee being made here — the guarantee is about the
            // role the correction path runs as.)
            assertThatThrownBy(() -> {
                try (Connection connection = serviceConnection();
                        Statement statement = connection.createStatement()) {
                    statement.execute("DELETE FROM ocr.ocr_risk_flags");
                }
            })
                    .as("the correction service's role must NOT be able to delete a "
                            + "HIGH RISK flag — a flag that can be removed is a case "
                            + "that can be waved through")
                    .isInstanceOf(SQLException.class);

            assertThatThrownBy(() -> {
                try (Connection connection = serviceConnection();
                        Statement statement = connection.createStatement()) {
                    statement.execute(
                            "UPDATE ocr.ocr_risk_flags SET field_name = 'x'");
                }
            })
                    .as("the correction service's role must NOT be able to rewrite a "
                            + "HIGH RISK flag")
                    .isInstanceOf(SQLException.class);

            // And the catalogue agrees.
            assertThat(hasPrivilege(
                    "ekyc_ocr_service", "ocr.ocr_risk_flags", "DELETE"))
                    .as("the correction service must NOT have DELETE on "
                            + "ocr.ocr_risk_flags")
                    .isFalse();
            assertThat(hasPrivilege(
                    "ekyc_ocr_service", "ocr.ocr_risk_flags", "UPDATE"))
                    .as("the correction service must NOT have UPDATE on "
                            + "ocr.ocr_risk_flags")
                    .isFalse();
        }
    }

    // -------------------------------------------------------------------------
    //  The audit
    // -------------------------------------------------------------------------

    @Nested
    @DisplayName("the audit")
    class TheAudit {

        @Test
        @DisplayName("a correction is AUDITED — who, when, from what, to what")
        void aCorrectionIsAudited() {
            UUID clientId = UUID.randomUUID();
            UUID resultId = recordOneReading(clientId, UUID.randomUUID(), "full_name", "Rahim");
            UUID corrector = UUID.randomUUID();

            service().correct(
                    clientId, resultId, "Karim", corrector,
                    OcrCorrectionService.ACTOR_TYPE_USER);

            assertThat(countIn("audit", "audit_events"))
                    .as("the correction MUST be audited — 'every correction is AUDITED'")
                    .isEqualTo(1);

            String payload = payloadOfLatestAuditEvent();
            assertThat(payload)
                    .as("the audit event must record the field that was corrected")
                    .contains("full_name");
            assertThat(payload)
                    .as("the audit event must record what the engine read")
                    .contains("Rahim");
            assertThat(payload)
                    .as("the audit event must record what the customer claimed")
                    .contains("Karim");
            assertThat(payload)
                    .as("the audit event must record that the case was flagged")
                    .contains("CRITICAL");

            assertThat(actorIdOfLatestAuditEvent())
                    .as("the audit event must record WHO corrected")
                    .isEqualTo(corrector.toString());
            assertThat(actorTypeOfLatestAuditEvent())
                    .as("a correction is something a PERSON did — 'SYSTEM' would send a "
                            + "compliance reviewer looking at a machine")
                    .isEqualTo("USER");
        }

        @Test
        @DisplayName("a FAILED audit write rolls the CORRECTION back with it")
        void aFailedAuditWriteRollsTheCorrectionBack() {
            // THE ATOMICITY — the assertion this whole task exists for.
            //
            // Make the audit INSERT fail AFTER the correction has already run — the
            // exact position a real failure would occur in. If the correction and the
            // audit event did not share one transaction, the correction would commit
            // and the audit event would fail, leaving a changed critical identity
            // field with NO record of who changed it.
            //
            // The failure is produced by REVOKING the role's INSERT privilege, not by
            // dropping the table. Dropping the table is worse in every way: it
            // leaves the schema in a state Flyway believes is already migrated, so
            // the table is never restored and every SUBSEQUENT test fails with
            // "relation audit.audit_events does not exist" for a reason that has
            // nothing to do with what those tests are testing. A revocation is
            // undone in a finally block, so the schema is exactly as it was.
            UUID clientId = UUID.randomUUID();
            UUID sessionId = UUID.randomUUID();
            UUID resultId = recordOneReading(clientId, sessionId, "full_name", "Rahim");

            revokeTheAuditInsertPrivilege();
            try {
                assertThatThrownBy(() -> service().correct(
                        clientId, resultId, "Karim", UUID.randomUUID(),
                        OcrCorrectionService.ACTOR_TYPE_USER))
                        .as("the audit write MUST fail — if it did not, this test would be "
                                + "proving nothing")
                        .isInstanceOf(Exception.class);
            } finally {
                restoreTheAuditInsertPrivilege();
            }

            assertThat(countIn("ocr", "ocr_results"))
                    .as("the reading must still exist — the correction was rolled back, "
                            + "not the reading")
                    .isEqualTo(1);

            assertThat(correctedValueOf(resultId))
                    .as("the CORRECTION MUST BE GONE — the correction and its audit event "
                            + "must share one transaction, or a failure in the audit write "
                            + "would leave a changed critical field with no record of who "
                            + "changed it. That is the exact failure scenario #15 exists to "
                            + "prevent")
                    .isNull();

            assertThat(countIn("ocr", "ocr_risk_flags"))
                    .as("the RISK FLAG MUST BE GONE TOO — the flag, the correction and the "
                            + "audit event are one transaction, and a flag that survived a "
                            + "rolled-back correction would flag a case that was never "
                            + "corrected")
                    .isZero();

            assertThat(countIn("audit", "audit_events"))
                    .as("no audit event was written — the write failed, so there is "
                            + "nothing to record")
                    .isZero();
        }
    }

    // -------------------------------------------------------------------------
    //  The tenant boundary
    // -------------------------------------------------------------------------

    @Nested
    @DisplayName("the tenant boundary")
    class TheTenantBoundary {

        @Test
        @DisplayName("one tenant cannot correct another tenant's reading")
        void oneTenantCannotCorrectAnotherTenantsReading() {
            UUID owner = UUID.randomUUID();
            UUID intruder = UUID.randomUUID();
            UUID resultId = recordOneReading(owner, UUID.randomUUID(), "full_name", "Rahim");

            assertThatThrownBy(() -> service().correct(
                    intruder, resultId, "Karim", UUID.randomUUID(),
                    OcrCorrectionService.ACTOR_TYPE_USER))
                    .as("the RLS policy must refuse the correction — a tenant that could "
                            + "correct another tenant's critical field could change what a "
                            + "bank believes about a customer")
                    .isInstanceOf(Exception.class);

            assertThat(correctedValueOf(resultId))
                    .as("the reading must be untouched")
                    .isNull();
        }

        @Test
        @DisplayName("the reading role cannot correct — only the correction service can")
        void theReadingRoleCannotCorrectOnlyTheCorrectionServiceCan() {
            // Recording a reading and recording a CORRECTION are different powers. A
            // role that could do both could write a reading that looks like it came
            // from the engine and then correct it — producing a "the customer changed
            // their name" flag against a document the customer never saw.
            assertThat(hasPrivilege("ekyc_ocr_app", "ocr.ocr_results", "UPDATE"))
                    .as("the role that records readings must NOT be able to correct them")
                    .isFalse();
            assertThat(hasPrivilege("ekyc_ocr_service", "ocr.ocr_results", "UPDATE"))
                    .as("the correction service MUST be able to correct")
                    .isTrue();
            assertThat(hasPrivilege("ekyc_ocr_app", "ocr.ocr_results", "DELETE"))
                    .as("neither role may DELETE a reading — a deleted reading is evidence "
                            + "that no longer exists")
                    .isFalse();
            assertThat(hasPrivilege("ekyc_ocr_service", "ocr.ocr_results", "DELETE"))
                    .as("neither role may DELETE a reading — a deleted reading is evidence "
                            + "that no longer exists")
                    .isFalse();
        }

        @Test
        @DisplayName("the reading role cannot flag a case")
        void theReadingRoleCannotFlagACase() {
            assertThat(hasPrivilege("ekyc_ocr_app", "ocr.ocr_risk_flags", "INSERT"))
                    .as("recording a reading is not flagging a case — a role that could do "
                            + "both could raise a HIGH RISK flag on its own initiative")
                    .isFalse();
            assertThat(hasPrivilege("ekyc_ocr_app", "ocr.ocr_risk_flags", "SELECT"))
                    .isFalse();
        }

        @Test
        @DisplayName("the correction service may not erase the audit trail")
        void theCorrectionServiceMayNotEraseTheAuditTrail() {
            assertThat(hasPrivilege("ekyc_ocr_service", "audit.audit_events", "INSERT"))
                    .as("the correction service MUST be able to write the audit event")
                    .isTrue();
            assertThat(hasPrivilege("ekyc_ocr_service", "audit.audit_events", "DELETE"))
                    .as("the audit trail is append-only — the role that writes audit rows "
                            + "must not be able to erase them")
                    .isFalse();
            assertThat(hasPrivilege("ekyc_ocr_service", "audit.audit_events", "UPDATE"))
                    .as("the audit trail is append-only — a row that can be rewritten "
                            + "after the fact defeats the hash chain")
                    .isFalse();
            assertThat(hasPrivilege("ekyc_ocr_service", "audit.audit_events", "SELECT"))
                    .as("the correction service MUST be able to read the chain's tail — "
                            + "an audit event is appended to a hash chain, so appending "
                            + "one requires reading the previous event's hash. Without "
                            + "this the audit write fails outright and every correction "
                            + "goes unaudited")
                    .isTrue();
        }
    }

    // -------------------------------------------------------------------------
    //  Helpers
    // -------------------------------------------------------------------------

    /**
     * Records one reading and returns its id.
     */
    private UUID recordOneReading(
            UUID clientId, UUID sessionId, String fieldName, String value) {
        OcrResult result = new OcrResult(List.of(new OcrField(fieldName, value, 0.92)));
        return service().recordReadings(clientId, sessionId, UUID.randomUUID(), result).get(0);
    }

    /**
     * The {@code corrected_value} of a reading, as the OWNER.
     */
    private String correctedValueOf(UUID resultId) {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement();
                ResultSet rs = statement.executeQuery(
                        "SELECT corrected_value FROM ocr.ocr_results WHERE id = '"
                                + resultId + "'")) {
            if (!rs.next()) {
                return null;
            }
            return rs.getString(1);
        } catch (SQLException e) {
            throw new AssertionError(e);
        }
    }

    /**
     * The payload of the most recent audit event, as the OWNER.
     */
    private String payloadOfLatestAuditEvent() {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement();
                ResultSet rs = statement.executeQuery(
                        "SELECT payload::text FROM audit.audit_events "
                                + "ORDER BY recorded_at DESC, sequence_number DESC LIMIT 1")) {
            if (!rs.next()) {
                return "";
            }
            return rs.getString(1);
        } catch (SQLException e) {
            throw new AssertionError(e);
        }
    }

    /**
     * The actor id of the most recent audit event, as the OWNER.
     */
    private String actorIdOfLatestAuditEvent() {
        return auditColumnOfLatestEvent("actor_id");
    }

    /**
     * The actor type of the most recent audit event, as the OWNER.
     */
    private String actorTypeOfLatestAuditEvent() {
        return auditColumnOfLatestEvent("actor_type");
    }

    private String auditColumnOfLatestEvent(String column) {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement();
                ResultSet rs = statement.executeQuery(
                        "SELECT " + column + " FROM audit.audit_events "
                                + "ORDER BY recorded_at DESC, sequence_number DESC LIMIT 1")) {
            if (!rs.next()) {
                return null;
            }
            return rs.getString(1);
        } catch (SQLException e) {
            throw new AssertionError(e);
        }
    }

    /**
     * Counts the rows in a table, as the OWNER.
     */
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

    /**
     * Whether a role holds a table privilege.
     */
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
     * Takes away the correction service's INSERT privilege on the audit trail, so
     * the audit write fails.
     *
     * <p>Only INSERT is taken, so the chain's tail can still be READ. That matters:
     * the audit write reads the tail first and inserts second, so revoking only
     * the INSERT makes the failure land at the INSERT — after the correction has
     * already run, which is the position the test is about. Revoking SELECT as
     * well would make the write fail earlier, at the read, which would not test the
     * same thing.
     */
    private void revokeTheAuditInsertPrivilege() {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            statement.execute(
                    "REVOKE INSERT ON audit.audit_events FROM ekyc_ocr_service");
        } catch (SQLException e) {
            throw new AssertionError(e);
        }
    }

    /**
     * Gives the INSERT privilege back, so the next test has a working audit path.
     */
    private void restoreTheAuditInsertPrivilege() {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            statement.execute(
                    "GRANT SELECT, INSERT ON audit.audit_events TO ekyc_ocr_service");
        } catch (SQLException e) {
            throw new AssertionError(e);
        }
    }

    private Connection ownerConnection() throws SQLException {
        return DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    /**
     * A connection as the CORRECTION SERVICE's role — the role the correction path
     * actually runs as.
     *
     * <p>Used by the privilege tests that assert a right is genuinely REFUSED: the
     * assertion is a statement that throws, so it has to be attempted by the role the
     * guarantee is about. A catalogue check alone would pass even if the grant were
     * shadowed by something else.
     */
    private Connection serviceConnection() throws SQLException {
        return DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), "ekyc_ocr_service", APP_ROLE_PASSWORD);
    }

    /**
     * The OWNER DataSource — the superuser, which has DDL rights.
     */
    private static DataSource ownerDataSource() {
        var dataSource = new DriverManagerDataSource();
        dataSource.setDriverClassName("org.postgresql.Driver");
        dataSource.setUrl(POSTGRES.getJdbcUrl());
        dataSource.setUsername(POSTGRES.getUsername());
        dataSource.setPassword(POSTGRES.getPassword());
        return dataSource;
    }
}
