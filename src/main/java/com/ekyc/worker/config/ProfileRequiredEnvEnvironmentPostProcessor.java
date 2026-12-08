package com.ekyc.worker.config;

import java.util.Arrays;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.env.ConfigurableEnvironment;

/**
 * Runs the prod environment check BEFORE the application context exists.
 *
 * <p><strong>WHY THIS CLASS EXISTS — A FAILURE MEASURED IN THE API, AND THE SAME SHAPE
 * LATENT HERE.</strong>
 *
 * <p>The API's prod profile declares its hosts as bare placeholders:
 *
 * <pre>{@code
 * url: ${EKYC_DB_URL}
 * }</pre>
 *
 * <p>The API's validator existed to turn "that variable is not set" into a message the
 * operator can act on. In the real application it was not producing that message. It
 * produced:
 *
 * <pre>{@code
 * Caused by: org.springframework.util.PlaceholderResolutionException:
 *   Could not resolve placeholder 'EKYC_KAFKA_BOOTSTRAP' in value "${EKYC_KAFKA_BOOTSTRAP}"
 * }</pre>
 *
 * <p>— the exact failure it exists to replace, thrown by the framework before the validator
 * ever ran. The cause was the API's {@code KafkaHealthIndicator}, which carries
 * {@code @ConditionalOnProperty(prefix = "spring.kafka", name = "bootstrap-servers")}:
 * that condition is evaluated DURING the component scan, and under the prod profile the
 * property is a bare placeholder, so resolving it throws inside the scan.
 *
 * <p>The scan runs inside the {@code ConfigurationClassPostProcessor}, which is itself a
 * {@code BeanFactoryPostProcessor} and therefore runs BEFORE every ordinary
 * post-processor. So the validator — an ordinary {@code @Component} post-processor — could
 * not win that race.
 *
 * <p><strong>THE WORKER DOES NOT HAVE THE DEFECT TODAY, BUT IT HAS THE SHAPE.</strong>
 * Measured on 09 Dec 2026 by running the packaged worker jar under the prod profile with
 * nothing set, it produced the CORRECT message — all 31 variables named — because the
 * worker has no {@code @ConditionalOnProperty} on a bare-placeholder property. Its one
 * conditional ({@code WorkerIdleKeeper}) reads a property that has a default.
 *
 * <p>That is luck, not design. The next {@code @ConditionalOnProperty} on a bare
 * placeholder reintroduces the race, and it would reintroduce it SILENTLY — the validator
 * would still pass its tests, and the failure would only appear in a production deploy.
 *
 * <p><strong>WHY AN {@code EnvironmentPostProcessor} WINS.</strong> Spring Boot runs the
 * {@code EnvironmentPostProcessor}s during the
 * {@code ApplicationEnvironmentPreparedEvent} — which fires BEFORE the application context
 * is created. There is no context yet, so there is no scan yet, so there is no condition to
 * evaluate yet. The check happens first, unconditionally.
 *
 * <p>Measured: at that point in the boot sequence the prod profile's YAML has already been
 * loaded, and the active profile is already {@code prod}. So the check sees everything it
 * needs.
 *
 * <p><strong>WHY {@code spring.factories} AND NOT A COMPONENT SCAN.</strong> The
 * {@code spring.factories} file is read before anything else in the boot sequence. A
 * post-processor registered there cannot be defeated by the scan, because the scan has not
 * happened yet. This is Boot's own supported extension point for exactly this kind of
 * early check.
 */
public class ProfileRequiredEnvEnvironmentPostProcessor implements EnvironmentPostProcessor {

    /** The profile whose environment must be complete for the worker to start. */
    private static final String PROD = "prod";

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment,
                                       SpringApplication application) {
        checkIfProd(environment);
    }

    /**
     * Applies the check, but only under the prod profile.
     *
     * <p><strong>WHY THE PROFILE GUARD IS HERE AND NOT IN
     * {@link ProfileRequiredEnvValidator#check}.</strong> The check itself is the thing
     * under test — the drift guard in {@code ProfileRequiredEnvValidatorTest} drives it
     * against an environment where nothing is set, and it must be able to do that without
     * the profile guard swallowing the result. So the guard lives at the CALL SITE, and
     * every caller goes through this method.
     *
     * @param environment the environment to check
     * @throws IllegalStateException naming every missing variable, under the prod profile
     */
    public static void checkIfProd(ConfigurableEnvironment environment) {
        if (!isProdActive(environment)) {
            return;
        }

        ProfileRequiredEnvValidator.check(environment);
    }

    /**
     * Whether the prod profile is active.
     *
     * <p><strong>WHY NOT {@code environment.getProperty("spring.profiles.active")}.</strong>
     * That reads the RAW property, which is only one of the ways a profile can be
     * activated — {@code SPRING_PROFILES_ACTIVE} as an environment variable, a
     * {@code spring.profiles.active} system property, and a profile-specific config file
     * all set it in different ways. {@link ConfigurableEnvironment#getActiveProfiles()}
     * is the resolved answer, and it is what the container itself will act on.
     *
     * @param environment the environment to inspect
     * @return true when the prod profile is active
     */
    private static boolean isProdActive(ConfigurableEnvironment environment) {
        return Arrays.asList(environment.getActiveProfiles()).contains(PROD);
    }
}
