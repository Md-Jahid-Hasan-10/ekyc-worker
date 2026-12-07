package com.ekyc.worker.config;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.bind.PropertySourcesPlaceholdersResolver;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.core.env.StandardEnvironment;

/**
 * Checks that the worker's {@code application.yml} binds to the property objects.
 *
 * <p><strong>Why this test exists.</strong> A property that is written down in the YAML but
 * misspelled in the class — or renamed in one place and not the other — binds to nothing.
 * Spring does not fail: the field keeps its default, the application starts, the operator
 * changes the setting, and nothing happens. The change is silently ignored.
 *
 * <p>That is exactly the shape of a bug this file cannot catch on its own. The outbox's poll
 * interval and the publisher role's username are both read from the YAML; if either key is
 * wrong, the integration tests still pass (they construct the beans directly) and the
 * deployed worker still behaves as if the setting were absent.
 *
 * <p>So the YAML is loaded the way Spring loads it, bound the way Spring binds it, and the
 * resulting values are compared against what the code expects. A renamed key fails here
 * rather than in production.
 */
class WorkerPropertiesBindingTest {

    private final SchemaDataSourceProperties datasources = new SchemaDataSourceProperties();

    @Test
    @DisplayName("the publisher role binds from application.yml")
    void thePublisherRoleBinds() {
        // The RAW value at the YAML key path, not the bound object's field.
        //
        // This distinction is the whole point of the test. SchemaDataSourceProperties has a
        // hard-coded default of "ekyc_shared_publisher", so binding the OBJECT and asserting
        // on its field would pass even if the YAML key were misspelled — the default would
        // supply the value and the test would look green while the operator's setting was
        // being ignored. (Verified: with `publisher-username-TYPO` in the YAML, the
        // object-binding version of this test still passed.) Binding the raw key has no
        // default to fall back on, so a renamed key fails here.
        String rawUsername = binder()
                .bind("ekyc.datasources.publisher-username", String.class)
                .orElseThrow(() -> new AssertionError(
                        "application.yml does not define ekyc.datasources.publisher-username"));

        assertThat(rawUsername)
                .as("the publisher's username must come from application.yml, or the outbox "
                        + "publisher would connect as the writer's role and could not stamp "
                        + "published_at")
                .isEqualTo("ekyc_shared_publisher");

        String rawPassword = binder()
                .bind("ekyc.datasources.publisher-password", String.class)
                .orElseThrow(() -> new AssertionError(
                        "application.yml does not define ekyc.datasources.publisher-password"));

        assertThat(rawPassword).isEqualTo("ekyc_local_dev");
    }

    @Test
    @DisplayName("the publisher role is a different role from the writer's")
    void thePublisherIsNotTheWriter() {
        SchemaDataSourceProperties bound = binder()
                .bind("ekyc.datasources", SchemaDataSourceProperties.class).get();

        assertThat(bound.getPublisherUsername())
                .as("the writer's role has INSERT and SELECT only; the publisher needs UPDATE. "
                        + "If they are the same role, the boundary the whole outbox design "
                        + "rests on is gone")
                .isNotEqualTo(bound.usernameFor("shared"));
    }

    @Test
    @DisplayName("the outbox poll interval binds from application.yml")
    void thePollIntervalBinds() {
        Long interval = binder().bind("ekyc.outbox.poll-interval-ms", Long.class)
                .orElseThrow(() -> new AssertionError(
                        "application.yml does not define ekyc.outbox.poll-interval-ms"));

        assertThat(interval)
                .as("the @Scheduled job reads ${ekyc.outbox.poll-interval-ms:500}. If the YAML "
                        + "key does not match, the default is used and the operator's setting "
                        + "is ignored without any error")
                .isEqualTo(500L);
    }

    @Test
    @DisplayName("the screening service role binds from application.yml")
    void theScreeningServiceRoleBinds() {
        // THE RAW VALUE AT THE YAML KEY PATH, for the reason given above: binding the
        // OBJECT would pass on the class's hard-coded default even if the YAML key were
        // misspelled, and the operator's setting would be silently ignored.
        String rawUsername = binder()
                .bind("ekyc.datasources.screening-service-username", String.class)
                .orElseThrow(() -> new AssertionError(
                        "application.yml does not define "
                                + "ekyc.datasources.screening-service-username"));

        assertThat(rawUsername)
                .as("the screening service role must come from application.yml — the "
                        + "screening schema is owned by ekyc_screening_app, and the "
                        + "service role is the narrower one that may INSERT and SELECT "
                        + "and nothing else")
                .isEqualTo("ekyc_screening_service");

        String rawPassword = binder()
                .bind("ekyc.datasources.screening-service-password", String.class)
                .orElseThrow(() -> new AssertionError(
                        "application.yml does not define "
                                + "ekyc.datasources.screening-service-password"));

        assertThat(rawPassword)
                .as("the screening service role's password must bind too — a missing key "
                        + "here would leave the pool unable to authenticate, and the "
                        + "screening would fail at the first query rather than at "
                        + "startup")
                .isEqualTo("ekyc_local_dev");
    }

