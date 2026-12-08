package com.ekyc.worker.notification;

import com.ekyc.worker.audit.AuditEventWriter;
import com.ekyc.worker.common.TenantContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.EnumMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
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
     * The JSON mapper the SMS provider uses.
     *
     * <p>{@code null} when the configuration was built without one, which is the case
     * for the tests that only exercise the guard. The SMS provider is the only thing
     * that needs it, so its absence only matters when the SMS provider is the one
     * selected.
     */
    private final ObjectMapper objectMapper;

    /**
     * Creates the configuration.
     *
     * @param properties  the notification module's properties
     * @param environment the active environment
     */
    public NotificationConfig(NotificationProperties properties, Environment environment) {
        this(properties, environment, null);
    }

    /**
     * Creates the configuration.
     *
     * <p><strong>THIS CONSTRUCTOR IS THE ONE SPRING USES, AND THAT IS WHY IT IS
     * ANNOTATED.</strong> Because this class has TWO constructors, Spring cannot pick
     * one on its own — it needs a single "default" constructor, and with two it falls
     * back to the no-argument one, which does not exist. The failure this produces is
     * not a compile error and not a failed assertion: it is
     *
     * <pre>
     *     No default constructor found
     *     java.lang.NoSuchMethodException:
     *         com.ekyc.worker.notification.NotificationConfig$$SpringCGLIB$$0.&lt;init&gt;()
     * </pre>
     *
     * <p>and it fires when the SPRING CONTEXT LOADS, which is the moment the whole
     * worker starts. So the symptom is that the application cannot boot at all — not
     * that one provider is misconfigured.
     *
     * <p><strong>WHY THE UNIT TESTS DID NOT CATCH IT.</strong> Because the guard tests
     * construct this class DIRECTLY with {@code new}, and a directly constructed
     * object never goes through the CGLIB proxying that needs the constructor
     * resolved. The defect lives in the wiring, and the wiring is only exercised by a
     * test that starts the context. {@code JsonLoggingIT} is such a test, and it is
     * why the integration profile — not the unit suite — is where this was found.
     *
     * @param properties  the notification module's properties
     * @param environment the active environment
     * @param objectMapper the JSON mapper the SMS provider uses
     */
    @Autowired
    public NotificationConfig(NotificationProperties properties,
                              Environment environment,
                              ObjectMapper objectMapper) {
        this.properties = properties;
        this.environment = environment;
        this.objectMapper = objectMapper;
    }

    /**
     * The EMAIL provider.
     *
     * <p><strong>THE RETURN TYPE IS THE INTERFACE, NOT THE MOCK.</strong> Because the
     * mock is one implementation among several, and a bean method typed to
     * {@code MockNotificationProvider} could not return the real one at all. The whole
     * point of the seam is that the engine behind it is a configuration choice.
     *
     * @return the provider
     */
    @Bean
    public NotificationProvider emailNotificationProvider() {
        return providerFor(NotificationChannel.EMAIL, properties.getProviderEmail());
    }

    /**
     * The SMS provider.
     *
     * @return the provider
     */
    @Bean
    public NotificationProvider smsNotificationProvider() {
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
            NotificationProvider emailNotificationProvider,
            NotificationProvider smsNotificationProvider,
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
     * <p><strong>WHY THE CHOSEN PROVIDER IS A BEAN RATHER THAN BUILT HERE.</strong> Because
     * the SMS provider needs an {@code ObjectMapper} and a timeout, and the SES provider
     * needs an AWS client — and a bean method takes its collaborators as arguments, while a
     * private method cannot. So each real provider is a bean of its own, and this method
     * only CHOOSES between them by name.
     *
     * <p><strong>AND WHY THE CHOICE IS BY NAME AT ALL.</strong> Because the task says the
     * provider is chosen by configuration: "swapping from the mock to the real provider is
     * a config change, not a code change". The name is what an operator sets in an
     * environment variable, and it is checked rather than defaulted — see the failure
     * message.
     *
     * @param channel the channel
     * @param choice  the configured provider name
     * @return the provider
     */
    private NotificationProvider providerFor(NotificationChannel channel, String choice) {
        NotificationProvider provider;

        if (MockNotificationProvider.NAME.equals(choice)) {
            provider = new MockNotificationProvider(channel);
        } else if (SesEmailNotificationProvider.NAME.equals(choice)) {
            provider = sesEmailNotificationProvider();
        } else if (SslWirelessSmsNotificationProvider.NAME.equals(choice)) {
            provider = sslWirelessSmsNotificationProvider();
        } else {
            throw new IllegalStateException(
                    "unknown " + channel + " notification provider '" + choice + "'. Valid "
                            + "values are [" + MockNotificationProvider.NAME + ", "
                            + SesEmailNotificationProvider.NAME + ", "
                            + SslWirelessSmsNotificationProvider.NAME + "]. The value "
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
     * Builds the real SES email provider.
     *
     * <p><strong>WHY THE SENDER ADDRESS IS CHECKED HERE RATHER THAN LEFT TO SES.</strong>
     * Because an unverified sender produces a rejection on EVERY message, which is a
     * failure that looks like a bad address and is not one. Failing at startup, with a
     * message that says what is missing, is what lets an operator fix it in a minute
     * rather than discovering it through a customer's missing notification.
     *
     * @return the provider
     */
    private NotificationProvider sesEmailNotificationProvider() {
        String fromAddress = properties.getAwsSesFromAddress();
        if (fromAddress == null || fromAddress.isBlank()) {
            throw new IllegalStateException(
                    "the '" + SesEmailNotificationProvider.NAME + "' notification provider "
                            + "needs a sender address (ekyc.notification.aws-ses-from-address). "
                            + "It has none. The sender has to be a verified SES identity in "
                            + "the region the client talks to, and SES verifies an identity "
                            + "SEPARATELY in each region — so a sender verified in one "
                            + "region is not verified in another. Without this check every "
                            + "message would be rejected and every rejection would read like "
                            + "a bad recipient address.");
        }

        String replyTo = properties.getAwsSesReplyToAddress();
        return new SesEmailNotificationProvider(
                properties.getAwsSesRegion(),
                fromAddress,
                replyTo == null || replyTo.isBlank() ? null : replyTo);
    }

    /**
     * Builds the real SMS provider.
     *
     * <p><strong>WHY THE TOKEN AND THE SENDER ID ARE BOTH REQUIRED.</strong> Because the
     * gateway refuses a request without either, and the refusal arrives as a per-message
     * failure at runtime — for every customer, one at a time. Failing at startup says
     * "the SMS provider is not configured" once, instead.
     *
     * @return the provider
     */
    private NotificationProvider sslWirelessSmsNotificationProvider() {
        String apiToken = properties.getSmsApiToken();
        if (apiToken == null || apiToken.isBlank()) {
            throw new IllegalStateException(
                    "the '" + SslWirelessSmsNotificationProvider.NAME + "' notification "
                            + "provider needs an API token "
                            + "(ekyc.notification.sms-api-token). It has none. The token "
                            + "comes from the environment and is never in the repository.");
        }

        String senderId = properties.getSmsSenderId();
        if (senderId == null || senderId.isBlank()) {
            throw new IllegalStateException(
                    "the '" + SslWirelessSmsNotificationProvider.NAME + "' notification "
                            + "provider needs a registered sender ID "
                            + "(ekyc.notification.sms-sender-id). It has none. In "
                            + "Bangladesh a sender ID is registered with the aggregator and "
                            + "the operators against the bank's legal entity name, and "
                            + "unregistered sender IDs are blocked on the Grameenphone, "
                            + "Robi and Teletalk networks.");
        }

        return new SslWirelessSmsNotificationProvider(
                properties.getSmsEndpoint(),
                apiToken,
                senderId,
                properties.getSmsCountryCode(),
                properties.getSmsRequestTimeout(),
                objectMapper);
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
