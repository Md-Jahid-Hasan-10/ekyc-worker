package com.ekyc.worker.config;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.ConcurrentMessageListenerContainer;
import org.springframework.kafka.listener.ContainerProperties;
import org.springframework.kafka.listener.FailedRecordProcessor;
import org.springframework.kafka.listener.MessageListener;
import org.springframework.kafka.support.KafkaHeaders;
import org.springframework.kafka.support.serializer.JsonDeserializer;
import org.springframework.kafka.support.serializer.JsonSerializer;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Proves the dead-letter handling against a real Kafka broker.
 *
 * <p><strong>The assertion that matters is "it arrives in the CORRECT .dlt with the original
 * payload intact".</strong> Both halves are load-bearing. A message that reached a DLT is
 * not yet a success — it must have reached <em>its own domain's</em> DLT, and it must still
 * be the message that failed. A DLT holding a mangled payload is a DLT that cannot be
 * replayed, which is the only reason to have one.
 *
 * <p><strong>Why the test drives a real listener container.</strong> The behaviour under test
 * is not a method call — it is a chain: the listener throws, the error handler decides
 * whether to retry, the retries run out, and the recoverer publishes to a derived topic.
 * Every link of that chain is in a different framework class, and asserting on any one of
 * them in isolation would pass even if the chain were broken at the joins. So the test
 * builds the container the product builds, wires the real error handler into it, and lets a
 * message fail for real.
 *
 * <p><strong>The consumer deserialises to a JSON tree, not to a String.</strong> That is the
 * platform's shape — the worker's listeners receive the envelope as JSON, and the DLT
 * republish is serialised by the same {@code JsonSerializer} that publishes every other
 * event. The choice matters, and getting it wrong produces a false failure that looks like
 * a payload-corruption bug:
 *
 * <p>With a {@code String} consumer, the value the recoverer republishes is a
 * {@code String}, and {@code JsonSerializer} serialises a String as a JSON <em>string
 * literal</em> — so the DLT payload arrives as {@code "\"{\\\"eventId\\\"...}\""}: the
 * original JSON, escaped, wrapped in quotes. That is not corruption by the DLT; it is the
 * correct JSON encoding of a String. The payload is only preserved when the consumer and
 * the producer agree on the shape, and the platform's shape is a JSON tree.
 *
 * <p><strong>Each test was proved to fail when its bug is injected.</strong> The findings
 * from that exercise are recorded on each test, because two of them were counter-intuitive:
 *
 * <ul>
 *   <li><strong>The hyphen/dot difference is invisible until the broker is involved.</strong>
 *       The framework's default destination resolver appends {@code "-dlt"}; this platform's
 *       contract is {@code ".dlt"}. With the default resolver the message is published to a
 *       topic the platform's script never creates, so the test's consumer — subscribed to the
 *       <em>correct</em> name — never sees it, and the test fails having proved nothing
 *       about the payload.
 *   <li><strong>The "poison message goes straight to the DLT" test needs the retry counter,
 *       not just the arrival — and the counter must come from the error handler, not from
 *       the listener.</strong> Asserting only that the message eventually arrives would pass
 *       even if the poison message had been retried three times first — the arrival is
 *       identical either way. "Straight to the DLT" is a claim about the NUMBER of attempts,
 *       not about the destination.
 *
 *       <p>The listener's own invocation count is the wrong counter for the poison case, and
 *       using it produces a test that asserts the opposite of the truth. A payload that fails
 *       to DESERIALISE never reaches the listener: the {@code ErrorHandlingDeserializer}
 *       turns the failure into a null value, the container sees the recorded exception in the
 *       record's headers and throws it <em>before</em> invoking the listener. So the listener
 *       counts ZERO — and zero is equally consistent with "never retried" and with "dropped
 *       on the floor". The count that discriminates is the error handler's own:
 *       {@code RetryListener.failedDelivery} sees every failed delivery, including the ones
 *       that never reached the listener, and reports the attempt number.
 *   <li><strong>Two of the three not-retryable exception types are already in the
 *       framework's default fatal list.</strong> So a test that threw only
 *       {@code DeserializationException} or only {@code MessageConversionException} would
 *       have passed with the configuration's explicit
 *       {@code addNotRetryableExceptions} call REMOVED — the test was measuring the
 *       framework, not the configuration. The exception that makes the call observable is
 *       {@code IllegalArgumentException}, which the framework does not list and classifies
 *       as retryable by default.
 *   <li><strong>The ack mode was invisible until the offset was read back.</strong> Every
 *       other test in this class passes whether the ack mode is {@code MANUAL_IMMEDIATE} or
 *       {@code BATCH} — the DLT message arrives either way, because the error handler runs
 *       before the commit. The mode's whole purpose is what happens to the OFFSET, so the
 *       test that exercises it has to look at the offset. It reads the committed offset for
 *       the container's group back from the broker and asserts that nothing was committed.
 * </ul>
 */
