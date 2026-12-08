package com.ekyc.worker.config;

import com.ekyc.worker.common.CorrelationIdHolder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerInterceptor;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringSerializer;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.kafka.KafkaProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.core.ProducerFactory;
import org.springframework.kafka.support.serializer.JsonSerializer;

/**
 * The worker's Kafka producer configuration.
 *
 * <p><strong>Why the correlation ID appears twice.</strong> The correlation ID is set as a Kafka
 * <em>header</em> and also lives inside the envelope <em>body</em>. That is deliberate
 * redundancy, not duplication: a consumer that reads the body gets it even if the header is
 * stripped by an intermediary, and a consumer that only has the header (a generic log
 * shipper, a metrics interceptor) gets it without deserialising the payload. If the header and
 * the body ever disagree, the body wins — the header is a copy, the body is the contract.
 *
 * <p><strong>Durability.</strong> {@code acks=all} plus a nonzero {@code retries} means the
 * broker has durably written the record before the producer is told it succeeded. With the
 * default {@code acks=1} a leader failover between the write and the acknowledgement loses
 * the record with no error reported — the exact failure the outbox exists to make impossible.
 *
 * <p><strong>Ordering.</strong> {@code max.in.flight.requests.per.connection=5} is the maximum
 * Kafka permits while still guaranteeing per-key ordering. The ordering guarantee is per
 * <em>key</em>, and the publisher's key is {@code clientId:aggregateId} (decision D17), so all
 * events for one case land in one partition and stay in order. Going above 5 would break that
 * guarantee on retry; going below it would throttle throughput for no benefit.
 */
@Configuration
public class EventPublisherConfig {

    /**
     * The Kafka header under which the correlation ID travels.
     *
     * <p>The name is the one the API's gateway and the whole platform agree on. It is a
     * constant, not a configuration property, because changing it would silently break the
     * trace across the seam.
     */
    public static final String CORRELATION_ID_HEADER = "correlationId";

    /**
     * The producer's JSON serializer, configured to add no type headers.
     *
     * <p>{@code spring.json.add.type.headers=false} is the default in this worker, and it is
     * asserted here rather than left to the YAML: type headers embed Java class names in the
     * payload, which couples the wire format to the classpath. A consumer built against a
     * different version of the contracts jar would fail to deserialise a message whose JSON is
     * perfectly valid.
     *
     * <p><strong>It is constructed WITHOUT calling a setter, and that is load-bearing.</strong>
     * The obvious spelling of this bean is
     *
     * <pre>{@code new JsonSerializer<Object>().noTypeInfo()}</pre>
     *
     * and it is WRONG, for the same reason {@link DltValueSerializer} was wrong.
     * {@code noTypeInfo()} calls {@code setAddTypeInfo(false)}, and that setter also sets the
     * serializer's private {@code setterCalled} flag to {@code true}. Spring Kafka's
     * {@code JsonSerializer.configure()} then asserts:
     *
     * <pre>{@code JsonSerializer must be configured with property setters, or via configuration properties; not both}</pre>
     *
     * The assertion fires when {@code setterCalled} is true AND the configuration map contains
     * the key {@code spring.json.add.type.headers} or {@code spring.json.type.mapping}. It
     * tests the key's <em>presence</em> with {@code Map.containsKey}, not its value — so the
     * worker's {@code spring.json.add.type.headers: false} trips it exactly as a {@code true}
     * would.
     *
     * <p>The producer's configuration map is {@code kafkaProperties.buildProducerProperties()},
     * and {@code kafka.properties.spring.json.add.type.headers} is under the shared
     * {@code kafka.properties} block, so the key IS in that map. The exception is raised by
     * {@code createProducer()}, which {@code KafkaTemplate} calls on the first send — so this
     * fails at the moment the worker publishes, not at startup, and nothing about the
     * application's health or readiness would report it.
     *
     * <p><strong>The fix keeps the behaviour and removes the trap.</strong> Constructed
     * plainly, the serializer's {@code setterCalled} stays false, so {@code configure()} may
     * legally apply the configuration properties — and {@code configure()} is exactly what
     * honours {@code spring.json.add.type.headers: false}. Measured, on this build:
     *
     * <pre>
     * plain + configure(spring.json.add.type.headers=false) -> isAddTypeInfo() = false
     * plain + configure(empty)                              -> isAddTypeInfo() = true
     * noTypeInfo() + configure(spring.json.add.type.headers=false) -> IllegalStateException
     * </pre>
     *
     * So the YAML setting does the work it was always meant to do, and the wire format is
     * unchanged: still no type headers, still no class names coupled into the payload.
     *
     * <p><strong>Why the integration test did not catch it.</strong>
     * {@code OutboxPublisherIT} builds its own factory with a config map of
     * {@code bootstrap.servers}, {@code acks}, {@code retries} and {@code enable.idempotence}
     * — and NOT {@code spring.json.add.type.headers}. The key's absence is the only reason the
     * assertion did not fire there. The test proved the publishing path works; it could not
     * prove it works with the configuration the worker actually runs with.
     */
    @Bean
    public JsonSerializer<Object> eventEnvelopeJsonSerializer() {
        return new JsonSerializer<Object>();
    }

