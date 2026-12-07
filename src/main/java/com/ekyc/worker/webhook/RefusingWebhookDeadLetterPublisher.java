package com.ekyc.worker.webhook;

import java.util.UUID;

/**
 * The dead-letter publisher used when no real one is configured.
 *
 * <p><strong>IT THROWS, AND THAT IS THE POINT.</strong> A default that silently dropped the
 * payload would make the DLT requirement true in the type system and false in the platform: the
 * code would compile, the context would start, and the first delivery that exhausted its five
 * attempts would lose its payload with nothing in the logs but a FAILED row. The bank would
 * ask why it never received a verdict, and the platform's answer would be a delivery row with
 * a null payload and no explanation.
 *
 * <p>So the default fails loudly, at the moment the payload would have been lost. An operator
 * sees a stack trace naming the missing bean, and the delivery's payload is still in memory
 * and still in the attempt rows — nothing is lost silently.
 *
 * <p><strong>WHY IT IS NOT AN {@code @ConditionalOnMissingBean} DEFAULT THAT LOGS A WARNING.</strong>
 * A warning is not a failure. The delivery would still be marked FAILED and the payload still
 * lost, and the warning would be one line in a log that nobody reads until the bank complains
 * — by which time the delivery is long gone and the bank has had to build its own reconciliation
 * to find out what it missed.
 */
public class RefusingWebhookDeadLetterPublisher implements WebhookDeadLetterPublisher {

    @Override
    public void publish(UUID clientId,
                        UUID deliveryId,
                        UUID eventId,
                        WebhookEventType eventType,
                        byte[] payload,
                        String error,
                        int attemptCount,
                        String correlationId) {
        throw new IllegalStateException(
                "delivery " + deliveryId + " exhausted its " + attemptCount + " attempts and "
                        + "its payload could not be dead-lettered, because no "
                        + "WebhookDeadLetterPublisher is configured. A delivery that is marked "
                        + "FAILED without its payload being parked is a payload that is gone: "
                        + "the bank never received the verdict, the platform cannot replay it, "
                        + "and nothing in the logs says why. Configure the outbox-backed "
                        + "publisher.");
    }
}
