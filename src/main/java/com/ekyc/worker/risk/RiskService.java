package com.ekyc.worker.risk;

import com.ekyc.worker.audit.AuditEvent;
import com.ekyc.worker.audit.AuditEventWriter;
import com.ekyc.worker.common.TenantContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The risk module's entry point: evaluate a case, store the result, and record an
 * override.
 *
 * <p><strong>ONE ENGINE, CALLED TWICE.</strong> This service is what makes that true in
 * practice. {@link #evaluateProvisional} and {@link #evaluateFinal} are two methods that
 * do different bookkeeping — one says "this is provisional", the other says "this is
 * final" — but they call the SAME {@link RiskEngine#evaluate} with the SAME arguments
 * assembled the same way. There is no second formula anywhere.
 *
 * <p><strong>WHY THE ENGINE IS NOT INJECTED.</strong> The engine is pure and holds no
 * state, so there is nothing to configure and nothing to get wrong at wiring time. A
 * bean would only add a way for the engine to be swapped for a different implementation
 * in one deployment and not another — and a risk score that means two different things
 * in two workers is not auditable.
 *
 * <p><strong>WHY THE RESULT IS STORED WITH THE FACTOR SNAPSHOT.</strong> PRD §11.1: "The
 * version used is stored on every risk result, for reproducibility." The stored row
 * carries the version AND the factor snapshot, so a result can be reconstructed exactly:
 * here is the version, here are the weights and bands it resolved to, and here are the
 * factor values the engine saw.
 *
 * <p><strong>WHY THE OVERRIDE IS A SEPARATE ROW AND NOT A COLUMN UPDATE.</strong> Because
 * a result is a record of what the ENGINE computed, and an override is a record of what a
 * HUMAN decided about it. Overwriting the result's grade would destroy the first and
 * leave only the second — and then nobody could tell whether the engine had said HIGH
 * and was overruled, or had never said anything at all. The original result stays, and
 * the override sits beside it, carrying the original score and grade.
 *
 * <p><strong>WHY THE OVERRIDE IS AUDITED.</strong> For the same reason the correction is
 * (task 8.12): a human changing a decision's grade is exactly the kind of event the
 * audit trail exists for.
 */
public class RiskService {

    /**
     * The audit event type for a risk evaluation.
     */
    public static final String EVENT_RISK_EVALUATED = "RISK_EVALUATED";

    /**
     * The audit event type for a Maker's override.
     */
    public static final String EVENT_RISK_OVERRIDDEN = "RISK_OVERRIDDEN";

    /**
     * The actor type for a Maker — a person.
     */
    public static final String ACTOR_TYPE_MAKER = "MAKER";

    /**
     * The insert of a result.
     */
    private static final String INSERT_RESULT_SQL = """
            INSERT INTO risk.risk_results (
                client_id, application_id, session_id, evaluation_type, score, grade,
                factors_snapshot, engine_version, risk_config_version, evaluated_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?::jsonb, ?, ?, ?)
            RETURNING id
            """;

    /**
     * The insert of an override.
     */
    private static final String INSERT_OVERRIDE_SQL = """
            INSERT INTO risk.risk_overrides (
                client_id, result_id, original_score, original_grade,
                override_grade, reason, overridden_by, overridden_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
            """;

    /**
     * The read of a result's overrides.
     */
    private static final String SELECT_OVERRIDES_SQL = """
            SELECT original_score, original_grade, override_grade, reason,
                   overridden_by, overridden_at
            FROM risk.risk_overrides
            WHERE client_id = ? AND result_id = ?
            ORDER BY overridden_at
            """;

    private final JdbcTemplate jdbc;
    private final TenantContext tenantContext;
    private final RiskWeightService weightService;
    private final RiskThresholdService thresholdService;
    private final AuditEventWriter auditWriter;
    private final TransactionTemplate transactionTemplate;
    private final ObjectMapper objectMapper;
    private final RiskProjectionWriter projectionWriter;
    private final Clock clock;

    /**
     * Creates the risk service.
     *
     * @param jdbc              the {@link JdbcTemplate} bound to the {@code risk} schema's role
     * @param tenantContext     the tenant-context helper, over the same pool
     * @param weightService     the weight catalogue
     * @param thresholdService  the threshold catalogue
     * @param auditWriter       the audit writer, over the same pool
     * @param transactionTemplate the transaction template, over the same pool
     * @param objectMapper      the mapper used to serialise the factor snapshot
     */
    public RiskService(JdbcTemplate jdbc,
                        TenantContext tenantContext,
                        RiskWeightService weightService,
                        RiskThresholdService thresholdService,
                        AuditEventWriter auditWriter,
                        TransactionTemplate transactionTemplate,
                        ObjectMapper objectMapper) {
        this(jdbc, tenantContext, weightService, thresholdService, auditWriter,
                transactionTemplate, objectMapper, Clock.systemUTC());
    }

    /**
     * Creates the risk service with an explicit clock.
     *
     * <p>Present so that the tests can pin the timestamps. The production wiring uses the
     * system clock.
     *
     * @param clock the clock
     */
    public RiskService(JdbcTemplate jdbc,
                        TenantContext tenantContext,
                        RiskWeightService weightService,
                        RiskThresholdService thresholdService,
                        AuditEventWriter auditWriter,
                        TransactionTemplate transactionTemplate,
                        ObjectMapper objectMapper,
                        Clock clock) {
        this(jdbc, tenantContext, weightService, thresholdService, auditWriter,
                transactionTemplate, objectMapper, null, clock);
    }

    /**
     * Creates the risk service with the projection writer — the half that writes the
     * computed grade onto the CASE.
     *
     * <p><strong>WHY THE PROJECTION WRITER IS A COLLABORATOR AND NOT A DEPENDENCY OF THE
     * EVALUATION.</strong> The evaluation and the projection are one TRANSACTION, but they
     * are two different WRITES, and the projection is conditional: there is a case to write
     * onto only when the evaluation was made against one. A provisional evaluation against a
     * session that has not yet become a case has nothing to project onto.
     *
     * <p>So the projection writer is OPTIONAL here — {@code null} means "do not project" —
     * and the constructor that takes it is the one the production wiring uses.
     *
     * @param jdbc              the {@link JdbcTemplate} bound to the {@code risk} schema's role
     * @param tenantContext     the tenant-context helper, over the same pool
     * @param weightService     the weight catalogue
     * @param thresholdService  the threshold catalogue
     * @param auditWriter       the audit writer, over the same pool
     * @param transactionTemplate the transaction template, over the same pool
     * @param objectMapper      the mapper used to serialise the factor snapshot
     * @param projectionWriter  the writer that puts the grade onto the case, or null
     * @param clock             the clock
     */
    public RiskService(JdbcTemplate jdbc,
                        TenantContext tenantContext,
                        RiskWeightService weightService,
                        RiskThresholdService thresholdService,
                        AuditEventWriter auditWriter,
                        TransactionTemplate transactionTemplate,
                        ObjectMapper objectMapper,
                        RiskProjectionWriter projectionWriter,
                        Clock clock) {
        this.jdbc = jdbc;
        this.tenantContext = tenantContext;
        this.weightService = weightService;
        this.thresholdService = thresholdService;
        this.auditWriter = auditWriter;
        this.transactionTemplate = transactionTemplate;
        this.objectMapper = objectMapper;
        this.projectionWriter = projectionWriter;
        this.clock = clock;
    }

    /**
     * Evaluates a case PROVISIONALLY — at submission, on what is known so far.
     *
     * <p>The overload for a case with no session — a result that cannot be traced to a
     * document reading. The session-aware overload is the one to reach for.
     *
     * @param clientId      the tenant
     * @param applicationId the case, if it has one
     * @param values        the factor values measured so far
     * @return the stored result
     */
    public RiskEvaluation evaluateProvisional(UUID clientId,
                                               UUID applicationId,
                                               List<RiskFactorValue> values) {
        return evaluate(clientId, applicationId, null,
                RiskEngine.PROVISIONAL, values);
    }

    /**
     * Evaluates a case PROVISIONALLY — at submission, on what is known so far.
     *
     * @param clientId      the tenant
     * @param applicationId the case, if it has one
     * @param sessionId     the KYC session the case belongs to, if it has one
     * @param values        the factor values measured so far
     * @return the stored result
     */
    public RiskEvaluation evaluateProvisional(UUID clientId,
                                               UUID applicationId,
                                               UUID sessionId,
                                               List<RiskFactorValue> values) {
        return evaluate(clientId, applicationId, sessionId,
                RiskEngine.PROVISIONAL, values);
    }

    /**
     * Evaluates a case FINALLY — at Maker completion, on what the Maker completed.
     *
     * <p>The overload for a case with no session.
     *
     * @param clientId      the tenant
     * @param applicationId the case, if it has one
     * @param values        the factor values, including the maker-completed ones
     * @return the stored result
     */
    public RiskEvaluation evaluateFinal(UUID clientId,
                                         UUID applicationId,
                                         List<RiskFactorValue> values) {
        return evaluate(clientId, applicationId, null, RiskEngine.FINAL, values);
    }

    /**
     * Evaluates a case FINALLY — at Maker completion, on what the Maker completed.
     *
     * @param clientId      the tenant
     * @param applicationId the case, if it has one
     * @param sessionId     the KYC session the case belongs to, if it has one
     * @param values        the factor values, including the maker-completed ones
     * @return the stored result
     */
    public RiskEvaluation evaluateFinal(UUID clientId,
                                         UUID applicationId,
                                         UUID sessionId,
                                         List<RiskFactorValue> values) {
        return evaluate(clientId, applicationId, sessionId, RiskEngine.FINAL, values);
    }

    /**
     * Evaluates and stores a result.
     *
     * <p><strong>WHY THE TENANT CONTEXT IS SET FIRST, INSIDE THE TRANSACTION.</strong> The
     * RLS policy reads the {@code app.client_id} setting, and the setting is
     * transaction-local. If it were set before the transaction began, it would land on
     * whatever transaction later opened on that connection — the right one only by
     * accident. So it is the first statement inside the transaction.
     *
     * <p><strong>WHY THE RESULT AND ITS AUDIT EVENT COMMIT TOGETHER.</strong> A stored
     * risk result with no audit event is a decision nobody can see was made, and an
     * audit event for a result that does not exist is an event about nothing. They are
     * one transaction, over one pool.
     *
     * <p><strong>AND WHY THE GRADE REACHES THE CASE IN THE SAME TRANSACTION.</strong> The
     * computed grade is written onto the case by {@link RiskProjectionWriter}, inside the
     * same transaction. Before this, the chain had a missing last link —
     * {@code ocr.ocr_risk_flags → risk.risk_results → ??? → kyc_applications.risk_grade} —
     * and a case the reviewer saw carried no risk grade at all. The API cannot read the
     * {@code risk} schema, so the grade must be pushed; and it must be pushed in the same
     * transaction, because a case carrying a grade that no risk result supports is exactly
     * the case a regulator looks at.
     *
     * <p><strong>WHY THE SESSION IS RECORDED ALONGSIDE THE APPLICATION.</strong> Because
     * the score was computed against the reading that belonged to that session, and
     * scenario #15 says the risk scoring sees the ORIGINAL read. Without the session,
     * a stored result cannot be traced back to the reading it was computed against.
     *
     * @param clientId       the tenant
     * @param applicationId  the case, if it has one
     * @param sessionId      the KYC session the case belongs to, if it has one
     * @param evaluationType {@link RiskEngine#PROVISIONAL} or {@link RiskEngine#FINAL}
     * @param values         the factor values measured
     * @return the stored result, with its id
     */
    public RiskEvaluation evaluate(UUID clientId,
                                    UUID applicationId,
                                    UUID sessionId,
                                    String evaluationType,
                                    List<RiskFactorValue> values) {
        Map<String, RiskWeight> weights = weightService.findActive(clientId);
        List<RiskThreshold> thresholds = thresholdService.findActive(clientId);
        if (thresholds.isEmpty()) {
            throw new IllegalStateException(
                    "tenant " + clientId + " has no active risk thresholds, so a score "
                            + "cannot be graded. Grading against nothing would have to "
                            + "default, and a default grade in a regulated product is a "
                            + "decision nobody chose.");
        }

        RiskResult result = RiskEngine.evaluateAgainst(values, weights, thresholds);

        return transactionTemplate.execute(status -> {
            tenantContext.setClientId(clientId);

            UUID resultId = jdbc.queryForObject(
                    INSERT_RESULT_SQL,
                    UUID.class,
                    clientId,
                    applicationId,
                    sessionId,
                    evaluationType,
                    result.score(),
                    result.grade().storedValue(),
                    snapshotOf(result),
                    RiskEngine.ENGINE_VERSION,
                    activeVersionOf(clientId),
                    // The driver cannot infer a SQL type for a java.time.Instant.
                    Timestamp.from(Instant.now(clock)));

            auditWriter.append(new AuditEvent(
                    UUID.randomUUID(),
                    EVENT_RISK_EVALUATED,
                    clientId,
                    AuditEvent.SYSTEM_ACTOR_TYPE,
                    null,
                    null,
                    Instant.now(clock),
                    Map.of(
                            "resultId", resultId.toString(),
                            "evaluationType", evaluationType,
                            "score", result.score(),
                            "grade", result.grade().storedValue(),
                            "requiresHumanReview", result.requiresHumanReview(),
                            "missingFactors", result.missing())));

            // -------------------------------------------------------------------
            //  AND THE GRADE REACHES THE CASE.
            //
            //  **INSIDE THE TRANSACTION, AND THAT IS THE WHOLE POINT.** The
            //  result, its audit event and the case's grade are one transaction:
            //  they commit together or not at all.
            //
            //  The two failures that separate-transaction write-back would
            //  allow are both bad, and the second is the worse:
            //
            //    * the evaluation commits and the grade does not -> the case
            //      carries no risk grade, and it looks to a reviewer like a
            //      case that was never scored;
            //    * the grade commits and the evaluation does not -> the case
            //      carries a grade that NO risk result supports. **A case with
            //      an unsupported HIGH grade forces a review for no reason, and
            //      a case with an unsupported LOW grade auto-rejects a customer
            //      the engine never looked at.** In a regulated product the
            //      second is the one that reaches the wrong customer.
            //
            //  A writer that cannot see its own input cannot be trusted with
            //  the output — so the writer holds the risk-side rights too, one
            //  pool serves risk + audit + workflow, and this is one statement
            //  on one connection.
            //
            //  **ONLY WHEN THERE IS A CASE TO WRITE ONTO.** A provisional
            //  evaluation may be made against a session that has not yet
            //  become a case, and then there is nothing to project onto. The
            //  evaluation still stands — it is a real result about a real
            //  reading — so this is not an error.
            // -------------------------------------------------------------------
            if (projectionWriter != null && applicationId != null) {
                projectionWriter.project(
                        clientId, applicationId, result.grade(), result.score());
            }

            return new RiskEvaluation(resultId, evaluationType, result);
        });
    }

    /**
     * Evaluates a case PROVISIONALLY, assembling the factors first.
     *
     * <p><strong>WHY THE ASSEMBLER IS A PARAMETER AND NOT A FIELD.</strong> Because the
     * engine is pure and the service is the thing that stores results, and neither of
     * them has any business knowing how the factors are gathered. The caller knows
     * which factors have been measured and which session the case belongs to; this
     * method turns that into the list the engine weighs.
     *
     * <p>It is the SAME method as {@link #evaluateProvisional} with the assembly done
     * first — which is the point of task 9.4: "One {@code RiskEngine.evaluate(factors)}
     * called twice — not two different calculations that drift apart."
     *
     * @param clientId         the tenant
     * @param applicationId    the case, if it has one
     * @param sessionId        the KYC session the case belongs to, if it has one
     * @param assembler        assembles the factor values from what is known
     * @param measuredFactors  the factors that have been measured
     * @return the stored result
     */
    public RiskEvaluation evaluateProvisional(UUID clientId,
                                               UUID applicationId,
                                               UUID sessionId,
                                               RiskFactorAssembler assembler,
                                               RiskFactorAssembler.MeasuredFactors measuredFactors) {
        return evaluate(clientId, applicationId, sessionId, RiskEngine.PROVISIONAL,
                assembler.assemble(clientId, sessionId, measuredFactors));
    }

    /**
     * Evaluates a case FINALLY, assembling the factors first.
     *
     * <p>The FINAL counterpart of
     * {@link #evaluateProvisional(UUID, UUID, UUID, RiskFactorAssembler, RiskFactorAssembler.MeasuredFactors)}
     * — the same formula, over a richer set of known facts.
     *
     * @param clientId         the tenant
     * @param applicationId    the case, if it has one
     * @param sessionId        the KYC session the case belongs to, if it has one
     * @param assembler        assembles the factor values from what is known
     * @param measuredFactors  the factors that have been measured
     * @return the stored result
     */
    public RiskEvaluation evaluateFinal(UUID clientId,
                                         UUID applicationId,
                                         UUID sessionId,
                                         RiskFactorAssembler assembler,
                                         RiskFactorAssembler.MeasuredFactors measuredFactors) {
        return evaluate(clientId, applicationId, sessionId, RiskEngine.FINAL,
                assembler.assemble(clientId, sessionId, measuredFactors));
    }

    /**
     * Records a Maker's override of a result's grade.
     *
     * <p><strong>WHY THE ORIGINAL SCORE AND GRADE ARE RECORDED.</strong> Task 9.4: "the
     * override MUST be recorded: the original computed score AND grade, the override
     * value, the reason, and who did it." They are recorded on the override row, so the
     * original result row is never rewritten.
     *
     * <p><strong>WHY A HIGH GRADE STILL FORCES REVIEW AFTER AN OVERRIDE.</strong> The
     * override records what the Maker decided — but a Maker overriding a HIGH grade
     * down to LOW is exactly the act a regulator looks for. So the override cannot
     * REMOVE the human-review requirement; it can only add it. The engine's HIGH grade
     * remains the thing that forced review, and the stored result keeps it.
     *
     * @param clientId     the tenant
     * @param resultId     the result being overridden
     * @param originalScore the score the engine computed
     * @param originalGrade the grade the engine computed
     * @param overrideGrade the grade the Maker decided instead
     * @param reason       why
     * @param overriddenBy who
     * @return the recorded override
     */
    public RiskOverride override(UUID clientId,
                                  UUID resultId,
                                  double originalScore,
                                  RiskGrade originalGrade,
                                  RiskGrade overrideGrade,
                                  String reason,
                                  UUID overriddenBy) {
        RiskOverride override = new RiskOverride(
                originalScore,
                originalGrade,
                overrideGrade,
                reason,
                overriddenBy,
                Instant.now(clock));

        return transactionTemplate.execute(status -> {
            tenantContext.setClientId(clientId);

            jdbc.update(
                    INSERT_OVERRIDE_SQL,
                    clientId,
                    resultId,
                    override.originalScore(),
                    override.originalGrade().storedValue(),
                    override.overrideGrade().storedValue(),
                    override.reason(),
                    override.overriddenBy(),
                    // The driver cannot infer a SQL type for a java.time.Instant — it
                    // says so itself: "Can't infer the SQL type to use for an instance
                    // of java.time.Instant". So the timestamp is converted explicitly.
                    Timestamp.from(override.overriddenAt()));

            auditWriter.append(new AuditEvent(
                    UUID.randomUUID(),
                    EVENT_RISK_OVERRIDDEN,
                    clientId,
                    ACTOR_TYPE_MAKER,
                    overriddenBy.toString(),
                    null,
                    override.overriddenAt(),
                    Map.of(
                            "resultId", resultId.toString(),
                            "originalScore", override.originalScore(),
                            "originalGrade", override.originalGrade().storedValue(),
                            "overrideGrade", override.overrideGrade().storedValue(),
                            "reason", override.reason())));

            return override;
        });
    }

    /**
     * A result's recorded overrides.
     *
     * @param clientId the tenant
     * @param resultId the result
     * @return the overrides, oldest first
     */
    public List<RiskOverride> findOverrides(UUID clientId, UUID resultId) {
        List<RiskOverride> overrides = new java.util.ArrayList<>();
        // INSIDE A TRANSACTION, WITH THE TENANT CONTEXT SET FIRST.
        //
        // The overrides table has Row Level Security enabled and forced, and the
        // policy reads the `app.client_id` setting — which is transaction-local. A
        // read with no context therefore matches NO ROWS: not an error, just an empty
        // list, which reads as "this case has no overrides" when in fact the policy
        // hid them. That is the quiet failure, and it is why the context is set
        // inside the transaction here, for the same reason the writes set it.
        transactionTemplate.executeWithoutResult(status -> {
            tenantContext.setClientId(clientId);
            jdbc.query(
                    SELECT_OVERRIDES_SQL,
                    (RowCallbackHandler) rs -> overrides.add(new RiskOverride(
                            rs.getDouble("original_score"),
                            RiskGrade.parse(rs.getString("original_grade")),
                            RiskGrade.parse(rs.getString("override_grade")),
                            rs.getString("reason"),
                            (UUID) rs.getObject("overridden_by"),
                            rs.getTimestamp("overridden_at").toInstant())),
                    clientId,
                    resultId);
        });
        return overrides;
    }

    /**
     * The factor snapshot, as the JSON that goes into the result row.
     *
     * <p><strong>WHY THE SNAPSHOT IS BUILT FROM THE RESULT AND NOT FROM THE INPUT.</strong>
     * Because the engine may IGNORE a supplied factor — one with no weight at this
     * version. A snapshot built from the input would list a factor the engine did not
     * use, and a result could not be reproduced from it. The snapshot is the engine's
     * own view.
     */
    private String snapshotOf(RiskResult result) {
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("factors", result.factors());
        snapshot.put("missing", result.missing());
        snapshot.put("weightTotal", result.weightTotal());
        // THE GRADE AND THE REVIEW REQUIREMENT ARE PART OF THE SNAPSHOT.
        //
        // The snapshot exists so that a stored result can be RECONSTRUCTED — given the
        // snapshot and the version, the score and the grade can be recomputed and
        // compared against what was stored. A snapshot of the factors alone does not
        // carry the grade, and a grade that is not in the snapshot is a grade a
        // consumer has to take on trust.
        //
        // `requiresHumanReview` is here for the same reason. "This case needs a human"
        // is a fact about the evaluation, and a consumer reading the stored result
        // must be able to see it without re-deriving the grade from the thresholds.
        snapshot.put("grade", result.grade().storedValue());
        snapshot.put("requiresHumanReview", result.requiresHumanReview());
        try {
            return objectMapper.writeValueAsString(snapshot);
        } catch (Exception e) {
            throw new IllegalStateException(
                    "the factor snapshot could not be serialised, so the result cannot be "
                            + "stored: " + e.getMessage(), e);
        }
    }

    /**
     * The risk configuration version in force — the one the weights and thresholds came
     * from.
     *
     * <p>Stored on the result so that a result can be reconstructed months later. If it
     * cannot be determined, the result is stored with version 0, which means "no
     * versioned configuration was in force" — and a test asserts that this case cannot
     * happen when weights and thresholds exist.
     */
    private int activeVersionOf(UUID clientId) {
        List<Integer> versions = jdbc.query(
                "SELECT version FROM risk.risk_config_versions "
                        + "WHERE client_id = ? AND active = TRUE "
                        + "ORDER BY version DESC LIMIT 1",
                (rs, rowNum) -> rs.getInt("version"),
                clientId);
        return versions.isEmpty() ? 0 : versions.get(0);
    }

    /**
     * A stored result.
     *
     * @param resultId       the result's id
     * @param evaluationType {@code PROVISIONAL} or {@code FINAL}
     * @param result         what the engine computed
     */
    public record RiskEvaluation(UUID resultId,
                                 String evaluationType,
                                 RiskResult result) {
    }
}
