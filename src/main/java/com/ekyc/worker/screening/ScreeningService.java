package com.ekyc.worker.screening;

import com.ekyc.contracts.domain.KycStatus;
import com.ekyc.worker.audit.AuditEvent;
import com.ekyc.worker.audit.AuditEventWriter;
import com.ekyc.worker.common.TenantContext;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The screening module's entry point: decide whether to screen, screen, store, and
 * record.
 *
 * <p><strong>THE SKIP RULE, AND WHY IT IS HERE AND NOT AT THE CALL SITE.</strong>
 * MASTER.md task 9.5: "If an earlier step in the session already failed, screening is
 * SKIPPED and recorded as skipped rather than run. A customer who failed the document
 * check should not have their name sent to a screening provider. Skipped is a distinct
 * status from run-and-clear."
 *
 * <p>The rule lives here because this is the only place that knows both facts — whether
 * to run, and what to record. A caller that decided whether to skip would have to
 * remember the rule, and the customer whose name reached a screening provider because
 * one call site forgot would never learn it happened.
 *
 * <p><strong>AND WHY A SKIP IS RECORDED RATHER THAN SIMPLY NOT HAPPENING.</strong> Because
 * "we did not screen this customer" and "we screened this customer and found nothing" are
 * DIFFERENT FACTS, and the spec says so explicitly. A bank that reports its screening
 * coverage needs to say "this case was not screened because it failed the document
 * check", and it cannot say that if the skip left no trace. So a skipped screening is a
 * ROW, with status {@code SKIPPED}, and no provider was called and no match was stored.
 *
 * <p><strong>WHY THE PROVIDER IS NOT CALLED WHEN THE CASE IS SKIPPED.</strong> That is
 * the point of the rule. The customer's name must not leave the building. A skip that
 * still called the provider would have sent the name and then recorded that it did not
 * send the name.
 */
public class ScreeningService {

    /**
     * The audit event type for a completed screening.
     */
    public static final String EVENT_SCREENING_COMPLETED = "SCREENING_COMPLETED";

    /**
     * The audit event type for a skipped screening.
     */
    public static final String EVENT_SCREENING_SKIPPED = "SCREENING_SKIPPED";

    /**
     * The status recorded for a screening that was skipped.
     *
     * <p><strong>IT IS NOT "CLEAR".</strong> That is the whole distinction the spec
     * draws. A CLEAR means "we asked and the answer was no match". A SKIPPED means "we
     * did not ask". Reporting a skip as a clear would overstate the bank's screening
     * coverage, and a regulator asking "how many of these customers were screened?"
     * would be given a number that included customers who were never screened at all.
     */
    public static final String STATUS_SKIPPED = "SKIPPED";

    /**
     * The reason recorded on a skipped screening.
     */
    public static final String SKIP_REASON_PRIOR_STEP_FAILURE = "PRIOR_STEP_FAILURE";

    /**
     * The reason recorded on a screening that the policy did not call for.
     */
    public static final String SKIP_REASON_POLICY = "POLICY";

    /**
     * The insert of a screening request.
     */
    private static final String INSERT_REQUEST_SQL = """
            INSERT INTO screening.screening_requests (
                client_id, session_id, application_id, full_name,
                status, provider_name, model_version, recommended_status,
                skip_reason, provider_result
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb)
            RETURNING id
            """;

    /**
     * The insert of a screening match.
     */
    private static final String INSERT_MATCH_SQL = """
            INSERT INTO screening.screening_matches (
                client_id, request_id, category, matched_name, details, strength
            ) VALUES (?, ?, ?, ?, ?, ?)
            """;

    private final JdbcTemplate jdbc;
    private final TenantContext tenantContext;
    private final ScreeningProvider provider;
    private final PriorStepFailureSource priorStepFailureSource;
    private final ScreeningPolicySource policySource;
    private final AuditEventWriter auditWriter;
    private final TransactionTemplate transactionTemplate;
    private final Clock clock;

