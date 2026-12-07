package com.ekyc.worker.face;

import com.ekyc.worker.audit.AuditEventWriter;
import com.ekyc.worker.common.TenantContext;
import java.util.Arrays;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import software.amazon.awssdk.regions.Region;

/**
 * Wires the face module.
 *
 * <p><strong>THE PROD PROFILE REFUSES THE MOCK, FOR BOTH CAPABILITIES, AND THAT IS
 * THE POINT OF THIS CLASS.</strong> MASTER.md's risk R15 says a mock or OSS result
 * "must never be mistaken for a real one", and its mitigation is "prod refuses
 * mock/OSS".
 *
 * <p><strong>AND LIVENESS IS THE CAPABILITY WHERE THAT FAILURE IS WORST.</strong> A
 * mocked liveness check is a customer being wrongly cleared — a fraud control that did
 * not run, reported as a fraud control that passed. There is no symptom to detect it by.
 * Every check passes, every audit row is written, the session completes and looks
 * completely healthy. The fiction is discovered by the bank, on a real customer, in
 * production.
 *
 * <p><strong>WHY THE WORKER NEEDS ITS OWN GUARD, GIVEN THE API HAS ONE.</strong> The
 * API's {@code ProdProfileProviderGuard} checks the provider's NAME against a forbidden
 * list and refuses any provider whose metadata says it is not production-ready. That
 * guard is the right one to have — and it is in a DIFFERENT DEPLOYABLE. The worker and
 * the API share no code except the contracts jar (decision D23), so the worker cannot
 * call the API's guard and must have its own.
 *
 * <p><strong>AND WHY THIS GUARD READS THE PROVIDER OBJECT RATHER THAN THE CONFIGURED
 * NAME.</strong> Because the configuration could name {@code aws-rekognition} while the
 * worker is wired with the mock, and then the API's name-based guard passes while the
 * bank receives mock liveness results. This guard reads the object that will actually
 * run, so a NEW mock with a name nobody blocklisted still says "I am not
 * production-ready" and is still refused.
 *
 * <p><strong>WHY AN UNKNOWN PROVIDER NAME IS A STARTUP FAILURE.</strong> Because the
 * alternative is a silent fallback to the mock, and a silent fallback in the liveness
 * path means a bank receives liveness results that no liveness provider produced.
 *
 * <p><strong>WHY THE RECOGNITION CLIENT IS A SINGLE BEAN.</strong> Because MASTER.md
 * task 10.3's headline constraint is "One SDK, two capabilities" — liveness and face
 * match share the SDK and the credentials. One bean means one client instance, one
 * credential chain, one connection pool, one place to change a region or a timeout.
 *
 * <p><strong>AND WHY THE LIVENESS REGION IS GUARDED AT STARTUP.</strong> Because AWS
 * does not offer Rekognition Face Liveness in {@code ap-southeast-1} — the service is
 * offered in eight regions, and Singapore is not one of them. A deployment that
 * configured Singapore for liveness would fail at the first verification of a live
 * customer with a provider error that says nothing about the region. The guard turns
 * that into a startup failure with a message that names the regions that work.
 */
@Configuration
@EnableConfigurationProperties(FaceProperties.class)
public class FaceConfig {

    /**
     * The logger.
     */
    private static final Logger log = LoggerFactory.getLogger(FaceConfig.class);

    /**
     * The profile that must not run an unmeasured provider.
     */
    public static final String PROD_PROFILE = "prod";

    /**
     * The regions where AWS offers Amazon Rekognition Face Liveness.
     *
     * <p><strong>THIS LIST IS SHORT, AND SHORT ON PURPOSE.</strong> Face Liveness is
     * offered in eight regions, and {@code ap-southeast-1} (Singapore) is not one of
     * them — which is why the liveness capability needs its own region property.
     *
     * <p>The list is taken from AWS's own endpoints-and-quotas page, which publishes a
     * per-region transactions-per-second quota for the Face Liveness operations
     * ({@code CreateFaceLivenessSession}, {@code GetFaceLivenessSessionResults} and
     * {@code StartFaceLivenessSession}) and lists exactly these eight.
     */
    public static final Set<String> LIVENESS_REGIONS = Set.of(
            "us-east-1",
            "us-west-2",
            "eu-west-1",
            "ap-south-1",
            "ap-northeast-1",
            "ap-southeast-5",
            "ap-southeast-7",
            "sa-east-1");

    /**
     * The face module's properties.
     */
    private final FaceProperties properties;

    /**
     * The active environment, used to detect the {@code prod} profile.
     */
    private final Environment environment;

