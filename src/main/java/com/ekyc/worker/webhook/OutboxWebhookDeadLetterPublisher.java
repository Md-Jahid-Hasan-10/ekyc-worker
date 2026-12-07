package com.ekyc.worker.webhook;

import com.ekyc.worker.common.OutboxWriter;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Parks an exhausted delivery's payload in the platform's outbox, on its way to the
 * dead-letter topic.
 *
 * <p><strong>WHY THE OUTBOX AND NOT A DIRECT KAFKA PUBLISH.</strong> The dead letter must be
 * written in the SAME TRANSACTION as the delivery's FAILED mark. A direct publish cannot be:
 * a publish either happens before the commit (and survives a rollback — a payload parked for a
 * delivery that never failed) or after it (and can be lost if the process dies in between — a
 * delivery marked FAILED whose payload is gone). The outbox removes the ordering question:
 * the row is written in the delivery's transaction, so the database decides both or neither,
 * and the poller moves it to Kafka afterwards.
 *
 * <p><strong>WHY IT REUSES {@link OutboxWriter} RATHER THAN WRITING THE INSERT AGAIN.</strong>
 * Hand-off H1 says never to hand-write a second copy of the outbox write in the worker. The
 * insert's column set, the envelope shape and the event id's uniqueness are all contracts
 * with the publisher and the dedup, and a second copy of that insert is a second thing to
 * keep in step. The writer is the platform's.
 *
 * <p><strong>THE ENVELOPE IS THE NINE AGREED FIELDS, READ REFLECTIVELY.</strong> The
 * {@code EventEnvelope} type is Jahid's task 2.1 and does not exist yet, so the writer reads
 * the fields by name off a map. When the real record lands, this code needs no change.
 *
 * <p><strong>THE EVENT ID IS THE DELIVERY'S EVENT ID, DERIVED SO IT CANNOT COLLIDE.</strong>
 * The outbox's {@code event_id} is UNIQUE (decision D16), and the webhook's {@code event_id}
 * is unique per tenant per event. The dead letter's event id is therefore DERIVED from the
 * delivery's — it is the delivery's event id with a fixed suffix — rather than being the
 * delivery's id itself, because the delivery's id is a different namespace and reusing it
 * could collide with an unrelated event that happens to share it. The derivation is a name
 * hash so that the id stays a UUID and stays inside the column's type.
 */
public class OutboxWebhookDeadLetterPublisher implements WebhookDeadLetterPublisher {

    /**
     * The aggregate type the dead-lettered delivery is published under.
     *
     * <p>The aggregate is the delivery — the thing the event is about — and the aggregate id
     * is the delivery's id, so every dead letter for one delivery lands in the same Kafka
     * partition and stays in order.
     */
    public static final String AGGREGATE_TYPE = "webhook_delivery";

    /**
     * The version the dead-letter envelope carries.
     */
    public static final String ENVELOPE_VERSION = "1.0";

    /**
     * The actor the dead-letter envelope names.
     */
    public static final String ACTOR = "ekyc-worker:webhook";

    /**
     * The environment the dead letter is published under.
     *
     * <p>The outbox's {@code environment} column is NOT NULL, and the platform's environments
     * are {@code SANDBOX} and {@code PRODUCTION}. The value is a CONSTANT rather than a
     * property because the platform has exactly two of them and the choice is not the
     * operator's to make per deployment — a misconfigured environment would file a
     * production dead letter under sandbox, where nobody looks.
     */
    public static final String ENVIRONMENT = "PRODUCTION";

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final Clock clock;

    /**
     * Creates the publisher.
     *
     * @param jdbc         the template over the pool that spans {@code webhook} and
     *                     {@code shared} — the same one the delivery's transaction runs on
     * @param objectMapper used to serialise the envelope
     */
    public OutboxWebhookDeadLetterPublisher(JdbcTemplate jdbc, ObjectMapper objectMapper) {
        this(jdbc, objectMapper, Clock.systemUTC());
    }

    /**
     * Creates the publisher with an explicit clock.
     *
     * @param clock the clock
     */
    public OutboxWebhookDeadLetterPublisher(JdbcTemplate jdbc,
                                             ObjectMapper objectMapper,
                                             Clock clock) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.clock = clock;
    }

    @Override
    public void publish(UUID clientId,
                        UUID deliveryId,
                        UUID eventId,
                        WebhookEventType eventType,
                        byte[] payload,
                        String error,
                        int attemptCount,
                        String correlationId) {

        OutboxWriter writer = new OutboxWriter(
                DEAD_LETTER_TOPIC,
                AGGREGATE_TYPE,
                deliveryId,
                jdbc,
                objectMapper);

        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("eventId", deadLetterEventId(eventId));
        envelope.put("eventType", DEAD_LETTER_EVENT_TYPE);
        envelope.put("version", ENVELOPE_VERSION);
        envelope.put("occurredAt", Instant.now(clock).toString());
        envelope.put("clientId", clientId.toString());
        envelope.put("environment", ENVIRONMENT);
        envelope.put("correlationId", correlationId);
        envelope.put("actor", ACTOR);
        envelope.put("payload", deadLetterPayload(deliveryId, eventId, eventType, payload, error,
                attemptCount));

        // `true` — the write REQUIRES an ambient transaction on this DataSource.
        //
        // The dead letter and the FAILED mark must commit together, and the guard is what
        // turns a wiring mistake into a failure at the moment of the write rather than a
        // payload that commits on its own while the delivery's status rolls back.
        writer.write(envelope, true);
    }

    /**
     * The dead letter's payload: everything an operator needs to replay the delivery.
     *
     * <p>The bank's payload is carried VERBATIM — as the string the bytes decode to — because
     * the payload IS the thing that was lost, and a re-serialised version of it would be a
     * different thing. It is the sanitized payload, so it carries no internal score,
     * threshold or reviewer comment, and parking it in a dead-letter topic does not turn a
     * sanitized payload into an internal one.
     */
    private Map<String, Object> deadLetterPayload(UUID deliveryId,
                                                   UUID eventId,
                                                   WebhookEventType eventType,
                                                   byte[] payload,
                                                   String error,
                                                   int attemptCount) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("deliveryId", deliveryId.toString());
        body.put("eventId", eventId.toString());
        body.put("eventType", eventType.eventName());
        body.put("attemptCount", attemptCount);
        body.put("error", error);
        body.put("payload", new String(payload, StandardCharsets.UTF_8));
        return body;
    }

    /**
     * The dead letter's own event id.
     *
     * <p>Derived from the delivery's event id so that it is stable — the same exhausted
     * delivery always yields the same dead-letter event id, so a replay of the dead letter
     * cannot create a second one — and so that it cannot collide with the ORIGINAL event's id
     * in the outbox's unique column.
     */
    private UUID deadLetterEventId(UUID eventId) {
        return UUID.nameUUIDFromBytes(
                ("webhook.delivery_failed:" + eventId).getBytes(StandardCharsets.UTF_8));
    }
}