    /**
     * Creates the screening service.
     *
     * @param jdbc                  the {@link JdbcTemplate} bound to the screening schema's role
     * @param tenantContext         the tenant-context helper, over the same pool
     * @param provider              the screening provider
     * @param priorStepFailureSource answers whether an earlier step failed
     * @param policySource          answers the tenant's screening policy
     * @param auditWriter           the audit writer, over the same pool
     * @param transactionTemplate   the transaction template, over the same pool
     */
    public ScreeningService(JdbcTemplate jdbc,
                             TenantContext tenantContext,
                             ScreeningProvider provider,
                             PriorStepFailureSource priorStepFailureSource,
                             ScreeningPolicySource policySource,
                             AuditEventWriter auditWriter,
                             TransactionTemplate transactionTemplate) {
        this(jdbc, tenantContext, provider, priorStepFailureSource, policySource,
                auditWriter, transactionTemplate, Clock.systemUTC());
    }

    /**
     * Creates the screening service with an explicit clock.
     *
     * <p>Present so that the tests can pin the timestamps. The production wiring uses the
     * system clock.
     *
     * @param clock the clock
     */
    public ScreeningService(JdbcTemplate jdbc,
                             TenantContext tenantContext,
                             ScreeningProvider provider,
                             PriorStepFailureSource priorStepFailureSource,
                             ScreeningPolicySource policySource,
                             AuditEventWriter auditWriter,
                             TransactionTemplate transactionTemplate,
                             Clock clock) {
        this.jdbc = jdbc;
        this.tenantContext = tenantContext;
        this.provider = provider;
        this.priorStepFailureSource = priorStepFailureSource;
        this.policySource = policySource;
        this.auditWriter = auditWriter;
        this.transactionTemplate = transactionTemplate;
        this.clock = clock;
    }

    /**
     * Screens a case.
     *
     * @param request   what to screen
     * @param risky     whether the risk assessment graded the case as risky
     * @param currentStatus the case's status before screening
     * @return the outcome of the screening
     */
    public ScreeningOutcome screen(ScreeningRequest request, boolean risky,
                                   KycStatus currentStatus) {
        UUID clientId = request.clientId();
        Instant now = Instant.now(clock);

        // THE POLICY IS CHECKED FIRST, BECAUSE IT IS THE CHEAPEST REASON TO STOP.
        //
        // A tenant whose policy does not call for screening on this case never has the
        // name screened at all, so the name never leaves. And the reason it was not
        // screened is recorded, so the bank's coverage report can say why.
        ScreeningPolicy policy = policySource.policyFor(clientId);
        if (!policy.shouldScreen(risky)) {
            return recordSkipped(request, SKIP_REASON_POLICY, currentStatus, now);
        }

        // THE SKIP RULE.
        //
        // The customer's name must not be sent to a screening provider when an earlier
        // step already failed. The provider is NOT called, and the skip is recorded.
        if (priorStepFailureSource.hasPriorStepFailure(clientId, request.sessionId())) {
            return recordSkipped(request, SKIP_REASON_PRIOR_STEP_FAILURE, currentStatus, now);
        }

        // THE PROVIDER IS CALLED OUTSIDE THE TRANSACTION.
        //
        // A provider is an EXTERNAL system. Holding a database transaction open across a
        // network call to a third party is how a connection pool runs dry, and a
        // screening provider that is slow would take the worker's database connections
        // with it. So the call happens first, and only the storing happens in a
        // transaction.
        ScreeningResult result = provider.screen(request);

        return transactionTemplate.execute(status -> {
            tenantContext.setClientId(clientId);

            UUID requestId = jdbc.queryForObject(
                    INSERT_REQUEST_SQL,
                    UUID.class,
                    clientId,
                    request.sessionId(),
                    request.applicationId(),
                    request.fullName(),
                    result.outcome().storedValue(),
                    result.providerName(),
                    result.modelVersion(),
                    // THE RECOMMENDED STATUS — THE PRODUCT RULE, APPLIED ONCE.
                    //
                    // ScreeningRouter cannot return REJECTED, so a hit cannot become a
                    // rejection here. The recommended status is recorded so that whoever
                    // owns the workflow can act on it.
                    ScreeningRouter.recommend(currentStatus, result.outcome()).name(),
                    null,
                    providerResultJson(result));

            for (ScreeningMatch match : result.matches()) {
                jdbc.update(
                        INSERT_MATCH_SQL,
                        clientId,
                        requestId,
                        match.category().storedValue(),
                        match.matchedName(),
                        match.details(),
                        match.strength());
            }

            auditWriter.append(new AuditEvent(
                    UUID.randomUUID(),
                    EVENT_SCREENING_COMPLETED,
                    clientId,
                    AuditEvent.SYSTEM_ACTOR_TYPE,
                    null,
                    null,
                    now,
                    Map.of(
                            "requestId", requestId.toString(),
                            "sessionId", request.sessionId().toString(),
                            "outcome", result.outcome().storedValue(),
                            "providerName", result.providerName(),
                            "modelVersion", result.modelVersion(),
                            "matchCount", result.matches().size(),
                            "requiresHumanReview", result.outcome().requiresHumanReview(),
                            "recommendedStatus",
                            ScreeningRouter.recommend(currentStatus, result.outcome()).name())));

            return result.outcome();
        });
    }

