package com.ekyc.worker.face;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

/**
 * Proves that ONE SDK client serves BOTH capabilities.
 *
 * <p><strong>WHY THIS IS THE HEADLINE CONSTRAINT AND NOT A DETAIL.</strong> MASTER.md
 * task 10.3 says: "liveness and face match share the SDK and the credentials — one
 * client, two capabilities."
 *
 * <p>Two clients would mean two credential chains resolving separately, two connection
 * pools, and two places to change a region or a timeout. But the deeper reason is
 * VISIBILITY: a caller that holds a {@code FaceMatchProvider} cannot tell whether the
 * thing behind it shares a client with the liveness provider, and does not need to.
 * That only holds if the sharing is real, and a test is what makes it real rather than
 * merely intended.
 */
class RekognitionClientSharingTest {

    @DisplayName("both providers are given the SAME SDK client instance")
    @Test
    void bothProvidersAreGivenTheSameSdkClientInstance() {
        FaceConfig config = config("dev");

        LivenessProvider liveness = config.livenessProvider();
        FaceMatchProvider faceMatch = config.faceMatchProvider();

        // The RECOGNITION providers are the ones that share the client — the mocks
        // hold no client at all, so the test configures both capabilities to use the
        // real provider and inspects what they were given.
        assertThat(liveness)
                .as("the liveness provider must be the real one for this test to mean "
                        + "anything — the mock holds no client")
                .isInstanceOf(RekognitionLivenessProvider.class);

        assertThat(faceMatch)
                .isInstanceOf(RekognitionFaceMatchProvider.class);

        assertThat(clientOf((RekognitionLivenessProvider) liveness))
                .as("'one SDK, two capabilities' means ONE instance. Two clients would "
                        + "mean two credential chains and two connection pools")
                .isSameAs(clientOf((RekognitionFaceMatchProvider) faceMatch));
    }

    @DisplayName("the configuration builds the client once and reuses it")
    @Test
    void theConfigurationBuildsTheClientOnceAndReusesIt() {
        FaceConfig config = config("dev");

        assertThat(config.rekognitionSdk())
                .as("the bean and the providers must all see the same instance — "
                        + "otherwise the client would be built once per provider, which "
                        + "is exactly the two-client failure this test exists to catch")
                .isSameAs(config.rekognitionSdk());

        assertThat(config.rekognitionSdk())
                .isSameAs(config.sharedRekognitionSdk());
    }

    @DisplayName("the real providers report the same provider name and model version")
    @Test
    void theRealProvidersReportTheSameProviderNameAndModelVersion() {
        FaceConfig config = config("dev");

        LivenessProvider liveness = config.livenessProvider();
        FaceMatchProvider faceMatch = config.faceMatchProvider();

        assertThat(liveness.providerName())
                .as("both capabilities are answered by the same vendor, and every "
                        + "recorded result says which vendor produced it")
                .isEqualTo(faceMatch.providerName());

        assertThat(liveness.modelVersion())
                .as("the model version is recorded on every result, and both "
                        + "capabilities run on the same SDK version")
                .isEqualTo(faceMatch.modelVersion());
    }

    @DisplayName("the real providers say they are production-ready and the mocks do not")
    @Test
    void theRealProvidersSayTheyAreProductionReadyAndTheMocksDoNot() {
        FaceConfig real = config("dev", RekognitionLivenessProvider.NAME,
                RekognitionFaceMatchProvider.NAME);

        assertThat(real.livenessProvider().productionReady())
                .as("the prod guard reads this flag, so the real provider must say true")
                .isTrue();

        assertThat(real.faceMatchProvider().productionReady()).isTrue();

        FaceConfig mock = config("dev", MockLivenessProvider.NAME,
                MockFaceMatchProvider.NAME);

        assertThat(mock.livenessProvider().productionReady()).isFalse();
        assertThat(mock.faceMatchProvider().productionReady()).isFalse();
    }

    /**
     * The client the given provider holds.
     *
     * @param provider the provider
     * @return the client
     */
    private static RekognitionSdk clientOf(RekognitionLivenessProvider provider) {
        return provider.rekognitionSdk();
    }

    /**
     * The client the given provider holds.
     *
     * @param provider the provider
     * @return the client
     */
    private static RekognitionSdk clientOf(RekognitionFaceMatchProvider provider) {
        return provider.rekognitionSdk();
    }

    /**
     * Builds a configuration using the real providers.
     *
     * @param profile the active profile
     * @return the configuration
     */
    private static FaceConfig config(String profile) {
        return config(profile, RekognitionLivenessProvider.NAME,
                RekognitionFaceMatchProvider.NAME);
    }

    /**
     * Builds a configuration for the given profile and providers.
     *
     * @param profile           the active profile
     * @param livenessProvider  the configured liveness provider name
     * @param faceMatchProvider the configured face-match provider name
     * @return the configuration
     */
    private static FaceConfig config(String profile,
                                     String livenessProvider,
                                     String faceMatchProvider) {
        FaceProperties properties = new FaceProperties();
        properties.setLivenessProvider(livenessProvider);
        properties.setFaceMatchProvider(faceMatchProvider);
        properties.setLivenessOutputBucket("test-bucket");

        MockEnvironment environment = new MockEnvironment();
        environment.setActiveProfiles(profile);

        return new FaceConfig(properties, environment);
    }
}
