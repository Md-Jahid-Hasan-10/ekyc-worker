package com.ekyc.worker.notification;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

/**
 * Proves that the real providers are wired BY CONFIGURATION.
 *
 * <p><strong>WHAT THIS FILE IS FOR.</strong> MASTER.md task 10.4: "the provider is
 * chosen by configuration — swapping from the mock to the real provider is a config
 * change, not a code change", and "the real provider is marked productionReady=true".
 *
 * <p>So the swap has to be provable from configuration alone, and the {@code prod}
 * guard has to accept the real providers while still refusing the mock. The guard test
 * that already existed covers the refusal half; this covers the acceptance half and the
 * swap.
 *
 * <p><strong>AND WHY THE MISSING-CREDENTIAL CASES ARE HERE RATHER THAN IN A
 * DEPLOYMENT NOTE.</strong> Because a provider that starts and then fails every message
 * is the worst failure mode there is: the deployment looks healthy, the log says
 * FAILED, and the bank discovers that no customer was ever told anything. Failing at
 * startup, naming what is missing, is the behaviour that turns a bank-wide outage into
 * a one-line fix.
 */
class RealNotificationProviderConfigTest {

    @Test
    @DisplayName("the prod profile ACCEPTS the real email provider")
    void theProdProfileAcceptsTheRealEmailProvider() {
        NotificationConfig config = config("prod", SesEmailNotificationProvider.NAME,
                MockNotificationProvider.NAME);

        NotificationProvider provider = config.emailNotificationProvider();

        assertThat(provider.productionReady())
                .as("the real provider IS production-ready — that is the whole difference "
                        + "between it and the mock")
                .isTrue();
        assertThat(provider.providerName())
                .isEqualTo(SesEmailNotificationProvider.NAME);
    }

    @Test
    @DisplayName("the prod profile ACCEPTS the real SMS provider")
    void theProdProfileAcceptsTheRealSmsProvider() {
        NotificationConfig config = config("prod", MockNotificationProvider.NAME,
                SslWirelessSmsNotificationProvider.NAME);

        NotificationProvider provider = config.smsNotificationProvider();

        assertThat(provider.productionReady()).isTrue();
        assertThat(provider.providerName())
                .isEqualTo(SslWirelessSmsNotificationProvider.NAME);
    }

    @Test
    @DisplayName("the swap from the mock to the real provider is a CONFIG change")
    void theSwapFromTheMockToTheRealProviderIsAConfigChange() {
        // THE REQUIREMENT, LITERALLY.
        //
        // The same code, the same wiring, two different providers — and the ONLY
        // difference is the configured name. If this test needed a code change to pass,
        // the seam would not be real.
        //
        // THE MOCK HALF RUNS OUTSIDE PRODUCTION, because the prod profile refuses the
        // mock — which is correct, and is covered by its own test below. The point of
        // this one is that the SAME wiring yields either provider depending on the
        // configuration.
        NotificationConfig mock = config("dev", MockNotificationProvider.NAME,
                MockNotificationProvider.NAME);
        NotificationConfig real = config("prod", SesEmailNotificationProvider.NAME,
                SslWirelessSmsNotificationProvider.NAME);

        assertThat(mock.emailNotificationProvider().providerName())
                .isEqualTo(MockNotificationProvider.NAME);
        assertThat(real.emailNotificationProvider().providerName())
                .isEqualTo(SesEmailNotificationProvider.NAME);
        assertThat(real.smsNotificationProvider().providerName())
                .isEqualTo(SslWirelessSmsNotificationProvider.NAME);
    }

    @Test
    @DisplayName("the real email provider REFUSES to start without a sender address")
    void theRealEmailProviderRefusesToStartWithoutASenderAddress() {
        NotificationProperties properties = new NotificationProperties();
        properties.setProviderEmail(SesEmailNotificationProvider.NAME);
        properties.setAwsSesFromAddress("");

        NotificationConfig config = new NotificationConfig(properties, environment("prod"));

        assertThatThrownBy(config::emailNotificationProvider)
                .as("an unverified sender rejects EVERY message, and a rejection reads "
                        + "like a bad recipient address — so it has to fail at startup "
                        + "instead")
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("sender address")
                .hasMessageContaining("verified");
    }

