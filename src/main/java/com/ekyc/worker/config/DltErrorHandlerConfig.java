package com.ekyc.worker.config;

import com.ekyc.worker.observability.MetricsDeadLetterRecoverer;
import com.ekyc.worker.observability.WorkerMetrics;
import java.util.HashMap;
import java.util.Map;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringSerializer;
import org.springframework.boot.autoconfigure.kafka.KafkaProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.core.ProducerFactory;
import org.springframework.kafka.listener.CommonErrorHandler;
import org.springframework.kafka.listener.ContainerProperties;
import org.springframework.kafka.listener.ConsumerRecordRecoverer;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.support.ExponentialBackOffWithMaxRetries;
import org.springframework.kafka.support.serializer.ErrorHandlingDeserializer;
import org.springframework.kafka.support.serializer.JsonDeserializer;

/**
 * Wires the Kafka error handling: what happens to a message that a listener cannot process.
 *
 * <p><strong>What this class is for.</strong> A listener throws. The message cannot be
 * processed. Something has to happen to it, and the three possibilities — retry it, drop it,
 * or park it for a human — are all defensible in the abstract. What is not defensible is
 * losing the message silently. This class makes the third the default: after the retries are
 * exhausted, the message is republished to a dead-letter topic where it can be diagnosed and
 * replayed.
 *
 * <p><strong>The DLT topic is derived from the failed record's topic.</strong> A message that
 * failed on {@code document.uploaded} lands on {@code document.uploaded.dlt}, and one that
 * failed on {@code audit.event} lands on {@code audit.event.dlt}. There is no global DLT.
 * The reason is diagnosis: a single global topic mixes every domain's failures into one
 * stream, so answering "what broke in document uploads last Tuesday?" becomes a filtering
 * exercise over an undifferentiated pile, and a replay of one domain's failures would
 * re-deliver another domain's too. The per-domain split is the platform's naming contract —
 * see {@code ekyc-platform-infra/kafka/03-kafka-topics.sh}, which creates
 * {@code <topic>.dlt} for every topic, and the naming comment at the top of that script.
 *
 * <p><strong>Why this class supplies its own destination resolver.</strong> The framework's
 * default resolver appends {@code "-dlt"} — with a hyphen — to the original topic. This
 * platform's contract is {@code ".dlt"} — with a dot. The two are one character apart and
 * completely incompatible: the topics the script creates are {@code document.uploaded.dlt},
 * and the default resolver would publish to {@code document.uploaded-dlt}, a topic that does
 * not exist. On a broker with auto-create enabled that would silently create a SECOND set of
 * dead-letter topics that no operator knows about and no script manages, and with
 * auto-create disabled the publish would fail. So the resolver is stated explicitly rather
 * than left to the default, and a test asserts the exact topic name.
 *
 * <p><strong>The retry policy is three attempts with exponential backoff.</strong> The
 * intervals are 1s, 2s and 4s. A transient failure — a database that is briefly unreachable,
 * a downstream that is restarting — usually clears within seconds, so a fast retry recovers
 * the message without a human ever seeing it. A message that has failed four times over
 * seven seconds is probably not transient, and continuing to retry it only delays the
 * diagnosis.
 *
 * <p><strong>Poison messages are NOT retried.</strong> A message that cannot be deserialised,
 * or whose payload does not have the shape the listener expects, will fail identically on
 * every attempt. Retrying it three times with backoff achieves nothing except three times
 * the delay before the same inevitable failure. Those exceptions are classified as
 * not-retryable, which sends the message straight to the DLT — where it is at least visible
 * and can be examined.
 *
 * <p><strong>What the DLT message preserves.</strong> The original payload, the original key,
 * the original partition and the original headers all survive, and the exception's class and
 * message are added. Without the payload the DLT is useless — an operator needs to see what
 * the message actually said. Without the exception the DLT says only that something failed,
 * which is the state the message was already in before it reached the DLT. The original
 * topic, partition and offset are added as headers so the message can be traced back and
 * replayed into its original topic.
 *
 * <p><strong>Why the ack mode is MANUAL_IMMEDIATE.</strong> The container must not commit an
 * offset for a message the listener did not successfully process. With the default
 * {@code BATCH} ack mode, the offset of the last record in a polled batch is committed when
 * the batch is handled, so a message that failed in the middle of the batch is committed as
 * though it had been processed — and it is never seen again. With {@code RECORD} the same
 * class of problem appears at the batch boundary. {@code MANUAL_IMMEDIATE} makes the
 * container commit only after the handler has actually succeeded.
 *
 * <p><strong>Why this does not open its own transaction.</strong> A container that both
 * writes to the database and consumes from Kafka should use a transaction manager that spans
 * both, and that is a separate concern from the error handler. The error handler's job is
 * narrower: decide when to stop retrying and where to send the message. Keeping the two
 * separate is deliberate — a listener container configured with a transaction manager and one
 * configured without it are both legitimate, and the error handler must behave identically in
 * both.
 *
 * <p><strong>Two findings that the implementation surfaced, both of which are easy to undo
 * by accident.</strong>
 *
 * <p>The first is that the poison-message requirement is not merely a matter of
 * configuration — it is unreachable without the {@link ErrorHandlingDeserializer}. A
 * deserialization failure happens BEFORE the listener is invoked, so the listener never
 * throws, the error handler is never asked to handle anything, the consumer fails its poll,
 * and the message sits on the partition forever blocking it. The framework says so
 * outright. The wrapper converts the failure into a value the listener receives, with the
 * raw bytes and the exception recorded in the record's headers, so the message flows
 * through the normal path and reaches the DLT carrying its original bytes. See
 * {@link #workerConsumerDeserializerProperties()}.
 *
 * <p>The second is that the dead-letter producer needs its own value serializer. The
 * ordinary producer's {@code JsonSerializer} encodes a {@code byte[]} as a base64 JSON
 * string — and the bytes a failed deserialization leaves behind are exactly a
 * {@code byte[]}. So without {@link DltValueSerializer} a poison message would arrive at
 * the dead-letter topic as {@code "e3RoaXMgaXMgbm90IGpzb24gYXQgYWxs"} instead of the text
 * that failed. The bytes would not be lost, but they would be unreadable by eye, and an
 * operator staring at a dead letter would have to decode base64 to find out what the
 * message said. A dead-letter topic exists so that a human can look at it.
 */
