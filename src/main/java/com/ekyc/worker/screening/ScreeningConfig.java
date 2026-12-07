package com.ekyc.worker.screening;

import com.ekyc.worker.audit.AuditEventWriter;
import com.ekyc.worker.common.TenantContext;
import java.util.Arrays;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Wires the screening module.
 *
 * <p><strong>THE PROD PROFILE REFUSES THE MOCK, AND THAT IS THE POINT OF THIS
 * CLASS.</strong> MASTER.md task 9.5: the mock "MUST be clearly marked as not
 * production-ready, because the prod profile provider guard (task 4.10) must refuse it. A
 * screening result from a mock provider must never reach a production bank."
 *
 * <p><strong>WHY THE WORKER NEEDS ITS OWN GUARD, GIVEN THE API HAS ONE.</strong> The
 * API's {@code ProdProfileProviderGuard} checks the provider's NAME against a forbidden
 * list and refuses any provider whose metadata says it is not production-ready. That
 * guard is the right one to have — and it is in a DIFFERENT DEPLOYABLE. The worker and
 * the API share no code except the contracts jar (decision D23), so the worker cannot
 * call the API's guard and must have its own.
 *
 * <p>And the worker's guard is the STRONGER of the two, because it reads the provider
 * OBJECT rather than the configured NAME. The OCR module's guard says why that matters:
 * "This guard reads the ENGINE THAT ACTUALLY RUNS — the object that will produce the
 * readings. Those are different facts, and the gap between them is exactly where R15's
 * failure lives." The same gap exists here: the configuration could name a real provider
 * while the worker is wired with the mock, and then the API's guard passes while the
 * bank receives mock screenings.
 *
 * <p><strong>WHY AN UNKNOWN PROVIDER NAME IS A STARTUP FAILURE.</strong> Because the
 * alternative is a silent fallback to the mock, and a silent fallback in the screening
 * path means a bank receives screening results that no screening provider produced and
 * has no way to tell. That is MASTER.md's R15: "Mock/OSS results mistaken for real
 * ones — High — the bank trusts a non-production result", and its mitigation is "prod
 * refuses mock/OSS".
 *
 * <p><strong>AND WHY THE FAILURE IS IN THE PROD DIRECTION.</strong> A missing provider
 * or a mock provider in production must stop the worker from starting. It must not
 * degrade to a warning, because the whole value of the check is that the deployment
 * does not come up believing it is screening.
 */
@Configuration
@EnableConfigurationProperties(ScreeningProperties.class)
public class ScreeningConfig {

    /**
     * The logger.
     */
    private static final Logger log = LoggerFactory.getLogger(ScreeningConfig.class);

    /**
     * The profile that must not run an unmeasured provider.
     */
    public static final String PROD_PROFILE = "prod";

    /**
     * The screening module's properties.
     */
    private final ScreeningProperties properties;

    /**
     * The active environment, used to detect the {@code prod} profile.
     */
    private final Environment environment;

    /**
     * Creates the configuration.
     *
     * @param properties  the screening module's properties
     * @param environment the active environment
     */
    public ScreeningConfig(ScreeningProperties properties, Environment environment) {
        this.properties = properties;
        this.environment = environment;
    }

    /**
     * The screening provider, chosen by the {@code provider} property.
     *
     * @return the provider
     */
    @Bean
    public ScreeningProvider screeningProvider() {
        String choice = properties.getProvider();

        ScreeningProvider provider;
        if (MockScreeningProvider.NAME.equals(choice)) {
            provider = MockScreeningProvider.fromClasspath(properties.getMockResource());
        } else {
            throw new IllegalStateException(
                    "unknown screening provider '" + choice + "'. Valid values are "
                            + Arrays.toString(new String[] {MockScreeningProvider.NAME})
                            + ". The value is checked rather than defaulted, because a "
                            + "misspelled property that silently fell back to the mock "
                            + "provider would put screening results in front of a bank "
                            + "that no screening provider produced.");
        }

        guardAgainstUnmeasuredProvider(provider);

        log.info("the screening module is using the '{}' provider (model '{}')",
                provider.providerName(), provider.modelVersion());
        return provider;
    }

    /**
     * Refuses to start the {@code prod} profile with a provider that is not fit for
     * production.
     *
     * @param provider the provider to check
     */
    private void guardAgainstUnmeasuredProvider(ScreeningProvider provider) {
        if (!isProdProfile()) {
            return;
        }
        if (!provider.productionReady()) {
            throw new IllegalStateException(
                    "the '" + PROD_PROFILE + "' profile refuses to start with the '"
                            + provider.providerName() + "' screening provider: it is not "
                            + "production-ready, and a screening result from it would be a "
                            + "statement about a test fixture rather than about a named "
                            + "person. A bank that trusted one would have told its "
                            + "regulator it had screened a customer against a list the "
                            + "engineer typed into a test resource. Configure a real "
                            + "provider before running in production.");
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
     * The screening module's entry point.
     *
     * <p><strong>WHY THE PORTS ARE BEANS RATHER THAN CONSTRUCTED IN HERE.</strong>
     * Because they are the two things that will change when the API's workflow module
     * (task 9.1) exists and the worker's policy read is wired. Making them beans means
     * the swap is a change in ONE place — the wiring — and the screening module never
     * changes.
     *
     * <p><strong>WHY THE SERVICE'S OWN POOL IS USED.</strong> The screening request
     * and its audit event must commit together, and Spring binds a transaction's
     * connection by DataSource INSTANCE — so the screening service, its tenant context
     * and its audit writer are all over ONE pool.
     */
    @Bean
    public ScreeningService screeningService(
            @Qualifier("screeningServiceJdbcTemplate") JdbcTemplate jdbc,
            @Qualifier("screeningServiceTenantContext") TenantContext tenantContext,
            ScreeningProvider screeningProvider,
            PriorStepFailureSource priorStepFailureSource,
            ScreeningPolicySource screeningPolicySource,
            @Qualifier("screeningServiceAuditWriter") AuditEventWriter auditWriter,
            @Qualifier("screeningServiceTransactionTemplate")
                    TransactionTemplate transactionTemplate) {
        return new ScreeningService(jdbc, tenantContext, screeningProvider,
                priorStepFailureSource, screeningPolicySource, auditWriter,
                transactionTemplate);
    }

    /**
     * The default answer to "has an earlier step in this session already failed?".
     *
     * <p><strong>IT IS A BEAN SO THAT IT CAN BE REPLACED, NOT SO THAT IT CAN BE
     * USED.</strong> The worker cannot read the API's session schema, so this is the
     * answer until the workflow module exists. When it does, the wiring supplies a real
     * implementation instead — and because it is a bean, the swap is one line.
     */
    @Bean
    @ConditionalOnMissingBean(PriorStepFailureSource.class)
    public PriorStepFailureSource priorStepFailureSource() {
        return new DefaultPriorStepFailureSource();
    }

    /**
     * The default answer to "what is this tenant's screening policy?".
     *
     * <p><strong>IT IS A BEAN SO THAT IT CAN BE REPLACED, NOT SO THAT IT CAN BE
     * USED.</strong> The worker cannot read the API's compliance policy table, so this
     * is the answer until it is given rights on it.
     */
    @Bean
    @ConditionalOnMissingBean(ScreeningPolicySource.class)
    public ScreeningPolicySource screeningPolicySource() {
        return new DefaultScreeningPolicySource();
    }
}