    @Test
    @DisplayName("the real SMS provider REFUSES to start without a token")
    void theRealSmsProviderRefusesToStartWithoutAToken() {
        NotificationProperties properties = new NotificationProperties();
        properties.setProviderSms(SslWirelessSmsNotificationProvider.NAME);
        properties.setSmsApiToken("");
        properties.setSmsSenderId("EKYCBANK");

        NotificationConfig config = new NotificationConfig(properties, environment("prod"));

        assertThatThrownBy(config::smsNotificationProvider)
                .as("a token that is wrong authorizes nothing, and the failure arrives "
                        + "one customer at a time unless it is caught here")
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("API token");
    }

    @Test
    @DisplayName("the real SMS provider REFUSES to start without a sender id")
    void theRealSmsProviderRefusesToStartWithoutASenderId() {
        NotificationProperties properties = new NotificationProperties();
        properties.setProviderSms(SslWirelessSmsNotificationProvider.NAME);
        properties.setSmsApiToken("secret-token");
        properties.setSmsSenderId("");

        NotificationConfig config = new NotificationConfig(properties, environment("prod"));

        assertThatThrownBy(config::smsNotificationProvider)
                .as("in Bangladesh a sender id has to be registered with the aggregator "
                        + "and the operators, and unregistered ones are blocked")
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("sender ID");
    }

    @Test
    @DisplayName("an unknown provider name is still a startup failure")
    void anUnknownProviderNameIsStillAStartupFailure() {
        NotificationProperties properties = new NotificationProperties();
        properties.setProviderEmail("ses");
        properties.setProviderSms(MockNotificationProvider.NAME);

        NotificationConfig config = new NotificationConfig(properties, environment("prod"));

        assertThatThrownBy(config::emailNotificationProvider)
                .as("a misspelled property that silently fell back to the mock would "
                        + "leave a bank holding a log of customer messages that nobody "
                        + "sent")
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("ses")
                .hasMessageContaining(SesEmailNotificationProvider.NAME)
                .hasMessageContaining(SslWirelessSmsNotificationProvider.NAME);
    }

    @Test
    @DisplayName("the credentials are NEVER in the properties' defaults")
    void theCredentialsAreNeverInThePropertiesDefaults() {
        // A credential that has a default has a default that ends up in the repository.
        NotificationProperties properties = new NotificationProperties();

        assertThat(properties.getSmsApiToken())
                .as("a token with a default is a token in the source repository")
                .isEmpty();
        assertThat(properties.getAwsSesFromAddress()).isEmpty();
        assertThat(properties.getSmsSenderId()).isEmpty();
    }

    @Test
    @DisplayName("the mock is still refused in production")
    void theMockIsStillRefusedInProduction() {
        // THE GUARD MUST NOT HAVE BEEN WEAKENED BY ADDING THE REAL PROVIDERS.
        //
        // It would be easy to relax the guard while adding the real ones. This is the
        // check that it was not.
        NotificationConfig config = config("prod", MockNotificationProvider.NAME,
                MockNotificationProvider.NAME);

        assertThatThrownBy(config::emailNotificationProvider)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("production-ready");
    }

    /**
     * Builds a configuration for the given profile and provider names.
     *
     * @param profile        the active profile
     * @param emailProvider  the email provider name
     * @param smsProvider    the SMS provider name
     * @return the configuration
     */
    private static NotificationConfig config(String profile,
                                              String emailProvider,
                                              String smsProvider) {
        NotificationProperties properties = new NotificationProperties();
        properties.setProviderEmail(emailProvider);
        properties.setProviderSms(smsProvider);
        properties.setAwsSesFromAddress("no-reply@bank.bd");
        properties.setSmsApiToken("secret-token");
        properties.setSmsSenderId("EKYCBANK");

        return new NotificationConfig(properties, environment(profile),
                new ObjectMapper());
    }

    /**
     * Builds an environment with the given active profile.
     *
     * @param profile the profile
     * @return the environment
     */
    private static MockEnvironment environment(String profile) {
        MockEnvironment environment = new MockEnvironment();
        environment.setActiveProfiles(profile);
        return environment;
    }
}
