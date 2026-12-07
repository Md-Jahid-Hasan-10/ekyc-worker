package com.ekyc.worker.notification;

import com.ekyc.worker.audit.AuditEventWriter;
import com.ekyc.worker.common.TenantContext;
import java.util.EnumMap;
import java.util.Map;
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
 * Wires the notification module.
 *
 * <p><strong>THE PROD PROFILE REFUSES THE MOCK, AND THAT IS THE POINT OF THIS CLASS.</strong>
 * MASTER.md task 9.6: the providers must be "swapped in by configuration", and task 10.4
 * requires the real one to be marked production-ready. A mock notification provider that
 * ran in production would record {@code SENT} for every customer's KYC decision while
 * delivering none of them — and the bank's evidence that it told its customer would be a
 * test double's receipt.
 *
 * <p><strong>WHY THE WORKER NEEDS ITS OWN GUARD, GIVEN THE API HAS ONE.</strong> The
 * worker and the API share no code except the contracts jar (decision D23), so the worker
 * cannot call the API's {@code ProdProfileProviderGuard} and must have its own. And the
 * worker's is the STRONGER of the two, because it reads the provider OBJECT rather than
 * the configured NAME — the same reasoning the screening module uses, and for the same
 * reason: the gap between "the name configured" and "the engine that ran" is exactly
 * where R15 lives.
 *
 * <p><strong>WHY AN UNKNOWN PROVIDER NAME IS A STARTUP FAILURE.</strong> Because the
 * alternative is a silent fallback to the mock, and a silent fallback in the notification
 * path means a bank holds a log of messages nobody sent.
 */
@Configuration
@EnableConfigurationProperties(NotificationProperties.class)
public class NotificationConfig {

    /**
     * The logger.
     */
    private static final Logger log = LoggerFactory.getLogger(NotificationConfig.class);

    /**
     * The profile that must not run a mock provider.
     */
    public static final String PROD_PROFILE = "prod";

    /**
     * The notification module's properties.
     */
    private final NotificationProperties properties;

    /**
     * The active environment, used to detect the {@code prod} profile.
     */
    private final Environment environment;

    /**
     * Creates the configuration.
     *
     * @param properties  the notification module's properties
     * @param environment the active environment
     */
    public NotificationConfig(NotificationProperties properties, Environment environment) {
        this.properties = properties;
        this.environment = environment;
    }

    /**
     * The EMAIL provider.
     *
     * @return the provider
     */
    @Bean
    public MockNotificationProvider emailNotificationProvider() {
        return providerFor(NotificationChannel.EMAIL, properties.getProviderEmail());
    }

    /**
     * The SMS provider.
     *
     * @return the provider
     */
    @Bean
    public MockNotificationProvider smsNotificationProvider() {
        return providerFor(NotificationChannel.SMS, properties.getProviderSms());
    }

    /**
     * The template set and the renderer.
     *
     * @return the template service
     */
    @Bean
    public TemplateService templateService() {
        return new TemplateService(NotificationTemplates.builtIn());
    }

    /**
     * The notification module's entry point.
     *
     * <p><strong>WHY THE PORTS ARE BEANS RATHER THAN CONSTRUCTED IN HERE.</strong> Because
     * they are the three things that change when the worker is given rights on the API's
     * {@code client} and {@code session} schemas. Making them beans means the swap is a
     * change in ONE place — the wiring — and the notification module never changes.
     *
     * <p><strong>WHY THE SERVICE'S OWN POOL IS USED.</strong> The notification log row and
     * its audit event must commit together, and Spring binds a transaction's connection by
     * DataSource INSTANCE — so the notification service, its tenant context and its audit
     * writer are all over ONE pool.
     */
    @Bean
    public NotificationService notificationService(
            @Qualifier("notificationServiceJdbcTemplate") JdbcTemplate jdbc,
            @Qualifier("notificationServiceTenantContext") TenantContext tenantContext,
            MockNotificationProvider emailNotificationProvider,
            MockNotificationProvider smsNotificationProvider,
            NotificationSwitchSource notificationSwitchSource,
            NotificationChannelSource notificationChannelSource,
            CustomerContactSource customerContactSource,
            BranchContactSource branchContactSource,
            TemplateService templateService,
            @Qualifier("notificationServiceAuditWriter") AuditEventWriter auditWriter,
            @Qualifier("notificationServiceTransactionTemplate")
                    TransactionTemplate transactionTemplate) {

        Map<NotificationChannel, NotificationProvider> providers =
                new EnumMap<>(NotificationChannel.class);
        providers.put(NotificationChannel.EMAIL, emailNotificationProvider);
        providers.put(NotificationChannel.SMS, smsNotificationProvider);

        return new NotificationService(jdbc, tenantContext, providers,
                notificationSwitchSource, notificationChannelSource, customerContactSource,
                branchContactSource, templateService, auditWriter, transactionTemplate);
    }

