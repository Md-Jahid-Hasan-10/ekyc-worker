package com.ekyc.worker.notification;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

/**
 * Proves the notification module's production guard.
 *
 * <p><strong>WHAT THE GUARD IS FOR.</strong> MASTER.md task 9.6 requires the providers to be
 * "swapped in by configuration", and task 10.4 requires the real one to be marked
 * production-ready. R15's mitigation is "prod refuses mock/OSS".
 *
 * <p><strong>WHY IT MATTERS MORE HERE THAN IT DOES FOR SCREENING.</strong> A screening
 * result from a mock provider would give a bank a wrong answer about a named person. A
 * notification from a mock provider would give the bank a **receipt for a message nobody
 * delivered** — and the notification log is the platform's record that it told a customer
 * something. The bank would hold evidence that it told its customer, produced by a test
 * double.
 *
 * <p><strong>WHY THE WORKER HAS ITS OWN GUARD, GIVEN THE API HAS ONE.</strong> The worker
 * and the API share no code except the contracts jar (decision D23), so the worker cannot
 * call the API's {@code ProdProfileProviderGuard} and must have its own. And the worker's
 * is the STRONGER of the two, because it reads the provider OBJECT rather than the
 * configured NAME — the gap between "the name configured" and "the engine that ran" is
 * exactly where R15 lives.
 *
 * <p><strong>WHY THIS TEST EXISTS SEPARATELY FROM THE INTEGRATION TEST.</strong> Because
 * the integration test builds the service by hand and never starts a Spring context, so
 * the guard is never exercised there. A guard with no test is a comment. (Verified: with
 * the guard's check disabled, the integration suite stayed green — which is exactly the
 * kind of false negative this file exists to prevent.)
 */
class NotificationProviderGuardTest {

    @Test
    @DisplayName("the prod profile refuses a provider that is not production-ready")
    void theProdProfileRefusesAProviderThatIsNotProductionReady() {
        NotificationConfig config = config("prod");

        assertThatThrownBy(config::emailNotificationProvider)
                .as("a notification the mock recorded as SENT is a receipt for a message "
                        + "nobody delivered — and the bank would hold it as evidence that it "
                        + "told its customer. The deployment must not come up believing it is "
                        + "notifying")
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("prod")
                .hasMessageContaining(MockNotificationProvider.NAME);
    }

    @Test
    @DisplayName("the refusal explains what a bank would have trusted")
    void theRefusalExplainsWhatABankWouldHaveTrusted() {
        NotificationConfig config = config("prod");

        assertThatThrownBy(config::smsNotificationProvider)
                .as("a refusal that only says 'not allowed' leaves the on-call engineer "
                        + "with nothing to act on — the message has to say what would "
                        + "have gone wrong")
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("production-ready")
                .hasMessageContaining("Configure a real provider");
    }

    @Test
    @DisplayName("the guard refuses BOTH channels")
    void theGuardRefusesBothChannels() {
        // BOTH, NOT JUST THE EMAIL ONE.
        //
        // The resume link goes out by SMS, and a bank that has taken over its own customer
        // messaging still needs resume links. A guard that covered only the email
        // provider would let the SMS provider — the one that carries the credential —
        // record sends in production.
        NotificationConfig config = config("prod");

        assertThatThrownBy(config::emailNotificationProvider)
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(config::smsNotificationProvider)
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("outside production the mock provider is allowed")
    void outsideProductionTheMockProviderIsAllowed() {
        NotificationConfig config = config("dev");

        assertThat(config.emailNotificationProvider().providerName())
                .as("outside production the mock is the only provider there is, and "
                        + "refusing it would mean the module could not run at all")
                .isEqualTo(MockNotificationProvider.NAME);
    }

    @Test
    @DisplayName("outside production the provider says it is not production-ready")
    void outsideProductionTheProviderSaysItIsNotProductionReady() {
        NotificationConfig config = config("dev");

        assertThat(config.smsNotificationProvider().productionReady())
                .as("the flag is the mechanism; the guard is the enforcement. Both have to "
                        + "be right, because a flag that nothing reads is a comment")
                .isFalse();
    }

    @Test
    @DisplayName("an unknown provider name is a startup failure, not a fallback")
    void anUnknownProviderNameIsAStartupFailureNotAFallback() {
        NotificationProperties properties = new NotificationProperties();
        properties.setProviderEmail("emial");
        properties.setProviderSms(MockNotificationProvider.NAME);

        MockEnvironment environment = new MockEnvironment();
        environment.setActiveProfiles("dev");

        NotificationConfig config = new NotificationConfig(properties, environment);

        assertThatThrownBy(config::emailNotificationProvider)
                .as("a misspelled property that silently fell back to the mock would leave "
                        + "the bank holding a log of customer messages that nobody sent, "
                        + "and the spelling mistake would be invisible")
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("emial");
    }

    /**
     * Builds a configuration for the given profile.
     *
     * @param profile the active profile
     * @return the configuration
     */
    private static NotificationConfig config(String profile) {
        NotificationProperties properties = new NotificationProperties();
        properties.setProviderEmail(MockNotificationProvider.NAME);
        properties.setProviderSms(MockNotificationProvider.NAME);

        MockEnvironment environment = new MockEnvironment();
        environment.setActiveProfiles(profile);

        return new NotificationConfig(properties, environment);
    }
}
