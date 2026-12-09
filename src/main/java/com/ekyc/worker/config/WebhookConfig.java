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
import java.util.HashMap;
import java.util.Map;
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
     * The topics that carry the events the webhook module delivers.
     *
     * <p><strong>TWO TOPICS FOR THREE EVENTS, AND THE REASON IS WORTH READING.</strong> The
     * webhook module publishes three events of its own, and they arrive on the platform's
     * topics: a submission on {@code session.submitted}, and BOTH a verdict and a
     * correction on {@code workflow.verdict_final}. The correction is a distinct EVENT
     * TYPE ({@code verdict.corrected}) on the verdict TOPIC — which is exactly what PRD
     * §9.2 rule 7 asks for, because a bank must be able to tell a first verdict from a
     * correction, and a distinct event type does that without changing the transport.
     *
     * <p>So {@code verdict.corrected} is deliberately NOT in this list: it is not a topic,
     * and subscribing to a topic that does not exist fails the container's startup rather
     * than quietly delivering nothing.
     */
    public static final String[] WEBHOOK_TOPICS = new String[] {
            "session.submitted",
            "workflow.verdict_final"
    };

    /**
     * The webhook consumer's group id.
     *
     * <p>Its own group, distinct from the audit consumer's — the two consume different
     * topics and must not claim each other's messages.
     */
    public static final String CONSUMER_GROUP_ID = "ekyc-webhook-consumer";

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
     * <p><strong>THE API-BACKED ONE, AND THIS IS THE WHOLE SWAP.</strong> The endpoint
     * configuration lives in the API's {@code client} schema and the worker has no grant on
     * it — that boundary is the architecture's, and it holds. So the lookup is a port, and
     * this is the implementation of it: the worker asks the API's internal route, which is
     * restricted to the platform's own network.
     *
     * <p><strong>THE DEV SOURCE IS THE FALLBACK, AND IT IS NOT SILENT.</strong> When no API
     * base URL is configured the worker falls back to the source that reports NO endpoints,
     * and says so at startup. "Delivered nothing" is a visible, recoverable fact; delivering
     * a verdict somewhere is not. The fallback is deliberately useless rather than
     * approximately right — a source that guessed an endpoint would be far worse than one
     * that admits it has none.
     */
    @Bean
    @org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean(
            WebhookEndpointSource.class)
    public WebhookEndpointSource webhookEndpointSource(
            WebhookProperties properties,
            com.fasterxml.jackson.databind.ObjectMapper objectMapper) {

        String apiBaseUrl = properties.getApiBaseUrl();

        if (apiBaseUrl == null || apiBaseUrl.isBlank()) {
            org.slf4j.LoggerFactory.getLogger(WebhookConfig.class).warn(
                    "No API base URL is configured for the webhook endpoint lookup, so the "
                            + "worker will deliver NOTHING. The tenant's endpoints live in "
                            + "the API's client schema and the worker has no grant on it, so "
                            + "the lookup needs the API's internal route. Set "
                            + "EKYC_WEBHOOK_API_BASE_URL.");
            return new DefaultWebhookEndpointSource();
        }

        return new com.ekyc.worker.webhook.ApiWebhookEndpointSource(
                apiBaseUrl,
                java.time.Duration.ofMillis(properties.getTimeoutMillis()),
                objectMapper);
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

    // -------------------------------------------------------------------------
    //  The consumer — the thing that makes the module a feature
    // -------------------------------------------------------------------------

    /**
     * The listener that turns platform events into webhook deliveries.
     */
    @Bean
    public com.ekyc.worker.webhook.WebhookEventListener webhookEventListener(
            WebhookService webhookService,
            com.fasterxml.jackson.databind.ObjectMapper objectMapper) {
        return new com.ekyc.worker.webhook.WebhookEventListener(webhookService, objectMapper);
    }

    /**
     * The consumer factory for the webhook consumer.
     *
     * <p><strong>IT IS THE AUDIT CONSUMER'S SHAPE, WITH ITS OWN GROUP AND ITS OWN
     * TOPICS.</strong> The deserialiser properties come from the shared error-handler
     * configuration, so a payload that is not an envelope reaches the dead-letter topic
     * instead of sticking the partition — the same behaviour the audit consumer has, and
     * the same reason.
     *
     * <p><strong>AND IT READS FROM THE EARLIEST OFFSET.</strong> A webhook the bank was
     * never told about is a case the bank did not act on, so a consumer that starts fresh
     * must catch up rather than skip.
     */
    @Bean
    @org.springframework.beans.factory.annotation.Qualifier("webhookConsumerFactory")
    public org.springframework.kafka.core.DefaultKafkaConsumerFactory<String,
            com.ekyc.contracts.envelope.EventEnvelope> webhookConsumerFactory(
            org.springframework.boot.autoconfigure.kafka.KafkaProperties kafkaProperties,
            DltErrorHandlerConfig dltErrorHandlerConfig) {

        Map<String, Object> props =
                new HashMap<>(kafkaProperties.buildConsumerProperties());

        props.put(org.apache.kafka.clients.consumer.ConsumerConfig.GROUP_ID_CONFIG,
                CONSUMER_GROUP_ID);
        props.put(org.apache.kafka.clients.consumer.ConsumerConfig.AUTO_OFFSET_RESET_CONFIG,
                "earliest");
        props.put(org.apache.kafka.clients.consumer.ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG,
                org.apache.kafka.common.serialization.StringDeserializer.class);
        props.put(org.apache.kafka.clients.consumer.ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG,
                false);
        props.putAll(dltErrorHandlerConfig.typedConsumerDeserializerProperties(
                com.ekyc.contracts.envelope.EventEnvelope.class));

        return new org.springframework.kafka.core.DefaultKafkaConsumerFactory<>(props);
    }

    /**
     * The container that consumes the topics carrying the webhook events.
     *
     * <p><strong>THE ACK MODE IS READ FROM THE SHARED BEAN</strong>, so the container and
     * the error handler cannot disagree about when an offset may be committed.
     *
     * <p><strong>AND THE TOPICS ARE THE PLATFORM'S, NOT THE WEBHOOK MODULE'S.</strong> The
     * webhook module publishes three events of its own, and they arrive on the topics that
     * carry them — the module maps each arriving event onto its own vocabulary in
     * {@code WebhookEventListener}. Subscribing to a topic named after a webhook event
     * would mean the platform published to a topic only the webhook module listens to,
     * which is not how the platform's event flow works.
     */
    @Bean
    public org.springframework.kafka.listener.ConcurrentMessageListenerContainer<String,
            com.ekyc.contracts.envelope.EventEnvelope> webhookEventListenerContainer(
            @org.springframework.beans.factory.annotation.Qualifier("webhookConsumerFactory")
            org.springframework.kafka.core.DefaultKafkaConsumerFactory<String,
                    com.ekyc.contracts.envelope.EventEnvelope> webhookConsumerFactory,
            com.ekyc.worker.webhook.WebhookEventListener listener,
            org.springframework.kafka.listener.CommonErrorHandler errorHandler,
            org.springframework.kafka.listener.ContainerProperties.AckMode ackMode) {

        org.springframework.kafka.listener.ContainerProperties containerProperties =
                new org.springframework.kafka.listener.ContainerProperties(WEBHOOK_TOPICS);
        containerProperties.setAckMode(ackMode);

        org.springframework.kafka.listener.ConcurrentMessageListenerContainer<String,
                com.ekyc.contracts.envelope.EventEnvelope> container =
                new org.springframework.kafka.listener.ConcurrentMessageListenerContainer<>(
                        webhookConsumerFactory, containerProperties);

        container.setCommonErrorHandler(errorHandler);

        // THE ACKNOWLEDGEMENT IS NOT OPTIONAL — see the same adapter in
        // {@code AuditConsumerConfig} for the full reasoning. The container runs under
        // MANUAL_IMMEDIATE, and under a manual ack mode Spring commits an offset ONLY
        // when the listener acknowledges the record.
        //
        // Measured on the running worker on 09 Dec 2026: this consumer's group
        // CURRENT-OFFSET was `-` against a LOG-END-OFFSET of 3. Every message was
        // delivered and every delivery row was written, and the group's committed offset
        // never moved. On the next restart the whole topic would be replayed, with
        // `shared.consumer_dedup` as the only thing standing between a replay and a
        // duplicate bank callback.
        //
        // The acknowledgement happens AFTER the listener returns, so the offset advances
        // only for a record that was actually handled. If the listener throws, the
        // acknowledgement is never reached and the error handler owns the offset.
        container.setupMessageListener(
                (org.springframework.kafka.listener.AcknowledgingMessageListener<String,
                        com.ekyc.contracts.envelope.EventEnvelope>) (record, acknowledgment) -> {
                    listener.onEvent(record.value(), record.headers());
                    acknowledgment.acknowledge();
                });

        return container;
    }
}