@Configuration
public class DltErrorHandlerConfig {

    /**
     * The suffix that turns a topic into its dead-letter topic.
     *
     * <p><strong>This is a DOT, not a hyphen, and that is not a typo.</strong> The framework's
     * default is {@code "-dlt"}; this platform's contract is {@code ".dlt"}, as created by
     * {@code ekyc-platform-infra/kafka/03-kafka-topics.sh}. The two must not be mixed: a
     * message published to {@code document.uploaded-dlt} lands in a topic that no script
     * creates and no operator watches.
     */
    public static final String DLT_SUFFIX = ".dlt";

    /**
     * The number of times a failed message is retried before it is dead-lettered.
     *
     * <p>Three retries means four deliveries in total: the first attempt, then three retries
     * after the 1s, 2s and 4s backoffs. A message that survives four attempts is not going to
     * be fixed by a fifth.
     */
    public static final int MAX_RETRIES = 3;

    /**
     * The first backoff interval. The next two are twice this, then twice that: 1s, 2s, 4s.
     */
    public static final long INITIAL_BACKOFF_MS = 1_000L;

    /**
     * The factor each backoff interval is multiplied by.
     */
    public static final double BACKOFF_MULTIPLIER = 2.0;

    /**
     * The producer factory for dead-letter publications.
     *
     * <p><strong>It is a SEPARATE factory from the ordinary event producer</strong>, and it
     * differs in exactly one thing: the value serializer. The ordinary producer's
     * {@link org.springframework.kafka.support.serializer.JsonSerializer} would encode the
     * raw bytes of a failed deserialization as a base64 JSON string, so a poison message
     * would arrive at the dead-letter topic unreadable. See {@link DltValueSerializer} for
     * why that defeats the purpose of a dead-letter topic.
     *
     * <p>Everything else is deliberately IDENTICAL to the ordinary producer: the same
     * {@code acks=all}, the same retries, the same idempotence, the same ordering guarantee.
     * A dead letter that is lost because its producer was configured less carefully than
     * the rest of the platform would be a worse failure than the one it was meant to
     * preserve.
     *
     * @param kafkaProperties the shared Kafka properties
     * @return the producer factory
     */
    @Bean
    public ProducerFactory<String, Object> dltProducerFactory(KafkaProperties kafkaProperties) {
        // `buildProducerProperties()` — NOT `getProducer().buildProperties(null)`, which
        // leaves `bootstrap.servers` out of the map. See the note in
        // EventPublisherConfig.eventProducerFactory.
        Map<String, Object> config = new HashMap<>(kafkaProperties.buildProducerProperties());

        // The same durability settings as the ordinary producer — see above.
        config.put(ProducerConfig.ACKS_CONFIG, "all");
        config.put(ProducerConfig.RETRIES_CONFIG, 5);
        config.put(ProducerConfig.MAX_IN_FLIGHT_REQUESTS_PER_CONNECTION, 5);
        config.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, true);

