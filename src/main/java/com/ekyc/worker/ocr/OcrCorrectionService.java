package com.ekyc.worker.ocr;

import com.ekyc.worker.audit.AuditEvent;
import com.ekyc.worker.audit.AuditEventWriter;
import com.ekyc.worker.common.TenantContext;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Records what the OCR engine read, and what the customer said it should be.
 *
 * <p><strong>WHAT THIS CLASS IS RESPONSIBLE FOR.</strong> The three behaviours
 * MASTER.md's task 8.12 names:
 *
 * <ol>
 *   <li><strong>Record the readings.</strong> What the engine read, per field, with
 *       its confidence and its criticality.</li>
 *   <li><strong>Record the corrections.</strong> What the customer claimed the
 *       document said instead — written to {@code corrected_value}, never to
 *       {@code ocr_value}.</li>
 *   <li><strong>Flag the case HIGH RISK</strong> when the corrected field is
 *       CRITICAL, and <strong>audit every correction</strong> — who, when, from
 *       what, to what.</li>
 * </ol>
 *
 * <p><strong>WHY THE OCR VALUE IS NEVER WRITTEN BY THIS CLASS.</strong> Because the
 * requirement is "a correction is not an overwrite" (scenario #15), and the class
 * that could break that rule is the one that performs corrections. So this class
 * writes {@code corrected_value} and has no code path that writes
 * {@code ocr_value} — the SQL below simply never mentions it.
 *
 * <p>That is the FIRST line of defence, and it is not the strongest one. A class
 * with no code path that can overwrite the value can still be bypassed by a
 * second one that can, or by a migration, or by one hand-written {@code UPDATE}
 * in psql. So the guarantee is also enforced by the DATABASE: the trigger in
 * {@code ocr/V1__create_ocr_results.sql} raises on ANY change to
 * {@code ocr_value}. This class relies on that trigger as the real control and
 * keeps itself out of the way of it.
 *
 * <p><strong>WHY THE CORRECTION AND ITS AUDIT EVENT COMMIT TOGETHER.</strong>
 * Because they must not be separable. If the correction committed and the audit
 * write then failed, the platform would hold a changed critical identity field
 * with no record of who changed it or what they changed it to — which is exactly
 * the state the requirement forbids ("every correction is AUDITED — who
 * corrected, when, from what, to what"). A gap there is not a missing log line;
 * it is an unauditable change to a critical field.
 *
 * <p>The other order is just as bad: if the audit event committed and the
 * correction then failed, the audit trail would claim a correction that never
 * happened — a phantom correction in a compliance record.
 *
 * <p>So the correction, the risk flag and the audit event are written in ONE
 * transaction, over ONE connection. See {@link #correct} for how the transaction
 * is opened.
 *
 * <p><strong>WHY A CRITICAL CORRECTION IS A FLAG AND NOT A SCORE.</strong> Because
 * the requirement says "flags the case as HIGH RISK automatically", and because a
 * score would be a judgement the platform makes about how SUSPICIOUS the
 * correction is — a judgement that belongs to the bank's risk model, not to the
 * OCR module. The OCR module knows two things: the field is critical, and the
 * customer changed it. The risk module knows whether that combination should be
 * HIGH RISK, LOW RISK or something in between. This class raises the flag with
 * the facts attached and lets the risk module decide what the flag means.
 *
 * <p>What this class does NOT do is decide that the customer is a fraud. A
 * correction to a critical field is overwhelmingly innocent — the OCR misread a
 * name, or the document is damaged. It is flagged because it needs a human
 * either way, and because the cost of a missed fraud is much higher than the
 * cost of a review.
 *
 * <p><strong>WHY THE CRITICALITY IS DECIDED HERE AND NOT BY THE CALLER.</strong>
 * Because a caller that passed the criticality in could pass the wrong one, and
 * the consequence of getting it wrong is a silent failure: the correction is
 * recorded, the customer is not told, and the case is not flagged. The
 * criticality is a property of the field NAME, it is decided by
 * {@link OcrCriticality}, and this class decides it. The caller cannot get it
 * wrong because the caller does not supply it.
 *
 * <p><strong>WHY THE SERVICE ROLE MAY NOT INSERT READINGS.</strong> Because
 * recording a reading and recording a CORRECTION are different powers. A role
 * that can do both could write a reading that looks like it came from the
 * engine and then correct it, producing a "the customer changed their name"
 * flag against a document the customer never saw. The database enforces this:
 * the readings go in through the {@code ekyc_ocr_app} role, and the corrections
 * through the {@code ekyc_ocr_service} role.
 */
public class OcrCorrectionService {

    /**
     * The event type written to the audit trail when a reading is recorded.
     *
     * <p>Recorded, because the requirement says "every correction is AUDITED" —
     * and because a reading that cannot be traced to a document is not evidence
     * of anything. The correction's own event type is the one that matters, but
     * a trail that shows corrections with no readings before them is a trail
     * that cannot be reconstructed.
     */
    public static final String EVENT_OCR_READING_RECORDED = "ocr.reading.recorded";

    /**
     * The event type written to the audit trail when a correction is recorded.
     */
    public static final String EVENT_OCR_FIELD_CORRECTED = "ocr.field.corrected";

    /**
     * The actor type for a correction made by a customer.
     *
     * <p>{@code USER} rather than {@code SYSTEM}, because a correction is
     * something a person did. The audit trail's actor column is how a compliance
     * reviewer finds out WHO changed a critical field, and "SYSTEM" would send
     * them looking at a machine.
     */
    public static final String ACTOR_TYPE_USER = "USER";

    /**
     * The actor type for a correction made by a staff member or a service on a
     * customer's behalf.
     */
    public static final String ACTOR_TYPE_SERVICE = "SERVICE";

    /**
     * The template over the correction service's own pool — the one whose role
     * may UPDATE a reading and INSERT a risk flag.
     */
    private final JdbcTemplate jdbc;

    /**
     * The tenant-context helper, over the same pool.
     */
    private final TenantContext tenantContext;

    /**
     * The audit writer.
     *
     * <p>Over the SAME pool. This is what makes the correction and its audit
     * event commit together — see the class javadoc.
     */
    private final AuditEventWriter auditWriter;

    /**
     * The transaction template.
     *
     * <p>Over the SAME pool. See {@link #inTransaction(Supplier)}.
     */
    private final TransactionTemplate transactionTemplate;

    /**
     * Creates the service.
     *
     * @param jdbc               the correction service's {@link JdbcTemplate}
     * @param tenantContext      the tenant-context helper, over the same pool
     * @param auditWriter        the audit writer, over the same pool
     * @param transactionTemplate the transaction template, over the same pool
     */
    public OcrCorrectionService(
            JdbcTemplate jdbc,
            TenantContext tenantContext,
            AuditEventWriter auditWriter,
            TransactionTemplate transactionTemplate) {
        this.jdbc = Objects.requireNonNull(jdbc, "the template must not be null");
        this.tenantContext =
                Objects.requireNonNull(tenantContext, "the tenant context must not be null");
        this.auditWriter = Objects.requireNonNull(auditWriter, "the audit writer must not be null");
        this.transactionTemplate =
                Objects.requireNonNull(transactionTemplate, "the transaction template must not be null");
    }

    /**
     * Records what the engine read.
     *
     * <p><strong>WHY THE CRITICALITY IS DECIDED HERE.</strong> See the class
     * javadoc: a caller that supplied the criticality could supply the wrong
     * one, and the failure would be silent. The field name decides it.
     *
     * <p><strong>WHY NO AUDIT EVENT IS WRITTEN FOR EVERY READING.</strong> Because
     * a document has a handful of fields and an audit row per field would bury
     * the corrections in noise. The reading IS recorded, in the ocr schema, with
     * its confidence — that is the record. The audit event is written for the
     * CORRECTION, which is the event with a consequence.
     *
     * @param clientId   the tenant
     * @param sessionId  the KYC session, or {@code null}
     * @param documentId the document, or {@code null}
     * @param result     what the engine read
     * @return the ids of the rows written, in the order of the readings
     */
    public List<UUID> recordReadings(
            UUID clientId,
            UUID sessionId,
            UUID documentId,
            OcrResult result) {
        Objects.requireNonNull(result, "the result must not be null");

        return inTransaction(() -> {
            // THE TENANT CONTEXT MUST BE SET INSIDE THE TRANSACTION, AND THIS IS
            // WHY.
            //
            // The setting is transaction-local: `set_config('app.client_id', ?, true)`
            // lasts exactly until the transaction ends. So setting it OUTSIDE a
            // transaction applies it to the implicit single-statement transaction that
            // the set_config call itself opens — which ends the instant that call
            // returns. The setting is then discarded, and the connection goes back to
            // the pool clean.
            //
            // The INSERT that follows would then run with no tenant context, and
            // `ocr.ocr_results` has Row Level Security ENABLED and FORCED with a
            // policy over client_id. The statement is refused:
            //
            //   ERROR: new row violates row-level security policy for table "ocr_results"
            //
            // That is the policy working, not a bug in it. See TenantContext's javadoc
            // for the full reasoning, and AuditEventListener.store for the same
            // pattern in this codebase: open the transaction, THEN set the context as
            // the first statement.
            tenantContext.setClientId(clientId);

            List<UUID> ids = new ArrayList<>();
            for (OcrField field : result.fields()) {
                UUID id = UUID.randomUUID();
                jdbc.update(
                        "INSERT INTO ocr.ocr_results ("
                                + "id, client_id, session_id, document_id, field_name, "
                                + "ocr_value, confidence, criticality) "
                                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                        id,
                        clientId,
                        sessionId,
                        documentId,
                        field.fieldName(),
                        field.value(),
                        field.confidence(),
                        OcrCriticality.of(field.fieldName()).storedValue());
                ids.add(id);
            }
            return ids;
        });
    }

    /**
     * Records a customer's correction to a field.
     *
     * <p><strong>THE TRANSACTION IS OPENED HERE.</strong> Because the correction,
     * the risk flag and the audit event are three writes that must commit
     * together, and a caller that opened the transaction would have to know that
     * — and a caller that DIDN'T know that would get three separate commits,
     * which is the failure this class exists to prevent.
     *
     * <p>So the correction path is the transaction's outer boundary, and the
     * audit write joins it. The audit writer's own contract says it must not
     * open a transaction of its own — it joins the caller's — and here the
     * caller is this method.
     *
     * <p><strong>WHY THE ROLLBACK IS SAFE.</strong> Because the ocr schema's
     * trigger refuses to clear {@code corrected_value}, and refuses to change
     * {@code ocr_value}. So a failed correction leaves the reading exactly as it
     * was: uncorrected, with the OCR value it always had. There is no partial
     * state to clean up, because the only thing a correction writes is the
     * corrected value, and that write is all-or-nothing.
     *
     * @param clientId   the tenant
     * @param resultId   the reading being corrected
     * @param newValue   what the customer says the document says
     * @param correctedBy who is making the correction
     * @param actorType  {@link #ACTOR_TYPE_USER} or {@link #ACTOR_TYPE_SERVICE}
     * @return what happened — the outcome, the score, and the flag
     */
    public CorrectionOutcome correct(
            UUID clientId,
            UUID resultId,
            String newValue,
            UUID correctedBy,
            String actorType) {
        Objects.requireNonNull(clientId, "the tenant must not be null");
        Objects.requireNonNull(resultId, "the reading must not be null");
        Objects.requireNonNull(correctedBy, "the corrector must not be null");

        if (newValue == null) {
            // The trigger on ocr_results refuses to clear corrected_value, and it
            // would raise with a message about the database. This check says the
            // same thing in the caller's own terms, before any SQL runs.
            throw new IllegalArgumentException(
                    "a correction must state what the customer claims the document says. "
                            + "A null correction is not a correction to nothing — it is the "
                            + "absence of one, and the platform does not offer an "
                            + "un-correction, because the audit trail must show that a "
                            + "correction happened.");
        }

        Instant now = Instant.now();
        String actor = actorType == null || actorType.isBlank()
                ? ACTOR_TYPE_USER
                : actorType;

        return inTransaction(() -> {
            tenantContext.setClientId(clientId);

            Reading reading = readReading(resultId);
            if (reading == null) {
                // No row. This is either "there is no such reading" or "the
                // reading belongs to another tenant" — the RLS policy makes the
                // two indistinguishable, deliberately. So the message does not
                // distinguish them either.
                throw new OcrCorrectionException(
                        "no OCR reading " + resultId + " is visible to this tenant");
            }

            String previousValue = reading.correctedValue();
            if (newValue.equals(previousValue)) {
                // A correction that changes nothing. Re-writing the same value
                // would set corrected_at and corrected_by again — saying the
                // customer corrected the field at a new time, when they did not.
                // And on a CRITICAL field it would raise a SECOND risk flag for
                // a correction that did not happen.
                //
                // So this is a no-op that reports the reading's current state.
                return new CorrectionOutcome(
                        reading.fieldName(),
                        reading.ocrValue(),
                        newValue,
                        OcrCriticality.of(reading.fieldName()),
                        false,
                        null,
                        reading.correctedAt(),
                        reading.correctedBy());
            }

            // The correction itself. The SQL does not mention ocr_value, and the
            // trigger would reject it if it did.
            int updated = jdbc.update(
                    "UPDATE ocr.ocr_results "
                            + "SET corrected_value = ?, corrected_at = ?, corrected_by = ? "
                            + "WHERE id = ?",
                    newValue,
                    Timestamp.from(now),
                    correctedBy,
                    resultId);

            if (updated != 1) {
                // The row was visible a moment ago and is not visible now. That
                // means the tenant context changed underneath us, which is a bug
                // in the caller — not something to write an audit event about.
                throw new OcrCorrectionException(
                        "the OCR reading " + resultId + " could not be corrected");
            }

            OcrCriticality criticality = OcrCriticality.of(reading.fieldName());
            UUID flagId = null;

            if (criticality == OcrCriticality.CRITICAL) {
                // The HIGH RISK flag. Written in the same transaction as the
                // correction and the audit event, so a flag cannot exist for a
                // correction that did not happen, nor can a correction exist
                // without its flag.
                flagId = UUID.randomUUID();
                jdbc.update(
                        "INSERT INTO ocr.ocr_risk_flags ("
                                + "id, client_id, session_id, ocr_result_id, document_id, "
                                + "field_name, from_value, to_value, corrected_by, corrected_at) "
                                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                        flagId,
                        clientId,
                        reading.sessionId(),
                        resultId,
                        reading.documentId(),
                        reading.fieldName(),
                        reading.ocrValue(),
                        newValue,
                        correctedBy,
                        Timestamp.from(now));
            }

            // The audit event. Written last, so that if the audit write fails the
            // whole transaction rolls back — including the correction and the
            // flag. The alternative, an audit event for a correction that was
            // then rolled back, is a phantom correction in a compliance record.
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("ocrResultId", resultId.toString());
            payload.put("fieldName", reading.fieldName());
            payload.put("fromValue", reading.ocrValue());
            payload.put("toValue", newValue);
            payload.put("criticality", criticality.storedValue());
            payload.put("riskFlagged", criticality == OcrCriticality.CRITICAL);
            if (flagId != null) {
                payload.put("riskFlagId", flagId.toString());
            }

            auditWriter.append(new AuditEvent(
                    UUID.randomUUID(),
                    EVENT_OCR_FIELD_CORRECTED,
                    clientId,
                    actor,
                    correctedBy.toString(),
                    null,
                    now,
                    payload));

            return new CorrectionOutcome(
                    reading.fieldName(),
                    reading.ocrValue(),
                    newValue,
                    criticality,
                    true,
                    flagId,
                    now,
                    correctedBy);
        });
    }

    /**
     * The reading, as it stands.
     *
     * @param clientId the tenant
     * @param resultId the reading's id
     * @return the reading, or {@code null} if no such reading is visible
     */
    public Reading findReading(UUID clientId, UUID resultId) {
        // Inside a transaction, for the reason given in recordReadings: the tenant
        // setting is transaction-local, so setting it outside one leaves the SELECT
        // with no context, and the RLS policy denies it.
        return inTransaction(() -> {
            tenantContext.setClientId(clientId);
            return readReading(resultId);
        });
    }

    /**
     * The risk flags raised for a session.
     *
     * @param clientId  the tenant
     * @param sessionId the KYC session
     * @return the flags, newest first
     */
    public List<RiskFlag> findRiskFlags(UUID clientId, UUID sessionId) {
        // Inside a transaction, for the reason given in recordReadings.
        return inTransaction(() -> {
            tenantContext.setClientId(clientId);
            return jdbc.query(
                    "SELECT id, client_id, session_id, ocr_result_id, document_id, "
                            + "field_name, from_value, to_value, corrected_by, corrected_at "
                            + "FROM ocr.ocr_risk_flags "
                            + "WHERE client_id = ? AND session_id = ? "
                            + "ORDER BY corrected_at DESC",
                    RISK_FLAG_MAPPER,
                    clientId,
                    sessionId);
        });
    }

    /**
     * Whether a session has been flagged HIGH RISK.
     *
     * @param clientId  the tenant
     * @param sessionId the KYC session
     * @return {@code true} if at least one critical field in it was corrected
     */
    public boolean isHighRisk(UUID clientId, UUID sessionId) {
        // Inside a transaction, for the reason given in recordReadings.
        return inTransaction(() -> {
            tenantContext.setClientId(clientId);
            Integer count = jdbc.queryForObject(
                    "SELECT count(*) FROM ocr.ocr_risk_flags "
                            + "WHERE client_id = ? AND session_id = ?",
                    Integer.class,
                    clientId,
                    sessionId);
            return count != null && count > 0;
        });
    }

    /**
     * Reads one reading.
     *
     * @param resultId the reading's id
     * @return the reading, or {@code null} if no such reading is visible
     */
    private Reading readReading(UUID resultId) {
        List<Reading> rows = jdbc.query(
                "SELECT id, client_id, session_id, document_id, field_name, ocr_value, "
                        + "corrected_value, confidence, criticality, corrected_at, corrected_by "
                        + "FROM ocr.ocr_results WHERE id = ?",
                READING_MAPPER,
                resultId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /**
     * Runs the work inside a transaction.
     *
     * <p><strong>WHY A TRANSACTION IS OPENED HERE RATHER THAN BY AN ANNOTATION.</strong>
     * Because the audit writer's contract says it must join the caller's
     * transaction rather than opening one, and because the transaction manager
     * has to be over the SAME DataSource instance as the templates — a
     * transaction manager over a different instance would put the three writes
     * on three connections and give them three commits, which is the exact
     * failure this class exists to prevent.
     *
     * <p>So the transaction manager is built over this service's pool and the
     * template runs on it. See {@code SchemaDataSourceConfig}.
     *
     * @param work the work to do
     * @param <T>  the work's result
     * @return the work's result
     */
    private <T> T inTransaction(Supplier<T> work) {
        return transactionTemplate.execute(status -> work.get());
    }

    /**
     * A reading, as the service sees it.
     *
     * @param id             the reading's id
     * @param clientId       the tenant
     * @param sessionId      the KYC session, or {@code null}
     * @param documentId     the document, or {@code null}
     * @param fieldName      the field's name
     * @param ocrValue       what the engine read
     * @param correctedValue what the customer claimed instead, or {@code null}
     * @param confidence     the engine's confidence, or {@code null}
     * @param criticality    the criticality
     * @param correctedAt    when the correction was made, or {@code null}
     * @param correctedBy    who made the correction, or {@code null}
     */
    public record Reading(
            UUID id,
            UUID clientId,
            UUID sessionId,
            UUID documentId,
            String fieldName,
            String ocrValue,
            String correctedValue,
            Double confidence,
            OcrCriticality criticality,
            Instant correctedAt,
            UUID correctedBy) {
    }

    /**
     * A HIGH RISK flag.
     *
     * @param id           the flag's id
     * @param clientId     the tenant
     * @param sessionId    the KYC session, or {@code null}
     * @param ocrResultId  the reading that was corrected
     * @param documentId   the document, or {@code null}
     * @param fieldName    the field's name
     * @param fromValue    what the engine read
     * @param toValue      what the customer claimed instead
     * @param correctedBy  who made the correction
     * @param correctedAt  when the correction was made
     */
    public record RiskFlag(
            UUID id,
            UUID clientId,
            UUID sessionId,
            UUID ocrResultId,
            UUID documentId,
            String fieldName,
            String fromValue,
            String toValue,
            UUID correctedBy,
            Instant correctedAt) {
    }

    /**
     * What a correction did.
     *
     * @param fieldName     the corrected field's name
     * @param ocrValue      what the engine read — UNCHANGED by the correction
     * @param correctedValue what the customer claimed
     * @param criticality   the field's criticality
     * @param changed       whether a correction was actually written
     * @param riskFlagId    the flag's id, or {@code null} if the field is not critical
     * @param correctedAt   when the correction was made, or {@code null}
     * @param correctedBy   who made the correction, or {@code null}
     */
    public record CorrectionOutcome(
            String fieldName,
            String ocrValue,
            String correctedValue,
            OcrCriticality criticality,
            boolean changed,
            UUID riskFlagId,
            Instant correctedAt,
            UUID correctedBy) {
    }

    /**
     * Raised when a correction cannot be made.
     */
    public static class OcrCorrectionException extends RuntimeException {

        /**
         * Creates the exception.
         *
         * @param message the message
         */
        public OcrCorrectionException(String message) {
            super(message);
        }
    }

    /**
     * Maps a row of {@code ocr.ocr_results} to a {@link Reading}.
     */
    private static final RowMapper<Reading> READING_MAPPER = (rs, rowNum) -> new Reading(
            rs.getObject("id", UUID.class),
            rs.getObject("client_id", UUID.class),
            rs.getObject("session_id", UUID.class),
            rs.getObject("document_id", UUID.class),
            rs.getString("field_name"),
            rs.getString("ocr_value"),
            rs.getString("corrected_value"),
            confidenceOf(rs),
            OcrCriticality.parse(rs.getString("criticality")),
            toInstant(rs.getTimestamp("corrected_at")),
            rs.getObject("corrected_by", UUID.class));

    /**
     * Reads the confidence, which is {@code numeric(5,4)} and NULLABLE.
     *
     * <p><strong>WHY NOT {@code (Double) rs.getObject("confidence")}.</strong> Because
     * a {@code numeric} column comes back from the driver as a {@link java.math.BigDecimal},
     * and the blind cast throws:
     *
     * <pre>
     *   ClassCastException: class java.math.BigDecimal cannot be cast to class java.lang.Double
     * </pre>
     *
     * <p><strong>WHY NOT {@code rs.getDouble("confidence")}.</strong> Because that would
     * lose the NULL. The column's own migration says why the distinction matters:
     *
     * <pre>
     *   -- Numeric because a confidence is a probability in [0,1] and it is compared
     *   -- ... a field it did not read has no confidence at all, and 0.0 is a DIFFERENT
     *   -- claim — it says the engine was certain.
     * </pre>
     *
     * <p>So the NULL is checked first, and only a present value is converted.
     *
     * @param rs the row
     * @return the confidence, or {@code null} if the engine read nothing
     */
    private static Double confidenceOf(ResultSet rs) throws SQLException {
        BigDecimal confidence = rs.getBigDecimal("confidence");
        return confidence == null ? null : confidence.doubleValue();
    }

    /**
     * Maps a row of {@code ocr.ocr_risk_flags} to a {@link RiskFlag}.
     */
    private static final RowMapper<RiskFlag> RISK_FLAG_MAPPER = (rs, rowNum) -> new RiskFlag(
            rs.getObject("id", UUID.class),
            rs.getObject("client_id", UUID.class),
            rs.getObject("session_id", UUID.class),
            rs.getObject("ocr_result_id", UUID.class),
            rs.getObject("document_id", UUID.class),
            rs.getString("field_name"),
            rs.getString("from_value"),
            rs.getString("to_value"),
            rs.getObject("corrected_by", UUID.class),
            toInstant(rs.getTimestamp("corrected_at")));

    /**
     * Converts a timestamp to an instant, treating null as null.
     *
     * @param timestamp the timestamp
     * @return the instant, or {@code null}
     */
    private static Instant toInstant(Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toInstant();
    }
}