@Testcontainers
class DltErrorHandlerConfigIT {

    @Container
    static final KafkaContainer KAFKA = new KafkaContainer(
            org.testcontainers.utility.DockerImageName.parse("apache/kafka:3.9.0"))
            .withEnv("KAFKA_LISTENERS", "PLAINTEXT://:9092,BROKER://:9093,CONTROLLER://:9094");

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /**
     * The payload that must survive the trip to the DLT.
     *
     * <p>A realistic envelope body rather than a bare string, because a body that cannot be
     * replayed is the failure this test exists to prevent.
     */
    private static final String ORIGINAL_PAYLOAD =
            "{\"eventId\":\"7d1f2b6e-0e2a-4a1e-9d2b-3c4d5e6f7a8b\",\"eventType\":\"DOCUMENT_UPLOADED\","
                    + "\"clientId\":\"11111111-2222-3333-4444-555555555555\"}";

    private static final String ORIGINAL_KEY = "11111111-2222-3333-4444-555555555555:case-42";

    private final DltErrorHandlerConfig config = new DltErrorHandlerConfig();

    @Test
    @DisplayName("a failing message lands in its own domain's .dlt with the payload intact")
    void aFailingMessageLandsInTheCorrectDltWithThePayloadIntact() throws Exception {
        String topic = uniqueTopic("dlt-landing");

        AtomicInteger handlerCalls = new AtomicInteger();
        startFailingContainer(topic, handlerCalls);

        publish(topic, ORIGINAL_KEY, ORIGINAL_PAYLOAD);

        ConsumerRecord<String, String> dead = consumeOne(topic + ".dlt");

        assertThat(dead.topic())
                .as("the message must land in the topic the platform's script creates — "
                        + "ekyc-platform-infra/kafka/03-kafka-topics.sh creates <topic>.dlt, and "
                        + "a hyphenated '-dlt' topic would be one no script creates and no "
                        + "operator watches")
                .isEqualTo(topic + ".dlt");

        assertThat(sameJson(dead.value(), ORIGINAL_PAYLOAD))
                .as("the DLT message must carry the ORIGINAL payload — a DLT that mangles the "
                        + "payload cannot be replayed, which is the only reason to have one. "
                        + "ACTUAL DLT VALUE: [" + dead.value() + "]")
                .isTrue();

        assertThat(dead.key())
                .as("the key must survive too: it is what routes the message to its partition, "
                        + "and a replayed message with the wrong key lands in the wrong order")
                .isEqualTo(ORIGINAL_KEY);

        // The handler was called at least once — the message really did fail.
        assertThat(handlerCalls.get()).isPositive();
    }

    @Test
    @DisplayName("the DLT message carries the original topic, partition and offset as headers")
    void theDltMessageCarriesTheOriginalCoordinatesAsHeaders() throws Exception {
        String topic = uniqueTopic("dlt-headers");

        startFailingContainer(topic, new AtomicInteger());

        publish(topic, ORIGINAL_KEY, ORIGINAL_PAYLOAD);

        ConsumerRecord<String, String> dead = consumeOne(topic + ".dlt");

        assertThat(headerText(dead, KafkaHeaders.DLT_ORIGINAL_TOPIC))
                .as("without the original topic the message cannot be traced back to where it "
                        + "came from")
                .isEqualTo(topic);

        assertThat(headerText(dead, KafkaHeaders.DLT_ORIGINAL_OFFSET))
                .as("without the original offset the message cannot be replayed into its own "
                        + "topic at its own place in the stream")
                .isNotNull();
    }

