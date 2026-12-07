package com.ekyc.worker.screening;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

/**
 * Proves the screening module's production guard.
 *
 * <p><strong>WHAT THE GUARD IS FOR.</strong> MASTER.md task 9.5: the mock provider
 * "MUST be clearly marked as not production-ready, because the prod profile provider
 * guard (task 4.10) must refuse it. A screening result from a mock provider must never
 * reach a production bank." And R15's mitigation is "prod refuses mock/OSS" — the
 * severity is High, because the bank would be trusting a non-production result.
 *
 * <p><strong>WHY THE WORKER HAS ITS OWN GUARD, GIVEN THE API HAS ONE.</strong> The
 * worker's guard is the STRONGER of the two, and the reason is worth stating here
 * because it is the difference between the two guards: the API's
 * {@code ProdProfileProviderGuard} reads the provider's NAME against a forbidden list,
 * while this one reads the provider OBJECT — the engine that will actually run.
 *
 * <p>Those are different facts, and the gap between them is exactly where R15 lives: the
 * configuration could name a real provider while the worker is wired with the mock, and
 * then a name-based guard passes while the bank receives mock screenings. The worker and
 * the API share no code except the contracts jar (decision D23), so the worker cannot
 * call the API's guard and must have its own — and it should have the stronger one.
 *
 * <p><strong>WHY THE FAILURE IS A STARTUP FAILURE AND NOT A WARNING.</strong> Because
 * the whole value of the check is that the deployment does not come up believing it is
 * screening. A warning would be printed and then ignored, and the bank would receive
 * mock screenings — and the guard would have done its job in the sense that it spoke.
 */
class ScreeningProviderGuardTest {

    @DisplayName("the prod profile refuses a provider that is not production-ready")
    @Test
    void theProdProfileRefusesAProviderThatIsNotProductionReady() {
        ScreeningConfig config = config("prod");

        assertThatThrownBy(config::screeningProvider)
                .as("a screening result from a mock provider must never reach a "
                        + "production bank — R15: 'the bank trusts a non-production "
                        + "result'. The deployment must not come up believing it is "
                        + "screening")
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("prod")
                .hasMessageContaining("mock-screening");
    }

    @DisplayName("the refusal explains what a bank would have trusted")
    @Test
    void theRefusalExplainsWhatABankWouldHaveTrusted() {
        ScreeningConfig config = config("prod");

        assertThatThrownBy(config::screeningProvider)
                .as("a refusal that only says 'not allowed' leaves the on-call engineer "
                        + "with nothing to act on — the message has to say what would "
                        + "have gone wrong")
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("production-ready")
                .hasMessageContaining("Configure a real provider");
    }

    @DisplayName("outside production the mock provider is allowed")
    @Test
    void outsideProductionTheMockProviderIsAllowed() {
        ScreeningConfig config = config("dev");

        ScreeningProvider provider = config.screeningProvider();

        assertThat(provider.providerName())
                .as("outside production the mock is the only provider there is, and "
                        + "refusing it would mean the module could not run at all")
                .isEqualTo(MockScreeningProvider.NAME);
    }

    @DisplayName("outside production the provider says it is not production-ready")
    @Test
    void outsideProductionTheProviderSaysItIsNotProductionReady() {
        ScreeningConfig config = config("dev");

        assertThat(config.screeningProvider().productionReady())
                .as("the flag is the mechanism; the guard is the enforcement. Both have "
                        + "to be right, because a flag that nothing reads is a comment")
                .isFalse();
    }

    @DisplayName("an unknown provider name is a startup failure, not a fallback")
    @Test
    void anUnknownProviderNameIsAStartupFailureNotAFallback() {
        ScreeningProperties properties = new ScreeningProperties();
        properties.setProvider("screenng");

        MockEnvironment environment = new MockEnvironment();
        environment.setActiveProfiles("dev");

        ScreeningConfig config = new ScreeningConfig(properties, environment);

        assertThatThrownBy(config::screeningProvider)
                .as("a misspelled property that silently fell back to the mock would put "
                        + "screening results in front of a bank that no screening "
                        + "provider produced — and the spelling mistake would be "
                        + "invisible")
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("screenng");
    }

    /**
     * Builds a configuration for the given profile.
     *
     * @param profile the active profile
     * @return the configuration
     */
    private static ScreeningConfig config(String profile) {
        ScreeningProperties properties = new ScreeningProperties();
        properties.setProvider(MockScreeningProvider.NAME);
        properties.setMockResource("screening/mock-screening.yml");

        MockEnvironment environment = new MockEnvironment();
        environment.setActiveProfiles(profile);

        return new ScreeningConfig(properties, environment);
    }
}
