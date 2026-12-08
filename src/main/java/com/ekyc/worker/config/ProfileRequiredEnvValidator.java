package com.ekyc.worker.config;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.Environment;
import org.springframework.core.env.PropertySource;

/**
 * Refuses to start the {@code prod} profile when an environment variable it depends on is
 * missing.
 *
 * <p><strong>WHY THIS CLASS EXISTS — MEASURED, NOT ASSUMED.</strong>
 *
 * <p>This worker's {@code application-prod.yml} declares twenty-nine bare placeholders — a
 * placeholder with no default, such as {@code ${EKYC_KAFKA_SASL_JAAS_CONFIG}}. The comments
 * in that file say, more than once, that "if the variable is missing the worker fails to
 * start, which is the correct outcome."
 *
 * <p><strong>Before this class existed, that statement was false.</strong> Measured against
 * Spring Boot 3.5.16, a bare placeholder that cannot be resolved does NOT stop the context:
 *
 * <table border="1">
 *   <caption>What happens when the variable is absent</caption>
 *   <tr><th>Access path</th><th>Result</th></tr>
 *   <tr><td>Context startup</td><td><strong>succeeds</strong> — no failure at all</td></tr>
 *   <tr><td>{@code @ConfigurationProperties} binding</td>
 *       <td>binds the <strong>literal string</strong> {@code "${EKYC_DB_URL}"}</td></tr>
 *   <tr><td>{@code Environment.getProperty(...)}</td>
 *       <td>throws {@code PlaceholderResolutionException}</td></tr>
 * </table>
 *
 * <p>So a production deploy of this worker with a missing {@code EKYC_KAFKA_SASL_JAAS_CONFIG}
 * would boot, report itself healthy, publish its metrics, and then fail at Kafka connect
 * time — with a SASL error that names the symptom and not the cause. The operator's first
 * question would be "why is the JAAS config rejected?", when the real answer is "it was
 * never set". The worker would look alive for as long as the deploy window lasted.
 *
 * <p>This class turns that into a message that names the variable:
 *
 * <pre>{@code
 * Cannot start under the prod profile: 3 required environment variables are not set:
 *   EKYC_KAFKA_SASL_JAAS_CONFIG, EKYC_KAFKA_TRUSTSTORE_LOCATION, ...
 * }</pre>
 *
 * <p><strong>WHY THE WORKER NEEDED ITS OWN COPY AND NOT A SHARED ONE.</strong> The API has an
 * equivalent class, {@code com.ekyc.api.config.ProfileRequiredEnvValidator}. The two are
 * NOT the same: they guard different property paths and different variables. The API
 * additionally requires {@code EKYC_WEB_BASE_URL}, which the worker never reads, and the
 * worker additionally requires the SES, SMS and webhook variables, which the API never
 * reads. A shared class with one REQUIRED map would have had to name the union of both, and
 * each application would then refuse to start over a variable the other one needed.
 *
 * <p><strong>WHERE THE CHECK RUNS.</strong> It runs in
 * {@link ProfileRequiredEnvEnvironmentPostProcessor} — an
 * {@link org.springframework.boot.env.EnvironmentPostProcessor}, registered through
 * {@code META-INF/spring.factories}. That runs during the
 * {@code ApplicationEnvironmentPreparedEvent}, which fires BEFORE the application context
 * is created at all. So the check happens before the datasource is ever asked to build a
 * pool, before the Kafka consumer is created, and before any component condition is
 * evaluated — so the operator gets the message that names the variable, rather than the
 * first symptom downstream of it.
 *
 * <p><strong>WHY IT RUNS ONLY UNDER {@code prod}.</strong> The sandbox profile deliberately
 * carries development defaults, and so does the base file — that is where local work
 * happens. A validator that fired in the sandbox would stop every developer from running
 * the worker.
 */
public class ProfileRequiredEnvValidator {

    /**
     * The property paths the prod profile requires from the environment, and the environment
     * variable each one is read from.
     *
     * <p><strong>WHY THIS MAP IS EXPLICIT AND NOT DERIVED.</strong> Deriving it would mean
     * scanning every property for a {@code ${...}} pattern and reporting whatever was left
     * over — but that would also catch a placeholder in a value that is not actually
     * required, and would report a property name rather than the variable the operator has
     * to set. The operator sets a VARIABLE. So the message names a variable.
     *
     * <p><strong>WHY IT IS NOT THE API'S MAP.</strong> See the class javadoc: the two
     * applications read different variables, and each must refuse to start only over its own.
     *
     * <p><strong>HOW IT WAS KEPT IN STEP WITH THE YAML.</strong> The twenty-nine entries
     * below were derived by extracting the bare placeholders from
     * {@code application-prod.yml} mechanically, and {@code ProfileRequiredEnvValidatorTest}
     * re-derives them the same way and asserts the map covers every one of them. A variable
     * added to the YAML without a map entry fails that test — which is the drift this map
     * is otherwise exposed to.
     */
    private static final Map<String, String> REQUIRED = buildRequirements();