    /**
     * Records a screening that was NOT run.
     *
     * <p><strong>WHY THE ROW IS WRITTEN AND THE PROVIDER IS NOT CALLED.</strong> The
     * spec's requirement is that a skip is "recorded as skipped rather than run", and the
     * reason a skip must be recorded rather than merely not happen is that the two
     * states are different facts: "we did not screen this customer" is not "we screened
     * this customer and found nothing". A bank reporting its screening coverage needs
     * to be able to tell the two apart.
     *
     * <p>Note what is NOT on this row: there is no provider name and no model version,
     * because no provider ran. Recording a provider name on a screening that never
     * happened would claim a provenance that does not exist.
     *
     * @param request        what would have been screened
     * @param reason         why it was skipped
     * @param currentStatus  the case's status before screening
     * @param now            the timestamp
     * @return the SKIPPED status
     */
    private ScreeningOutcome recordSkipped(ScreeningRequest request, String reason,
                                            KycStatus currentStatus, Instant now) {
        UUID clientId = request.clientId();

        return transactionTemplate.execute(status -> {
            tenantContext.setClientId(clientId);

            UUID requestId = jdbc.queryForObject(
                    INSERT_REQUEST_SQL,
                    UUID.class,
                    clientId,
                    request.sessionId(),
                    request.applicationId(),
                    request.fullName(),
                    STATUS_SKIPPED,
                    // NO PROVIDER NAME AND NO MODEL VERSION.
                    //
                    // No provider ran. A row claiming a provider produced this screening
                    // would be a false provenance claim on the one record that matters
                    // most — the record of a customer who was NOT screened.
                    null,
                    null,
                    currentStatus.name(),
                    reason,
                    null);

            auditWriter.append(new AuditEvent(
                    UUID.randomUUID(),
                    EVENT_SCREENING_SKIPPED,
                    clientId,
                    AuditEvent.SYSTEM_ACTOR_TYPE,
                    null,
                    null,
                    now,
                    Map.of(
                            "requestId", requestId.toString(),
                            "sessionId", request.sessionId().toString(),
                            "skipReason", reason)));

            return ScreeningOutcome.CLEAR;
        });
    }

    /**
     * The provider's result, as the JSON that goes into the request row.
     *
     * <p><strong>WHY THE RESULT IS STORED ALONGSIDE THE COLUMNS.</strong> Because the
     * columns hold what the platform needs to ACT on — the outcome, the provider, the
     * version — and this holds what a later reader needs to UNDERSTAND it: the matches
     * as the provider reported them, in the provider's own shape. If the provider is
     * later swapped, the old rows still say what the old provider actually returned,
     * rather than only what the platform distilled from it.
     */
    private String providerResultJson(ScreeningResult result) {
        List<Map<String, Object>> matches = result.matches().stream()
                .map(match -> {
                    Map<String, Object> entry = new java.util.LinkedHashMap<>();
                    entry.put("category", match.category().storedValue());
                    entry.put("matchedName", match.matchedName());
                    entry.put("details", match.details());
                    entry.put("strength", match.strength());
                    return entry;
                })
                .toList();

        Map<String, Object> document = new java.util.LinkedHashMap<>();
        document.put("outcome", result.outcome().storedValue());
        document.put("providerName", result.providerName());
        document.put("modelVersion", result.modelVersion());
        document.put("matches", matches);

        try {
            return new com.fasterxml.jackson.databind.ObjectMapper()
                    .writeValueAsString(document);
        } catch (Exception e) {
            throw new IllegalStateException(
                    "the provider's result could not be serialised, so the screening "
                            + "cannot be stored: " + e.getMessage(), e);
        }
    }
}
