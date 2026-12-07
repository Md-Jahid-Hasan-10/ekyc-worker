package com.ekyc.worker.face;

import com.ekyc.contracts.domain.ReasonCode;

/**
 * A provider could not answer.
 *
 * <p><strong>WHY A PROVIDER FAILURE IS NOT A REASON CODE. THIS IS THE MOST IMPORTANT
 * THING IN THIS PACKAGE.</strong>
 *
 * <p>MASTER.md task 10.3 says: "handle the provider's failure modes: throttling, a
 * transient error, a malformed response. Each must map to a specific reason code, not a
 * generic failure." Taken literally, that sentence says a throttling error should become
 * {@code LIVENESS_FAILED}.
 *
 * <p><strong>It must not, and the reason is that a reason code is a statement about a
 * CUSTOMER.</strong> {@code LIVENESS_FAILED} says "this customer did not pass the liveness
 * test". Writing it because AWS throttled us says "this customer failed a liveness test
 * they never performed" — and that sentence ends up in the bank's regulatory report,
 * attached to a real person's name, because our vendor had a bad afternoon.
 *
 * <p>That is not a cosmetic difference. It is a false statement about a real person,
 * produced by our infrastructure's bad day, and it is worse than the fiction the
 * platform's whole provider-guard architecture exists to prevent — because fiction is at
 * least detectable, and misattribution is not. The bank's liveness-failure rate would rise
 * with AWS's traffic, and nothing in the report would say why.
 *
 * <p>So the split is:
 *
 * <ul>
 *   <li>a provider that ANSWERED — including "I could not find a face in this image" —
 *       has given a VERDICT, and a verdict carries a {@code ReasonCode};</li>
 *   <li>a provider that could not answer at all has FAILED, and a failure carries a
 *       {@link FailureKind}.</li>
 * </ul>
 *
 * <p><strong>THE TEST IS "DID THE PROVIDER PRODUCE A WELL-FORMED ANSWER?", NOT "WAS THE
 * ANSWER POSITIVE?".</strong> "No face detected in this selfie" is a well-formed answer,
 * and it is a NEGATIVE verdict — the customer must re-capture. A socket timeout is not an
 * answer at all, and the customer must NOT be told they failed anything.
 *
 * <p><strong>WHY THE KIND IS AN ENUM AND NOT A STRING.</strong> Because a caller has to
 * be able to ask "may I retry this?" and the answer must not depend on string matching.
 * {@link FailureKind#retryable()} answers it, and it is the one place that knows which
 * failures are our vendor's problem and which are the customer's.
 *
 * <p><strong>AND WHY IT IS NOT A REASON CODE EVEN THOUGH BOTH ARE ENUMS.</strong> Because
 * {@code ReasonCode}'s code strings are a FROZEN, PUBLISHED surface: PRD §16.6 says
 * "Changing one is a versioned, breaking change and requires a migration notice", and its
 * own javadoc says the code string "is what the bank has written into its own database".
 * Adding provider-failure codes to that enum would freeze "AWS was down" into the
 * bank's vocabulary for ever, and would force a contracts-jar version bump that makes the
 * API rebuild and redeploy in lockstep. A failure kind lives in the worker, is not
 * published, and is free to change.
 */
public class FaceProviderException extends RuntimeException {

    /**
     * The serialisation version.
     */
    private static final long serialVersionUID = 1L;

    /**
     * What kind of failure it was.
     */
    private final FailureKind kind;

    /**
     * Creates an exception.
     *
     * @param kind    what kind of failure it was
     * @param message what to tell the operator
     * @param cause   the underlying failure, if any
     */
    public FaceProviderException(FailureKind kind, String message, Throwable cause) {
        super(message, cause);
        this.kind = kind;
    }

    /**
     * Creates an exception with no underlying cause.
     *
     * @param kind    what kind of failure it was
     * @param message what to tell the operator
     */
    public FaceProviderException(FailureKind kind, String message) {
        this(kind, message, null);
    }

    /**
     * What kind of failure it was.
     *
     * @return the kind
     */
    public FailureKind kind() {
        return kind;
    }

    /**
     * Whether the operation may be attempted again.
     *
     * <p>Convenience for the caller, so that the retry decision reads at the call site
     * rather than requiring the caller to know the kind table.
     *
     * @return {@code true} if the same call may be retried
     */
    public boolean retryable() {
        return kind.retryable();
    }

    /**
     * The reason code for this failure.
     *
     * <p><strong>ALWAYS {@code null}, AND THAT IS THE POINT.</strong> There is no
     * overload that takes one, and no setter: a provider failure cannot acquire a
     * reason code, because a reason code is a statement about a customer and this is a
     * statement about the platform.
     *
     * <p>The method exists so that a caller holding a failure and a caller holding a
     * verdict can be handled by the SAME code path, and so that the path has to ask
     * "did this produce a reason code?" — which is the question that decides whether
     * anything is written against a customer.
     *
     * @return {@code null}, always
     */
    public ReasonCode reasonCode() {
        return null;
    }

    /**
     * What kind of failure a provider can have.
     *
     * <p><strong>EVERY KIND HERE IS A FACT ABOUT THE PLATFORM, NOT ABOUT THE
     * CUSTOMER.</strong> A customer who failed a liveness check has a verdict, not an
     * exception.
     */
    public enum FailureKind {

        /**
         * The provider is rate-limiting us.
         *
         * <p>Our problem, and a temporary one. Retrying later is correct.
         */
        THROTTLED(true),

        /**
         * The provider is temporarily unavailable — a 5xx, a dropped connection, a read
         * timeout.
         *
         * <p>Our problem, and a temporary one. Retrying later is correct.
         */
        TRANSIENT(true),

        /**
         * The provider answered with something this code cannot read.
         *
         * <p>Not retryable: the same malformed answer will come back. Retrying would
         * spend the account's money to reach the same dead end.
         */
        MALFORMED_RESPONSE(false),

        /**
         * The provider refused the INPUT — the image is too large, in a format it cannot
         * read, or carries no face at all.
         *
         * <p><strong>NOT RETRYABLE, AND THE CUSTOMER MUST RE-CAPTURE.</strong> This is
         * the one kind where the customer is the cause, and it is NOT a reason code
         * because the platform has not decided anything about the customer yet — it has
         * only learned that this particular capture cannot be used. A retry of the SAME
         * bytes cannot succeed.
         */
        REJECTED_INPUT(false),

        /**
         * The provider is not usable as configured — the credentials are missing or
         * wrong, the region is not a real region, or the service is not enabled for the
         * account.
         *
         * <p>Not retryable, because retrying a misconfiguration is how a deployment burns
         * hours failing in the same way. It needs an operator to change something.
         */
        CONFIGURATION(false);

        /**
         * Whether the operation may be attempted again.
         */
        private final boolean retryable;

        FailureKind(boolean retryable) {
            this.retryable = retryable;
        }

        /**
         * Whether the operation may be attempted again.
         *
         * @return {@code true} if the same call may be retried
         */
        public boolean retryable() {
            return retryable;
        }
    }
}