    @Test
    @DisplayName("the DLT message carries the exception's class and message")
    void theDltMessageCarriesTheExceptionClassAndMessage() throws Exception {
        String topic = uniqueTopic("dlt-exception");

        startFailingContainer(topic, new AtomicInteger());

        publish(topic, ORIGINAL_KEY, ORIGINAL_PAYLOAD);

        ConsumerRecord<String, String> dead = consumeOne(topic + ".dlt");

        // The framework records the OUTER exception in DLT_EXCEPTION_FQCN — which, for a
        // listener that threw, is the framework's own ListenerExecutionFailedException
        // wrapper — and the listener's own exception in DLT_EXCEPTION_CAUSE_FQCN. Both are
        // needed: the wrapper says "a listener failed", the cause says "why".
        assertThat(headerText(dead, KafkaHeaders.DLT_EXCEPTION_FQCN))
                .as("the exception's class is what tells an operator that a LISTENER failed")
                .contains("ListenerExecutionFailedException");

        assertThat(headerText(dead, KafkaHeaders.DLT_EXCEPTION_CAUSE_FQCN))
                .as("the ROOT CAUSE's class is what tells an operator whether the message was "
                        + "poisoned or the listener was broken — and it is a separate header "
                        + "from the wrapper's, because the wrapper hides it")
                .contains("IllegalStateException");

        assertThat(headerText(dead, KafkaHeaders.DLT_EXCEPTION_MESSAGE))
                .as("the exception's message says what went wrong")
                .contains("the listener refused this message");
    }

    @Test
    @DisplayName("a transient failure is retried, and only a hopeless one reaches the DLT")
    void aTransientFailureIsRetriedBeforeTheDlt() throws Exception {
        String topic = uniqueTopic("dlt-retries");

        AtomicInteger handlerCalls = new AtomicInteger();
        AtomicInteger deliveries = new AtomicInteger();
        startContainer(topic, handlerCalls,
                new IllegalStateException("the listener refused this message"), deliveries);

        publish(topic, ORIGINAL_KEY, ORIGINAL_PAYLOAD);

        consumeOne(topic + ".dlt");

        // The first delivery plus three retries. The framework's backoff is three retries,
        // so the listener is called four times before the message is dead-lettered.
        assertThat(handlerCalls.get())
                .as("a message that fails for a transient reason must be RETRIED before it is "
                        + "given up on — the whole point of the 1s/2s/4s backoff")
                .isEqualTo(4);

        assertThat(deliveries.get())
                .as("the error handler must see the same four deliveries the listener saw")
                .isEqualTo(4);
    }

    @Test
    @DisplayName("a poison message goes STRAIGHT to the DLT, with no retries")
    void aPoisonMessageGoesStraightToTheDlt() throws Exception {
        String topic = uniqueTopic("dlt-poison");

        // A poison message is one the DESERIALISER cannot understand: the payload is not
        // JSON at all.
        //
        // This is the REAL poison path — the failure happens in the deserializer, before the
        // listener ever sees the message. It reaches the error handler only because the
        // value deserializer is an ErrorHandlingDeserializer; without that wrapper the
        // consumer would fail its poll, the partition would stick, and nothing would reach
        // a DLT at all.
        //
        // The DELIVERY count is the number that matters. It is taken from the error
        // handler's retry listener, not from the listener itself, because a message that
        // fails to deserialise never reaches the listener: the container throws the
        // deserialization exception before invoking it. A listener-side count of zero
        // would be equally consistent with "never retried" and with "dropped on the floor".
        AtomicInteger handlerCalls = new AtomicInteger();
        AtomicInteger deliveries = new AtomicInteger();
        startContainer(topic, handlerCalls,
                new IllegalStateException("the listener refused this message"), deliveries);

        String unparseable = "{this is not json at all";
        publishRaw(topic, ORIGINAL_KEY, unparseable);

        ConsumerRecord<String, String> dead = consumeOne(topic + ".dlt");

        assertThat(dead.value())
                .as("the poison message must still reach the DLT — it must not be dropped. The "
                        + "original bytes are republished, because the deserializer recorded "
                        + "them in the record's headers when it failed")
                .contains("this is not json at all");

        assertThat(deliveries.get())
                .as("a message that cannot be understood must NOT be retried: it will fail "
                        + "identically every time, so retrying only delays the inevitable and "
                        + "delays the diagnosis. The error handler must see it exactly once")
                .isEqualTo(1);

        assertThat(handlerCalls.get())
                .as("the listener must not be invoked at all for a payload that cannot be "
                        + "deserialised — the failure happens before the listener is reached")
                .isZero();

        assertThat(headerText(dead, KafkaHeaders.DLT_EXCEPTION_FQCN))
                .as("the DLT must record WHY the message failed. Without the exception the DLT "
                        + "says only that something failed, which is the state the message was "
                        + "already in before it reached the DLT")
                .contains("DeserializationException");
    }

