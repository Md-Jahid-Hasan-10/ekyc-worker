package com.ekyc.worker.config;

import com.ekyc.worker.common.TenantContext;
import com.ekyc.worker.webhook.DefaultWebhookEndpointSource;
import com.ekyc.worker.webhook.HttpWebhookTransport;
import com.ekyc.worker.webhook.OutboxWebhookDeadLetterPublisher;
import com.ekyc.worker.webhook.WebhookDeadLetterPublisher;
import com.ekyc.worker.webhook.WebhookDispatcher;
import com.ekyc.worker.webhook.WebhookEndpointSource;
import com.ekyc.worker.webhook.WebhookProperties;
import com.ekyc.worker.webhook.WebhookRetryJob;
import com.ekyc.worker.webhook.WebhookRetryScheduleJob;
import com.ekyc.worker.webhook.WebhookService;
import com.ekyc.worker.webhook.WebhookSigner;
import com.ekyc.worker.webhook.WebhookTransport;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Wires the webhook module (worker task 9.7).
 *
 * <p><strong>ONE POOL, OVER THE WEBHOOK SERVICE'S ROLE.</strong> The delivery row, its
 * attempts and the update of its progress must commit together — Spring binds a transaction's
 * connection by DataSource INSTANCE, so two pools would mean two connections and two commits.
 *
 * <p>And the role is the narrower one: {@code ekyc_webhook_service} may write a delivery,
 * record its attempts and UPDATE its progress, and it may not administer the schema and it
 * may not DELETE anything. The bank's evidence of what the platform told it must not be
 * erasable by the platform.
 */
@Configuration
@EnableConfigurationProperties(WebhookProperties.class)
public class WebhookConfig {

    /**
     * The profile that must not sign with the development secret.
     */
    public static final String PROD_PROFILE = "prod";

    /**
     * The WEBHOOK SERVICE's DataSource.
     *
     * <p>Distinct from the per-schema {@code webhookJdbcTemplate}, which runs as
     * {@code ekyc_webhook_app} and owns the schema. The service role is the narrower one: it
     * writes deliveries and records attempts, and it may not administer anything.
     */
    @Bean
    public DataSource webhookServiceDataSource(SchemaDataSourceProperties properties) {
        com.zaxxer.hikari.HikariDataSource dataSource =
                new com.zaxxer.hikari.HikariDataSource();
        dataSource.setPoolName("ekyc-worker-webhook-service-pool");
        dataSource.setJdbcUrl(properties.getUrl());
        dataSource.setUsername(properties.getWebhookServiceUsername());
        dataSource.setPassword(properties.getWebhookServicePassword());
        dataSource.setMaximumPoolSize(properties.getMaximumPoolSize());
        dataSource.setMinimumIdle(properties.getMinimumIdle());
        dataSource.setConnectionTimeout(properties.getConnectionTimeoutMs());
        dataSource.setSchema("webhook");
        return dataSource;
    }

    /**
     * The transaction manager over the WEBHOOK SERVICE's DataSource.
     *
     * <p>Built over the SAME DataSource instance the templates use — Spring keys the
     * thread-bound connection by DataSource instance, so a transaction manager over a
     * different instance would put the attempt row and the delivery's update on two separate
     * connections, with two separate commits.
     */
    @Bean
    public PlatformTransactionManager webhookServiceTransactionManager(
            @Qualifier("webhookServiceDataSource") DataSource webhookServiceDataSource) {
        return new org.springframework.jdbc.datasource.DataSourceTransactionManager(
                webhookServiceDataSource);
    }

    /**
     * The WEBHOOK SERVICE's {@link JdbcTemplate}, over the service's DataSource.
     */
    @Bean
    public JdbcTemplate webhookServiceJdbcTemplate(
            @Qualifier("webhookServiceDataSource") DataSource webhookServiceDataSource) {
        return new JdbcTemplate(webhookServiceDataSource);
    }

    /**
     * The transaction template the webhook module records its deliveries in.
     */
    @Bean
    public TransactionTemplate webhookServiceTransactionTemplate(
            @Qualifier("webhookServiceTransactionManager")
                    PlatformTransactionManager webhookServiceTransactionManager) {
        return new TransactionTemplate(webhookServiceTransactionManager);
    }

    /**
     * The tenant-context helper the webhook module uses.
     *
     * <p>Over the webhook service's DataSource, so the {@code set_config} it runs lands on
     * the transaction's own connection — the one the RLS policy governs.
     */
    @Bean
    public TenantContext webhookServiceTenantContext(
            @Qualifier("webhookServiceJdbcTemplate") JdbcTemplate jdbc) {
        return new TenantContext(jdbc);
    }

    /**
     * The signer.
     *
     * <p>The secret is a property, so it is a CONFIGURATION change and not a code change —
     * the same rule the platform applies to every other swappable capability.
     *
     * <p><strong>AND THE {@code prod} PROFILE REFUSES THE DEVELOPMENT SECRET.</strong> A bank
     * whose webhook signature can be forged with a secret that is published in the source
     * repository has no webhook at all — and it has the bank's CONFIDENCE that it has one,
     * which is worse. Unlike the notification module's guard, this one reads the CONFIGURED
     * SECRET rather than a provider OBJECT, because there is no mock signer to confuse with
     * a real one: the secret is either the development default or it is not.
     */
    @Bean
    public WebhookSigner webhookSigner(WebhookProperties properties,
                                       org.springframework.core.env.Environment environment) {
        guardAgainstDevelopmentSecret(properties, environment);
        return new WebhookSigner(properties.getSecret(), properties.getToleranceMillis());
    }

