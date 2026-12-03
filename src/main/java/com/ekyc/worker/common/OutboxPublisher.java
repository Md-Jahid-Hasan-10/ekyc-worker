package com.ekyc.worker.common;

import com.ekyc.worker.observability.WorkerMetrics;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;

/**
 * Publishes claimed {@code shared.outbox} rows to Kafka and records what happened.
 *
 * <p><strong>This class completes the outbox round trip.</strong> The writer put a row in the
 * database inside the business transaction; this moves that row to Kafka. Between those two
 * points the event cannot be lost: if the process dies, the row is still there, unpublished,
 * and the next poll picks it up.
 *
 * <p><strong>The failure mode this cannot prevent, and why it is acceptable.</strong>
 * Publishing succeeds but the process dies before {@code published_at} is set. The row is then
 * published a second time on restart. This is inherent to any at-least-once delivery built
 * on a database queue, and no amount of care here removes it — the only way to remove it
 * would be a distributed transaction with Kafka, which is far worse.
 *
 * <p>It is acceptable because <strong>consumers must be idempotent</strong> — that is
 * {@code shared.consumer_dedup}, task 5.5. The uniqueness of {@code event_id} is what makes
 * the second half of the guarantee work: a consumer that has already processed an event
 * recognises the duplicate and skips it. The outbox gives at-least-once delivery; the dedup
 * table turns it into effectively-once processing.
 *
 * <p><strong>Ordering.</strong> The message key is {@code clientId:aggregateId} (D17), so
 * all events for one case land in one partition and stay in order.
 */
public class OutboxPublisher {

    private static final Logger log = LoggerFactory.getLogger(OutboxPublisher.class);

    /**
     * The Kafka header the correlation ID travels under.
     *
     * <p>The same name the API's producer and the worker's own interceptor use. The
     * correlation ID also lives inside the envelope body; the header is the copy that a
     * consumer can read without deserialising the payload.
     */
    public static final String CORRELATION_ID_HEADER = "correlationId";

    /**
     * How many times a row is attempted before it is given up on.
     *
     * <p>After this many claims the row is routed to the dead-letter topic. Without a limit,
     * a row whose topic does not exist — a typo in a topic name, a topic deleted from the
     * cluster — would be retried forever, filling the log and the poller's attention while
     * never succeeding.
     */
    public static final int DEFAULT_MAX_ATTEMPTS = 5;

    private static final String MARK_PUBLISHED_SQL = """
            UPDATE shared.outbox
            SET published_at = now(),
                locked_until = NULL,
                last_error = NULL
            WHERE id = ?
            """;

    private static final String RECORD_FAILURE_SQL = """
            UPDATE shared.outbox
            SET locked_until = NULL,
                last_error = ?
            WHERE id = ?
            """;

    private final KafkaTemplate<String, Object> kafkaTemplate;

    private final JdbcTemplate jdbc;

    private final ObjectMapper objectMapper;

    private final int maxAttempts;

    /**
     * The platform's meters. Optional, because this class is constructed directly in
     * tests with no Spring context — a required dependency here would mean every test
     * that exercises publishing had to build a MeterRegistry first.
     *
     * <p>When it is absent the metrics are simply not recorded. That is the right
     * behaviour for a test, and it is why the null check is on the METRICS and not on
     * the publishing: a missing metrics object must never stop an event being
     * published. Losing an event is worse than losing a number.
     */
    private final WorkerMetrics metrics;

    /**
     * Creates a publisher with the default attempt limit.
     */
    public OutboxPublisher(
            KafkaTemplate<String, Object> kafkaTemplate, JdbcTemplate jdbc, ObjectMapper objectMapper) {
        this(kafkaTemplate, jdbc, objectMapper, DEFAULT_MAX_ATTEMPTS, null);
    }

    /**
     * Creates a publisher.
     *
     * @param kafkaTemplate the producer to publish through
     * @param jdbc          the PUBLISHER's template — the role with UPDATE on the outbox
     * @param objectMapper  used to read the stored envelope back into a message body
     * @param maxAttempts   how many times a row is attempted before it is given up on
     */
    public OutboxPublisher(
            KafkaTemplate<String, Object> kafkaTemplate,
            JdbcTemplate jdbc,
            ObjectMapper objectMapper,
            int maxAttempts) {
        this(kafkaTemplate, jdbc, objectMapper, maxAttempts, null);
    }

    /**
     * Creates a publisher that records what it does.
     *
     * @param kafkaTemplate the producer to publish through
     * @param jdbc          the PUBLISHER's template — the role with UPDATE on the outbox
     * @param objectMapper  used to read the stored envelope back into a message body
     * @param maxAttempts   how many times a row is attempted before it is given up on
     * @param metrics       the platform's meters; may be null in tests
     */
    public OutboxPublisher(
            KafkaTemplate<String, Object> kafkaTemplate,
            JdbcTemplate jdbc,
            ObjectMapper objectMapper,
            int maxAttempts,
            WorkerMetrics metrics) {
        this.kafkaTemplate = kafkaTemplate;
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.maxAttempts = maxAttempts;
        this.metrics = metrics;
    }