    @Test
    @DisplayName("the screening provider binds from application.yml")
    void theScreeningProviderBinds() {
        String rawProvider = binder()
                .bind("ekyc.screening.provider", String.class)
                .orElseThrow(() -> new AssertionError(
                        "application.yml does not define ekyc.screening.provider"));

        assertThat(rawProvider)
                .as("which screening engine this deployment uses must come from "
                        + "application.yml — it is the switch between a test provider and "
                        + "a real one, and a misspelled key would silently fall back to "
                        + "the mock")
                .isEqualTo("mock-screening");

        String rawMockResource = binder()
                .bind("ekyc.screening.mock-resource", String.class)
                .orElseThrow(() -> new AssertionError(
                        "application.yml does not define ekyc.screening.mock-resource"));

        assertThat(rawMockResource)
                .as("the mock provider's test map must bind — a missing key would leave "
                        + "the provider reading nothing, and a provider that read "
                        + "nothing reports every customer as CLEAR")
                .isEqualTo("screening/mock-screening.yml");
    }

    @Test
    @DisplayName("the notification service role binds from application.yml")
    void theNotificationServiceRoleBinds() {
        // THE RAW VALUE AT THE YAML KEY PATH, for the reason given above: binding the
        // OBJECT would pass on the class's hard-coded default even if the YAML key were
        // misspelled, and the operator's setting would be silently ignored.
        String rawUsername = binder()
                .bind("ekyc.datasources.notification-service-username", String.class)
                .orElseThrow(() -> new AssertionError(
                        "application.yml does not define "
                                + "ekyc.datasources.notification-service-username"));

        assertThat(rawUsername)
                .as("the notification service role must come from application.yml — the "
                        + "notification schema is owned by ekyc_notification_app, and the "
                        + "service role is the narrower one that may INSERT and SELECT "
                        + "and nothing else")
                .isEqualTo("ekyc_notification_service");

        String rawPassword = binder()
                .bind("ekyc.datasources.notification-service-password", String.class)
                .orElseThrow(() -> new AssertionError(
                        "application.yml does not define "
                                + "ekyc.datasources.notification-service-password"));

        assertThat(rawPassword)
                .as("the notification service role's password must bind too — a missing "
                        + "key here would leave the pool unable to authenticate, and the "
                        + "notification would fail at the first query rather than at "
                        + "startup")
                .isEqualTo("ekyc_local_dev");
    }

    @Test
    @DisplayName("the notification providers bind from application.yml")
    void theNotificationProvidersBind() {
        String rawEmailProvider = binder()
                .bind("ekyc.notification.provider-email", String.class)
                .orElseThrow(() -> new AssertionError(
                        "application.yml does not define ekyc.notification.provider-email"));

        assertThat(rawEmailProvider)
                .as("which email engine this deployment uses must come from "
                        + "application.yml — it is the switch between a test provider and "
                        + "a real one, and a misspelled key would silently fall back to "
                        + "the mock")
                .isEqualTo("mock-notification");

        String rawSmsProvider = binder()
                .bind("ekyc.notification.provider-sms", String.class)
                .orElseThrow(() -> new AssertionError(
                        "application.yml does not define ekyc.notification.provider-sms"));

        assertThat(rawSmsProvider)
                .as("the SMS provider must bind too — the resume link goes out by SMS, and "
                        + "a missing key here would leave the module unable to send it")
                .isEqualTo("mock-notification");
    }

    @Test
    @DisplayName("the notification provider and the service role are READ SEPARATELY")
    void theNotificationProviderAndTheServiceRoleAreReadSeparately() {
        // THE TWO SETTINGS ARE NOT THE SAME SETTING, AND THIS IS THE POINT.
        //
        // The provider is WHICH ENGINE sends the message; the role is WHICH DATABASE
        // ROLE records that it did. They are different concerns with different owners
        // — the engine is the bank's vendor integration and the role is the bank's
        // database access — and binding them to one key would mean changing one
        // silently changed the other.
        SchemaDataSourceProperties bound = binder()
                .bind("ekyc.datasources", SchemaDataSourceProperties.class).get();

        assertThat(bound.getNotificationServiceUsername())
                .as("the notification service role is a DATABASE role, and it must not be "
                        + "the provider's name — the provider is an engine and the role is "
                        + "a grant")
                .isNotEqualTo("mock-notification")
                .isNotEqualTo(bound.getNotificationServicePassword());
    }

    /**
     * Binds the real {@code application.yml}, exactly as Spring does at startup.
     *
     * <p><strong>Why the placeholder resolver is not optional.</strong> The YAML is written
     * with {@code ${ENV_VAR:default}} placeholders so every setting can be overridden from
     * the environment. A bare {@link Binder} does NOT resolve those — it hands back the
     * literal text {@code ${EKYC_DB_USER_SHARED_PUBLISHER:ekyc_shared_publisher}} — which is
     * exactly the failure this test is built to catch, and it would make the test fail for
     * the wrong reason. Boot binds through a {@link PropertySourcesPlaceholdersResolver},
     * so the test must too, or it is not testing what Boot does.
     */
    private Binder binder() {
        StandardEnvironment environment = new StandardEnvironment();

        try {
            environment.getPropertySources().addFirst(
                    new org.springframework.boot.env.YamlPropertySourceLoader()
                            .load("application.yml", new org.springframework.core.io.ClassPathResource(
                                    "application.yml"))
                            .get(0));
        } catch (java.io.IOException e) {
            throw new AssertionError("application.yml could not be read", e);
        }

        return new Binder(
                ConfigurationPropertySources.get(environment),
                new PropertySourcesPlaceholdersResolver(environment));
    }
}
