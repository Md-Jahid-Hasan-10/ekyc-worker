package com.ekyc.worker.face;

/**
 * A face-match provider: something that can be asked whether two faces are the same
 * person.
 *
 * <p><strong>WHY THIS INTERFACE HAS THE SAME SHAPE AS THE LIVENESS ONE.</strong> Because
 * MASTER.md task 10.3's headline constraint is "One SDK, two capabilities" — liveness
 * and face match share the Rekognition client and the credentials. Two interfaces with
 * the same shape are what make that sharing invisible to a caller: a caller that holds a
 * {@code FaceMatchProvider} cannot tell whether the thing behind it shares a client with
 * the liveness provider, and does not need to.
 *
 * <p>And the shape is not an accident of convenience. Both capabilities share the three
 * facts that must be recorded on every result — the provider's name, its model version,
 * and whether it may be trusted with a real customer's biometric data — because both are
 * the same kind of fact about the same kind of decision. A face-match result and a
 * liveness result are both statements about a NAMED PERSON produced by an EXTERNAL
 * VENDOR, and both carry the same obligation under risk R15.
 *
 * <p><strong>WHY THE READINESS FLAG IS HERE.</strong> For the same reason as on
 * {@link LivenessProvider}: a mock face match is a customer wrongly cleared — "the face
 * in the selfie matched the face on the document" reported as a fact, when the match was
 * decided by a fixture file. The API's {@code ProdProfileProviderGuard} cannot see this
 * worker's beans (decision D23 — the worker and the API are separate deployables that
 * share no code but the contracts jar), so the worker's own guard reads the provider
 * OBJECT that will actually run.
 *
 * <p><strong>WHY A PROVIDER FAILURE IS AN EXCEPTION AND A BELOW-THRESHOLD MATCH IS A
 * RESULT.</strong> Because they are different facts about different things. A similarity
 * of 0.4 is a statement about the customer, and it carries
 * {@code FACE_MATCH_BELOW_THRESHOLD}. A socket timeout is a statement about AWS, and it
 * carries a {@link FaceProviderException.FailureKind}. Collapsing them would tell the
 * bank that a customer failed a biometric check that was never performed.
 */
public interface FaceMatchProvider {

    /**
     * The provider's name, as recorded on every result.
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
     * <p><strong>THE MOCK RETURNS {@code false}.</strong> A face-match verdict is
     * biometric evidence about a named person. A verdict from a test provider is a
     * statement about a fixture, and if one ever reached a production bank the bank
     * would have told its regulator that a customer's face was verified against their
     * document when nothing of the sort happened.
     *
     * @return {@code true} only if this provider is fit for production
     */
    boolean productionReady();

    /**
     * Compares a captured face with the face on a document.
     *
     * @param request what to compare
     * @return the result, carrying the provider's own name and model version
     * @throws FaceProviderException if the provider could not answer — never because the
     *                               faces did not match, which is a result
     */
    FaceMatchResult compare(FaceMatchRequest request);
}
