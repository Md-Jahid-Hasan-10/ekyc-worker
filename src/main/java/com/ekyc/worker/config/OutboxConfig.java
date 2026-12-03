package com.ekyc.worker.config;

import com.ekyc.worker.common.ConsumerDedupService;
import com.ekyc.worker.common.OutboxPublishJob;
import com.ekyc.worker.common.OutboxPoller;
import com.ekyc.worker.common.OutboxPublisher;
import com.ekyc.worker.observability.OutboxBacklogSampler;
import com.ekyc.worker.observability.WorkerMetrics;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Wires the outbox's publisher side: the poller, the publisher and the scheduled job.
 *
 * <p><strong>Which DataSource each piece uses.</strong> The poller and the publisher both use
 * the PUBLISHER's DataSource — the role with {@code SELECT, UPDATE} on
 * {@code shared.outbox}. The poller needs UPDATE because claiming a row writes a lease and
 * an attempt count; the publisher needs it to stamp {@code published_at}.
 *
 * <p>The writer's DataSource — the {@code shared} role with {@code INSERT, SELECT} only — is
 * deliberately NOT used here. A component that could publish should not also be able to
 * insert outbox rows, and vice versa.
 *
 * <p><strong>Why the claim runs in its own transaction.</strong> The claim is two statements
 * that must be atomic with each other and must commit before the publish. A
 * {@link TransactionTemplate} makes that explicit and keeps the transaction from spanning
 * the Kafka round trip.
 */
@Configuration
public class OutboxConfig {

    /**
     * The transaction manager over the publisher's DataSource.
     *
     * <p>It must be built over the SAME DataSource the publisher's template uses. Spring
     * keys the transaction's connection by the DataSource instance, so a transaction manager
     * over a different instance would leave the claim's connection unbound — and the claim
     * would not be atomic.
     */
    @Bean
    public PlatformTransactionManager outboxPublisherTransactionManager(
            @Qualifier("outboxPublisherDataSource") DataSource outboxPublisherDataSource) {
        return new org.springframework.jdbc.datasource.DataSourceTransactionManager(
                outboxPublisherDataSource);
    }

    /**
     * The template that runs the claim in its own short transaction.
     */
    @Bean
    public TransactionTemplate outboxClaimTransactionTemplate(
            @Qualifier("outboxPublisherTransactionManager") PlatformTransactionManager transactionManager) {
        return new TransactionTemplate(transactionManager);
    }

    /**
     * The poller.
     */
    @Bean
    public OutboxPoller outboxPoller(
            @Qualifier("outboxPublisherJdbcTemplate") JdbcTemplate jdbc,
            @Qualifier("outboxClaimTransactionTemplate") TransactionTemplate transactionTemplate) {
        return new OutboxPoller(jdbc, transactionTemplate);
    }

    /**
     * The publisher.
     */
    @Bean
    public OutboxPublisher outboxPublisher(
            KafkaTemplate<String, Object> kafkaTemplate,
            @Qualifier("outboxPublisherJdbcTemplate") JdbcTemplate jdbc,
            ObjectMapper objectMapper,
            WorkerMetrics metrics) {
        return new OutboxPublisher(
                kafkaTemplate, jdbc, objectMapper, OutboxPublisher.DEFAULT_MAX_ATTEMPTS, metrics);
    }

    /**
     * The sampler that publishes the outbox's backlog size and age.
     *
     * <p>It runs on the PUBLISHER's template — the role with SELECT on the outbox — so it
     * can read the backlog without being able to change it. A monitoring job that could
     * write to the table it is monitoring would be a job that could alter the evidence.
     */
    @Bean
    public OutboxBacklogSampler outboxBacklogSampler(
            @Qualifier("outboxPublisherJdbcTemplate") JdbcTemplate jdbc, WorkerMetrics metrics) {
        return new OutboxBacklogSampler(jdbc, metrics);
    }

    /**
     * The scheduled job that drains the outbox.
     */
    @Bean
    public OutboxPublishJob outboxPublishJob(OutboxPoller poller, OutboxPublisher publisher) {
        return new OutboxPublishJob(poller, publisher);
    }

    /**
     * The lease length, exposed as a bean so the configuration is visible in one place.
     */
    @Bean
    public Duration outboxClaimLease() {
        return OutboxPoller.DEFAULT_LEASE;
    }

    /**
     * The dedup service every consumer in every module uses.
     *
     * <p><strong>It runs on the WRITER's DataSource, not the publisher's.</strong> The
     * {@code shared} role has {@code INSERT} and {@code SELECT} on
     * {@code shared.consumer_dedup} — which is exactly what the service needs: it inserts a
     * row and it never updates or deletes one. The publisher's role has UPDATE on the outbox
     * and no rights at all on the dedup table.
     *
     * <p><strong>Why this bean is in the outbox's configuration class.</strong> It is here
     * because the dedup table and the outbox are both in the {@code shared} schema, and
     * because the two are the two halves of one guarantee: the outbox delivers at-least-once,
     * and the dedup service is what makes that safe for a consumer. Putting them together
     * makes the relationship visible.
     */
    @Bean
    public ConsumerDedupService consumerDedupService(JdbcTemplate sharedJdbcTemplate) {
        return new ConsumerDedupService(sharedJdbcTemplate);
    }
}