    private static Map<String, String> buildRequirements() {
        Map<String, String> requirements = new LinkedHashMap<>();
        requirements.put("spring.kafka.bootstrap-servers", "EKYC_KAFKA_BOOTSTRAP");
        requirements.put("spring.kafka.consumer.group-id", "EKYC_KAFKA_GROUP");
        requirements.put("spring.kafka.properties.sasl.jaas.config", "EKYC_KAFKA_SASL_JAAS_CONFIG");
        requirements.put("spring.kafka.properties.ssl.truststore.location", "EKYC_KAFKA_TRUSTSTORE_LOCATION");
        requirements.put("spring.kafka.properties.ssl.truststore.password", "EKYC_KAFKA_TRUSTSTORE_PASSWORD");
        requirements.put("spring.data.redis.host", "EKYC_REDIS_HOST");
        requirements.put("spring.data.redis.password", "EKYC_REDIS_PASSWORD");
        requirements.put("ekyc.datasources.url", "EKYC_DB_URL");
        requirements.put("ekyc.datasources.password", "EKYC_DB_PASSWORD");
        requirements.put("ekyc.datasources.owner-username", "EKYC_DB_OWNER_USER");
        requirements.put("ekyc.datasources.owner-password", "EKYC_DB_OWNER_PASSWORD");
        requirements.put("ekyc.providers.ocr.name", "EKYC_OCR_PROVIDER");
        requirements.put("ekyc.providers.ocr.model-version", "EKYC_OCR_MODEL_VERSION");
        requirements.put("ekyc.providers.liveness.name", "EKYC_LIVENESS_PROVIDER");
        requirements.put("ekyc.providers.liveness.model-version", "EKYC_LIVENESS_MODEL_VERSION");
        requirements.put("ekyc.providers.face-match.name", "EKYC_FACE_PROVIDER");
        requirements.put("ekyc.providers.face-match.model-version", "EKYC_FACE_MODEL_VERSION");
        requirements.put("ekyc.providers.screening.name", "EKYC_SCREENING_PROVIDER");
        requirements.put("ekyc.providers.screening.model-version", "EKYC_SCREENING_MODEL_VERSION");
        requirements.put("ekyc.providers.email.name", "EKYC_EMAIL_PROVIDER");
        requirements.put("ekyc.providers.sms.name", "EKYC_SMS_PROVIDER");
        requirements.put("ekyc.encryption.master-key", "EKYC_ENCRYPTION_MASTER_KEY");
        requirements.put("ekyc.jwt.secret", "EKYC_JWT_SECRET");
        requirements.put("ekyc.face.liveness-output-bucket", "EKYC_AWS_LIVENESS_BUCKET");
        requirements.put("ekyc.document.aws.key-id", "EKYC_AWS_KMS_KEY_ID");
        requirements.put("ekyc.document.s3.bucket", "EKYC_S3_BUCKET");
        requirements.put("ekyc.notification.aws-ses-from-address", "EKYC_AWS_SES_FROM_ADDRESS");
        requirements.put("ekyc.notification.sms-api-token", "EKYC_SMS_API_TOKEN");
        requirements.put("ekyc.notification.sms-sender-id", "EKYC_SMS_SENDER_ID");
        requirements.put("ekyc.webhook.secret", "EKYC_WEBHOOK_SECRET");
        requirements.put("ekyc.cors.allowed-origins", "EKYC_CORS_ALLOWED_ORIGINS");
        return Collections.unmodifiableMap(requirements);
    }

    /**
     * <strong>WHY THIS CLASS IS NOT A BEAN ANYMORE.</strong> It was a
     * {@code @Component} implementing {@link BeanFactoryPostProcessor}. That registration
     * cannot beat the component scan — the scan is performed by the
     * {@code ConfigurationClassPostProcessor}, which is itself a
     * {@code BeanFactoryPostProcessor} and therefore runs BEFORE every ordinary
     * post-processor.
     *
     * <p>Measured in the API on 09 Dec 2026 by running the packaged jar under the prod
     * profile with nothing set: the validator never got to speak, because the scan threw
     * first with {@code PlaceholderResolutionException: Could not resolve placeholder
     * 'EKYC_KAFKA_BOOTSTRAP'} — the exact failure the validator exists to replace.
     *
     * <p>The worker does not have that defect TODAY — it has no
     * {@code @ConditionalOnProperty} on a bare-placeholder property, so the scan does not
     * throw. But that is luck, not design: the next such conditional reintroduces the race
     * SILENTLY, and it would show up only in a production deploy.
     *
     * <p><strong>WHERE THE CHECK RUNS NOW.</strong>
     * {@link ProfileRequiredEnvEnvironmentPostProcessor} — an
     * {@link org.springframework.boot.env.EnvironmentPostProcessor}, registered through
     * {@code META-INF/spring.factories}. It runs during the
     * {@code ApplicationEnvironmentPreparedEvent}, which fires BEFORE the application
     * context is created at all — so before the scan, before any condition is evaluated,
     * and before any bean is created.
     */
    public ProfileRequiredEnvValidator() {
    }