    /**
     * Refuses to start the {@code prod} profile with the development signing secret.
     *
     * @param properties  the webhook module's properties
     * @param environment the active environment
     */
    private void guardAgainstDevelopmentSecret(WebhookProperties properties,
                                                org.springframework.core.env.Environment environment) {
        if (!java.util.Arrays.asList(environment.getActiveProfiles())
                .contains(PROD_PROFILE)) {
            return;
        }
        if (properties.isDevelopmentSecret()) {
            throw new IllegalStateException(
                    "the '" + PROD_PROFILE + "' profile refuses to start with the development "
                            + "webhook signing secret. A bank whose webhook signature can be "
                            + "forged with a secret that is published in the source repository "
                            + "has no webhook at all — and it has the bank's CONFIDENCE that it "
                            + "has one, which is worse. Configure EKYC_WEBHOOK_SECRET before "
                            + "running in production.");
        }
    }

    /**
     * The HTTP transport.
     */
    @Bean
    public WebhookTransport webhookTransport(WebhookProperties properties) {
        return new HttpWebhookTransport(
                java.time.Duration.ofMillis(properties.getTimeoutMillis()));
    }

    /**
     * Where the tenant's endpoints come from.
     *
     * <p>The default reports NO endpoints, and that is the safe direction: "delivered
     * nothing" is a visible, recoverable fact, while delivering a verdict somewhere is not.
     *
     * <p><strong>THE OVERRIDE IS A SINGLE BEAN, AND THAT IS THE WHOLE SWAP.</strong> The
     * endpoint configuration lives in the API's {@code client} schema and the worker has no
     * grant on it, so the lookup is a port — and when the cross-repo grant lands, the
     * implementation of this one bean changes and nothing else does.
     */
    @Bean
    @org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean(
            WebhookEndpointSource.class)
    public WebhookEndpointSource webhookEndpointSource() {
        return new DefaultWebhookEndpointSource();
    }

    /**
     * The dispatcher.
     */
    @Bean
    public WebhookDispatcher webhookDispatcher(
            @Qualifier("webhookServiceJdbcTemplate") JdbcTemplate jdbc,
            @Qualifier("webhookServiceTenantContext") TenantContext tenantContext,
            WebhookSigner signer,
            WebhookTransport transport,
            @Qualifier("webhookServiceTransactionTemplate")
                    TransactionTemplate transactionTemplate,
            WebhookDeadLetterPublisher deadLetterPublisher) {
        return new WebhookDispatcher(jdbc, tenantContext, signer, transport, transactionTemplate,
                deadLetterPublisher);
    }

    /**
     * Where an exhausted delivery's payload is parked.
     *
     * <p><strong>THE OUTBOX-BACKED ONE, AND IT MUST BE OVER THE WEBHOOK SERVICE'S OWN
     * POOL.</strong> The dead letter and the delivery's FAILED mark must commit together, and
     * a transaction's connection is bound by DataSource INSTANCE — so a publisher over a
     * different pool would put the dead letter and the FAILED mark on two connections, with
     * two commits, and the delivery could be marked FAILED with its payload still in memory.
     *
     * <p>That is also why the webhook service's role holds rights on BOTH {@code webhook} and
     * {@code shared}: the dead-letter row lives in {@code shared.outbox}, and the write has to
     * join the delivery's transaction. See the role's own comment in
     * {@code ekyc-platform-infra/init/02-worker-roles.sql}.
     */
    @Bean
    public WebhookDeadLetterPublisher webhookDeadLetterPublisher(
            @Qualifier("webhookServiceJdbcTemplate") JdbcTemplate jdbc,
            com.fasterxml.jackson.databind.ObjectMapper objectMapper) {
        return new OutboxWebhookDeadLetterPublisher(jdbc, objectMapper);
    }

    /**
     * The webhook module's entry point.
     *
     * <p>Wired with the webhook service's own template, tenant context and transaction
     * template — all over ONE pool, so the delivery row and its attempt commit together.
     */
    @Bean
    public WebhookService webhookService(
            @Qualifier("webhookServiceJdbcTemplate") JdbcTemplate jdbc,
            @Qualifier("webhookServiceTenantContext") TenantContext tenantContext,
            WebhookEndpointSource endpointSource,
            WebhookSigner signer,
            WebhookDispatcher dispatcher,
            @Qualifier("webhookServiceTransactionTemplate")
                    TransactionTemplate transactionTemplate) {
        return new WebhookService(jdbc, tenantContext, endpointSource, signer, dispatcher,
                transactionTemplate);
    }

    /**
     * The retry job: it attempts the deliveries whose turn has come.
     *
     * <p><strong>IT IS SCHEDULED, AND THE INTERVAL IS SHORT, BECAUSE THE SCHEDULE IS IN THE
     * DATABASE.</strong> The retry schedule spans twelve hours, but the job only has to ASK
     * which deliveries are due — the database holds {@code next_attempt_at}, so the job can
     * run every few seconds without the schedule being anywhere near "every few seconds".
     * A thread that slept between attempts would hold a connection for twelve hours.
     */
    @Bean
    public WebhookRetryJob webhookRetryJob(
            @Qualifier("webhookServiceJdbcTemplate") JdbcTemplate jdbc,
            @Qualifier("webhookServiceTenantContext") TenantContext tenantContext,
            WebhookEndpointSource endpointSource,
            WebhookDispatcher dispatcher,
            @Qualifier("webhookServiceTransactionTemplate")
                    TransactionTemplate transactionTemplate) {
        return new WebhookRetryJob(jdbc, tenantContext, endpointSource, dispatcher,
                transactionTemplate);
    }

    /**
     * The scheduled wrapper around the retry job.
     */
    @Bean
    public WebhookRetryScheduleJob webhookRetryScheduleJob(WebhookRetryJob webhookRetryJob) {
        return new WebhookRetryScheduleJob(webhookRetryJob);
    }
}
