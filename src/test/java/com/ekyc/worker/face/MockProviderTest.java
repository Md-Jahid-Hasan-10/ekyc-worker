package com.ekyc.worker.face;

import static org.assertj.core.api.Assertions.assertThat;

import com.ekyc.contracts.domain.ReasonCode;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Proves the mock providers behave like providers.
 *
 * <p><strong>WHY THE MOCKS ARE TESTED AT ALL, WHEN THEY ARE "JUST MOCKS".</strong>
 * Because the mock is the substrate of every sandbox test, and every assertion in
 * those tests is an assertion ABOUT the mock's answer. If the mock answered at
 * random, or answered "live" for a capture with no challenges, the sandbox tests
 * would still pass — for the wrong reason — and the reason code they recorded would
 * be an accident. The mock is the instrument, and an instrument that does not do what
 * it claims measures nothing.
 *
 * <p><strong>AND WHY THE THREE THINGS THAT ARE ASSERTED HERE ARE THE THREE THINGS
 * THAT MATTER.</strong> The name says "mock", the flag says "not production-ready",
 * and the answer is DETERMINISTIC and follows from the input's evidence. The third
 * is the one a naive mock gets wrong.
 */
class MockProviderTest {

    @DisplayName("the mock liveness provider says what it is in three places")
    @Test
    void theMockLivenessProviderSaysWhatItIsInThreePlaces() {
        MockLivenessProvider provider = new MockLivenessProvider();

        // THE MECHANISM.
        assertThat(provider.productionReady())
                .as("the mock must report that it is not production-ready — this is "
                        + "the flag the prod guard reads")
                .isFalse();

        // THE WARNING, RECORDED ON EVERY ROW.
        assertThat(provider.providerName())
                .as("the name is written to every stored liveness result, so it must "
                        + "say that the answer came from a test provider")
                .contains("mock");

        assertThat(provider.modelVersion())
                .as("the model version is stored beside the name, and 'mock-1' says "
                        + "the same thing")
                .contains("mock");
    }

    @DisplayName("the mock face-match provider says what it is in three places")
    @Test
    void theMockFaceMatchProviderSaysWhatItIsInThreePlaces() {
        MockFaceMatchProvider provider = new MockFaceMatchProvider();

        assertThat(provider.productionReady())
                .as("the mock must report that it is not production-ready — this is "
                        + "the flag the prod guard reads")
                .isFalse();

        assertThat(provider.providerName())
                .as("the name is written to every stored face-match result, so it must "
                        + "say that the answer came from a test provider")
                .contains("mock");

        assertThat(provider.modelVersion())
                .as("the model version is stored beside the name, and 'mock-1' says "
                        + "the same thing")
                .contains("mock");
    }

    @DisplayName("the mock liveness provider answers LIVE when every challenge happened")
    @Test
    void theMockLivenessProviderAnswersLiveWhenEveryChallengeHappened() {
        LivenessResult result = new MockLivenessProvider().assess(livenessRequest(
                List.of(
                        new ChallengeMeasurement("BLINK", 0.80d, true),
                        new ChallengeMeasurement("TURN_HEAD", 0.60d, true))));

        assertThat(result.outcome())
                .as("both challenges registered above the detection threshold, so the "
                        + "capture is live")
                .isEqualTo(LivenessOutcome.LIVE);

        assertThat(result.reasonCode())
                .as("a live customer has no reason code — there is nothing wrong with "
                        + "them")
                .isNull();

        assertThat(result.providerName())
                .isEqualTo(MockLivenessProvider.NAME);

        assertThat(result.modelVersion())
                .isEqualTo(MockLivenessProvider.MODEL_VERSION);
    }

    @DisplayName("the mock liveness provider answers NOT_LIVE when a challenge did not happen")
    @Test
    void theMockLivenessProviderAnswersNotLiveWhenAChallengeDidNotHappen() {
        LivenessResult result = new MockLivenessProvider().assess(livenessRequest(
                List.of(
                        new ChallengeMeasurement("BLINK", 0.05d, false),
                        new ChallengeMeasurement("TURN_HEAD", 0.90d, true))));

        assertThat(result.outcome())
                .as("one challenge was measured and did not register — the customer "
                        + "was asked to blink and the blink did not happen. That is a "
                        + "NOT_LIVE, not a spoof")
                .isEqualTo(LivenessOutcome.NOT_LIVE);

        assertThat(result.reasonCode())
                .as("a not-live customer carries the liveness-failed reason code")
                .isEqualTo(ReasonCode.LIVENESS_FAILED);
    }

