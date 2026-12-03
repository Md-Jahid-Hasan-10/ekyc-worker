package com.ekyc.worker.audit;

import com.ekyc.contracts.envelope.EventEnvelope;
import com.ekyc.worker.common.ConsumerDedupService;
import com.ekyc.worker.common.CorrelationIdHolder;
import com.ekyc.worker.common.TenantContext;
import com.fasterxml.jackson.databind.JsonNode;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.header.Headers;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Consumes {@code audit.event} and writes the event into the audit schema.
 *
 * <p><strong>What this listener is responsible for.</strong> Everything about the message
 * that arrives: recognising a duplicate, carrying the correlation ID through, reading the
 * actor and the tenant off the envelope, and — above all — never acknowledging a message it
 * did not write.
 *
 * <p><strong>The last point is the whole job.</strong> The audit trail is the tamper-evident
 * record of everything that happened in the platform. If the worker acknowledges a message
 * whose audit row was never written, that event has vanished: the offset has moved past it,
 * the broker will not deliver it again, and no trace of it remains anywhere. Nothing fails.
 * Nothing logs an error. The compliance gap is invisible until someone goes looking for an
 * event that is not there.
 *
 * <p>So the rule this class is built around is: <strong>the message is acknowledged only
 * after the audit row is committed.</strong> The container's ack mode is
 * {@code MANUAL_IMMEDIATE} (task 5.6's {@code workerAckMode()}), so the offset is committed
 * only after the listener returns normally. Any exception propagates out of the listener, the
 * container does not commit, and the error handler retries and eventually routes the message
 * to {@code audit.event.dlt} — where it is visible, rather than gone.
 *
 * <p><strong>Why the failures are not swallowed.</strong> A listener that catches its own
 * exceptions and returns normally is a listener that acknowledges messages it did not write.
 * The exception must therefore propagate, all the way out of the listener. It is not caught
 * here, it is not logged and forgotten, and it is not converted into a "skip this one"
 * return value. The error handler owns the retry-and-dead-letter policy, and it can only do
 * that job if the exception reaches it.
 *
 * <p><strong>Why the dedup insert and the audit insert are in ONE transaction.</strong> The
 * outbox delivers at-least-once, so the same message will arrive more than once. The dedup
 * insert is what makes the second arrival harmless. But the dedup row and the audit row must
 * commit TOGETHER, and the reason is a specific, quiet failure:
 *
 * <p>If the dedup row committed first and the audit write then failed, the event would be
 * marked as processed while its audit row did not exist. The retry would arrive, the dedup
 * service would report "already seen", and the listener would skip it — and the audit row
 * would never be written. The work would never happen, and nothing would report it. So both
 * writes share one transaction, and a failure in either rolls both back.
 *
 * <p><strong>Why that needs its own role and its own pool.</strong> The dedup table is in
 * {@code shared} and the audit table is in {@code audit}. One Postgres connection can span
 * both schemas — a transaction is per-connection, and schemas are only separated by grants.
 * But one Spring transaction CANNOT span two {@code DataSource}s: each
 * {@code DataSourceTransactionManager} commits and rolls back its own connection
 * independently, so the two writes would not be atomic.
 *
 * <p>So the audit consumer has ONE pool, authenticated as ONE role that has {@code USAGE} on
 * both {@code audit} and {@code shared} and {@code INSERT}/{@code SELECT} on both
 * {@code audit.audit_events} and {@code shared.consumer_dedup}. One connection, one
 * transaction, one commit. This is a deliberate exception to the "one schema, one role"
 * invariant, and it is documented in the {@link AuditConsumerConfig} that builds it.
 *
 * <p><strong>And the same reasoning applies to the projection (task 5.13).</strong> The
 * projection row lives in {@code workflow}, which the worker does not own. If the
 * projection insert went through a second pool, it would get a second connection and a
 * second commit — and the audit row and its projection could end up on opposite sides of a
 * crash. So the projection is written through a second {@code JdbcTemplate} over the SAME
 * DataSource instance, and the role's third schema holds exactly one privilege:
 * {@code INSERT} on {@code workflow.audit_projection}, and nothing else.
 *
 * <p><strong>The envelope is the contracts type.</strong> {@code EventEnvelope} lives in
 * {@code ekyc-common-contracts} and is used directly — never copied. The contract is the
 * single definition of what an event looks like, and a second copy would drift silently:
 * the JSON would still parse, the extra field would be ignored, and the audit trail would
 * quietly stop matching the events. A field the contract does not have cannot be read, so
 * the compile error is the drift alarm.
 *
 * <p><strong>Why the actor's id is text.</strong> The contract types it as a String
 * ({@code Actor(ActorType type, String id)}), and the audit table's {@code actor_id}
 * column is {@code text}. An actor can be a customer id, a staff id, a service name or the
 * name of a rule — not all of those are UUIDs, and parsing one as a UUID would reject a
 * legitimate event as a poison message.
 *
 * <p><strong>Why the correlation ID comes from the header first.</strong> The correlation ID
 * travels as a Kafka header AND inside the envelope body. The header is read first because
 * that is where the platform's publisher puts it — and because the header survives a body
 * that has been reshaped by an intermediary. The body is the fallback, because a message
 * that has been through a bridge that drops headers still carries the ID inside.
 *
 * <p><strong>What a poison message does.</strong> A payload that is not an envelope at all
 * cannot be read, and the fields it needs are {@code NOT NULL} columns in a compliance
 * table. The listener therefore throws {@link IllegalArgumentException}, which task 5.6's
 * error handler classifies as not-retryable — so the message goes STRAIGHT to
 * {@code audit.event.dlt} rather than being retried three times against a payload that will
 * never become an envelope.
 */
public class AuditEventListener {

    private static final Logger log = LoggerFactory.getLogger(AuditEventListener.class);

    /**
     * The name this consumer records in {@code shared.consumer_dedup}.
     *
     * <p><strong>The consumer's name is part of the dedup key</strong>
     * ({@code (consumer_name, event_id)}), so it must be stable and must not collide with
     * another consumer's name. If it did, the first consumer to see an event would claim it
     * for everybody, and every other consumer would skip it as a duplicate.
     */
    public static final String CONSUMER_NAME = "audit-consumer";

    /**
     * The Kafka header the correlation ID travels under.
     *
     * <p>The same name the platform's producer writes — see
     * {@link com.ekyc.worker.config.EventPublisherConfig#CORRELATION_ID_HEADER}. It is a
     * constant rather than a configuration property because changing it would silently break
     * the trace across the seam.
     */
    public static final String CORRELATION_ID_HEADER = "correlationId";

    private final ConsumerDedupService dedupService;

    private final AuditEventWriter writer;

    private final AuditProjectionWriter projectionWriter;

    private final TransactionTemplate transactionTemplate;

    private final TenantContext tenantContext;

    /**
     * Creates a listener.
     *
     * @param dedupService       the dedup service, over the SAME DataSource the audit write
     *                           uses — so that the two inserts share one transaction
     * @param writer             the audit writer; it joins the caller's transaction and must
     *                           not open one of its own
     * @param projectionWriter   the read-projection writer (task 5.13); it joins the same
     *                           transaction, and must not open one of its own
     * @param transactionTemplate the template that runs the dedup insert, the audit write
     *                           and the projection write as one transaction
     * @param tenantContext      sets the tenant context, which the RLS policies read
     */
    public AuditEventListener(
            ConsumerDedupService dedupService,
            AuditEventWriter writer,
            AuditProjectionWriter projectionWriter,
            TransactionTemplate transactionTemplate,
            TenantContext tenantContext) {
        this.dedupService = dedupService;
        this.writer = writer;
        this.projectionWriter = projectionWriter;
        this.transactionTemplate = transactionTemplate;
        this.tenantContext = tenantContext;
    }

    /**
     * Handles one audit event.
     *
     * <p><strong>Every failure propagates.</strong> The method has no catch block, on
     * purpose: an exception that reaches the container means the offset is not committed, the
     * error handler retries, and the message eventually reaches the dead-letter topic. A
     * listener that caught its own exceptions would acknowledge messages it did not write,
     * which is the one failure this class exists to prevent.
     *
     * @param envelope the event envelope, as received
     * @param headers  the message's Kafka headers; the correlation ID is read from them
     */
    public void onEvent(EventEnvelope envelope, Headers headers) {

        if (envelope == null) {
            throw new IllegalArgumentException(
                    "the audit envelope must not be null. A null message carries no event id, "
                            + "no tenant and no payload, so there is nothing to record.");
        }

        UUID eventId = asUuid(envelope.eventId(), "eventId");
        UUID clientId = asUuid(envelope.clientId(), "clientId");
        String eventType = asString(envelope.eventType(), "eventType");
        Instant occurredAt = envelope.occurredAt();

        // The header first, the body second. See the class javadoc.
        String effectiveCorrelationId = correlationIdFromHeaders(headers);
        if (effectiveCorrelationId == null || effectiveCorrelationId.isBlank()) {
            effectiveCorrelationId = asString(envelope.correlationId(), "correlationId");
        }

        Map<String, Object> payload = asPayload(envelope.payload());

        AuditEvent event = new AuditEvent(
                eventId,
                eventType,
                clientId,
                envelope.actor() == null || envelope.actor().type() == null
                        ? null
                        : envelope.actor().type().name(),
                envelope.actor() == null ? null : envelope.actor().id(),
                effectiveCorrelationId,
                occurredAt,
                payload);

        // The correlation ID also goes on the thread, so the log lines this handler emits
        // carry it and the trace ties together. It is cleared in a finally block, because a
        // leaked value on a pooled thread attributes one tenant's event to another.
        CorrelationIdHolder.set(effectiveCorrelationId);
        try {
            store(event);
        } finally {
            CorrelationIdHolder.clear();
        }
    }

    /**
     * Writes the event, deduplicated, in one transaction.
     *
     * <p><strong>The order is load-bearing.</strong> The tenant context is set FIRST,
     * because the RLS policies read it and an insert without it is denied by the database.
     * Then the dedup insert, whose OUTCOME is the decision. Then the audit write. Then the
     * projection write (task 5.13), which reads the audit row back.
     *
     * <p>All FOUR run inside one transaction, so a failure in the projection write rolls the
     * dedup row and the audit row back with it, and the retry is not swallowed as a
     * duplicate.
     *
     * <p><strong>Why the projection write comes AFTER the audit write.</strong> The
     * projection is a copy of the audit row, made by the database with a single
     * {@code INSERT ... SELECT}. The audit row has to exist before that statement can
     * read it. Putting the projection first would insert a row copied from nothing, and
     * the projection writer's own check would turn that into a failure — which is the
     * right outcome, but a confusing way to get there.
     */
    private void store(AuditEvent event) {
        transactionTemplate.executeWithoutResult(status -> {
            // The tenant context must be set on the transaction's own connection, before any
            // statement that the RLS policy governs.
            tenantContext.setClientId(event.clientId());

            // The dedup insert IS the decision: 1 row inserted means new, 0 means this
            // consumer has already processed this event.
            if (dedupService.isDuplicate(CONSUMER_NAME, event.eventId(), event.clientId())) {
                log.debug("audit event {} has already been recorded — skipping the duplicate",
                        event.eventId());
                return;
            }

            writer.append(event);

            // The projection, in the SAME transaction. If this fails, the audit row is
            // rolled back with it — because a decision trail that exists in one schema and
            // not the other is exactly the divergence task 5.13 exists to prevent.
            projectionWriter.append(event.eventId());

            log.info("recorded audit event {} of type {} for client {}",
                    event.eventId(), event.eventType(), event.clientId());
        });
    }

    private String asString(Object value, String field) {
        if (value == null) {
            throw new IllegalArgumentException(
                    "the audit envelope's '" + field + "' must not be null — the audit row needs it");
        }
        String text = value.toString();
        if (text.isBlank()) {
            throw new IllegalArgumentException(
                    "the audit envelope's '" + field + "' must not be blank — the audit row needs it");
        }
        return text;
    }

    private UUID asUuid(Object value, String field) {
        String raw = asString(value, field);
        try {
            return UUID.fromString(raw);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(
                    "the audit envelope's '" + field + "' must be a UUID, but was '" + raw + "'", e);
        }
    }

    /**
     * Reads the envelope's payload.
     *
     * <p>The payload is stored as JSONB, so anything that can be serialised is acceptable.
     * A null payload becomes an empty object rather than an error: the column is
     * {@code NOT NULL}, and an event that carries no detail is still an event that happened.
     *
     * <p>The contract types the payload as a Jackson {@code JsonNode}, because that is the
     * one shape that survives a round trip through JSON without the contracts library
     * having to know what any particular module's payload looks like. It is converted here
     * into a plain map, because the audit writer canonicalises the payload with sorted keys
     * to compute the payload hash — and a {@code JsonNode}'s field order is the order it
     * happened to arrive in, which would make the hash depend on the wire order.
     */
    private Map<String, Object> asPayload(JsonNode value) {
        if (value == null || value.isNull()) {
            return new LinkedHashMap<>();
        }
        if (value.isObject()) {
            Map<String, Object> payload = new LinkedHashMap<>();
            value.fields().forEachRemaining(entry -> payload.put(entry.getKey(), toPlainValue(entry.getValue())));
            return payload;
        }
        throw new IllegalArgumentException(
                "the audit envelope's 'payload' must be an object, but was "
                        + value.getNodeType().name().toLowerCase());
    }

    /**
     * Converts one JSON node into a plain Java value.
     *
     * <p>A nested object becomes a map and an array becomes a list, recursively, so the
     * whole payload is plain data and the canonicaliser can sort it.
     */
    private Object toPlainValue(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (node.isObject()) {
            Map<String, Object> nested = new LinkedHashMap<>();
            node.fields().forEachRemaining(entry -> nested.put(entry.getKey(), toPlainValue(entry.getValue())));
            return nested;
        }
        if (node.isArray()) {
            List<Object> nested = new ArrayList<>();
            node.forEach(element -> nested.add(toPlainValue(element)));
            return nested;
        }
        if (node.isNumber()) {
            // Keep the number as a decimal, so 1 and 1.0 do not silently become different
            // payloads with different hashes.
            return node.decimalValue();
        }
        if (node.isBoolean()) {
            return node.booleanValue();
        }
        return node.asText();
    }

    /**
     * The correlation ID carried by the Kafka header.
     *
     * <p><strong>The header name is a platform contract, not the framework's.</strong> The
     * framework has a {@code KafkaHeaders.RECEIVED_CORRELATION_ID}, but it does not exist —
     * the framework's correlation id is the Kafka protocol's own producer correlation id,
     * which is a number the broker assigns and which has nothing to do with the platform's
     * trace ID. The platform's header is the literal {@code correlationId}, the same name
     * {@link com.ekyc.worker.config.EventPublisherConfig} and
     * {@link com.ekyc.worker.common.OutboxPublisher} write.
     *
     * <p>The value is read as UTF-8 bytes, because that is what the platform's producer
     * writes — a header must be readable by anything that can talk to Kafka, including a
     * shell script.
     *
     * @param headers the message's headers; may be {@code null}
     * @return the correlation ID, or {@code null} when the header is absent
     */
    private String correlationIdFromHeaders(Headers headers) {
        if (headers == null) {
            return null;
        }
        Header header = headers.lastHeader(CORRELATION_ID_HEADER);
        if (header == null || header.value() == null) {
            return null;
        }
        return new String(header.value(), StandardCharsets.UTF_8);
    }
}
