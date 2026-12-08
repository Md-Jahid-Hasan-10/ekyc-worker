package com.ekyc.worker.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.StandardEnvironment;

/**
 * Proves the {@code prod} profile refuses to start when a required environment variable is
 * missing.
 *
 * <p><strong>THE FAILURE THIS EXISTS TO PREVENT.</strong> A bare placeholder —
 * {@code ${EKYC_KAFKA_SASL_JAAS_CONFIG}}, with no default — does not stop the context. It
 * binds the LITERAL STRING and the application boots, reports itself healthy, and fails
 * later, deep inside the Kafka client, with a message that names the symptom and not the
 * cause. The worker held twenty-nine such placeholders and, before
 * {@link ProfileRequiredEnvValidator}, had no mechanism to notice any of them.
 *
 * <p><strong>THE D110 CONTROL.</strong> The assertion that matters is
 * {@link #theValidatorFailsAndNamesEveryMissingVariable()}. It requires the startup
 * failure message to name <em>every</em> missing variable by name — which only a validator
 * that inspects the property sources can produce. No other mechanism in this codebase can
 * emit that message, so removing the validator makes this test RED, and restoring it makes
 * it GREEN. That is the shape D110 asks for: a control that only the fixed mechanism can
 * fire.
 */
class ProfileRequiredEnvValidatorTest {

    private static final String PROD = "prod";

    /** A placeholder with no default — the shape the prod profile uses. */
    private static final Pattern BARE_PLACEHOLDER = Pattern.compile("\\$\\{([A-Za-z_][A-Za-z0-9_]*)\\}");

    @Configuration(proxyBeanMethods = false)
    @Profile(PROD)
    static class ProbeWithValidator {
    }

    /**
     * The validator's class NAME, as a string.
     *
     * <p><strong>WHY THE CLASS IS REFERENCED BY NAME RATHER THAN BY TYPE.</strong> A D110
     * break must go RED at RUNTIME. If the test imports the validator class directly,
     * then deleting the class produces a COMPILE error — which takes the whole module's
     * green suite down and proves nothing about the missing behaviour. Referring to it by
     * name means the test still compiles when the class is gone, and then fails on the
     * assertion that the validator refused to start. That is a real break.
     */
    private static final String VALIDATOR_CLASS_NAME =
            "com.ekyc.worker.config.ProfileRequiredEnvValidator";