    @DisplayName("the mock liveness provider answers SPOOF_DETECTED when nothing was challenged")
    @Test
    void theMockLivenessProviderAnswersSpoofDetectedWhenNothingWasChallenged() {
        LivenessResult result = new MockLivenessProvider()
                .assess(livenessRequest(List.of()));

        assertThat(result.outcome())
                .as("no challenge was ever measured — the capture was never "
                        + "challenged, so there is no evidence of presence at all")
                .isEqualTo(LivenessOutcome.SPOOF_DETECTED);

        assertThat(result.reasonCode())
                .isEqualTo(ReasonCode.LIVENESS_SPOOF_DETECTED);
    }

    @DisplayName("the mock liveness provider answers the same way every time")
    @Test
    void theMockLivenessProviderAnswersTheSameWayEveryTime() {
        MockLivenessProvider provider = new MockLivenessProvider();

        List<ChallengeMeasurement> measurements = List.of(
                new ChallengeMeasurement("BLINK", 0.80d, true));

        LivenessResult first = provider.assess(livenessRequest(measurements));
        LivenessResult second = provider.assess(livenessRequest(measurements));

        assertThat(second.outcome())
                .as("a random mock makes every sandbox assertion flaky and every "
                        + "recorded reason code an accident")
                .isEqualTo(first.outcome());

        assertThat(second.score())
                .isEqualTo(first.score());
    }

    @DisplayName("the mock face-match provider matches two identical images")
    @Test
    void theMockFaceMatchProviderMatchesTwoIdenticalImages() {
        byte[] image = "the same selfie and the same document".getBytes();

        FaceMatchResult result = new MockFaceMatchProvider()
                .compare(faceMatchRequest(image, image));

        assertThat(result.matched())
                .as("the same bytes are the same image")
                .isTrue();

        assertThat(result.reasonCode())
                .as("a matched customer has no reason code")
                .isNull();

        assertThat(result.similarity())
                .as("the similarity must be a real number in the 0..1 range, not a "
                        + "boolean, so the threshold arithmetic is exercised")
                .isGreaterThanOrEqualTo(result.threshold());
    }

    @DisplayName("the mock face-match provider does not match two different images")
    @Test
    void theMockFaceMatchProviderDoesNotMatchTwoDifferentImages() {
        FaceMatchResult result = new MockFaceMatchProvider()
                .compare(faceMatchRequest(
                        "the selfie".getBytes(),
                        "a completely different document".getBytes()));

        assertThat(result.matched())
                .as("different bytes are a different image, and the mock's different "
                        + "images must fall below the default threshold — a mock "
                        + "whose different images matched would make every negative-"
                        + "path test vacuous")
                .isFalse();

        assertThat(result.reasonCode())
                .as("a customer whose face did not match carries the below-threshold "
                        + "reason code")
                .isEqualTo(ReasonCode.FACE_MATCH_BELOW_THRESHOLD);

        assertThat(result.similarity())
                .as("the score and the verdict must not disagree — the database's CHECK "
                        + "constraint exists to guarantee exactly that")
                .isLessThan(result.threshold());
    }

    @DisplayName("the mock face-match provider answers the same way every time")
    @Test
    void theMockFaceMatchProviderAnswersTheSameWayEveryTime() {
        MockFaceMatchProvider provider = new MockFaceMatchProvider();

        byte[] selfie = "a selfie".getBytes();
        byte[] document = "a document".getBytes();

        FaceMatchResult first = provider.compare(faceMatchRequest(selfie, document));
        FaceMatchResult second = provider.compare(faceMatchRequest(selfie, document));

        assertThat(second.matched()).isEqualTo(first.matched());
        assertThat(second.similarity()).isEqualTo(first.similarity());
    }

    /**
     * Builds a liveness request with the given measurements.
     *
     * @param measurements the client's measurements
     * @return the request
     */
    private static LivenessRequest livenessRequest(
            List<ChallengeMeasurement> measurements) {
        return new LivenessRequest(
                UUID.randomUUID(),
                UUID.randomUUID(),
                UUID.randomUUID(),
                "a frame".getBytes(),
                "a frame sha",
                measurements);
    }

    /**
     * Builds a face-match request.
     *
     * @param selfie   the selfie bytes
     * @param document the document bytes
     * @return the request
     */
    private static FaceMatchRequest faceMatchRequest(byte[] selfie, byte[] document) {
        return new FaceMatchRequest(
                UUID.randomUUID(),
                UUID.randomUUID(),
                UUID.randomUUID(),
                selfie,
                "a selfie sha",
                document,
                "a document sha");
    }
}
