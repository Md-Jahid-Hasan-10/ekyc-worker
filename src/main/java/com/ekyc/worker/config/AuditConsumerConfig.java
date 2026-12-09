package com.ekyc.worker.config;

import com.ekyc.contracts.envelope.EventEnvelope;
import com.ekyc.worker.audit.AuditEventListener;
import com.ekyc.worker.audit.AuditEventWriter;
import com.ekyc.worker.audit.AuditHashChain;
import com.ekyc.worker.audit.AuditProjectionWriter;
import com.ekyc.worker.audit.AuditService;
import com.ekyc.worker.common.ConsumerDedupService;
import com.ekyc.worker.common.TenantContext;
import com.ekyc.worker.observability.WorkerMetrics;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariDataSource;
import java.util.HashMap;
import java.util.Map;
import javax.sql.DataSource;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.kafka.KafkaProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;
import org.springframework.kafka.listener.AcknowledgingMessageListener;
import org.springframework.kafka.listener.CommonErrorHandler;
import org.springframework.kafka.listener.ConcurrentMessageListenerContainer;
import org.springframework.kafka.listener.ContainerProperties;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Wires the audit consumer: its pool, its transaction, its listener container.
 *
 * <p><strong>Why this consumer has its own role and its own pool.</strong> The audit
 * consumer writes to two schemas — {@code audit} (the audit rows) and {@code shared} (the
 * dedup table) — and those two writes must commit TOGETHER. The reason is a specific,
 * quiet failure: if the dedup row committed first and the audit write then failed, the event
 * would be marked as processed while its audit row did not exist. The retry would arrive, the
 * dedup service would report "already seen", and the audit row would never be written. The
 * event would be lost, and nothing would report it.
 *
 * <p>One Postgres connection CAN span both schemas — a transaction is per-connection, and
 * schemas are separated by grants, not by connections. But one Spring transaction CANNOT span
 * two {@code DataSource}s: Spring binds the transaction's connection by DataSource
 * <em>instance</em>, and each {@code DataSourceTransactionManager} commits and rolls back its
 * own connection independently. Two pools would mean two connections and two commits, and the
 * atomicity would be gone.
 *
 * <p>So there is ONE pool here, authenticated as ONE role that holds rights on both
 * schemas. That is a deliberate, documented exception to the "one schema, one role"
 * invariant, and the role is deliberately narrow:
 *
 * <ul>
 *   <li>{@code USAGE} on {@code audit} and on {@code shared};
 *   <li>{@code SELECT, INSERT} on {@code audit.audit_events} and on
 *       {@code shared.consumer_dedup};
 *   <li><strong>nothing else</strong> — no {@code UPDATE}, no {@code DELETE}, no DDL rights,
 *       and it owns neither schema.
 * </ul>
 *
 * <p>The tamper-evidence property survives that exception. The role still cannot
 * {@code UPDATE} or {@code DELETE} an audit row, so nobody who can reach the audit table
 * through this pool can rewrite history. What the role CAN do is insert a new row — which is
 * the only thing an append-only audit trail needs.
 *
 * <p><strong>AND A THIRD SCHEMA, FOR TASK 5.13.</strong> The consumer also writes the audit
 * READ PROJECTION into {@code workflow.audit_projection}, so that the API can serve a
 * case's decision trail from its own schema. That write must commit with the audit write —
 * a decision trail that exists in one schema and not the other is a divergence — so it
 * goes through the SAME pool, on the SAME connection, in the SAME transaction.
 *
 * <p>The projection is the worker's ONLY write outside the schemas it owns, and the
 * privilege is the narrowest in the platform: {@code INSERT} on
 * {@code workflow.audit_projection}, and <strong>nothing else</strong>. The role cannot
 * {@code SELECT} the projection, cannot {@code UPDATE} it, cannot {@code DELETE} it, and
 * cannot reach any other table in {@code workflow}. The worker appends to the projection
 * and can do nothing else to it — and it cannot even read back what it wrote, because
 * reading is not something a writer needs to do.
 *
 * <p><strong>Why the container is built here rather than by an annotation.</strong> The
 * worker depends on the bare {@code spring-kafka} library, not on
 * {@code spring-boot-starter-kafka}, so there is no auto-configured
 * {@code ConcurrentKafkaListenerContainerFactory} and no {@code @KafkaListener} processing.
 * The container is built explicitly, which is also what makes the ack mode and the error
 * handler visible at the point where the container is created.
 *
 * <p><strong>Why the ack mode is read from the bean.</strong> The container must not commit
 * an offset for a message the listener did not successfully process. Task 5.6 owns that
 * decision — {@link DltErrorHandlerConfig#workerAckMode()} — so the container READS it from
 * there rather than hard-coding it. Two places that each decide the ack mode is two places
 * where they can disagree, and the one that is not read is the one that is in force.
 */
@Configuration
public class AuditConsumerConfig {

    /**
     * The topic the audit consumer reads.
     *
     * <p>Created by {@code ekyc-platform-infra/kafka/03-kafka-topics.sh} (task 1.4). It is
     * a constant rather than a configuration property because it is a platform-wide
     * contract: the publisher writes to it and the consumer reads from it, and a mismatch
     * means the audit trail silently never fills.
     */
    public static final String AUDIT_TOPIC = "audit.event";

    /**
     * The consumer group's group id.
     *
     * <p>Its own group, distinct from the worker's default {@code ekyc-worker} group. The
     * audit consumer must see every audit event, and a shared group would let another
     * consumer's partition assignment steal them.
     */
    public static final String CONSUMER_GROUP_ID = "ekyc-audit-consumer";

    /**
     * The audit consumer's DataSource.
     *
     * <p>Authenticated as the {@code ekyc_audit_consumer} role, which holds rights on both
     * {@code audit} and {@code shared} — see the class javadoc for why one pool serves both.
     */
    @Bean
    public DataSource auditConsumerDataSource(SchemaDataSourceProperties properties) {
        HikariDataSource dataSource = new HikariDataSource();
        dataSource.setPoolName("ekyc-worker-audit-consumer-pool");
        dataSource.setJdbcUrl(properties.getUrl());
        dataSource.setUsername(properties.getAuditConsumerUsername());
        dataSource.setPassword(properties.getAuditConsumerPassword());
        dataSource.setMaximumPoolSize(properties.getMaximumPoolSize());
        dataSource.setMinimumIdle(properties.getMinimumIdle());
        dataSource.setConnectionTimeout(properties.getConnectionTimeoutMs());
        // The search path is a convenience, not the boundary — every statement in this
        // consumer is schema-qualified anyway. The boundary is the role's grants.
        dataSource.setSchema("audit");
        return dataSource;
    }

    /**
     * The audit consumer's {@link JdbcTemplate}, over the audit consumer's DataSource.
     */
    @Bean
    public JdbcTemplate auditConsumerJdbcTemplate(
            @Qualifier("auditConsumerDataSource") DataSource auditConsumerDataSource) {
        return new JdbcTemplate(auditConsumerDataSource);
    }

    /**
     * The transaction manager over the audit consumer's DataSource.
     *
     * <p><strong>It must be built over the SAME DataSource instance the templates use.</strong>
     * Spring keys the thread-bound connection by the DataSource instance, so a transaction
     * manager over a different instance would leave the dedup insert and the audit insert on
     * two separate connections — and two separate commits, which is the exact failure this
     * configuration exists to prevent.
     */
    @Bean
    public PlatformTransactionManager auditConsumerTransactionManager(
            @Qualifier("auditConsumerDataSource") DataSource auditConsumerDataSource) {
        return new DataSourceTransactionManager(auditConsumerDataSource);
    }

    /**
     * The template the listener runs its dedup insert and audit write in.
     */
    @Bean
    public TransactionTemplate auditConsumerTransactionTemplate(
            @Qualifier("auditConsumerTransactionManager") PlatformTransactionManager transactionManager) {
        return new TransactionTemplate(transactionManager);
    }

    /**
     * The dedup service the audit consumer uses.
     *
     * <p><strong>This is a SECOND instance, over the audit consumer's DataSource</strong> —
     * not the one {@link OutboxConfig#consumerDedupService(JdbcTemplate)} publishes. The
     * published one is over the {@code shared} DataSource, and using it here would put the
     * dedup insert on a different connection from the audit insert. The dedup row would
     * commit on its own, and the failure this consumer exists to prevent would follow.
     *
     * <p>The service itself needs no change: its SQL is schema-qualified
     * ({@code INSERT INTO shared.consumer_dedup}), so it works from any DataSource whose role
     * holds the grant.
     */
    @Bean
    public ConsumerDedupService auditConsumerDedupService(
            @Qualifier("auditConsumerJdbcTemplate") JdbcTemplate jdbc) {
        return new ConsumerDedupService(jdbc);
    }

    /**
     * The tenant context helper the listener uses.
     *
     * <p>Over the audit consumer's DataSource, so that the {@code set_config} it runs lands
     * on the transaction's own connection — the one the RLS policy governs.
     */
    @Bean
    public TenantContext auditConsumerTenantContext(
            @Qualifier("auditConsumerJdbcTemplate") JdbcTemplate jdbc) {
        return new TenantContext(jdbc);
    }

    /**
     * The audit writer.
     *
     * <p>Over the audit consumer's DataSource, so the audit insert lands on the SAME
     * connection as the dedup insert — which is what makes the two commit together.
     *
     * <p>The bean is typed as the {@link AuditEventWriter} PORT, not the implementation.
     * Task 5.9 replaces the implementation with {@code AuditService}, and the port is what
     * lets that happen without the listener or the container changing.
     */
    @Bean
    public AuditEventWriter auditEventWriter(
            @Qualifier("auditConsumerJdbcTemplate") JdbcTemplate jdbc,
            AuditHashChain auditHashChain,
            WorkerMetrics metrics) {
        return new AuditService(jdbc, auditHashChain, metrics);
    }

    /**
     * The projection writer's {@link JdbcTemplate}, over the audit consumer's DataSource.
     *
     * <p><strong>IT MUST BE THE SAME DataSource INSTANCE.</strong> This is a SECOND
     * template over the SAME pool, not a second pool. Spring binds a transaction's
     * connection by DataSource instance, so a template over a different instance would put
     * the projection insert on a different connection — with its own commit, and its own
     * rollback.
     *
     * <p>That would defeat the whole point of task 5.13. The projection row and the audit
     * row must commit TOGETHER, so that a crash between them cannot leave a decision trail
     * that exists in one schema and not the other — a divergence that is invisible to
     * everything except a caller who happened to look for it.
     */
    @Bean
    public JdbcTemplate auditProjectionJdbcTemplate(
            @Qualifier("auditConsumerDataSource") DataSource auditConsumerDataSource) {
        return new JdbcTemplate(auditConsumerDataSource);
    }

    /**
     * The read-projection writer (task 5.13).
     *
     * <p>Over the audit consumer's DataSource, for the same reason as every other bean in
     * this class: the projection insert must land on the SAME connection as the dedup and
     * audit inserts.
     */
    @Bean
    public AuditProjectionWriter auditProjectionWriter(
            @Qualifier("auditProjectionJdbcTemplate") JdbcTemplate jdbc) {
        return new AuditProjectionWriter(jdbc);
    }

    /**
     * The audit chain's hash computation.
     *
     * <p>A bean of its own because the hash computation is pure and shared: the writer
     * computes a chain's hashes with it, and the verification path recomputes them with
     * it. If those were two copies of the formula they could drift — and a verifier that
     * computes a DIFFERENT hash than the writer wrote would report every chain as
     * tampered. One instance, one formula.
     */
    @Bean
    public AuditHashChain auditHashChain(ObjectMapper objectMapper) {
        return new AuditHashChain(objectMapper);
    }

    /**
     * The listener itself.
     *
     * <p><strong>THE QUALIFIER ON THE WRITER IS LOAD-BEARING.</strong> There are now
     * TWO beans of type {@link AuditEventWriter} in the context: this module's
     * {@code auditEventWriter}, over the audit consumer's pool, and
     * {@code ocrServiceAuditWriter}, over the OCR correction service's pool. Task
     * 8.12 added the second one.
     *
     * <p>Without the qualifier, Spring cannot choose between them and the context
     * fails to start:
     *
     * <pre>
     *   NoUniqueBeanDefinitionException: No qualifying bean of type
     *   'com.ekyc.worker.audit.AuditEventWriter' available: expected single matching
     *   bean but found 2: auditEventWriter,ocrServiceAuditWriter
     * </pre>
     *
     * <p>And the qualifier is not a formality: the two writers write to DIFFERENT
     * pools on purpose. The audit consumer's writer and its transaction manager are
     * over one pool, so the dedup insert and the audit insert commit together. The
     * OCR correction service's writer is over the OCR pool, so the correction, the
     * risk flag and the audit event commit together. Swapping them would put the
     * audit write on a different connection from its own transaction — which is the
     * exact failure task 8.12 exists to prevent.
     */
    @Bean
    public AuditEventListener auditEventListener(
            @Qualifier("auditConsumerDedupService") ConsumerDedupService dedupService,
            @Qualifier("auditEventWriter") AuditEventWriter writer,
            AuditProjectionWriter projectionWriter,
            @Qualifier("auditConsumerTransactionTemplate") TransactionTemplate transactionTemplate,
            @Qualifier("auditConsumerTenantContext") TenantContext tenantContext) {
        return new AuditEventListener(
                dedupService, writer, projectionWriter, transactionTemplate, tenantContext);
    }

    /**
     * The consumer configuration.
     *
     * <p><strong>The deserialization properties come from the production bean.</strong>
     * {@link DltErrorHandlerConfig#workerConsumerDeserializerProperties()} is what makes a
     * genuinely unparseable payload reach the dead-letter topic instead of sticking the
     * partition. A container configured any other way would not have that behaviour, and
     * the poison-message path would be untested against the configuration the product
     * actually runs.
     */
    @Bean
    @org.springframework.beans.factory.annotation.Qualifier("auditConsumerFactory")
    public DefaultKafkaConsumerFactory<String, EventEnvelope> auditConsumerFactory(
            KafkaProperties kafkaProperties,
            DltErrorHandlerConfig dltErrorHandlerConfig) {

        // `buildConsumerProperties()` — NOT `getConsumer().buildProperties(null)`.
        //
        // The two look equivalent and are not. `getConsumer().buildProperties(null)`
        // builds ONLY the consumer-specific keys, reading the bootstrap servers from
        // the CONSUMER sub-object — which is empty, because `spring.kafka.bootstrap-servers`
        // populates the TOP-LEVEL `KafkaProperties.bootstrapServers`. Only
        // `buildConsumerProperties()` runs `buildCommonProperties()` first and therefore
        // actually puts `bootstrap.servers` in the map.
        //
        // With the short form the consumer was constructed with `bootstrap.servers = []`
        // and died on startup with "No resolvable bootstrap urls given in bootstrap.servers".
        // This was a REAL defect, not a test artefact: the worker had never connected to
        // a broker. It was found by booting the whole context in a test — every other
        // worker test wires its own factories by hand, so nothing else could see it.
        Map<String, Object> props = new HashMap<>(kafkaProperties.buildConsumerProperties());

        props.put(ConsumerConfig.GROUP_ID_CONFIG, CONSUMER_GROUP_ID);
        // The audit trail must be complete, so a consumer that starts fresh reads from the
        // beginning of the topic rather than from the tail.
        props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        // The container commits offsets itself under MANUAL_IMMEDIATE.
        props.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
        // The typed target: this consumer KNOWS its envelope type, because the contracts jar
        // is published. The ErrorHandlingDeserializer wrapper is the same one the shared
        // configuration uses, so a payload that is not an envelope still reaches the DLT
        // rather than sticking the partition — see the method javadoc.
        props.putAll(dltErrorHandlerConfig.typedConsumerDeserializerProperties(EventEnvelope.class));

        return new DefaultKafkaConsumerFactory<>(props);
    }

    /**
     * The listener container that consumes {@code audit.event}.
     *
     * <p><strong>The ack mode is read from task 5.6's bean</strong>, so the container and
     * the error handler cannot disagree about when an offset may be committed.
     *
     * @param consumerFactory the consumer factory built above
     * @param listener        the audit listener
     * @param errorHandler    the shared error handler — retry, then dead-letter
     * @param ackMode         the ack mode, read from {@link DltErrorHandlerConfig}
     */
    @Bean
    public ConcurrentMessageListenerContainer<String, EventEnvelope> auditEventListenerContainer(
            @org.springframework.beans.factory.annotation.Qualifier("auditConsumerFactory")
            DefaultKafkaConsumerFactory<String, EventEnvelope> consumerFactory,
            AuditEventListener listener,
            CommonErrorHandler errorHandler,
            ContainerProperties.AckMode ackMode) {

        ContainerProperties containerProperties = new ContainerProperties(AUDIT_TOPIC);
        containerProperties.setAckMode(ackMode);

        ConcurrentMessageListenerContainer<String, EventEnvelope> container =
                new ConcurrentMessageListenerContainer<>(consumerFactory, containerProperties);

        container.setCommonErrorHandler(errorHandler);

        // The adapter is where the record becomes the listener's two arguments: the envelope
        // body, and the headers the correlation ID is read from.
        //
        // THE ACKNOWLEDGEMENT IS NOT OPTIONAL. The container runs under MANUAL_IMMEDIATE
        // (see {@link DltErrorHandlerConfig#workerAckMode()}), and under a manual ack mode
        // Spring commits an offset ONLY when the listener acknowledges the record. A
        // listener that never acknowledges leaves the consumer group's committed offset at
        // `-` forever.
        //
        // Measured on the running worker on 09 Dec 2026: the audit consumer consumed every
        // message on `audit.event` and wrote every audit row — and the group's
        // CURRENT-OFFSET was still `-` against a LOG-END-OFFSET of 3. The message was
        // processed and then, on the next restart, would be delivered again from the last
        // committed position. `shared.consumer_dedup` absorbed the duplicate, so no second
        // audit row appeared — but the deduplication was doing the work the offset commit
        // should have done, which is not the same thing: the deduplication window is
        // bounded and the replay is not.
        //
        // It also made `kafka_consumer_topic_records_lag` NaN, because the Kafka client
        // computes that gauge from the COMMITTED offset — so `ekyc:kafka_consumer_lag:max`
        // was NaN, and the two lag alerts (`KafkaConsumerLagHigh`,
        // `KafkaConsumerLagGrowing`) could never fire. A consumer group that cannot report
        // its own lag cannot be alerted on.
        //
        // The acknowledgement happens AFTER the listener returns, so the offset advances
        // only for a record that was actually written. If the listener throws, the
        // acknowledgement is never reached and the error handler owns the offset.
        container.setupMessageListener((AcknowledgingMessageListener<String, EventEnvelope>)
                (record, acknowledgment) -> {
                    listener.onEvent(record.value(), record.headers());
                    acknowledgment.acknowledge();
                });

        return container;
    }
}
