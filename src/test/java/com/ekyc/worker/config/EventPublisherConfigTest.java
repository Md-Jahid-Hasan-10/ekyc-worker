package com.ekyc.worker.config;

import static org.assertj.core.api.Assertions.assertThat;

import com.ekyc.worker.common.CorrelationIdHolder;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.header.Header;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for the correlation-ID holder and the producer interceptor.
 *
 * <p>These do not need a broker. The interceptor is invoked directly with a record, which is
 * exactly what the Kafka client does on the sending thread.
 */
class EventPublisherConfigTest {

    @AfterEach
    void clearHolder() {
        CorrelationIdHolder.clear();
    }

    @Test
    @DisplayName("the holder round-trips a correlation ID and clears it")
    void holderRoundTrip() {
        assertThat(CorrelationIdHolder.isSet()).isFalse();

        CorrelationIdHolder.set("corr-123");
        assertThat(CorrelationIdHolder.get()).isEqualTo("corr-123");
        assertThat(CorrelationIdHolder.isSet()).isTrue();

        CorrelationIdHolder.clear();
        assertThat(CorrelationIdHolder.isSet()).isFalse();
        assertThat(CorrelationIdHolder.get()).isNull();
    }

    @Test
    @DisplayName("the holder caps an over-long correlation ID at 64 characters")
    void holderCapsLength() {
        String tooLong = "x".repeat(200);

        CorrelationIdHolder.set(tooLong);

        assertThat(CorrelationIdHolder.get()).hasSize(CorrelationIdHolder.MAX_LENGTH);
    }

    @Test
    @DisplayName("getOrCreate generates an ID when the thread has none")
    void getOrCreateGeneratesWhenUnset() {
        assertThat(CorrelationIdHolder.isSet()).isFalse();

        String generated = CorrelationIdHolder.getOrCreate();

        assertThat(generated).isNotBlank();
        assertThat(CorrelationIdHolder.get()).isEqualTo(generated);
    }

    @Test
    @DisplayName("the interceptor stamps the correlation ID from the holder onto the header")
    void interceptorStampsHeader() {
        CorrelationIdHolder.set("corr-abc");
        var interceptor = new EventPublisherConfig.CorrelationIdProducerInterceptor();
        var record = new ProducerRecord<String, Object>("audit.event", "key-1", "payload");

        interceptor.onSend(record);

        assertThat(headerValue(record, EventPublisherConfig.CORRELATION_ID_HEADER)).isEqualTo("corr-abc");
    }

    @Test
    @DisplayName("the interceptor generates a correlation ID when the thread has none")
    void interceptorGeneratesWhenUnset() {
        var interceptor = new EventPublisherConfig.CorrelationIdProducerInterceptor();
        var record = new ProducerRecord<String, Object>("audit.event", "key-1", "payload");

        interceptor.onSend(record);

        String stamped = headerValue(record, EventPublisherConfig.CORRELATION_ID_HEADER);
        assertThat(stamped).isNotBlank();
        // Every published message must carry a correlation ID — an untraceable message is how
        // events go missing without anyone noticing.
        assertThat(stamped).isEqualTo(CorrelationIdHolder.get());
    }

    @Test
    @DisplayName("the envelope body's correlation ID wins over the thread-local one")
    void bodyCorrelationIdWins() {
        CorrelationIdHolder.set("from-thread");
        var interceptor = new EventPublisherConfig.CorrelationIdProducerInterceptor();
        var record = new ProducerRecord<String, Object>("audit.event", "key-1",
                Map.of("correlationId", "from-body"));

        interceptor.onSend(record);

        assertThat(headerValue(record, EventPublisherConfig.CORRELATION_ID_HEADER)).isEqualTo("from-body");
    }

    @Test
    @DisplayName("the interceptor replaces an existing header rather than adding a second one")
    void interceptorReplacesExistingHeader() {
        var interceptor = new EventPublisherConfig.CorrelationIdProducerInterceptor();
        var record = new ProducerRecord<String, Object>("audit.event", "key-1", "payload");
        record.headers().add(EventPublisherConfig.CORRELATION_ID_HEADER,
                "stale".getBytes(StandardCharsets.UTF_8));

        CorrelationIdHolder.set("fresh");
        interceptor.onSend(record);

        long headerCount = java.util.Arrays.stream(record.headers().toArray())
                .filter(h -> EventPublisherConfig.CORRELATION_ID_HEADER.equals(h.key()))
                .count();
        assertThat(headerCount).isEqualTo(1);
        assertThat(headerValue(record, EventPublisherConfig.CORRELATION_ID_HEADER)).isEqualTo("fresh");
    }

    @Test
    @DisplayName("the producer factory is configured for durability and ordering")
    void producerFactoryIsDurable() {
        var properties = new org.springframework.boot.autoconfigure.kafka.KafkaProperties();
        properties.getProducer().setBootstrapServers(java.util.List.of("localhost:9092"));
        var factory = new EventPublisherConfig()
                .eventProducerFactory(properties, new EventPublisherConfig().eventEnvelopeJsonSerializer());

        Map<String, Object> config = factory.getConfigurationProperties();

        assertThat(config.get(ProducerConfig.ACKS_CONFIG)).isEqualTo("all");
        assertThat(config.get(ProducerConfig.RETRIES_CONFIG)).isEqualTo(5);
        // 5 is the maximum that still preserves per-key ordering across retries.
        assertThat(config.get(ProducerConfig.MAX_IN_FLIGHT_REQUESTS_PER_CONNECTION)).isEqualTo(5);
        assertThat(config.get(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG)).isEqualTo(true);
        // The interceptor must be REGISTERED, not merely declared. An unregistered
        // interceptor is dead code and the trace breaks across the seam silently.
        assertThat(config.get(ProducerConfig.INTERCEPTOR_CLASSES_CONFIG).toString())
                .contains(EventPublisherConfig.CorrelationIdProducerInterceptor.class.getName());
    }

    @Test
    @DisplayName("the JSON serializer adds no type headers")
    void serializerAddsNoTypeHeaders() {
        var serializer = new EventPublisherConfig().eventEnvelopeJsonSerializer();

        assertThat(serializer.isAddTypeInfo()).isFalse();
    }

    private String headerValue(ProducerRecord<String, Object> record, String name) {
        Header header = record.headers().lastHeader(name);
        if (header == null || header.value() == null) {
            return null;
        }
        return new String(header.value(), StandardCharsets.UTF_8);
    }
}