        return new DefaultKafkaProducerFactory<>(
                config, new StringSerializer(), new DltValueSerializer());
    }

    /**
     * The template dead-letter messages are published through.
     */
    @Bean
    public KafkaTemplate<String, Object> dltKafkaTemplate(ProducerFactory<String, Object> dltProducerFactory) {
        return new KafkaTemplate<>(dltProducerFactory);
    }

    /**
     * The recoverer that republishes a failed message to its dead-letter topic.
     *
     * <p><strong>The destination resolver is written out rather than defaulted.</strong> The
     * framework's default appends {@code "-dlt"}; this platform's contract is {@code ".dlt"},
     * and the difference is invisible until a message vanishes into a topic nobody created.
     *
     * <p>The partition is deliberately left unset ({@code -1}), so the producer's own
     * partitioner chooses it. Pinning the DLT record to the failed record's partition would
     * be wrong whenever the DLT topic has fewer partitions than the original — and the
     * platform's script creates both with the same partition count, but a DLT that is
     * routinely one partition short would then fail to publish at all.
     *
     * @param kafkaTemplate the template the dead-letter record is published through
     * @return the recoverer
     */
    @Bean
    public DeadLetterPublishingRecoverer deadLetterPublishingRecoverer(
            KafkaTemplate<String, Object> dltKafkaTemplate) {

        return new DeadLetterPublishingRecoverer(
                dltKafkaTemplate,
                (record, exception) -> new TopicPartition(record.topic() + DLT_SUFFIX, -1));
    }

    /**
     * The recoverer the error handler actually calls, with the metrics wrapped around it.
     *
     * <p><strong>WHY THIS IS A SEPARATE BEAN.</strong> The framework's
     * {@link CommonErrorHandler} takes a {@link ConsumerRecordRecoverer}, and the
     * {@link DeadLetterPublishingRecoverer} is one — but the thing the error handler is
     * given has to be the wrapper, because that is where the metrics are recorded. It is
     * the one place that knows a message has just become a dead letter.
     *
     * <p>The destination resolver — the {@code .dlt} naming contract — stays inside the
     * {@link DeadLetterPublishingRecoverer}, where it is guarded by a test. This wrapper
     * measures the recoverer; it does not reimplement any part of it.
     */
    @Bean
    public ConsumerRecordRecoverer metricsDeadLetterRecoverer(
            DeadLetterPublishingRecoverer recoverer, WorkerMetrics metrics) {
        MetricsDeadLetterRecoverer wrapper = new MetricsDeadLetterRecoverer(recoverer, metrics);
        return wrapper::recover;
    }

    /**
     * The error handler: retry a few times, then dead-letter.
     *
     * <p><strong>The backoff is three retries of 1s, 2s and 4s.</strong>
     * {@link ExponentialBackOffWithMaxRetries} computes the intervals from the retry count
     * rather than from a maximum elapsed time, which is what "three attempts" means; the
     * plain {@code ExponentialBackOff} would stop on a time budget instead, and the number of
     * retries would then depend on how long the broker happened to take.
     *
     * <p><strong>The poison-message classification.</strong> The exceptions listed here are
     * ones that will fail identically on every attempt:
     *
     * <ul>
     *   <li>{@link org.springframework.kafka.support.serializer.DeserializationException} —
     *       the payload could not be turned into an object at all;
     *   <li>{@link org.springframework.messaging.converter.MessageConversionException} — the
     *       payload is valid JSON but not the shape the listener expects;
     *   <li>{@link IllegalArgumentException} — the payload was understood but its contents
     *       are not usable, which is a property of the message and not of the moment.
     * </ul>
     *
     * <p>The first two are already in the framework's default fatal list; they are named
     * explicitly here because relying on a default is how a list of exceptions quietly stops
     * meaning what it says — the default can change between framework versions, and the
     * behaviour that depends on it would change with it.
     *
     * <p>Classifying an exception as not-retryable is what makes it go STRAIGHT to the DLT.
     * The framework substitutes a zero-delay, zero-retry backoff for such an exception, whose
     * very first backoff request is the stop signal — so the message is republished on the
     * first failure, with no 1s/2s/4s wait in front of it.
     *
     * @param recoverer the recoverer that dead-letters a message whose retries are exhausted
     * @param backOff   the retry policy; it is a bean so the error handler and any test read
     *                  the SAME policy rather than two copies of it that can drift apart
     * @return the error handler
     */
    @Bean
    public CommonErrorHandler dltErrorHandler(
            ConsumerRecordRecoverer metricsDeadLetterRecoverer,
            ExponentialBackOffWithMaxRetries backOff) {

        DefaultErrorHandler errorHandler = new DefaultErrorHandler(metricsDeadLetterRecoverer, backOff);

        // A message that cannot be understood will not be understood on the next attempt
        // either. Retrying it only delays the inevitable, three times over.
        errorHandler.addNotRetryableExceptions(
                org.springframework.kafka.support.serializer.DeserializationException.class,
                org.springframework.messaging.converter.MessageConversionException.class,
                IllegalArgumentException.class);

        return errorHandler;
    }

    /**
     * The ack mode the worker's listener containers run with.
     *
     * <p><strong>Why this is exposed as a bean at all.</strong> The container factory that
     * consumes it is not built here — the listener containers arrive with task 5.8's
     * {@code AuditEventListener}. But the ack mode is part of THIS task's contract, and the
     * reason it matters is specific: the error handler's promise that a message reaches the
     * DLT after its retries are exhausted is only keepable if the offset is not committed
     * before the handler succeeds.
     *
     * <p>With the default {@code BATCH} ack mode the container commits the offset of the
     * last record in a polled batch once the batch has been handled. A message that threw in
     * the middle of that batch is committed as processed — the offset moved past it — and it
     * is never redelivered. The failure is silent: the message is gone, and nothing ever
     * said so.
     *
     * <p>{@code MANUAL_IMMEDIATE} means the container commits only after the handler has
     * actually succeeded.
     *
     * @return the ack mode
     */
    @Bean
    public ContainerProperties.AckMode workerAckMode() {
        return ContainerProperties.AckMode.MANUAL_IMMEDIATE;
    }

    /**
     * The backoff the error handler uses, exposed as a bean so the retry policy is visible
     * in one place and can be asserted on directly.
     *
     * <p><strong>It is a bean rather than a local variable in the error handler.</strong> The
     * error handler takes it as a parameter, so there is exactly one instance and one place
     * that decides the retry policy. Two copies of the policy would be two places to change
     * when it changes, and the one that was not changed would be the one in force.
     *
     * @return the backoff
     */
    @Bean
    public ExponentialBackOffWithMaxRetries dltRetryBackOff() {
        ExponentialBackOffWithMaxRetries backOff = new ExponentialBackOffWithMaxRetries(MAX_RETRIES);
        backOff.setInitialInterval(INITIAL_BACKOFF_MS);
        backOff.setMultiplier(BACKOFF_MULTIPLIER);
        return backOff;
    }

    /**
     * The consumer's deserialization configuration.
     *
     * <p><strong>This bean exists because of a hard constraint that is easy to miss.</strong>
     * The task requires that a poison message — one that cannot be deserialised — go
     * STRAIGHT to the dead-letter topic. That requirement cannot be met with a bare
     * deserializer, and the reason is structural:
     *
     * <p>A deserialization failure happens BEFORE the listener is invoked. The record never
     * reaches the listener, so the listener never throws, so the error handler is never
     * asked to handle anything. The consumer instead fails its poll, and the message sits
     * on the partition forever, blocking the partition. The error handler is not even in
     * the path. The framework says this outright: "This error handler cannot process
     * 'SerializationException's directly; please consider configuring an
     * 'ErrorHandlingDeserializer' in the value and/or key deserializer."
     *
     * <p>What {@link ErrorHandlingDeserializer} changes is that the failure is caught at the
     * deserializer and turned into a <em>value</em> the listener receives — a null — with
     * the raw bytes and the exception recorded in the record's headers. The record then
     * flows through the normal path: the listener is invoked, the error handler sees the
     * failure, the not-retryable classification applies, and the message goes to the DLT
     * carrying its original bytes.
     *
     * <p>Without this wrapper the platform's requirement is not merely unmet — it is
     * unreachable, and the failure mode is a stuck partition rather than a dead letter.
     *
     * <p><strong>Why these are PROPERTIES and not an instance.</strong> The Kafka client
     * constructs a deserializer by class name, so it uses the no-argument constructor. An
     * {@code ErrorHandlingDeserializer} built that way has no delegate, and the framework
     * asserts "No delegate deserializer configured". The delegate must therefore be named
     * in a property — {@code spring.deserializer.value.delegate.class} — and the framework
     * instantiates that too. The delegate is a {@link JsonDeserializer}, which also has a
     * no-argument constructor, and its target type is named the same way.
     *
     * <p><strong>Why the target type is {@code Object}.</strong> The platform's producer
     * writes no type headers (see {@link EventPublisherConfig#eventEnvelopeJsonSerializer}),
     * so the deserializer has no type to read and must be told what to produce. {@code
     * Object} produces the JSON tree — maps, lists and scalars — which is what a listener
     * needs when the envelope type is not known at compile time, and which is what lets the
     * dead-letter republish reproduce the original JSON.
     *
     * <p><strong>Why type headers are ignored.</strong> {@code spring.json.use.type.headers}
     * is false: there are no type headers on this platform, and if one ever arrived — from
     * a producer built differently — honouring it would make the worker's deserialization
     * behaviour depend on the sender. The target type is the contract.
     *
     * @return the consumer deserialization properties
     */
    @Bean
    public Map<String, Object> workerConsumerDeserializerProperties() {
        Map<String, Object> props = new HashMap<>();
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, ErrorHandlingDeserializer.class);
        props.put(ErrorHandlingDeserializer.VALUE_DESERIALIZER_CLASS, JsonDeserializer.class);
        // The target type: a JSON tree, because the envelope type is not known at compile
        // time and there are no type headers to read one from.
        props.put(JsonDeserializer.VALUE_DEFAULT_TYPE, Object.class.getName());
        // No type headers on this platform, so the target type is always the answer.
        props.put(JsonDeserializer.USE_TYPE_INFO_HEADERS, false);
        return props;
    }

    /**
     * The deserialization properties for a consumer that KNOWS its envelope type.
     *
     * <p><strong>Same wrapper, same error behaviour — only the target type differs.</strong>
     * The {@link ErrorHandlingDeserializer} is still the outermost deserializer, so a payload
     * that is not a valid envelope still arrives at the listener as a null with the raw
     * bytes and the exception in the record's headers, and still reaches the dead-letter
     * topic rather than sticking the partition. That behaviour is what the DLT path is
     * built on, and it does not change here.
     *
     * <p><strong>Why the target type is now known.</strong> The contracts jar is published
     * (task 2.9), so the audit consumer deserializes straight into
     * {@link com.ekyc.contracts.envelope.EventEnvelope} instead of a JSON tree it has to
     * walk by hand. A payload whose shape does not match the contract then fails in the
     * deserializer, where the error handler can classify it as a poison message, instead of
     * failing later in the listener with a {@code ClassCastException} or a missing-field
     * error that reads like a bug.
     *
     * <p><strong>Why the dead-letter republish still works.</strong> The
     * {@link DltValueSerializer} writes a {@code byte[]} — the raw bytes of a failed
     * deserialization — to the wire verbatim, so the dead-letter message's payload is
     * byte-for-byte the original whatever the target type was.
     *
     * @param targetType the type the consumer expects
     * @return the consumer deserialization properties
     */
    public Map<String, Object> typedConsumerDeserializerProperties(Class<?> targetType) {
        Map<String, Object> props = new HashMap<>();
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, ErrorHandlingDeserializer.class);
        props.put(ErrorHandlingDeserializer.VALUE_DESERIALIZER_CLASS, JsonDeserializer.class);
        props.put(JsonDeserializer.VALUE_DEFAULT_TYPE, targetType.getName());
        // No type headers on this platform, so the target type is always the answer.
        props.put(JsonDeserializer.USE_TYPE_INFO_HEADERS, false);
        return props;
    }
}