    /**
     * Creates the configuration.
     *
     * @param properties  the face module's properties
     * @param environment the active environment
     */
    public FaceConfig(FaceProperties properties, Environment environment) {
        this.properties = properties;
        this.environment = environment;
    }

    /**
     * The shared Rekognition client.
     *
     * <p><strong>IT IS A FIELD AND NOT A BEAN PARAMETER, SO THE SHARING IS
     * STRUCTURAL.</strong> Both providers below take the client from here, and this
     * field holds exactly one instance for the life of the application. That is what
     * makes "one SDK, two capabilities" true rather than merely intended — and it is
     * true even when the configuration is built by hand in a test, where Spring's
     * bean memoisation is not there to do it.
     *
     * <p>It is created lazily, on the first provider that needs it, so a deployment
     * running only the mocks never builds an SDK client it will not use.
     */
    private RekognitionSdk rekognitionSdk;

    /**
     * The shared Rekognition client, built once and used by both capabilities.
     *
     * <p><strong>THE CLIENT IS MEMOISED BY THE SPRING CONTAINER TOO.</strong> A
     * {@code @Bean} method is invoked once per application context unless the bean
     * is prototype-scoped, so the bean and the field hold the SAME instance.
     *
     * @return the shared client
     */
    @Bean
    public RekognitionSdk rekognitionSdk() {
        return sharedRekognitionSdk();
    }

    /**
     * The shared Rekognition client, built once.
     *
     * <p>Called by the {@link #rekognitionSdk()} bean method and by the providers
     * below. The second call returns the first call's instance.
     *
     * @return the shared client
     */
    RekognitionSdk sharedRekognitionSdk() {
        if (rekognitionSdk != null) {
            return rekognitionSdk;
        }

        Region region = Region.of(properties.getRegion());
        Region livenessRegion = Region.of(properties.getLivenessRegion());

        guardAgainstALivenessRegionWithoutTheService(livenessRegion);

        rekognitionSdk = new RekognitionSdk(
                region,
                livenessRegion,
                properties.getMaxFaces(),
                properties.getRequestTimeout(),
                properties.getMatchThreshold());

        log.info("the Rekognition client is configured for face match in region '{}' and "
                        + "for liveness in region '{}', with at most {} face(s) per request, "
                        + "a {} timeout and a {} similarity threshold",
                region.id(),
                livenessRegion.id(),
                properties.getMaxFaces(),
                properties.getRequestTimeout(),
                properties.getMatchThreshold());
        return rekognitionSdk;
    }

    /**
     * Refuses to start when the liveness region is one where AWS does not offer
     * Rekognition Face Liveness.
     *
     * <p><strong>WHY THIS IS A STARTUP FAILURE AND NOT A RUNTIME MISTAKE.</strong>
     * Because the failure AWS would return is `InvalidParameterException` or an
     * endpoint error at the first verification, hours into a pilot, on a live customer.
     * And because the failure it produces is a *confusing* one: the worker would report
     * a provider failure, retry it, and never tell an operator that the region is
     * simply wrong. The region list is a constant in AWS's documentation, so the check
     * is a lookup, not a guess.
     *
     * <p><strong>AND WHY IT IS A CHECKLIST RATHER THAN A REGEX.</strong> Because
     * "ap-southeast-" is a prefix of Singapore, Malaysia and Thailand, and only
     * Malaysia and Thailand have the service. A prefix test would be wrong in both
     * directions, and the list is short enough to state exactly.
     */
    private void guardAgainstALivenessRegionWithoutTheService(Region livenessRegion) {
        if (LIVENESS_REGIONS.contains(livenessRegion.id())) {
            return;
        }

        throw new IllegalStateException(
                "the liveness region '" + livenessRegion.id() + "' does not offer Amazon "
                        + "Rekognition Face Liveness. The service is available only in "
                        + LIVENESS_REGIONS + ". The face-match region ('"
                        + properties.getRegion() + "') may be different, because "
                        + "CompareFaces and DetectFaces are offered more widely than "
                        + "Face Liveness is. Set 'ekyc.face.liveness-region' to a region "
                        + "in the list, and put the liveness output bucket in that same "
                        + "region. Failing here is deliberate: the alternative is a "
                        + "provider failure at the first verification of a live customer, "
                        + "with a message that says nothing about the region.");
    }

