package com.ekyc.worker.audit;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.UUID;

/**
 * One audit event, as the listener read it off the wire.
 *
 * <p><strong>Why this is a record rather than the envelope itself.</strong> The envelope
 * ({@code com.ekyc.contracts.envelope.EventEnvelope}) is the wire shape: it carries the
 * payload as a Jackson {@code JsonNode}, and it says nothing about the audit table's
 * columns. This record is the STORED shape: named accessors, the actor already flattened,
 * and the payload already a plain map. Keeping the two apart means a change to the wire
 * format cannot silently move a column, and a change to the table cannot break the
 * consumer's deserialisation.
 *
 * <p><strong>The actor.</strong> The envelope's {@code actor} field is an object with a
 * {@code type} and an {@code id} (decision D18). The audit table has {@code actor_type} and
 * {@code actor_id} as separate columns, so the actor is flattened here — once, at the edge,
 * where the wire shape meets the column shape.
 *
 * <p><strong>The actor's id is a String, not a UUID.</strong> That is the contract's own
 * type — {@code Actor(ActorType type, String id)} — and the audit table's {@code actor_id}
 * column is {@code text} for the same reason. An actor can be a customer id, a staff id, a
 * service name or the name of a rule, and those are not all UUIDs. Parsing the id as a UUID
 * would reject a legitimate {@code "user-42"} as a poison message and send it to the
 * dead-letter topic, so the id is carried as the text it is.
 *
 * @param eventId      the envelope's {@code eventId} — the idempotency key
 * @param eventType    the envelope's {@code eventType}, e.g. {@code document.uploaded}
 * @param clientId     the envelope's {@code clientId} — the tenant
 * @param actorType    the actor's type, e.g. {@code USER}, {@code SERVICE} or {@code SYSTEM}
 * @param actorId      the actor's id; may be {@code null} for a {@code SYSTEM} actor
 * @param correlationId the correlation ID, taken from the Kafka header
 * @param occurredAt   the envelope's {@code occurredAt} — when the thing happened
 * @param payload      the envelope's {@code payload} — what the event was about
 */
public record AuditEvent(
        UUID eventId,
        String eventType,
        UUID clientId,
        String actorType,
        String actorId,
        String correlationId,
        Instant occurredAt,
        Map<String, Object> payload) {

    /**
     * The actor type used when the envelope names no actor.
     *
     * <p>{@code SYSTEM} is the honest answer: an event with no actor was not performed by a
     * user, a service or the system acting on someone's behalf. The column is {@code NOT
     * NULL}, so a value must be chosen, and inventing {@code USER} for a scheduled job would
     * put a false attribution into the compliance record.
     */
    public static final String SYSTEM_ACTOR_TYPE = "SYSTEM";

    /**
     * The actor's type, defaulting to {@link #SYSTEM_ACTOR_TYPE} when the envelope names none.
     */
    public String actorTypeOrSystem() {
        return actorType == null || actorType.isBlank() ? SYSTEM_ACTOR_TYPE : actorType;
    }

    /**
     * The event's timestamp at the precision the database will STORE it.
     *
     * <p><strong>WHY THIS EXISTS.</strong> The envelope's {@code occurredAt} is a JSON
     * timestamp, and JSON keeps whatever the producer wrote — which can be nanoseconds.
     * Postgres's {@code timestamptz} keeps MICROSECONDS. So the instant in memory and the
     * instant in the column are not the same string, and the hash chain covers the
     * timestamp: hashing the in-memory value and verifying against the stored one compares
     * two different strings and every such event is reported as tampered with.
     *
     * <p>Measured on 09 Dec 2026: 366 consecutive events written by the API's
     * session-abandonment sweep carried {@code occurredAt = "2026-12-09T16:33:28.449144046Z"};
     * the column stored {@code 2026-12-09 16:33:28.449144+00}; recomputing the hash with
     * the stored (microsecond) form did not reproduce the stored hash, and recomputing it
     * with the original (nanosecond) form did. Every one of those rows was a false
     * "BROKEN", and the verification stops at the first break, so it reported one broken
     * row and hid the other 365.
     *
     * <p>The older {@code audit.recorded} events have millisecond precision, which survives
     * the round trip unchanged — which is exactly why the defect stayed hidden until an
     * event with sub-millisecond precision was published.
     *
     * <p><strong>WHY TRUNCATION AND NOT ROUNDING.</strong> Postgres truncates; rounding
     * would make the in-memory value differ from the stored one in the other direction,
     * which is the same defect with a different sign.
     */
    public Instant occurredAtAsStored() {
        return occurredAt == null ? null : occurredAt.truncatedTo(ChronoUnit.MICROS);
    }
}