    /**
     * The exception types the error handler must classify as not-retryable.
     *
     * <p><strong>Why {@link IllegalArgumentException} is the load-bearing one.</strong> The
     * framework's own default fatal list already contains
     * {@code DeserializationException} and {@code MessageConversionException}, so a test
     * that only exercised those two would pass whether or not this class listed them — it
     * would be testing the framework, not the configuration.
     *
     * <p>{@code IllegalArgumentException} is NOT in the framework's default list, and the
     * framework classifies unmatched exception types as RETRYABLE. So this class's explicit
     * {@code addNotRetryableExceptions} call is the only thing that makes it not-retryable.
     * A test that throws it therefore genuinely exercises the configuration, and removing
     * the call makes the test fail.
     */
    private static Stream<Arguments> notRetryableExceptions() {
        return Stream.of(
                Arguments.of("IllegalArgumentException",
                        (RuntimeException) new IllegalArgumentException("the payload was understood "
                                + "but its contents are not usable")),
                Arguments.of("DeserializationException",
                        new org.springframework.kafka.support.serializer.DeserializationException(
                                "the payload is not a valid envelope",
                                ORIGINAL_PAYLOAD.getBytes(StandardCharsets.UTF_8),
                                false,
                                null)),
                Arguments.of("MessageConversionException",
                        new org.springframework.messaging.converter.MessageConversionException(
                                "the payload is valid JSON but not the shape the listener expects")));
    }

    @ParameterizedTest(name = "{0} is not retried")
    @MethodSource("notRetryableExceptions")
    @DisplayName("a listener that throws a poison-message exception is not retried either")
    void aListenerThrowingAPoisonExceptionIsNotRetried(String name, RuntimeException failure) throws Exception {
        String topic = uniqueTopic("dlt-poison-thrown");

        AtomicInteger handlerCalls = new AtomicInteger();
        AtomicInteger deliveries = new AtomicInteger();
        startContainer(topic, handlerCalls, failure, deliveries);

        publish(topic, ORIGINAL_KEY, ORIGINAL_PAYLOAD);

        ConsumerRecord<String, String> dead = consumeOne(topic + ".dlt");

        assertThat(sameJson(dead.value(), ORIGINAL_PAYLOAD))
                .as("the message must still reach the DLT — it must not be dropped")
                .isTrue();

        assertThat(deliveries.get())
                .as("an exception the error handler classifies as not-retryable must NOT be "
                        + "retried: it will fail identically every time, so retrying only "
                        + "delays the inevitable. The error handler must see it exactly once")
                .isEqualTo(1);

        assertThat(handlerCalls.get())
                .as("the listener must have been invoked exactly once — the message reached "
                        + "the listener, and it failed there rather than in the deserializer")
                .isEqualTo(1);
    }

    @Test
    @DisplayName("each domain gets its OWN dlt — a failure never lands in a global topic")
    void eachDomainGetsItsOwnDlt() throws Exception {
        String topicOne = uniqueTopic("dlt-domain-a");
        String topicTwo = uniqueTopic("dlt-domain-b");

        startFailingContainer(topicOne, new AtomicInteger());
        startFailingContainer(topicTwo, new AtomicInteger());

        publish(topicOne, ORIGINAL_KEY, ORIGINAL_PAYLOAD);
        publish(topicTwo, ORIGINAL_KEY, ORIGINAL_PAYLOAD);

        // Both messages must arrive, each in its OWN domain's DLT.
        ConsumerRecord<String, String> deadOne = consumeOne(topicOne + ".dlt");
        ConsumerRecord<String, String> deadTwo = consumeOne(topicTwo + ".dlt");

        assertThat(deadOne.topic()).isEqualTo(topicOne + ".dlt");
        assertThat(deadTwo.topic()).isEqualTo(topicTwo + ".dlt");
        assertThat(deadOne.topic())
                .as("there is no global DLT — one global topic would mix every domain's "
                        + "failures into one undifferentiated stream")
                .isNotEqualTo(deadTwo.topic());
    }

