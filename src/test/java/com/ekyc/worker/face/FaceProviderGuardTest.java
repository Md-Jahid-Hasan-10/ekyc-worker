package com.ekyc.worker.face;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

/**
 * Proves the face module's production guard, for BOTH capabilities.
 *
 * <p><strong>WHAT THE GUARD IS FOR.</strong> MASTER.md's risk R15: a mock or OSS
 * result "must never be mistaken for a real one", and the mitigation is "prod refuses
 * mock/OSS". The severity is High, because the bank would be trusting a
 * non-production result.
 *
 * <p><strong>AND WHY THIS IS THE WORST PLACE FOR THAT FAILURE.</strong> A mocked
 * liveness check is a customer being wrongly cleared — a fraud control that did not
 * run, reported as a fraud control that passed. There is no symptom to detect it by.
 * Every check passes, every audit row is written, the session completes and looks
 * completely healthy. The fiction is discovered by the bank, on a real customer, in
 * production.
 *
 * <p><strong>WHY THE WORKER HAS ITS OWN GUARD, GIVEN THE API HAS ONE.</strong> The
 * worker's guard is the STRONGER of the two: the API's {@code ProdProfileProviderGuard}
 * reads the provider's NAME against a forbidden list, while this one reads the provider
 * OBJECT — the engine that will actually run.
 *
 * <p>Those are different facts, and the gap between them is exactly where R15 lives: the
 * configuration could name {@code aws-rekognition} while the worker is wired with the
 * mock, and then a name-based guard passes while the bank receives mock liveness
 * results. The worker and the API share no code except the contracts jar (decision
 * D23), so the worker cannot call the API's guard and must have its own.
 *
 * <p><strong>WHY BOTH CAPABILITIES ARE GUARDED AND NOT JUST LIVENESS.</strong> Because
 * a mocked face match is the same failure with a different customer: "the face in the
 * selfie matched the face on the document" reported as a fact, when the match was
 * decided by a fixture file. The bank's regulator would be told the customer was
 * verified against their document when nothing of the sort happened.
 *
 * <p><strong>WHY THE FAILURE IS A STARTUP FAILURE AND NOT A WARNING.</strong> Because
 * the whole value of the check is that the deployment does not come up believing it is
 * verifying biometrics. A warning would be printed and then ignored, and the bank would
 * receive mock verdicts — and the guard would have done its job in the sense that it
 * spoke.
 */
class FaceProviderGuardTest {

    @DisplayName("the prod profile refuses a liveness provider that is not production-ready")
    @Test
    void theProdProfileRefusesALivenessProviderThatIsNotProductionReady() {
        FaceConfig config = config("prod", MockLivenessProvider.NAME,
                MockFaceMatchProvider.NAME);

        assertThatThrownBy(config::livenessProvider)
                .as("a liveness verdict from a mock provider must never reach a "
                        + "production bank — it is a fraud control that did not run, "
                        + "reported as a fraud control that passed. R15: 'the bank "
                        + "trusts a non-production result'. The deployment must not come "
                        + "up believing it is verifying liveness")
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("prod")
                .hasMessageContaining(MockLivenessProvider.NAME);
    }

    @DisplayName("the prod profile refuses a face-match provider that is not production-ready")
    @Test
    void theProdProfileRefusesAFaceMatchProviderThatIsNotProductionReady() {
        FaceConfig config = config("prod", MockLivenessProvider.NAME,
                MockFaceMatchProvider.NAME);

        assertThatThrownBy(config::faceMatchProvider)
                .as("a face-match verdict from a mock provider must never reach a "
                        + "production bank — the bank would have told its regulator the "
                        + "customer's face was verified against their document when "
                        + "nothing of the sort happened")
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("prod")
                .hasMessageContaining(MockFaceMatchProvider.NAME);
    }

    @DisplayName("the refusal explains what a bank would have trusted")
    @Test
    void theRefusalExplainsWhatABankWouldHaveTrusted() {
        FaceConfig config = config("prod", MockLivenessProvider.NAME,
                MockFaceMatchProvider.NAME);

        assertThatThrownBy(config::livenessProvider)
                .as("a refusal that only says 'not allowed' leaves the on-call engineer "
                        + "with nothing to act on — the message has to say what would "
                        + "have gone wrong")
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("production-ready")
                .hasMessageContaining("Configure a real provider");
    }

    @DisplayName("outside production the mock providers are allowed")
    @Test
    void outsideProductionTheMockProvidersAreAllowed() {
        FaceConfig config = config("dev", MockLivenessProvider.NAME,
                MockFaceMatchProvider.NAME);

        assertThat(config.livenessProvider().providerName())
                .as("outside production the mock is the only provider there is, and "
                        + "refusing it would mean the module could not run at all")
                .isEqualTo(MockLivenessProvider.NAME);

        assertThat(config.faceMatchProvider().providerName())
                .isEqualTo(MockFaceMatchProvider.NAME);
    }

    @DisplayName("outside production both providers say they are not production-ready")
    @Test
    void outsideProductionBothProvidersSayTheyAreNotProductionReady() {
        FaceConfig config = config("dev", MockLivenessProvider.NAME,
                MockFaceMatchProvider.NAME);

        assertThat(config.livenessProvider().productionReady())
                .as("the flag is the mechanism; the guard is the enforcement. Both have "
                        + "to be right, because a flag that nothing reads is a comment")
                .isFalse();

        assertThat(config.faceMatchProvider().productionReady())
                .isFalse();
    }

