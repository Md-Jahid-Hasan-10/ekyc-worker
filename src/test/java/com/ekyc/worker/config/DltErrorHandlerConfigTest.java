package com.ekyc.worker.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.kafka.KafkaProperties;
import org.springframework.kafka.support.ExponentialBackOffWithMaxRetries;

/**
 * Unit tests for the parts of the dead-letter configuration that do not need a broker.
 *
 * <p><strong>Why these live apart from the integration test.</strong> The integration test
 * proves the behaviour against a real broker: that a failed message arrives in its own
 * domain's {@code .dlt} with the payload intact. What it cannot prove is the producer's
 * <em>configuration</em> — a broker that is up and healthy will happily accept a message
 * published with {@code acks=1} and no idempotence, and the difference only shows up when
 * the broker is under stress or the network drops. So the durability settings are asserted
 * here, directly on the factory's configuration properties, which is where they live.
 */
class DltErrorHandlerConfigTest {

    private final DltErrorHandlerConfig config = new DltErrorHandlerConfig();

    private KafkaProperties kafkaProperties() {
        var properties = new KafkaProperties();
        properties.getProducer().setBootstrapServers(List.of("localhost:9092"));
        return properties;
    }

    @Test
    @DisplayName("the dead-letter producer is configured for durability and ordering")
    void dltProducerFactoryIsDurable() {
        var factory = config.dltProducerFactory(kafkaProperties());

        Map<String, Object> props = factory.getConfigurationProperties();

        // A dead letter that is lost because its producer was configured less carefully than
        // the rest of the platform would be a worse failure than the one it preserved.
        assertThat(props.get(ProducerConfig.ACKS_CONFIG)).isEqualTo("all");
        assertThat(props.get(ProducerConfig.RETRIES_CONFIG)).isEqualTo(5);
        // 5 is the maximum that still preserves per-key ordering across retries.
        assertThat(props.get(ProducerConfig.MAX_IN_FLIGHT_REQUESTS_PER_CONNECTION)).isEqualTo(5);
        assertThat(props.get(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG)).isEqualTo(true);
    }

    @Test
    @DisplayName("the dead-letter producer uses the DLT value serializer, not the ordinary one")
    void dltProducerFactoryUsesTheDltValueSerializer() {
        var factory = config.dltProducerFactory(kafkaProperties());

        // The ordinary producer's JsonSerializer would encode the raw bytes of a failed
        // deserialization as a base64 JSON string, so a poison message would arrive at the
        // dead-letter topic unreadable.
        assertThat(factory.getValueSerializer()).isInstanceOf(DltValueSerializer.class);
        assertThat(factory.getKeySerializer())
                .isInstanceOf(org.apache.kafka.common.serialization.StringSerializer.class);
    }

    @Test
    @DisplayName("the retry policy is three retries with a 1s/2s/4s backoff")
    void theRetryPolicyIsThreeExponentialRetries() {
        ExponentialBackOffWithMaxRetries backOff = config.dltRetryBackOff();

        assertThat(backOff.getMaxRetries()).isEqualTo(DltErrorHandlerConfig.MAX_RETRIES);
        assertThat(backOff.getInitialInterval()).isEqualTo(DltErrorHandlerConfig.INITIAL_BACKOFF_MS);
        assertThat(backOff.getMultiplier()).isEqualTo(DltErrorHandlerConfig.BACKOFF_MULTIPLIER);
    }

    @Test
    @DisplayName("the dead-letter topic suffix is a DOT, not a hyphen")
    void theDltSuffixIsADot() {
        // The framework's default resolver appends "-dlt"; this platform's contract is
        // ".dlt". The two are one character apart and completely incompatible.
        assertThat(DltErrorHandlerConfig.DLT_SUFFIX).isEqualTo(".dlt");
    }

    @Test
    @DisplayName("the ack mode is MANUAL_IMMEDIATE")
    void theAckModeIsManualImmediate() {
        assertThat(config.workerAckMode())
                .isEqualTo(org.springframework.kafka.listener.ContainerProperties.AckMode.MANUAL_IMMEDIATE);
    }

    @Test
    @DisplayName("the DLT serializer writes raw bytes verbatim")
    void theDltSerializerWritesRawBytesVerbatim() {
        var serializer = new DltValueSerializer();
        byte[] raw = "{this is not json at all".getBytes(StandardCharsets.UTF_8);

        // Byte-for-byte. A dead-letter payload that is a base64 rendering of a payload is a
        // different document from the payload that failed, and cannot be replayed.
        assertThat(serializer.serialize("some.topic", raw)).isEqualTo(raw);
    }