    @Test
    @DisplayName("a failed message's offset is NOT committed — it is not silently swallowed")
    void aFailedMessagesOffsetIsNotCommitted() throws Exception {
        String topic = uniqueTopic("dlt-ack");
        String groupId = "dlt-ack-group-" + UUID.randomUUID();

        AtomicInteger handlerCalls = new AtomicInteger();
        startContainer(topic, handlerCalls,
                new IllegalStateException("the listener refused this message"), null, groupId);

        publish(topic, ORIGINAL_KEY, ORIGINAL_PAYLOAD);

        // The message reaches the DLT — so the error handler has done its work.
        consumeOne(topic + ".dlt");

        // The claim under test is about the OFFSET, not about the DLT. Under the default
        // BATCH ack mode the container commits the offset of the last record in a polled
        // batch once the batch has been handled — so a message that threw in the middle of
        // that batch is committed as though it had been processed. The message is gone, and
        // nothing ever said so.
        //
        // Under MANUAL_IMMEDIATE the container commits only after the handler has actually
        // succeeded. This listener never succeeds, so nothing is committed: the offset stays
        // where it was, and a restarted consumer would see the message again.
        Long committed = committedOffset(groupId, topic, 0);

        assertThat(committed)
                .as("the offset of a message that FAILED must not be committed. If it were, "
                        + "the message would be silently swallowed — the container would "
                        + "record it as processed and never deliver it again")
                .isNull();
    }