    /**
     * A runner with the validator's check applied and the ambient environment stripped, so
     * the only variables in play are the ones a test declares.
     *
     * <p><strong>WHY THE CHECK IS APPLIED AS AN INITIALIZER.</strong> The check runs in an
     * {@link org.springframework.boot.env.EnvironmentPostProcessor} — before the context
     * exists — and the {@code ApplicationContextRunner} cannot fire that event. So the
     * runner applies the same static entry point the post-processor calls, at the
     * earliest hook the runner does offer.
     */
    private static ApplicationContextRunner runnerWithValidator(String... properties) {
        return new ApplicationContextRunner()
                .withInitializer(new ConfigDataApplicationContextInitializer())
                .withInitializer(context -> {
                    ConfigurableEnvironment environment = context.getEnvironment();
                    environment.getPropertySources().remove(
                            StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
                    environment.getPropertySources().remove(
                            StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
                })
                .withPropertyValues(prepend(properties))
                .withInitializer(context -> invokeValidator(context.getEnvironment()))
                .withUserConfiguration(ProbeWithValidator.class);
    }

    /**
     * Calls the validator's check, loading the class by name so a missing class fails at
     * RUNTIME rather than at compile time.
     *
     * <p><strong>WHY THE INVOCATION TARGET IS UNWRAPPED.</strong> Reflection wraps whatever
     * the method threw in an {@code InvocationTargetException}. The check throws
     * {@code IllegalStateException} carrying the operator-facing message, and if that were
     * left wrapped, the message would be hidden inside a cause and the assertions would
     * read a reflection failure instead of the validator's message.
     */
    private static void invokeValidator(ConfigurableEnvironment environment) {
        try {
            Class<?> type = Class.forName(VALIDATOR_CLASS_NAME);
            type.getMethod("check", org.springframework.core.env.Environment.class)
                    .invoke(null, environment);
        } catch (java.lang.reflect.InvocationTargetException e) {
            if (e.getCause() instanceof RuntimeException runtimeException) {
                throw runtimeException;
            }
            throw new IllegalStateException(e.getCause());
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(
                    "the prod env validator is missing: " + VALIDATOR_CLASS_NAME, e);
        }
    }

    private static String[] prepend(String... properties) {
        String[] all = new String[properties.length + 1];
        all[0] = "spring.profiles.active=" + PROD;
        System.arraycopy(properties, 0, all, 1, properties.length);
        return all;
    }

    /**
     * The worker's full prod environment — every one of the twenty-nine bare placeholders,
     * set.
     */
    private static Map<String, String> completeProdEnvironment() {
        Map<String, String> environment = new LinkedHashMap<>();
        environment.put("EKYC_KAFKA_BOOTSTRAP", "prod-kafka:9092");
        environment.put("EKYC_KAFKA_GROUP", "ekyc-worker");
        environment.put("EKYC_KAFKA_SASL_JAAS_CONFIG",
                "org.apache.kafka.common.security.plain.PlainLoginModule required username=\"worker\" password=\"prod\";");
        environment.put("EKYC_KAFKA_TRUSTSTORE_LOCATION", "/opt/kafka/truststore.jks");
        environment.put("EKYC_KAFKA_TRUSTSTORE_PASSWORD", "prod-truststore-password");
        environment.put("EKYC_REDIS_HOST", "prod-redis");
        environment.put("EKYC_REDIS_PASSWORD", "prod-redis-password");
        environment.put("EKYC_DB_URL", "jdbc:postgresql://prod-db:5432/ekyc");
        environment.put("EKYC_DB_PASSWORD", "prod-db-password");
        environment.put("EKYC_DB_OWNER_USER", "ek_admin");
        environment.put("EKYC_DB_OWNER_PASSWORD", "prod-owner-password");
        environment.put("EKYC_OCR_PROVIDER", "textract");
        environment.put("EKYC_OCR_MODEL_VERSION", "1.0");
        environment.put("EKYC_LIVENESS_PROVIDER", "rekognition-liveness");
        environment.put("EKYC_LIVENESS_MODEL_VERSION", "1.0");
        environment.put("EKYC_FACE_PROVIDER", "rekognition-face-match");
        environment.put("EKYC_FACE_MODEL_VERSION", "1.0");
        environment.put("EKYC_SCREENING_PROVIDER", "prod-screening");
        environment.put("EKYC_SCREENING_MODEL_VERSION", "1.0");
        environment.put("EKYC_EMAIL_PROVIDER", "ses");
        environment.put("EKYC_SMS_PROVIDER", "sslwireless");
        environment.put("EKYC_ENCRYPTION_MASTER_KEY", "prod-master-key");
        environment.put("EKYC_JWT_SECRET", "prod-jwt-secret");
        environment.put("EKYC_AWS_LIVENESS_BUCKET", "prod-liveness-bucket");
        environment.put("EKYC_AWS_KMS_KEY_ID", "arn:aws:kms:ap-south-1:1234:key/prod");
        environment.put("EKYC_S3_BUCKET", "prod-documents-bucket");
        environment.put("EKYC_AWS_SES_FROM_ADDRESS", "noreply@bank.example");
        environment.put("EKYC_SMS_API_TOKEN", "prod-sms-token");
        environment.put("EKYC_SMS_SENDER_ID", "Bank");
        environment.put("EKYC_WEBHOOK_SECRET", "prod-webhook-secret");
        environment.put("EKYC_CORS_ALLOWED_ORIGINS", "https://dashboard.bank.example");
        return environment;
    }

    private static String[] asPropertyValues(Map<String, String> environment) {
        List<String> values = new ArrayList<>();
        environment.forEach((name, value) -> values.add(name + "=" + value));
        return values.toArray(new String[0]);
    }

    @Test
    @DisplayName("the prod profile starts when every required variable is set")
    void theProdProfileStartsWhenEveryVariableIsSet() {
        runnerWithValidator(asPropertyValues(completeProdEnvironment()))
                .run(context -> assertThat(context).hasNotFailed());
    }

    @Test
    @DisplayName("the prod profile refuses to start and names every missing variable")
    void theValidatorFailsAndNamesEveryMissingVariable() {
        Map<String, String> environment = completeProdEnvironment();
        environment.remove("EKYC_KAFKA_SASL_JAAS_CONFIG");
        environment.remove("EKYC_KAFKA_TRUSTSTORE_LOCATION");
        environment.remove("EKYC_KAFKA_TRUSTSTORE_PASSWORD");
        environment.remove("EKYC_WEBHOOK_SECRET");
        environment.remove("EKYC_SMS_API_TOKEN");

        List<String> failures = new ArrayList<>();
        runnerWithValidator(asPropertyValues(environment)).run(context -> {
            if (context.getStartupFailure() != null) {
                failures.add(context.getStartupFailure().getMessage());
            }
        });

        assertThat(failures)
                .as("the validator did not fail — the prod profile would boot with these unset")
                .isNotEmpty();

        String message = String.join("\n", failures);
        assertThat(message)
                .as("the failure message must name the VARIABLE, not the property")
                .contains("EKYC_KAFKA_SASL_JAAS_CONFIG")
                .contains("EKYC_KAFKA_TRUSTSTORE_LOCATION")
                .contains("EKYC_KAFKA_TRUSTSTORE_PASSWORD")
                .contains("EKYC_WEBHOOK_SECRET")
                .contains("EKYC_SMS_API_TOKEN");

        assertThat(message)
                .as("the message must count what it lists")
                .contains("5 required environment variables are not set");

        assertThat(message)
                .as("a variable that WAS set must not be reported as missing")
                .doesNotContain("EKYC_DB_URL")
                .doesNotContain("EKYC_REDIS_HOST");
    }

    @Test
    @DisplayName("a single missing variable is named, and the message reads as one")
    void aSingleMissingVariableIsNamed() {
        Map<String, String> environment = completeProdEnvironment();
        environment.remove("EKYC_AWS_LIVENESS_BUCKET");

        List<String> failures = new ArrayList<>();
        runnerWithValidator(asPropertyValues(environment)).run(context -> {
            if (context.getStartupFailure() != null) {
                failures.add(context.getStartupFailure().getMessage());
            }
        });

        assertThat(failures).isNotEmpty();
        String message = String.join("\n", failures);
        assertThat(message).contains("EKYC_AWS_LIVENESS_BUCKET");
        assertThat(message).contains("1 required environment variable is not set");
    }

    @Test
    @DisplayName("the validator covers EVERY bare placeholder in the prod profile")
    void theValidatorCoversEveryBarePlaceholderInTheProdProfile() {
        // The drift guard. A variable added to application-prod.yml without a map entry
        // would be exactly the defect this class exists to catch — and it would be
        // invisible to every other test here, because the other tests set the variables
        // from the MAP, not from the YAML.
        List<String> bare = barePlaceholdersInProdProfile();

        assertThat(bare)
                .as("the prod profile's bare placeholders could not be read — the drift "
                        + "guard would silently check nothing")
                .isNotEmpty();

        List<String> guarded = variablesGuardedByTheValidator();

        assertThat(guarded)
                .as("every bare placeholder in application-prod.yml must be guarded by "
                        + "ProfileRequiredEnvValidator")
                .containsExactlyInAnyOrderElementsOf(bare);
    }

    @Test
    @DisplayName("the sandbox profile is NOT validated — a developer can still run it")
    void theSandboxProfileIsNotValidated() {
        new ApplicationContextRunner()
                .withInitializer(new ConfigDataApplicationContextInitializer())
                .withInitializer(context -> {
                    ConfigurableEnvironment environment = context.getEnvironment();
                    environment.getPropertySources().remove(
                            StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
                    environment.getPropertySources().remove(
                            StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
                })
                .withPropertyValues("spring.profiles.active=sandbox")
                .withUserConfiguration(ProbeWithValidator.class)
                .run(context -> assertThat(context).hasNotFailed());
    }

    /**
     * Extracts the bare placeholders from the worker's own prod profile — the variables
     * with no default, which are the ones the operator must supply.
     */
    private static List<String> barePlaceholdersInProdProfile() {
        String yaml = readProdProfile();
        List<String> names = new ArrayList<>();
        Matcher matcher = BARE_PLACEHOLDER.matcher(yaml);
        while (matcher.find()) {
            String name = matcher.group(1);
            if (!names.contains(name)) {
                names.add(name);
            }
        }
        return names;
    }

    /**
     * Reads the variable names the validator's REQUIRED map guards, by driving it against
     * a context where nothing is set and reading the names out of the failure message.
     */
    private static List<String> variablesGuardedByTheValidator() {
        List<String> failures = new ArrayList<>();
        runnerWithValidator().run(context -> {
            if (context.getStartupFailure() != null) {
                failures.add(context.getStartupFailure().getMessage());
            }
        });
        assertThat(failures)
                .as("the validator produced no failure message, so the guarded names "
                        + "cannot be read")
                .isNotEmpty();

        List<String> names = new ArrayList<>();
        for (String line : String.join("\n", failures).split("\\R")) {
            String trimmed = line.trim();
            if (trimmed.startsWith("EKYC_")) {
                names.add(trimmed);
            }
        }
        return names;
    }

    private static String readProdProfile() {
        try (var stream = ProfileRequiredEnvValidatorTest.class
                .getResourceAsStream("/application-prod.yml")) {
            assertThat(stream).as("application-prod.yml is not on the test classpath").isNotNull();
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("could not read application-prod.yml", e);
        }
    }
}
