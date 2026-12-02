package com.ekyc.worker.common;

import java.time.Instant;
import java.util.UUID;

/**
 * One row of {@code shared.outbox}, as claimed by the poller.
 *
 * <p><strong>A record, not a mutable bean.</strong> A claimed row is a snapshot of what the
 * publisher is about to send. Nothing may change it between the claim and the publish —
 * if something could, the publisher would be sending a message that does not match the row
 * it marked as published.
 *
 * <p><strong>The fields the publisher needs, and no more.</strong> Everything the publisher
 * needs is here as a typed column: the topic, the message key's two halves, the payload and
 * the correlation ID. Nothing is read back out of the payload JSON — decision D16 exists
 * precisely so the publisher can route a message without parsing the body.
 *
 * @param id            the outbox row's primary key
 * @param eventId       the envelope's event id — the idempotency key (D16)
 * @param aggregateType the aggregate type, e.g. {@code "application"}
 * @param aggregateId   the aggregate's id — the per-entity ordering key (D17)
 * @param topic         the Kafka topic to publish to
 * @param eventType     the envelope's event type
 * @param payload       the envelope JSON — the message body
 * @param correlationId the correlation ID, set as a Kafka header
 * @param clientId      the tenant's id
 * @param environment   the environment name
 * @param createdAt     when the row was written
 * @param attempts      how many times the row has been claimed, including this one
 */
public record OutboxRow(
        UUID id,
        UUID eventId,
        String aggregateType,
        UUID aggregateId,
        String topic,
        String eventType,
        String payload,
        UUID correlationId,
        UUID clientId,
        String environment,
        Instant createdAt,
        int attempts) {

    /**
     * The Kafka message key: {@code clientId:aggregateId}.
     *
     * <p><strong>Decision D17.</strong> The key is composed from two COLUMNS, never read out
     * of the payload JSON. Events for one case must land in one partition and stay in order;
     * the partitioner hashes the key, so the key decides the partition. If the key were read
     * out of the payload, a change to the payload's shape would silently reorder the events
     * of every case — with no error, just a case whose steps arrive out of sequence.
     *
     * <p>Both halves are needed. The client id keeps one tenant's traffic away from another's;
     * the aggregate id keeps one case's events together.
     */
    public String messageKey() {
        return clientId + ":" + aggregateId;
    }
}
