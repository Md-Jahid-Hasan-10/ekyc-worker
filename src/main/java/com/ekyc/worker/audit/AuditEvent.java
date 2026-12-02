package com.ekyc.worker.audit;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/**
 * One audit event, as the listener read it off the wire.
 *
 * <p><strong>Why this is a record rather than a map.</strong> The listener reads nine fields
 * out of the envelope reflectively — the envelope type does not exist yet (hand-off H1), so
 * this is the only shape that can be built. Once the field values are in hand, they are
 * copied into this record, and from that point on the code works with named accessors. A
 * {@code Map<String, Object>} would leave every downstream reader to guess what a
 * {@code String} in a map was supposed to be, and a typo in a key would be a {@code null}
 * rather than a compile error.
 *
 * <p><strong>The actor.</strong> The envelope's {@code actor} field is an object with a
 * {@code type} and an {@code id} (decision D18). The audit table has {@code actor_type} and
 * {@code actor_id} as separate columns, so the actor is flattened here — once, at the edge,
 * where the wire shape meets the column shape.
 *
 * @param eventId      the envelope's {@code eventId} — the idempotency key
 * @param eventType    the envelope's {@code eventType}, e.g. {@code DOCUMENT_UPLOADED}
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
        UUID actorId,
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
}