    @Test
    @DisplayName("the DLT serializer writes a string as its own text, not as a JSON literal")
    void theDltSerializerWritesAStringAsText() {
        var serializer = new DltValueSerializer();
        String text = "{\"eventId\":\"abc\"}";

        // Not "\"{\\\"eventId\\\"...}\"" — the JSON string literal of the payload. That is a
        // different document from the payload itself.
        assertThat(serializer.serialize("some.topic", text))
                .isEqualTo(text.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    @DisplayName("the DLT serializer writes an envelope as JSON")
    void theDltSerializerWritesAnEnvelopeAsJson() {
        var serializer = new DltValueSerializer();
        var envelope = new java.util.LinkedHashMap<String, Object>();
        envelope.put("eventId", "abc");
        envelope.put("eventType", "DOCUMENT_UPLOADED");

        byte[] written = serializer.serialize("some.topic", envelope);

        assertThat(new String(written, StandardCharsets.UTF_8))
                .contains("\"eventId\":\"abc\"")
                .contains("\"eventType\":\"DOCUMENT_UPLOADED\"");
    }

    // -------------------------------------------------------------------------
    //  The configure() path — the one the tests above do NOT take.
    //
    //  Every test above calls serialize() on a serializer that was never configured.
    //  That is the blind spot this test closes, and it is worth saying why it was
    //  a blind spot: the assertion that breaks the dead-letter path lives INSIDE
    //  configure(), so a serializer that is never configured can never trip it.
    //
    //  The three tests above therefore passed while every dead-letter publication
    //  failed in production.
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("the DLT serializer survives configure() with the worker's own JSON settings")
    void theDltSerializerSurvivesConfigureWithTheWorkersOwnJsonSettings() {
        var serializer = new DltValueSerializer();

        // EXACTLY what the worker's application.yml:80 sets, as the Kafka client would
        // hand it over. The VALUE is false — the serializer must not write type headers.
        //
        // The KEY'S PRESENCE is what matters, and that is the whole defect: Spring
        // Kafka's JsonSerializer.configure() asserts when the serializer was configured
        // through a setter AND the config map carries spring.json.add.type.headers or
        // spring.json.type.mapping. It calls Map.containsKey, not Map.get, so a key
        // whose value is `false` trips the assertion exactly as a key whose value is
        // `true` would.
        //
        // The assertion message is:
        //   "JsonSerializer must be configured with property setters, or via
        //    configuration properties; not both"
        Map<String, Object> configs = Map.of("spring.json.add.type.headers", false);

        // This must not throw. Before the fix it threw IllegalStateException, and that
        // exception is raised while the producer is being constructed — so EVERY
        // dead-letter publication failed, not just the malformed ones.
        org.assertj.core.api.Assertions.assertThatCode(() -> serializer.configure(configs, false))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("the DLT serializer still writes raw bytes after configure()")
    void theDltSerializerStillWritesRawBytesAfterConfigure() {
        var serializer = new DltValueSerializer();
        serializer.configure(Map.of("spring.json.add.type.headers", false), false);

        byte[] raw = "{this is not json at all".getBytes(StandardCharsets.UTF_8);

        // A serializer that can be configured but cannot serialize is no better than
        // one that cannot be configured: the dead letter would still be lost.
        assertThat(serializer.serialize("some.topic", raw)).isEqualTo(raw);
    }

    @Test
    @DisplayName("the DLT serializer writes an envelope as JSON after configure()")
    void theDltSerializerWritesAnEnvelopeAsJsonAfterConfigure() {
        var serializer = new DltValueSerializer();
        serializer.configure(Map.of("spring.json.add.type.headers", false), false);

        var envelope = new java.util.LinkedHashMap<String, Object>();
        envelope.put("eventId", "abc");
        envelope.put("eventType", "DOCUMENT_UPLOADED");

        byte[] written = serializer.serialize("some.topic", envelope);

        // And the type headers must NOT be written — that is what the worker's
        // spring.json.add.type.headers: false is for. The fix must make configure()
        // legal WITHOUT turning the type headers back on.
        assertThat(new String(written, StandardCharsets.UTF_8))
                .contains("\"eventId\":\"abc\"")
                .contains("\"eventType\":\"DOCUMENT_UPLOADED\"");
        assertThat(new String(written, StandardCharsets.UTF_8))
                .doesNotContain("java.util.LinkedHashMap");
    }
}