    /**
     * The default answer to "does the platform notify this tenant's customer?".
     *
     * <p><strong>IT IS A BEAN SO THAT IT CAN BE REPLACED, NOT SO THAT IT CAN BE USED.</strong>
     * The worker cannot read the API's compliance policy table, so this is the answer
     * until it is given rights on it. When it is, the wiring supplies a real
     * implementation instead — and because it is a bean, the swap is one line.
     */
    @Bean
    @ConditionalOnMissingBean(NotificationSwitchSource.class)
    public NotificationSwitchSource notificationSwitchSource() {
        return new DefaultNotificationSwitchSource();
    }

    /**
     * The default answer to "which channels does a decision notification use?".
     *
     * <p><strong>IT IS A BEAN SO THAT IT CAN BE REPLACED, NOT SO THAT IT CAN BE USED.</strong>
     */
    @Bean
    @ConditionalOnMissingBean(NotificationChannelSource.class)
    public NotificationChannelSource notificationChannelSource() {
        return new DefaultNotificationChannelSource();
    }

    /**
     * The default answer to "what are this session's deliverable contacts?".
     *
     * <p><strong>IT IS A BEAN SO THAT IT CAN BE REPLACED, NOT SO THAT IT CAN BE USED.</strong>
     */
    @Bean
    @ConditionalOnMissingBean(CustomerContactSource.class)
    public CustomerContactSource customerContactSource() {
        return new DefaultCustomerContactSource();
    }

    /**
     * The default answer to "how do we reach this branch?".
     *
     * <p><strong>IT IS A BEAN SO THAT IT CAN BE REPLACED, NOT SO THAT IT CAN BE USED.</strong>
     * The branch module (task 9.9) owns the branch's contact details, and it implements
     * this port. Until it does, the default reports that the branch cannot be reached, and
     * the branch alert is recorded as {@code SKIPPED_NO_ADDRESS} rather than vanishing.
     */
    @Bean
    @ConditionalOnMissingBean(BranchContactSource.class)
    public BranchContactSource branchContactSource() {
        return new DefaultBranchContactSource();
    }

    /**
     * Builds the provider for a channel, and guards it.
     *
     * @param channel the channel
     * @param choice  the configured provider name
     * @return the provider
     */
    private MockNotificationProvider providerFor(NotificationChannel channel, String choice) {
        MockNotificationProvider provider;

        if (MockNotificationProvider.NAME.equals(choice)) {
            provider = new MockNotificationProvider(channel);
        } else {
            throw new IllegalStateException(
                    "unknown " + channel + " notification provider '" + choice + "'. Valid "
                            + "values are [" + MockNotificationProvider.NAME + "]. The value "
                            + "is checked rather than defaulted, because a misspelled "
                            + "property that silently fell back to the mock would leave a "
                            + "bank holding a log of customer messages that nobody sent.");
        }

        guardAgainstUnmeasuredProvider(provider);

        log.info("the notification module is using the '{}' provider for the {} channel",
                provider.providerName(), channel);
        return provider;
    }

    /**
     * Refuses to start the {@code prod} profile with a provider that is not fit for
     * production.
     *
     * @param provider the provider to check
     */
    private void guardAgainstUnmeasuredProvider(NotificationProvider provider) {
        if (!isProdProfile()) {
            return;
        }
        if (!provider.productionReady()) {
            throw new IllegalStateException(
                    "the '" + PROD_PROFILE + "' profile refuses to start with the '"
                            + provider.providerName() + "' notification provider: it is not "
                            + "production-ready, and a notification it recorded as sent would "
                            + "be a receipt for a message nobody delivered. The bank would "
                            + "hold evidence that it told its customer, produced by a test "
                            + "double. Configure a real provider before running in "
                            + "production.");
        }
    }

    /**
     * Whether the {@code prod} profile is active.
     *
     * @return {@code true} if it is
     */
    private boolean isProdProfile() {
        return java.util.Arrays.asList(environment.getActiveProfiles()).contains(PROD_PROFILE);
    }
}
