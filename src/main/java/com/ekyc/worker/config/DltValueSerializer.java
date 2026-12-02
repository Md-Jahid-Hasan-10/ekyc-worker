package com.ekyc.worker.config;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.apache.kafka.common.serialization.Serializer;
import org.springframework.kafka.support.serializer.JsonSerializer;

/**
 * The value serializer for messages published to a dead-letter topic.
 *
 * <p><strong>Why this class exists.</strong> When a message fails to deserialize, the
 * framework does not lose it — it records the raw bytes and the exception in the record's
 * headers, and republishes those raw bytes to the dead-letter topic. That is the behaviour
 * that makes a poison message diagnosable instead of merely absent.
 *
 * <p>But those raw bytes are a {@code byte[]}, and the worker's ordinary producer
 * serialises values with {@link JsonSerializer} — which encodes a {@code byte[]} as a
 * base64 JSON string. So a poison message would arrive at the dead-letter topic as
 * {@code "e3RoaXMgaXMgbm90IGpzb24gYXQgYWxs"} rather than as the text that failed. The
 * bytes are not lost, but they are no longer readable by eye, and an operator staring at a
 * dead letter has to decode base64 to find out what the message said. A dead-letter topic
 * exists so that a human can look at it; base64 defeats that.
 *
 * <p><strong>What this serializer does.</strong>
 *
 * <ul>
 *   <li>a {@code byte[]} — which is what a failed deserialization leaves behind — is written
 *       to the wire VERBATIM, so the dead-letter message's payload is byte-for-byte the
 *       payload that failed;
 *   <li>anything else — an envelope that deserialized successfully and then failed in the
 *       listener — is serialised as JSON, exactly as the ordinary producer would.
 * </ul>
 *
 * <p><strong>Why the two cases are treated differently.</strong> They are not the same kind
 * of value. A {@code byte[]} here is not "a message whose content happens to be bytes" —
 * it is "the message, unparsed". Encoding it as JSON would change the document: it would
 * turn a payload into a JSON string containing a base64 rendering of a payload. The
 * dead-letter message has to be the message that failed, or it cannot be replayed.
 *
 * <p><strong>Why this is not used for ordinary events.</strong> The worker's normal producer
 * keeps {@link JsonSerializer}. Ordinary events are always objects, and the JSON encoding
 * is the platform's wire format. This serializer exists for the dead-letter path only,
 * where the value may be raw bytes that must not be re-encoded.
 */
public class DltValueSerializer implements Serializer<Object> {

    private final JsonSerializer<Object> jsonSerializer;

    /**
     * Creates the serializer.
     *
     * <p>The JSON serializer is created here rather than injected, because the Kafka client
     * instantiates serializers by class name and so needs a no-argument constructor.
     */
    public DltValueSerializer() {
        this.jsonSerializer = new JsonSerializer<Object>().noTypeInfo();
    }

    @Override
    public byte[] serialize(String topic, Object data) {
        if (data == null) {
            return null;
        }

        // Raw bytes are the message itself, not a value to be encoded. Write them as they
        // are, so the dead-letter message can be replayed and read by a human.
        if (data instanceof byte[] raw) {
            return raw;
        }

        // A String is the message's text. It is written as UTF-8 bytes rather than as a
        // JSON string literal, for the same reason: a dead-letter payload that is a JSON
        // string is a different document from the payload that failed.
        if (data instanceof String text) {
            return text.getBytes(StandardCharsets.UTF_8);
        }

        // Anything else is an envelope that deserialized successfully and then failed in
        // the listener. It is JSON, and JSON is what the platform publishes.
        return jsonSerializer.serialize(topic, data);
    }

    @Override
    public void configure(Map<String, ?> configs, boolean isKey) {
        jsonSerializer.configure(configs, isKey);
    }

    @Override
    public void close() {
        jsonSerializer.close();
    }
}