    /**
     * The liveness provider, chosen by the {@code liveness-provider} property.
     *
     * @return the provider
     */
    @Bean
    public LivenessProvider livenessProvider() {
        String choice = properties.getLivenessProvider();

        LivenessProvider provider;
        if (MockLivenessProvider.NAME.equals(choice)) {
            provider = new MockLivenessProvider();
        } else if (RekognitionLivenessProvider.NAME.equals(choice)) {
            provider = new RekognitionLivenessProvider(
                    sharedRekognitionSdk(),
                    properties.getLivenessOutputBucket(),
                    properties.getLivenessOutputKeyPrefix());
        } else {
            throw new IllegalStateException(
                    "unknown liveness provider '" + choice + "'. Valid values are "
                            + Arrays.toString(new String[] {
                                    MockLivenessProvider.NAME,
                                    RekognitionLivenessProvider.NAME})
                            + ". The value is checked rather than defaulted, because a "
                            + "misspelled property that silently fell back to the mock "
                            + "provider would put liveness results in front of a bank "
                            + "that no liveness provider produced.");
        }

        guardAgainstUnmeasuredProvider(provider, "liveness");

        log.info("the face module is using the '{}' liveness provider (model '{}')",
                provider.providerName(), provider.modelVersion());
        return provider;
    }

    /**
     * The face-match provider, chosen by the {@code face-match-provider} property.
     *
     * @return the provider
     */
    @Bean
    public FaceMatchProvider faceMatchProvider() {
        String choice = properties.getFaceMatchProvider();

        FaceMatchProvider provider;
        if (MockFaceMatchProvider.NAME.equals(choice)) {
            provider = new MockFaceMatchProvider(properties.getMatchThreshold());
        } else if (RekognitionFaceMatchProvider.NAME.equals(choice)) {
            provider = new RekognitionFaceMatchProvider(sharedRekognitionSdk());
        } else {
            throw new IllegalStateException(
                    "unknown face-match provider '" + choice + "'. Valid values are "
                            + Arrays.toString(new String[] {
                                    MockFaceMatchProvider.NAME,
                                    RekognitionFaceMatchProvider.NAME})
                            + ". The value is checked rather than defaulted, because a "
                            + "misspelled property that silently fell back to the mock "
                            + "provider would put face-match results in front of a bank "
                            + "that no face-match provider produced.");
        }

        guardAgainstUnmeasuredProvider(provider, "face-match");

        log.info("the face module is using the '{}' face-match provider (model '{}')",
                provider.providerName(), provider.modelVersion());
        return provider;
    }

    /**
     * Refuses to start the {@code prod} profile with a provider that is not fit for
     * production.
     *
     * @param provider the provider to check
     * @param capability what the provider does, for the message
     */
    private void guardAgainstUnmeasuredProvider(Object provider, String capability) {
        if (!isProdProfile()) {
            return;
        }

        boolean productionReady;
        String providerName;
        if (provider instanceof LivenessProvider liveness) {
            productionReady = liveness.productionReady();
            providerName = liveness.providerName();
        } else if (provider instanceof FaceMatchProvider faceMatch) {
            productionReady = faceMatch.productionReady();
            providerName = faceMatch.providerName();
        } else {
            throw new IllegalStateException(
                    "the " + capability + " provider is of an unexpected type "
                            + provider.getClass().getName() + " and cannot be checked "
                            + "for production readiness.");
        }

        if (!productionReady) {
            throw new IllegalStateException(
                    "the '" + PROD_PROFILE + "' profile refuses to start with the '"
                            + providerName + "' " + capability + " provider: it is not "
                            + "production-ready, and a " + capability + " result from it "
                            + "would be a statement about a test fixture rather than "
                            + "about a named person. A bank that trusted one would have "
                            + "told its regulator it had verified a customer's "
                            + "biometrics against their document when nothing of the "
                            + "sort happened. Configure a real provider before running "
                            + "in production.");
        }
    }

    /**
     * Whether the {@code prod} profile is active.
     *
     * @return {@code true} if it is
     */
    private boolean isProdProfile() {
        return Arrays.asList(environment.getActiveProfiles()).contains(PROD_PROFILE);
    }

    /**
     * The face module's entry point.
     *
     * <p><strong>WHY THE SERVICE'S OWN POOL IS USED.</strong> The face result and its
     * audit event must commit together, and Spring binds a transaction's connection by
     * DataSource INSTANCE — so the face service, its tenant context and its audit
     * writer are all over ONE pool.
     */
    @Bean
    public FaceService faceService(
            @Qualifier("faceServiceJdbcTemplate") JdbcTemplate jdbc,
            @Qualifier("faceServiceTenantContext") TenantContext tenantContext,
            LivenessProvider livenessProvider,
            FaceMatchProvider faceMatchProvider,
            @Qualifier("faceServiceAuditWriter") AuditEventWriter auditWriter,
            @Qualifier("faceServiceTransactionTemplate")
                    TransactionTemplate transactionTemplate) {
        return new FaceService(jdbc, tenantContext, livenessProvider,
                faceMatchProvider, auditWriter, transactionTemplate);
    }
}