    /**
     * The check itself, over an environment.
     *
     * <p><strong>WHY IT IS STATIC.</strong> The check is called from
     * {@link ProfileRequiredEnvEnvironmentPostProcessor}, which is instantiated by the
     * framework before the context exists and therefore cannot have anything autowired into
     * it. A static method takes the environment as an argument and needs nothing else.
     *
     * @param environment the environment to check
     * @throws IllegalStateException naming every missing variable
     */
    public static void check(Environment environment) {
        if (environment == null) {
            throw new IllegalStateException(
                    "Cannot validate the required environment variables: no Environment is "
                            + "available, so the check would silently pass.");
        }

        List<String> missing = new ArrayList<>();

        for (Map.Entry<String, String> requirement : REQUIRED.entrySet()) {
            String propertyPath = requirement.getKey();
            String variableName = requirement.getValue();

            String value = readRaw(environment, propertyPath);

            if (value == null || isUnresolvedPlaceholder(value)) {
                // Prefer the name INSIDE the placeholder — it is the variable that was not
                // resolved, read from the value itself rather than from a table that could
                // drift away from the YAML. Fall back to the declared mapping when the
                // property is absent entirely (no value at all to read a name from).
                String unresolvedName = extractVariableName(value);
                String name = unresolvedName != null ? unresolvedName : variableName;

                // De-duplicate: the operator sets a variable, not a property. Listing the
                // same variable twice would read like two different problems.
                if (!missing.contains(name)) {
                    missing.add(name);
                }
            }
        }

        if (!missing.isEmpty()) {
            throw new IllegalStateException(buildMessage(missing));
        }
    }

    /**
     * Reads a property, distinguishing "resolved to a value" from "is an unresolved
     * placeholder".
     *
     * <p><strong>WHY THE TRY/CATCH.</strong> {@code environment.getProperty(key)} resolves
     * placeholders against the whole property source stack, and THROWS
     * {@code PlaceholderResolutionException} when one cannot be resolved. That throw is the
     * signal this class is looking for — so it is caught, not propagated. Letting it escape
     * would mean the validator threw a Spring exception naming the FIRST missing PROPERTY,
     * before it could collect the full list and before it could say anything about the
     * VARIABLE the operator has to set.
     *
     * <p><strong>WHY NOT THE FIRST NON-NULL RAW VALUE.</strong> The YAML source holds the
     * literal text {@code "${EKYC_DB_URL}"}, while the value that actually resolves comes
     * from a HIGHER-priority source (the environment, or a system property). Reading the
     * first non-null raw value therefore found the YAML's placeholder even when the variable
     * was perfectly set, and reported every variable as missing on a fully-configured prod
     * profile. {@code getProperty} resolves against the whole stack, so it sees the value
     * that actually wins.
     *
     * @return the resolved value, or the raw placeholder text when it cannot be resolved
     */
    private static String readRaw(Environment environment, String propertyPath) {
        try {
            return environment.getProperty(propertyPath);
        } catch (org.springframework.util.PlaceholderResolutionException e) {
            // The value IS an unresolved placeholder. Return the raw text so the variable
            // name can be read out of it.
            return rawValueOf(environment, propertyPath);
        }
    }

    /**
     * Returns the raw, unresolved text of a property — the placeholder as written in the
     * configuration file.
     */
    private static String rawValueOf(Environment environment, String propertyPath) {
        if (!(environment instanceof ConfigurableEnvironment configurableEnvironment)) {
            return null;
        }
        for (PropertySource<?> source : configurableEnvironment.getPropertySources()) {
            Object raw = source.getProperty(propertyPath);
            if (raw != null) {
                return String.valueOf(raw);
            }
        }
        return null;
    }

    /**
     * Returns true when the value is a placeholder Spring could not resolve.
     *
     * <p>The shape is exact — {@code ${NAME}} — so that a legitimate value that merely
     * contains a dollar sign or a brace is not mistaken for one.
     */
    private static boolean isUnresolvedPlaceholder(String value) {
        return value.startsWith("${") && value.endsWith("}");
    }

    /**
     * Reads the variable name out of an unresolved placeholder.
     *
     * <p>{@code "${EKYC_DB_URL}"} yields {@code "EKYC_DB_URL"}. Returns {@code null} when the
     * value is not a placeholder.
     */
    private static String extractVariableName(String value) {
        if (!isUnresolvedPlaceholder(value)) {
            return null;
        }
        String name = value.substring(2, value.length() - 1);
        return name.isBlank() ? null : name;
    }

    private static String buildMessage(List<String> missing) {
        StringBuilder message = new StringBuilder()
                .append("Cannot start under the prod profile: ")
                .append(missing.size())
                .append(missing.size() == 1 ? " required environment variable is" : " required environment variables are")
                .append(" not set:");

        for (String variable : missing) {
            message.append(System.lineSeparator()).append("  ").append(variable);
        }

        return message.append(System.lineSeparator())
                .append("Set them in the environment before starting the worker. ")
                .append("A default is deliberately absent from application-prod.yml: ")
                .append("a default there is either a secret in the repository or a production ")
                .append("service silently talking to localhost.")
                .toString();
    }
}
