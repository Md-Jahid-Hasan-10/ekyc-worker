package com.ekyc.worker.face;

/**
 * A liveness provider for tests.
 *
 * <p><strong>THIS PROVIDER IS NOT PRODUCTION-READY, AND IT SAYS SO IN THREE PLACES.</strong>
 * The three places are: {@link #productionReady()} returns {@code false};
 * {@link #providerName()} returns a name that says what it is; and the guard in
 * {@code FaceConfig} refuses to start the {@code prod} profile with it. The first is the
 * MECHANISM, the second is the WARNING on every stored row, and the third is the
 * ENFORCEMENT. One of them alone would not be enough: a flag that nothing reads is a
 * comment, and a name alone is a blocklist entry someone has to remember to add.
 *
 * <p><strong>AND THIS IS THE CAPABILITY WHERE A MOCK IN PRODUCTION IS WORST.</strong> A
 * mocked liveness check is a customer being wrongly cleared — a fraud control that did
 * not run, reported as a fraud control that passed. There is no symptom to detect it by.
 * Every check passes, every audit row is written, the session completes and looks
 * completely healthy. The fiction is discovered by the bank, on a real customer, in
 * production.
 *
 * <p><strong>WHY THE MOCK DECIDES FROM THE CLIENT'S MEASUREMENTS RATHER THAN AT
 * RANDOM.</strong> Because a mock that answers at random makes a test that asserts
 * "the pipeline produced a liveness result" true for the wrong reason, and makes a
 * test that asserts "the pipeline recorded NOT_LIVE" flaky. The measurements are
 * EVIDENCE that the browser supplied, and the mock applies a simple threshold to
 * them, exactly as a real provider would. A test can therefore say "no blink was
 * measured" and get a deterministic NOT_LIVE.
 *
 * <p><strong>WHY THE MOCK REPORTS A SPOOF WHEN A CHALLENGE WAS SKIPPED ENTIRELY.</strong>
 * Because "the client never measured a challenge" and "the client measured a
 * challenge and nothing happened" are different facts, and a mock that collapsed them
 * would never exercise the SPOOF_DETECTED path. A sequence with no measurements at
 * all is a capture that was never challenged.
 *
 * <p><strong>WHY THE MOCK NEVER THROWS FOR A NEGATIVE VERDICT.</strong> Because "not
 * live" is an ANSWER, and a provider that threw when the customer failed would make a
 * failed check indistinguishable from a broken provider. The two need opposite
 * handling: one is recorded against the customer, the other is retried without telling
 * the customer anything. The mock's negative verdicts are verdicts.
 */
public class MockLivenessProvider implements LivenessProvider {

    /**
     * The provider's name.
     *
     * <p><strong>IT SAYS WHAT IT IS.</strong> "mock" appears in the name because the
     * name is recorded on every stored liveness result, and a reviewer reading a row
     * months later must be able to see at a glance that the answer came from a test
     * provider.
     */
    public static final String NAME = "mock-liveness";

    /**
     * The provider's model version.
     */
    public static final String MODEL_VERSION = "mock-1";

    /**
     * The motion magnitude at or above which the mock calls a challenge detected.
     *
     * <p>Deliberately a plain constant rather than configuration: a mock whose
     * threshold can be tuned from YAML has one more thing that can be wrong in a
     * sandbox, and the point of the mock is to be obviously fake.
     */
    private static final double DETECTION_THRESHOLD = 0.30d;

    /**
     * The score reported for a live verdict.
     */
    private static final double LIVE_SCORE = 0.99d;

    /**
     * The score reported for a not-live verdict.
     */
    private static final double NOT_LIVE_SCORE = 0.05d;

    /**
     * The score reported for a detected spoof.
     */
    private static final double SPOOF_SCORE = 0.95d;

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
    public LivenessResult assess(LivenessRequest request) {
        if (request == null || request.measurements() == null
                || request.measurements().isEmpty()) {
            // NO CHALLENGE WAS EVER MEASURED.
            //
            // This is not a broken provider and it is not a plain "not live" either.
            // The capture was never challenged, so there is nothing to judge and
            // nothing the customer did wrong — but there is also no evidence of
            // presence. The mock reports it as a spoof, which is the outcome that
            // says "this capture cannot be relied on", and it is the only way the
            // SPOOF_DETECTED path gets exercised at all.
            return new LivenessResult(
                    LivenessOutcome.SPOOF_DETECTED,
                    providerName(),
                    modelVersion(),
                    SPOOF_SCORE);
        }

        boolean everyChallengeDetected = request.measurements().stream()
                .allMatch(measurement -> measurement.motion() >= DETECTION_THRESHOLD);

        if (everyChallengeDetected) {
            return new LivenessResult(
                    LivenessOutcome.LIVE,
                    providerName(),
                    modelVersion(),
                    LIVE_SCORE);
        }

        // AT LEAST ONE CHALLENGE WAS MEASURED AND DID NOT HAPPEN.
        //
        // This is a NOT_LIVE, not a spoof: the customer was asked to blink and the
        // blink did not register. The remedy is to ask again, which is a different
        // remedy from the one a detected spoof gets.
        return new LivenessResult(
                LivenessOutcome.NOT_LIVE,
                providerName(),
                modelVersion(),
                NOT_LIVE_SCORE);
    }
}
