package com.ekyc.worker.screening;

import java.util.UUID;

/**
 * Tells the screening module whether an EARLIER step in the session already failed.
 *
 * <p><strong>WHY THIS IS A PORT AND NOT A PARAMETER.</strong> MASTER.md task 9.5: "If an
 * earlier step in the session already failed, screening is SKIPPED and recorded as
 * skipped rather than run. A customer who failed the document check should not have their
 * name sent to a screening provider."
 *
 * <p>The session and its steps live in the API's {@code session} schema. The worker has
 * no grant on it, and the risk module's precedent says exactly what to do about that:
 * "If this class read {@code ocr.ocr_risk_flags} directly, the risk module would need
 * rights on another schema's table, its pool would span three schemas, and the coupling
 * would be invisible from the risk module's own files. A port says what this class needs
 * — 'has a critical field been corrected for this case?' — and the wiring decides who
 * answers it."
 *
 * <p><strong>AND WHY IT IS NOT A BOOLEAN PARAMETER.</strong> Because a boolean parameter
 * means the CALLER decides, and a caller that forgets passes {@code false} and the
 * customer's name leaves the building. A port that answers the question from the
 * session's own state means the answer comes from the FACT, not from the caller's
 * memory. The skip rule is the rule that protects a customer's name from being sent to
 * a screening provider, and it should be the kind of rule that cannot be forgotten.
 *
 * <p><strong>WHY IT TAKES A SESSION AND NOT AN APPLICATION.</strong> The same reason the
 * risk module's correction port takes a session: the steps belong to the SESSION, and the
 * application is a later thing in the pipeline. The question is asked in the session's
 * terms.
 */
@FunctionalInterface
public interface PriorStepFailureSource {

    /**
     * Whether an earlier step in this session already failed.
     *
     * <p><strong>WHAT "FAILED" MEANS HERE, AND WHAT IT DOES NOT.</strong> It means the
     * customer could not complete a step — the document was rejected, the face did not
     * match, the OTP expired too many times. It does NOT mean a step returned a
     * negative screening finding, and it does not mean a step was skipped: a customer
     * who was never asked for a document has not failed the document check.
     *
     * @param clientId  the tenant
     * @param sessionId the KYC session
     * @return {@code true} if an earlier step in the session failed
     */
    boolean hasPriorStepFailure(UUID clientId, UUID sessionId);
}
