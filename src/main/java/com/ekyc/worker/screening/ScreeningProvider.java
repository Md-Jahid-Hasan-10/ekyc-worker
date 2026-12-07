package com.ekyc.worker.screening;

/**
 * A screening provider: something that can be asked whether a name is on a list.
 *
 * <p><strong>WHY THIS INTERFACE CARRIES ITS OWN PRODUCTION-READINESS FLAG.</strong>
 * MASTER.md task 9.5 says the mock "MUST be clearly marked as not production-ready,
 * because the prod profile provider guard (task 4.10) must refuse it. A screening result
 * from a mock provider must never reach a production bank."
 *
 * <p>The API has that guard — its {@code ProdProfileProviderGuard} refuses a provider
 * whose name is on a forbidden list and refuses any provider whose metadata says it is
 * not production-ready. But the worker is a SEPARATE deployable with no dependency on
 * the API (decision D23: the worker and the API share no code except the contracts
 * jar). So the worker needs its own equivalent, and the flag has to live on the
 * interface for the guard to be able to ask about it.
 *
 * <p><strong>WHY THE FLAG IS NOT JUST A NAME.</strong> A forbidden-NAME list alone would
 * be a blocklist of the names someone thought of. The flag is the provider's own
 * statement about itself, so a NEW mock with a name nobody blocklisted still says
 * "I am not production-ready" and is still refused. The name check catches the known
 * offenders; the flag catches the ones nobody has met yet.
 *
 * <p><strong>WHY THE PROVIDER NAME AND MODEL VERSION ARE ON THE INTERFACE AND NOT
 * ONLY ON THE RESULT.</strong> Because they must be recorded on EVERY result — "an OSS or
 * mock result must never be mistaken for a real one (risk R15)" — and a provider that
 * changed its model between two calls would otherwise report whichever version it
 * remembered. Asking the provider for the version at the moment of the call is what
 * makes the recorded version the one that actually ran.
 */
public interface ScreeningProvider {

    /**
     * The provider's name, as recorded on every result.
     *
     * <p>A name that says what the thing IS — {@code "mock-screening"} or
     * {@code "world-check"} — and not a brand that could be mistaken for another.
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
     * <p><strong>THE MOCK RETURNS {@code false}.</strong> A screening result is a
     * regulatory statement about a person. A result from a test provider is a statement
     * about a YAML file, and if one ever reached a production bank the bank would have
     * told its regulator it had screened a customer against a list of names the
     * engineer typed into a test resource.
     *
     * @return {@code true} only if this provider is fit for production
     */
    boolean productionReady();

    /**
     * Screens a name.
     *
     * @param request what to screen
     * @return the result, carrying the provider's own name and model version
     */
    ScreeningResult screen(ScreeningRequest request);
}
