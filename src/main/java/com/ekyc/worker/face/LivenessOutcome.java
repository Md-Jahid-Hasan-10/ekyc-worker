package com.ekyc.worker.face;

/**
 * What a liveness provider concluded about a capture.
 *
 * <p><strong>WHY THE ENUM HAS NO "ERROR" OR "UNKNOWN" MEMBER.</strong> Because a
 * provider that could not answer does not return an outcome — it throws
 * {@link FaceProviderException}. If this enum had a member for "the provider
 * failed", then a failure and a verdict would travel the same path, and every
 * caller would eventually handle them the same way. The distinction is the whole
 * point: a verdict is a statement about a <em>customer</em> and is recorded
 * against them; a failure is a statement about the <em>platform</em> and is
 * retried without telling the customer anything.
 *
 * <p><strong>WHY "NOT LIVE" AND "SPOOF DETECTED" ARE SEPARATE MEMBERS RATHER THAN
 * ONE "FAILED".</strong> Because they are different facts, and a fraud
 * investigation wants them separated. "Not live" says the check could not
 * establish presence — the customer may have been unable to follow the
 * challenge, and the remedy is to ask again. "Spoof detected" says a presentation
 * attack was detected — the remedy is to review, not to ask again. Collapsing
 * them would lose that distinction at the moment it matters most, and would
 * report an attack as an ordinary failure.
 *
 * @see LivenessResult
 */
public enum LivenessOutcome {

    /**
     * The provider established that a live person performed the challenges.
     *
     * <p>Carries no reason code: there is nothing to report against the
     * customer.
     */
    LIVE,

    /**
     * The provider answered, and the answer was that presence was not
     * established.
     *
     * <p>Recorded as {@code LIVENESS_FAILED}. This is a negative VERDICT, not a
     * provider failure — the customer is asked to try again.
     */
    NOT_LIVE,

    /**
     * The provider detected a presentation attack.
     *
     * <p>Recorded as {@code LIVENESS_SPOOF_DETECTED}. This is also a negative
     * verdict, but a different one, and it is not answered by asking the customer
     * to try again.
     */
    SPOOF_DETECTED
}
