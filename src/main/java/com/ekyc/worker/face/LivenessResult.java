package com.ekyc.worker.face;

import com.ekyc.contracts.domain.ReasonCode;

/**
 * What a liveness provider concluded, and everything needed to record that
 * conclusion later.
 *
 * <p><strong>WHY THE RESULT CARRIES THE PROVIDER NAME AND THE MODEL VERSION.</strong>
 * Because risk R15 says "an OSS or mock result must never be mistaken for a real
 * one", and the only way to satisfy that is to record WHO answered and WHAT
 * answered. A result with a blank provider column is indistinguishable from a
 * real one, which is precisely the confusion R15 forbids. The columns are NOT
 * NULL in the schema for the same reason.
 *
 * <p><strong>WHY THE PROVIDER IS ASKED FOR ITS NAME AT THE MOMENT OF THE CALL.</strong>
 * Because a provider that changed its model between two calls would otherwise
 * report whichever version it remembered. The provider is asked at the time the
 * verdict is produced, so the recorded version is the one that actually ran.
 *
 * <p><strong>WHY THE REASON CODE IS CARRIED HERE AND NOT DERIVED AT THE EDGE.</strong>
 * Because the correspondence between an outcome and a reason code is a product
 * rule, and a product rule belongs in one place. If the mapping lived in the
 * service layer, then the mock, the real provider and any future provider would
 * each have to be trusted to produce a consistent reason code, and the database
 * CHECK constraint would have to trust them too. Deriving it here — from the
 * outcome — means the outcome is the single input, and a verdict can never
 * arrive with a reason code that contradicts it.
 *
 * <p><strong>WHY A FAILED PROVIDER NEVER PRODUCES ONE OF THESE.</strong> Because a
 * provider that could not answer does not have a conclusion about the customer.
 * It throws {@link FaceProviderException}, and the caller records a failure
 * against the platform — never a statement about a person.
 *
 * @param outcome       what the provider concluded
 * @param providerName  the provider that produced the conclusion
 * @param modelVersion  the model version that produced it
 * @param score         the provider's own confidence, 0..1, or {@code null} if it
 *                      reports none
 * @param reasonCode    the reason code for a negative verdict, or {@code null} for
 *                      {@link LivenessOutcome#LIVE}
 */
public record LivenessResult(LivenessOutcome outcome,
                              String providerName,
                              String modelVersion,
                              Double score,
                              ReasonCode reasonCode) {

    /**
     * Creates a result, deriving the reason code from the outcome.
     *
     * <p>The derived code is the one the outcome means, whatever the caller
     * passed in — the reason code is not an independent input, it is a
     * consequence of the verdict.
     *
     * @param outcome      what the provider concluded
     * @param providerName the provider that produced it
     * @param modelVersion the model version that produced it
     * @param score        the provider's confidence, or {@code null}
     */
    public LivenessResult(LivenessOutcome outcome,
                           String providerName,
                           String modelVersion,
                           Double score) {
        this(outcome, providerName, modelVersion, score, reasonCodeFor(outcome));
    }

    /**
     * The reason code that goes with an outcome.
     *
     * @param outcome the outcome
     * @return {@code null} for a live verdict, otherwise the matching code
     */
    public static ReasonCode reasonCodeFor(LivenessOutcome outcome) {
        return switch (outcome) {
            case LIVE -> null;
            case NOT_LIVE -> ReasonCode.LIVENESS_FAILED;
            case SPOOF_DETECTED -> ReasonCode.LIVENESS_SPOOF_DETECTED;
        };
    }

    /**
     * Whether this result is a negative verdict.
     *
     * @return {@code true} unless the outcome is {@link LivenessOutcome#LIVE}
     */
    public boolean isNegative() {
        return outcome != LivenessOutcome.LIVE;
    }
}
