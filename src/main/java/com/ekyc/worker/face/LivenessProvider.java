package com.ekyc.worker.face;

/**
 * A liveness provider: something that can be asked whether the person in a capture is
 * really there.
 *
 * <p><strong>WHY THIS INTERFACE CARRIES ITS OWN PRODUCTION-READINESS FLAG.</strong>
 * MASTER.md's capability 12 says every external capability sits behind an interface with
 * a Dummy and a Real implementation, swappable "by configuration, with no code change",
 * and MASTER.md's risk R15 says the mitigation is "prod refuses mock/OSS" — because "a
 * mock result is well-formed and completely fictitious, so nothing downstream can tell it
 * from a real one".
 *
 * <p><strong>AND LIVENESS IS THE CAPABILITY WHERE THAT FAILURE IS WORST.</strong> A
 * mocked liveness check is a customer being wrongly cleared — a fraud control that did
 * not run, reported as a fraud control that passed. There is no symptom to detect it by.
 * Every check passes, every audit row is written, the session completes and looks
 * completely healthy. The fiction is discovered by the bank, on a real customer, in
 * production.
 *
 * <p>The API has a {@code ProdProfileProviderGuard} that refuses a provider whose name
 * is on a forbidden list and refuses any provider whose metadata says it is not
 * production-ready. But the worker is a SEPARATE deployable with no dependency on the
 * API (decision D23: the worker and the API share no code except the contracts jar). So
 * the worker needs its own guard, and the flag has to live on the interface for the guard
 * to be able to ask about it.
 *
 * <p><strong>WHY THE FLAG IS NOT JUST A NAME.</strong> A forbidden-NAME list alone would
 * be a blocklist of the names somebody thought of. The flag is the provider's own
 * statement about itself, so a NEW mock with a name nobody blocklisted still says "I am
 * not production-ready" and is still refused. The name check catches the known
 * offenders; the flag catches the ones nobody has met yet.
 *
 * <p><strong>WHY THE PROVIDER NAME AND MODEL VERSION ARE HERE AND NOT ONLY ON THE
 * RESULT.</strong> Because they must be recorded on EVERY result — "an OSS or mock
 * result must never be mistaken for a real one (risk R15)" — and a provider that changed
 * its model between two calls would otherwise report whichever version it remembered.
 * Asking the provider for the version at the moment of the call is what makes the recorded
 * version the one that actually ran.
 *
 * <p><strong>WHY THE PROVIDER RETURNS A VERDICT AND DOES NOT THROW FOR A NEGATIVE
 * RESULT.</strong> Because "this person is not live" is an ANSWER. A provider that threw
 * when the customer failed would make a failed check indistinguishable from a broken
 * provider, and the two need opposite handling: one is recorded against the customer,
 * the other is retried without telling the customer anything. See
 * {@link FaceProviderException}.
 */
public interface LivenessProvider {

    /**
     * The provider's name, as recorded on every result.
     *
     * <p>A name that says what the thing IS — {@code "mock-liveness"} or
     * {@code "aws-rekognition"} — and not a brand that could be mistaken for another.
     *
     * @return the provider name
     */
    String providerName();

    /**
     * The provider's model version, as recorded on every result.
     *
     * @return the model version
     */
    String modelVersion();

    /**
     * Whether this provider may be used in production.
     *
     * <p><strong>THE MOCK RETURNS {@code false}.</strong> A liveness verdict is a
     * statement that a person is who they claim to be. A verdict from a test provider is
     * a statement about a byte array, and if one ever reached a production bank the bank
     * would have told its regulator it verified a customer's presence, when no liveness
     * check ever ran.
     *
     * @return {@code true} only if this provider is fit for production
     */
    boolean productionReady();

    /**
     * Assesses whether the person in the capture is really there.
     *
     * @param request what to assess
     * @return the verdict, carrying the provider's own name and model version
     * @throws FaceProviderException if the provider could not answer — never because the
     *                               customer failed the check, which is a verdict
     */
    LivenessResult assess(LivenessRequest request);
}