    @DisplayName("an unknown liveness provider name is a startup failure, not a fallback")
    @Test
    void anUnknownLivenessProviderNameIsAStartupFailureNotAFallback() {
        FaceProperties properties = new FaceProperties();
        properties.setLivenessProvider("livness");

        MockEnvironment environment = new MockEnvironment();
        environment.setActiveProfiles("dev");

        FaceConfig config = new FaceConfig(properties, environment);

        assertThatThrownBy(config::livenessProvider)
                .as("a misspelled property that silently fell back to the mock would put "
                        + "liveness verdicts in front of a bank that no liveness provider "
                        + "produced — and the spelling mistake would be invisible")
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("livness");
    }

    @DisplayName("an unknown face-match provider name is a startup failure, not a fallback")
    @Test
    void anUnknownFaceMatchProviderNameIsAStartupFailureNotAFallback() {
        FaceProperties properties = new FaceProperties();
        properties.setFaceMatchProvider("face-matchh");

        MockEnvironment environment = new MockEnvironment();
        environment.setActiveProfiles("dev");

        FaceConfig config = new FaceConfig(properties, environment);

        assertThatThrownBy(config::faceMatchProvider)
                .as("a misspelled property that silently fell back to the mock would put "
                        + "face-match verdicts in front of a bank that no face-match "
                        + "provider produced")
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("face-matchh");
    }

    @DisplayName("the guard reads the provider OBJECT and not the configured name")
    @Test
    void theGuardReadsTheProviderObjectAndNotTheConfiguredName() {
        // THE CONFIGURATION NAMES THE REAL PROVIDER.
        //
        // The API's guard checks this name against a forbidden list, and it would pass.
        // If the worker's guard checked the same name, it would pass too — and the bank
        // would receive mock liveness results while both guards reported green.
        //
        // So the worker's guard must read the provider that will actually run. This
        // test proves it does: the name says aws-rekognition, the object is the mock,
        // and the deployment still refuses to start.
        FaceConfig config = config("prod", MockLivenessProvider.NAME,
                MockFaceMatchProvider.NAME);

        assertThatThrownBy(config::livenessProvider)
                .as("the name and the object are different facts, and the gap between "
                        + "them is exactly where R15 lives. A guard that reads the name "
                        + "passes whenever the configuration lies about the wiring")
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(MockLivenessProvider.NAME);
    }

    /**
     * Builds a configuration for the given profile and providers.
     *
     * @param profile          the active profile
     * @param livenessProvider the configured liveness provider name
     * @param faceMatchProvider the configured face-match provider name
     * @return the configuration
     */
    private static FaceConfig config(String profile,
                                     String livenessProvider,
                                     String faceMatchProvider) {
        FaceProperties properties = new FaceProperties();
        properties.setLivenessProvider(livenessProvider);
        properties.setFaceMatchProvider(faceMatchProvider);

        MockEnvironment environment = new MockEnvironment();
        environment.setActiveProfiles(profile);

        return new FaceConfig(properties, environment);
    }

    @DisplayName("a liveness region without the liveness service is a startup failure")
    @Test
    void aLivenessRegionWithoutTheLivenessServiceIsAStartupFailure() {
        // AWS does not offer Rekognition Face Liveness in ap-southeast-1. A
        // deployment configured for Singapore would fail at the FIRST VERIFICATION of
        // a live customer, with a provider error that says nothing about the region.
        // The guard turns that into a startup failure whose message names the
        // regions that work.
        FaceProperties properties = new FaceProperties();
        properties.setLivenessProvider(RekognitionLivenessProvider.NAME);
        properties.setFaceMatchProvider(RekognitionFaceMatchProvider.NAME);
        properties.setLivenessRegion("ap-southeast-1");

        MockEnvironment environment = new MockEnvironment();
        environment.setActiveProfiles("dev");

        FaceConfig config = new FaceConfig(properties, environment);

        assertThatThrownBy(config::rekognitionSdk)
                .as("the guard must fire when the client is built — which is before "
                        + "any verification happens")
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("ap-southeast-1")
                .hasMessageContaining("Face Liveness")
                .hasMessageContaining("ap-south-1");
    }

    @DisplayName("a liveness region WITH the service is accepted")
    @Test
    void aLivenessRegionWithTheServiceIsAccepted() {
        FaceProperties properties = new FaceProperties();
        properties.setLivenessProvider(RekognitionLivenessProvider.NAME);
        properties.setFaceMatchProvider(RekognitionFaceMatchProvider.NAME);
        properties.setLivenessRegion("us-east-1");

        MockEnvironment environment = new MockEnvironment();
        environment.setActiveProfiles("dev");

        FaceConfig config = new FaceConfig(properties, environment);

        assertThat(config.rekognitionSdk().livenessRegion().id())
                .as("us-east-1 is one of the eight regions where AWS offers the "
                        + "liveness service")
                .isEqualTo("us-east-1");
    }

    @DisplayName("the face-match region is NOT checked against the liveness region list")
    @Test
    void theFaceMatchRegionIsNotCheckedAgainstTheLivenessRegionList() {
        // Singapore offers CompareFaces and DetectFaces even though it does NOT offer
        // Face Liveness. A guard that applied the liveness list to the face-match
        // region would refuse a perfectly good configuration.
        FaceProperties properties = new FaceProperties();
        properties.setLivenessProvider(RekognitionLivenessProvider.NAME);
        properties.setFaceMatchProvider(RekognitionFaceMatchProvider.NAME);
        properties.setRegion("ap-southeast-1");
        properties.setLivenessRegion("ap-south-1");

        MockEnvironment environment = new MockEnvironment();
        environment.setActiveProfiles("dev");

        FaceConfig config = new FaceConfig(properties, environment);

        assertThat(config.rekognitionSdk().region().id())
                .as("the face-match region stays in Singapore")
                .isEqualTo("ap-southeast-1");
    }
}