    /**
     * The producer factory for the worker's outbound events.
     *
     * <p>Key serializer is {@link StringSerializer}: the Kafka key is
     * {@code clientId:aggregateId}, composed from two UUID columns (decision D17). Value
     * serializer is the JSON serializer above, so the wire format is the envelope's JSON and
     * nothing else.
     */
    @Bean
    public ProducerFactory<String, Object> eventProducerFactory(
            KafkaProperties kafkaProperties,
            JsonSerializer<Object> eventEnvelopeJsonSerializer) {

        // `buildProducerProperties()` — NOT `getProducer().buildProperties(null)`.
        //
        // The short form builds only the producer-specific keys and leaves
        // `bootstrap.servers` out of the map entirely, because `spring.kafka.bootstrap-servers`
        // populates the TOP-LEVEL `KafkaProperties.bootstrapServers` and only
        // `buildProducerProperties()` copies it in. The producer would then be
        // constructed with an empty bootstrap list. See the same note in
        // AuditConsumerConfig.auditConsumerFactory.
        Map<String, Object> config = new HashMap<>(kafkaProperties.buildProducerProperties());

        // Durability: every in-sync replica must acknowledge before the producer is told OK.
        config.put(ProducerConfig.ACKS_CONFIG, "all");
        // Retry transient failures (leader election, broker restart) rather than dropping them.
        config.put(ProducerConfig.RETRIES_CONFIG, 5);
        // Per-key ordering survives retries up to 5 in-flight requests. Do not raise it.
        config.put(ProducerConfig.MAX_IN_FLIGHT_REQUESTS_PER_CONNECTION, 5);
        // Idempotent producer: the broker de-duplicates retried batches by producer id and
        // sequence number, so a retry cannot append a second copy of the same record.
        config.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, true);
        // The correlation-ID interceptor is registered HERE, with the Kafka client, not
        // merely declared as a Spring bean. An interceptor bean that is never registered is
        // dead code: the producer would publish messages with no correlation header and the
        // trace would break across the seam with nothing failing.
        //
        // The Kafka client instantiates the class by name, so it must have a no-argument
        // constructor. The interceptor reads the correlation ID from a ThreadLocal, which
        // works because the client calls onSend() on the thread that is sending.
        config.put(ProducerConfig.INTERCEPTOR_CLASSES_CONFIG,
                CorrelationIdProducerInterceptor.class.getName());

        return new DefaultKafkaProducerFactory<>(config, new StringSerializer(), eventEnvelopeJsonSerializer);
    }

    /**
     * The {@link KafkaTemplate} the worker publishes through.
     *
     * <p>{@code ConditionalOnMissingBean} so a test can substitute a template that records
     * sends in memory instead of contacting a broker.
     */
    @Bean
    @ConditionalOnMissingBean(KafkaTemplate.class)
    public KafkaTemplate<String, Object> kafkaTemplate(ProducerFactory<String, Object> eventProducerFactory) {
        return new KafkaTemplate<>(eventProducerFactory);
    }

    /**
     * The producer interceptor that stamps the correlation ID onto every outgoing message.
     *
     * <p>This is the worker-side half of hand-off H6. The interceptor reads the correlation ID
     * from {@link CorrelationIdHolder}; if the current thread has none — a scheduled job, or a
     * retry of an event whose originating request is long finished — a fresh UUID is generated
     * so that <em>every</em> published message carries one. An outbound message with no
     * correlation ID cannot be traced, and an untraceable message is how events go missing
     * without anyone noticing.
     *
     * <p>The header value is UTF-8 bytes rather than a Java-serialised blob — a header must be
     * readable by anything that can talk to Kafka, including a shell script.
     *
     * <p><strong>It must have a no-argument constructor.</strong> The Kafka client
     * instantiates it by class name from {@code interceptor.classes}, so it cannot be
     * constructor-injected.
     */
    public static class CorrelationIdProducerInterceptor implements ProducerInterceptor<String, Object> {

        @Override
        public ProducerRecord<String, Object> onSend(ProducerRecord<String, Object> record) {
            if (record == null) {
                return null;
            }

            // The body is the contract, so it wins. Only stamp the header when the envelope
            // does not already carry a correlation ID of its own.
            String correlationId = correlationIdFromBody(record);
            if (correlationId == null || correlationId.isBlank()) {
                correlationId = CorrelationIdHolder.getOrCreate();
            }

            record.headers().remove(CORRELATION_ID_HEADER);
            // The header value is UTF-8 bytes, not a Java-serialised blob. A header must be
            // readable by anything that can talk to Kafka, including a shell script.
            record.headers().add(CORRELATION_ID_HEADER, correlationId.getBytes(StandardCharsets.UTF_8));

            return record;
        }

        @Override
        public void onAcknowledgement(org.apache.kafka.clients.producer.RecordMetadata metadata,
                Exception exception) {
            // Nothing to do. The correlation ID is already on the wire; the acknowledgement
            // only tells us whether the broker stored it.
        }

        @Override
        public void configure(Map<String, ?> configs) {
            // The interceptor has no configuration. It reads the correlation ID from the
            // thread, not from a Kafka property.
        }

        @Override
        public void close() {
            // Nothing to release.
        }

        /**
         * Extracts the correlation ID from the envelope body, if the body carries one.
         *
         * <p>Deliberately tolerant: the value may be a {@link com.ekyc.contracts.envelope.EventEnvelope}
         * (the normal case), a {@link Map} (a partially-built envelope), or something else
         * entirely. Anything that is not recognisable yields {@code null}, and the caller then
         * falls back to the thread-local value.
         */
        private String correlationIdFromBody(ProducerRecord<String, Object> record) {

            Object value = record.value();
            if (value == null) {
                return null;
            }
            if (value instanceof Map<?, ?> map) {
                Object raw = map.get("correlationId");
                return raw == null ? null : raw.toString();
            }
            try {
                var getter = value.getClass().getMethod("correlationId");
                Object raw = getter.invoke(value);
                return raw == null ? null : raw.toString();
            } catch (ReflectiveOperationException e) {
                // The body is not envelope-shaped. The header still gets stamped from the
                // thread-local, which is the best available answer.
                return null;
            }
        }
    }
}