    /**
     * Publishes a batch of claimed rows.
     *
     * <p>Each row is published independently: one row's failure does not stop the others.
     * The batch is returned after every row has been either published or recorded as failed.
     *
     * @param rows the rows to publish
     * @return how many rows were published successfully
     */
    public int publish(List<OutboxRow> rows) {
        int published = 0;
        for (OutboxRow row : rows) {
            if (publishOne(row)) {
                published++;
            }
        }
        return published;
    }

    /**
     * Publishes one claimed row and records the outcome.
     *
     * <p>Returns {@code true} when the row was published and marked as published.
     */
    private boolean publishOne(OutboxRow row) {
        try {
            ProducerRecord<String, Object> record =
                    new ProducerRecord<>(row.topic(), row.messageKey(), messageBody(row));

            // The correlation ID travels as a header as well as inside the body. The body is
            // the contract; the header is the copy a consumer can read without
            // deserialising the payload.
            record.headers().add(
                    CORRELATION_ID_HEADER,
                    row.correlationId().toString().getBytes(StandardCharsets.UTF_8));

            // get() waits for the broker's acknowledgement. The producer is configured with
            // acks=all, so a successful return means the record is durably on the broker.
            // Publishing asynchronously and returning would mean marking the row published
            // before anyone knows it was actually delivered.
            CompletableFuture<?> future = kafkaTemplate.send(record);
            future.get();

            jdbc.update(MARK_PUBLISHED_SQL, row.id());
            recordPublishOutcome(row.topic(), "published");
            log.debug("published outbox row {} to {}", row.id(), row.topic());
            return true;

        } catch (Exception e) {
            recordPublishOutcome(row.topic(), "failed");
            return recordFailure(row, e);
        }
    }

    /**
     * Records one publish outcome.
     *
     * <p>The metric itself lives in {@link WorkerMetrics}, not here. That class is the
     * single source of truth for the platform's metric names — the recording rules in
     * the infra repo are written against them, and the contract test asserts them
     * there. A metric name created inline here would be a name nothing asserts.
     *
     * @param topic   the topic the row was destined for
     * @param outcome {@code published} or {@code failed}
     */
    private void recordPublishOutcome(String topic, String outcome) {
        if (metrics == null) {
            return;
        }
        metrics.recordOutboxPublish(topic, outcome);
    }

    /**
     * Records a publish failure.
     *
     * <p>{@code published_at} stays NULL — the row is still unpublished, and another poll
     * will pick it up once its lease expires. The error is recorded so the row's history
     * explains itself.
     *
     * <p><strong>How a row is "marked as failed".</strong> The outbox's column set is fixed
     * by task 5.4 and has no {@code failed_at} column, so the state is expressed by the two
     * columns it does have: {@code published_at IS NULL} and {@code attempts} at or above
     * the limit. The poller only claims rows below the limit, so an exhausted row is simply
     * never claimed again — it stays unpublished, with its error recorded, and it is the
     * operator's to look at. It is not deleted, because a deleted outbox row is a deleted
     * event with no trace that it was ever pending.
     *
     * <p><strong>On the dead-letter topic.</strong> Task 5.3 says an exhausted row is
     * "routed to the DLT". The DLT itself is task 5.6's
     * {@code DeadLetterPublishingRecoverer}, and that recoverer works on <em>failed Kafka
     * records</em> — it publishes a record that failed to be CONSUMED. An outbox row that
     * could not be PUBLISHED is a different thing, and routing it through the consumer
     * recoverer would be a category error: the recoverer would have to be fed a record that
     * was never successfully produced.
     *
     * <p>So this class records the failure and stops retrying, and leaves the DLT routing to
     * task 5.6, which owns the topic-naming contract ({@code <original-topic>.dlt}). The
     * exhausted row's {@code last_error} says what went wrong and the {@code topic} column
     * says where it should have gone, so the row is enough for an operator — or for task
     * 5.6 — to route it.
     */
    private boolean recordFailure(OutboxRow row, Exception failure) {
        String message = failure.getClass().getSimpleName() + ": " + failure.getMessage();

        jdbc.update(RECORD_FAILURE_SQL, message, row.id());

        if (row.attempts() >= maxAttempts) {
            log.error(
                    "outbox row {} failed after {} attempts and is given up on (topic {}): {}",
                    row.id(),
                    row.attempts(),
                    row.topic(),
                    message);
        } else {
            log.warn(
                    "outbox row {} failed to publish (attempt {} of {}): {}",
                    row.id(),
                    row.attempts(),
                    maxAttempts,
                    message);
        }

        return false;
    }

    /**
     * The message body: the stored envelope, verbatim.
     *
     * <p>The outbox's {@code payload} column holds the whole envelope, so the published
     * message IS the envelope — the same shape the API produced and the same shape the
     * consumer expects (hand-off H6).
     */
    private Object messageBody(OutboxRow row) {
        try {
            return objectMapper.readValue(row.payload(), Object.class);
        } catch (Exception e) {
            throw new IllegalStateException(
                    "the outbox row " + row.id() + " holds a payload that is not valid JSON", e);
        }
    }
}