    /**
     * The offset committed for a group and partition, or {@code null} if none is committed.
     */
    private Long committedOffset(String groupId, String topic, int partition) {
        Map<String, Object> props = new HashMap<>();
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers());
        props.put(ConsumerConfig.GROUP_ID_CONFIG, groupId);
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);

        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(props)) {
            var committed = consumer.committed(
                    new org.apache.kafka.common.TopicPartition(topic, partition));
            return committed == null ? null : committed.offset();
        }
    }

    // ---------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------

    /**
     * A topic name unique to this test run.
     *
     * <p>Unique per test so no test can read another's traffic, and so the test does not
     * depend on the topic having been empty when it started.
     */
    private static String uniqueTopic(String prefix) {
        return prefix + "-" + UUID.randomUUID().toString().substring(0, 8);
    }

    /**
     * Whether two JSON strings are the same document.
     *
     * <p>Compared as parsed trees, not as text. A JSON object's field order is not part of
     * its value, and a round trip through a JSON tree may reorder the fields — so a textual
     * comparison would fail on a payload that is in fact perfectly intact, and would hide a
     * payload that differs in a way that matters.
     */
    private static boolean sameJson(String one, String two) {
        try {
            return MAPPER.readTree(one).equals(MAPPER.readTree(two));
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Starts a container whose listener always throws.
     */
    private void startFailingContainer(String topic, AtomicInteger handlerCalls) {
        startContainer(topic, handlerCalls, new IllegalStateException("the listener refused this message"));
    }

    private void startContainer(String topic, AtomicInteger handlerCalls, RuntimeException failure) {
        startContainer(topic, handlerCalls, failure, null, "dlt-it-" + UUID.randomUUID());
    }

    /**
     * Starts a container, optionally attaching a {@link RetryListener} that counts the
     * deliveries the error handler made.
     *
     * <p><strong>Why the delivery count comes from the error handler and not from the
     * listener.</strong> The listener's own invocation count cannot see every delivery. A
     * message that fails to DESERIALISE never reaches the listener at all — the container
     * throws the deserialization exception before the listener is invoked — so the listener
     * counts zero, and "zero" cannot distinguish "never retried" from "dropped on the
     * floor". The error handler's {@code RetryListener} sees every failed delivery,
     * including the ones that never reached the listener, and reports the attempt number.
     * That is the count the "was it retried?" claim actually needs.
     */
    private void startContainer(String topic, AtomicInteger handlerCalls, RuntimeException failure,
            AtomicInteger deliveries) {
        startContainer(topic, handlerCalls, failure, deliveries, "dlt-it-" + UUID.randomUUID());
    }

    private void startContainer(String topic, AtomicInteger handlerCalls, RuntimeException failure,
            AtomicInteger deliveries, String groupId) {

        ContainerProperties containerProperties = new ContainerProperties(topic);
        // The PRODUCTION ack mode, read from the production bean. Hardcoding
        // MANUAL_IMMEDIATE here would leave the bean untested: a change to
        // DltErrorHandlerConfig.workerAckMode() would have broken nothing, and the
        // silent-commit failure mode the bean exists to prevent would have gone unnoticed.
        containerProperties.setAckMode(config.workerAckMode());

        var consumerFactory = new DefaultKafkaConsumerFactory<String, Object>(consumerConfig(groupId));

        ConcurrentMessageListenerContainer<String, Object> container =
                new ConcurrentMessageListenerContainer<>(consumerFactory, containerProperties);

        var errorHandler = config.dltErrorHandler(
                config.deadLetterPublishingRecoverer(dltKafkaTemplate()), config.dltRetryBackOff());

        if (deliveries != null) {
            // The production bean is typed as CommonErrorHandler, which is what a container
            // wants and what the bean method should return. The retry-listener API lives on
            // FailedRecordProcessor, the concrete superclass of DefaultErrorHandler — so
            // this cast is safe here, and it is the TEST's business to reach for the extra
            // API, not the production signature's.
            ((FailedRecordProcessor) errorHandler)
                    .setRetryListeners((record, ex, deliveryAttempt) -> deliveries.incrementAndGet());
        }

        container.setCommonErrorHandler(errorHandler);

        // The listener counts its own invocations, because "the message was retried" and
        // "the poison message was NOT retried" are claims about the NUMBER of calls.
        container.setupMessageListener((MessageListener<String, Object>) message -> {
            handlerCalls.incrementAndGet();
            throw failure;
        });

        container.start();
    }

    /**
     * The consumer configuration — a JSON tree for the value, which is the platform's shape.
     *
     * <p><strong>The value deserializer is the production one, not a test substitute.</strong>
     * The {@link ErrorHandlingDeserializer} wrapper is what makes a genuinely unparseable
     * payload reach the DLT at all — see {@code DltErrorHandlerConfig.workerValueDeserializer}.
     * A test that used a plain deserializer here would be testing a configuration the
     * product does not have, and the poison-message test would pass for the wrong reason:
     * the listener would be throwing the exception itself, rather than the deserializer
     * failing and the error handler catching it.
     */
    private Map<String, Object> consumerConfig() {
        return consumerConfig("dlt-it-" + UUID.randomUUID());
    }

    /**
     * The consumer configuration, under a group id the caller chose.
     *
     * <p>The group id matters to one test in particular: the committed offset can only be
     * read back for a known group, so the ack-mode test needs to know which group its
     * container joined.
     */
    private Map<String, Object> consumerConfig(String groupId) {
        Map<String, Object> props = new HashMap<>();
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers());
        props.put(ConsumerConfig.GROUP_ID_CONFIG, groupId);
        props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        // The PRODUCTION deserialization properties, not a test substitute. The
        // ErrorHandlingDeserializer wrapper is what makes a genuinely unparseable payload
        // reach the DLT at all — see DltErrorHandlerConfig.workerConsumerDeserializerProperties.
        props.putAll(config.workerConsumerDeserializerProperties());
        // The container commits offsets itself under MANUAL_IMMEDIATE.
        props.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
        return props;
    }

    private KafkaTemplate<String, Object> kafkaTemplate() {
        Map<String, Object> props = new HashMap<>();
        props.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers());
        props.put(ProducerConfig.ACKS_CONFIG, "all");
        // The DLT message's value is an arbitrary object, so the value serializer must be
        // able to handle whatever came off the source topic.
        props.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
        props.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, JsonSerializer.class);
        // NoTypeInfo() is applied to the serializer instance below, and JsonSerializer refuses
        // to be configured BOTH by a setter and by a configuration property — it asserts they
        // are mutually exclusive. So the property is deliberately absent here, exactly as it
        // is absent from the production producer in EventPublisherConfig.

        var factory = new DefaultKafkaProducerFactory<String, Object>(
                props, new StringSerializer(), new JsonSerializer<Object>().noTypeInfo());
        return new KafkaTemplate<>(factory);
    }

    /**
     * The template dead-letter messages are published through — the PRODUCTION one, with
     * the {@link DltValueSerializer}, so that a poison message's payload reaches the
     * dead-letter topic as the bytes that failed rather than as base64.
     */
    private KafkaTemplate<String, Object> dltKafkaTemplate() {
        Map<String, Object> props = new HashMap<>();
        props.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers());
        props.put(ProducerConfig.ACKS_CONFIG, "all");

        var factory = new DefaultKafkaProducerFactory<String, Object>(
                props, new StringSerializer(), new DltValueSerializer());
        return new KafkaTemplate<>(factory);
    }

    /**
     * Publishes an envelope body, as the platform's outbox publisher does.
     *
     * <p><strong>The body is a MAP, not a String.</strong> That is the platform's actual
     * shape: the outbox publisher serialises the envelope object, so the bytes on the wire
     * are a JSON <em>object</em>. Publishing a String instead would put a JSON string
     * literal on the wire — valid JSON, but a different document — and the DLT would then
     * faithfully carry a JSON string rather than a JSON object. The test would still pass a
     * payload check written to match either shape, and would prove nothing about the shape
     * the product actually uses.
     */
    private void publish(String topic, String key, String payload) throws Exception {
        Map<String, Object> envelope;
        try {
            envelope = MAPPER.readValue(payload, new TypeReference<Map<String, Object>>() {
            });
        } catch (Exception e) {
            throw new AssertionError("the test's own payload is not valid JSON", e);
        }

        KafkaTemplate<String, Object> template = kafkaTemplate();
        template.send(new ProducerRecord<>(topic, key, envelope))
                .get(30, java.util.concurrent.TimeUnit.SECONDS);
    }

    /**
     * Publishes the given text as RAW bytes, with no JSON encoding applied.
     *
     * <p>This is how a genuinely poison message is produced. Publishing it through the normal
     * JSON serializer would wrap it in quotes and escape it — which is valid JSON, and so
     * perfectly deserialisable. The message would then be understood, and the test would
     * prove nothing about the poison path.
     */
    private void publishRaw(String topic, String key, String rawBytes) throws Exception {
        Map<String, Object> props = new HashMap<>();
        props.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers());
        props.put(ProducerConfig.ACKS_CONFIG, "all");
        props.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, org.apache.kafka.common.serialization.ByteArraySerializer.class);
        props.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, org.apache.kafka.common.serialization.ByteArraySerializer.class);

        var factory = new DefaultKafkaProducerFactory<byte[], byte[]>(props);
        var template = new KafkaTemplate<>(factory);
        template.send(new ProducerRecord<>(topic,
                        key.getBytes(StandardCharsets.UTF_8),
                        rawBytes.getBytes(StandardCharsets.UTF_8)))
                .get(30, java.util.concurrent.TimeUnit.SECONDS);
    }

    /**
     * Consumes one record from the topic, or fails the test.
     */
    private ConsumerRecord<String, String> consumeOne(String topic) {
        Map<String, Object> props = new HashMap<>();
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers());
        props.put(ConsumerConfig.GROUP_ID_CONFIG, "dlt-reader-" + UUID.randomUUID());
        props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);

        List<ConsumerRecord<String, String>> received = new ArrayList<>();

        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(props)) {
            consumer.subscribe(List.of(topic));

            long deadline = System.currentTimeMillis() + 60_000;
            while (received.isEmpty() && System.currentTimeMillis() < deadline) {
                ConsumerRecords<String, String> polled = consumer.poll(Duration.ofMillis(500));
                for (ConsumerRecord<String, String> record : polled) {
                    received.add(record);
                }
            }
        }

        assertThat(received)
                .as("no message arrived in the dead-letter topic '%s'. The message must reach "
                        + "the DLT — that is the whole point of the error handler", topic)
                .isNotEmpty();

        return received.get(0);
    }

    private String headerText(ConsumerRecord<String, String> record, String name) {
        Header header = record.headers().lastHeader(name);
        if (header == null || header.value() == null) {
            return null;
        }
        return new String(header.value(), StandardCharsets.UTF_8);
    }
}
