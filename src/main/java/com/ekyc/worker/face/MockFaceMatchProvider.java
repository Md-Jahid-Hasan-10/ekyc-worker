package com.ekyc.worker.face;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * A face-match provider for tests.
 *
 * <p><strong>THIS PROVIDER IS NOT PRODUCTION-READY, AND IT SAYS SO IN THREE PLACES.</strong>
 * The three places are: {@link #productionReady()} returns {@code false};
 * {@link #providerName()} returns a name that says what it is; and the guard in
 * {@code FaceConfig} refuses to start the {@code prod} profile with it. The first is the
 * MECHANISM, the second is the WARNING on every stored row, and the third is the
 * ENFORCEMENT.
 *
 * <p><strong>AND THE COST OF GETTING THIS WRONG IS A CUSTOMER CLEARED AS SOMEONE
 * ELSE.</strong> A mocked face match reported as a fact says "the face in the selfie
 * matched the face on the document", when the match was decided by a hash of two byte
 * arrays. A bank that has told its regulator a customer's face was verified against
 * their document has been told something false.
 *
 * <p><strong>WHY THE MOCK COMPARES THE TWO IMAGES' HASHES RATHER THAN ANSWING AT
 * RANDOM.</strong> Because a random answer makes a test that asserts "the pipeline
 * produced a match" true for the wrong reason, and makes a test that asserts "the
 * pipeline recorded FACE_MATCH_BELOW_THRESHOLD" flaky. Hashing the two images gives
 * a DETERMINISTIC answer with the same shape as a real provider's: the same image
 * compared with itself matches, and a different image does not.
 *
 * <p><strong>WHY THE SIMILARITY IS DERIVED FROM THE HASH COMPARISON RATHER THAN BEING
 * 0 OR 1.</strong> Because a real provider returns a continuous score, and a mock that
 * only ever returns 0.0 or 1.0 would never exercise the code path that compares a
 * score against a threshold. The mock produces a score in the same 0..1 range, so the
 * threshold arithmetic under test is the real arithmetic.
 *
 * <p><strong>WHY THE MOCK NEVER THROWS FOR A BELOW-THRESHOLD MATCH.</strong> Because
 * "the faces did not match" is a statement about a customer, and it is a RESULT. A
 * provider that threw for it would make a failed check indistinguishable from a
 * broken provider, and the two need opposite handling: one is recorded against the
 * customer, the other is retried without telling the customer anything.
 */
public class MockFaceMatchProvider implements FaceMatchProvider {

    /**
     * The provider's name.
     *
     * <p><strong>IT SAYS WHAT IT IS.</strong> "mock" appears in the name because the
     * name is recorded on every stored face-match result, and a reviewer reading a row
     * months later must be able to see at a glance that the answer came from a test
     * provider.
     */
    public static final String NAME = "mock-face-match";

    /**
     * The provider's model version.
     */
    public static final String MODEL_VERSION = "mock-1";

    /**
     * The default similarity threshold.
     *
     * <p>The same default the real provider uses, so that a sandbox configured with
     * the default threshold and a sandbox configured with the real threshold behave
     * identically.
     */
    public static final double DEFAULT_THRESHOLD = 0.85d;

    /**
     * The similarity reported when the two images are byte-identical.
     */
    private static final double IDENTICAL_SIMILARITY = 0.99d;

    /**
     * The similarity reported when the two images differ.
     *
     * <p>Deliberately just below the default threshold, so that two different images
     * produce a below-threshold result under the default — a mock whose different
     * images matched would make every negative-path test vacuous.
     */
    private static final double DIFFERENT_SIMILARITY = 0.10d;

    /**
     * The threshold the mock compares against.
     */
    private final double threshold;

    /**
     * Creates a mock with the default threshold.
     */
    public MockFaceMatchProvider() {
        this(DEFAULT_THRESHOLD);
    }

    /**
     * Creates a mock with an explicit threshold.
     *
     * @param threshold the similarity threshold, 0..1
     */
    public MockFaceMatchProvider(double threshold) {
        this.threshold = threshold;
    }

    @Override
    public String providerName() {
        return NAME;
    }

    @Override
    public String modelVersion() {
        return MODEL_VERSION;
    }

    @Override
    public boolean productionReady() {
        return false;
    }

    @Override
    public FaceMatchResult compare(FaceMatchRequest request) {
        boolean sameImage = sameBytes(
                request.selfieBytes(),
                request.documentBytes());

        double similarity = sameImage ? IDENTICAL_SIMILARITY : DIFFERENT_SIMILARITY;
        boolean matched = similarity >= threshold;

        return new FaceMatchResult(
                matched,
                similarity,
                threshold,
                providerName(),
                modelVersion());
    }

    /**
     * Whether two byte arrays are the same image.
     *
     * <p>Hashing rather than comparing arrays element by element, so that the mock
     * behaves like a provider that is handed opaque bytes and cannot see the picture.
     *
     * @param left  the first array; may be {@code null}
     * @param right the second array; may be {@code null}
     * @return {@code true} if the arrays are identical
     */
    private static boolean sameBytes(byte[] left, byte[] right) {
        if (left == null || right == null) {
            return left == right;
        }
        if (left.length != right.length) {
            return false;
        }
        return MessageDigest.isEqual(sha256(left), sha256(right));
    }

    /**
     * The SHA-256 of some bytes.
     *
     * @param bytes the bytes
     * @return the digest
     */
    private static byte[] sha256(byte[] bytes) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(bytes);
        } catch (NoSuchAlgorithmException e) {
            // SHA-256 IS REQUIRED OF EVERY JAVA PLATFORM, so this cannot happen.
            // If it somehow does, a mock that cannot hash cannot compare, and the
            // failure is better said loudly than worked around.
            throw new IllegalStateException(
                    "SHA-256 is unavailable on this platform", e);
        }
    }
}
