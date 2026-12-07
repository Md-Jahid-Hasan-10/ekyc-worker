package com.ekyc.worker.webhook;

import java.util.UUID;

/**
 * Parks an exhausted delivery's payload where a human can find it.
 *
 * <p><strong>WHAT "THE PAYLOAD GOES TO THE DLT" MEANS, AND WHY IT IS A PORT.</strong>
 *
 * <p>MASTER.md task 9.7: *"RETRY SCHEDULE: 1m, 5m, 30m, 2h, 12h — five attempts, then the
 * delivery is marked FAILED and the payload goes to the DLT"*. Two things must happen when the
 * fifth attempt fails: the delivery is marked FAILED, and the payload is not lost. A payload
 * that is lost is a verdict the bank never received and the platform can no longer replay —
 * and the bank's only recourse is the read API, which is a query the bank has to know to make.
 *
 * <p>The platform's dead-letter convention is a Kafka topic: {@code <topic>.dlt}, created for
 * every topic by {@code ekyc-platform-infra/kafka/03-kafka-topics.sh}, and monitored by
 * {@code DltDepthSampler}. The webhook module's dead-letter topic is therefore
 * {@code webhook.delivery_failed.dlt}, and the event that reaches it is the
 * {@code webhook.delivery_failed} event.
 *
 * <p><strong>THE PORT IS THE WHOLE SWAP, AND IT IS A PORT BECAUSE THE DEAD LETTER MUST BE
 * WRITTEN INSIDE THE DELIVERY'S TRANSACTION.</strong> The FAILED mark and the dead letter must
 * commit TOGETHER: a delivery marked FAILED whose payload was never parked is a payload that
 * is gone, and the bank has no way of knowing it is gone. A dead letter written outside that
 * transaction has the opposite failure — a payload parked for a delivery that later succeeded.
 *
 * <p>Publishing to Kafka requires a transaction that spans the database and the broker, and
 * the platform's answer to that is the outbox: a row in {@code shared.outbox}, written inside
 * the caller's transaction, and moved to Kafka by the poller afterwards. **The outbox row IS
 * the dead letter** — it is the durable, tenant-scoped record that the payload was parked and
 * that it is on its way to {@code webhook.delivery_failed}.
 *
 * <p>So the implementation writes the outbox row, and the port exists because:
 *
 * <ul>
 *   <li>the outbox write needs a connection the delivery's transaction already holds, and the
 *       role that holds it must span {@code webhook} and {@code shared};</li>
 *   <li>the outbox writer is a shared-schema concern, and the webhook module should not be
 *       coupled to its envelope shape — a test can supply a recording publisher and assert on
 *       what was parked.</li>
 * </ul>
 *
 * <p><strong>THE DEFAULT PUBLISHER MUST NOT SILENTLY DO NOTHING.</strong> A port whose default
 * implementation swallowed the payload would make the DLT requirement true in the type system
 * and false in the platform. The default implementation therefore throws — loudly, at
 * configuration time — because a webhook module that cannot dead-letter is a webhook module
 * that loses verdicts, and the operator must find that out when the context starts, not when a
 * bank asks why it never received a verdict.
 */
public interface WebhookDeadLetterPublisher {

    /**
     * The Kafka topic the dead-lettered delivery is published to.
     *
     * <p>Its own Kafka-level dead-letter topic, {@code webhook.delivery_failed.dlt}, is what
     * catches a dead letter that the platform itself cannot process.
     */
    String DEAD_LETTER_TOPIC = "webhook.delivery_failed";

    /**
     * The event type of the dead-lettered delivery.
     */
    String DEAD_LETTER_EVENT_TYPE = "webhook.delivery_failed";

    /**
     * Parks an exhausted delivery's payload.
     *
     * <p><strong>MUST BE CALLED INSIDE THE DELIVERY'S TRANSACTION.</strong> The caller's
     * transaction is what makes the FAILED mark and the dead letter commit together.
     *
     * @param clientId      the tenant
     * @param deliveryId    the exhausted delivery
     * @param eventId       the event the delivery was carrying
     * @param eventType     the event type the delivery was carrying
     * @param payload       the sanitized payload, as the exact bytes that were sent
     * @param error         why the delivery failed
     * @param attemptCount  how many attempts were made
     * @param correlationId the correlation id
     */
    void publish(UUID clientId,
                 UUID deliveryId,
                 UUID eventId,
                 WebhookEventType eventType,
                 byte[] payload,
                 String error,
                 int attemptCount,
                 String correlationId);
}
