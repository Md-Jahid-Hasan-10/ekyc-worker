package com.ekyc.worker.webhook;

import com.ekyc.contracts.envelope.EventEnvelope;
import com.ekyc.worker.common.CorrelationIdHolder;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.apache.kafka.common.header.Headers;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Turns platform events into webhook deliveries to the bank.
 *
 * <p><strong>WHY THIS CLASS EXISTS AT ALL.</strong> The webhook module had every piece
 * except this one. There was a signer, a dispatcher, a delivery table, a retry schedule and
 * a dead-letter path — and <strong>nothing that ever called them</strong>. The platform
 * published events, the worker consumed them for the audit trail, and the bank was never
 * told anything. A module that can do everything except be invoked is not a webhook
 * feature; it is a library.
 *
 * <p><strong>WHAT IT CONSUMES.</strong> The events the webhook module publishes are its
 * own three — {@code case.submitted}, {@code case.decided} and {@code case.corrected} —
 * and they arrive on the platform's own topics. So this listener is a consumer over the
 * topics that carry those events, and it maps each arriving event onto the module's
 * vocabulary.
 *
 * <p><strong>WHY THE MAPPING IS EXPLICIT RATHER THAN A NAME COMPARISON.</strong> The
 * platform's event names and the webhook module's names are two vocabularies, and they do
 * not overlap: the platform publishes {@code workflow.verdict_final} and the webhook
 * module publishes {@code case.decided}. A subscriber that had to know the internal topic
 * names would break whenever a topic is renamed, and the bank's subscription would start
 * failing for a reason that has nothing to do with the bank. So the mapping lives here, in
 * one place, next to a comment saying what it maps.
 *
 * <p><strong>WHY A FAILURE PROPAGATES.</strong> The same rule the audit listener follows:
 * the message is acknowledged only after the delivery has been attempted. If the
 * delivery throws, the exception reaches the container, the offset is not committed, the
 * error handler retries, and the message eventually reaches the dead-letter topic. A
 * listener that swallowed its own exceptions would acknowledge events it never delivered.
 *
 * <p><strong>AND WHY A TENANT WITH NO ENDPOINT IS NOT A FAILURE.</strong> A tenant that
 * has not subscribed to anything has nothing to be told, and that is a configuration state
 * rather than an error. It is logged and the message is acknowledged — because there is
 * nothing to retry, and retrying would block the partition for every other tenant.
 */
public class WebhookEventListener {

    private static final Logger log = LoggerFactory.getLogger(WebhookEventListener.class);

    /**
     * The Kafka header the correlation ID travels under.
     *
     * <p>The same name the platform's producer writes — see
     * {@link com.ekyc.worker.config.EventPublisherConfig#CORRELATION_ID_HEADER}.
     */
    public static final String CORRELATION_ID_HEADER = "correlationId";

    /**
     * The webhook module's event, derived from the platform's event.
     *
     * @param eventType the webhook event type
     */
    private final WebhookService webhookService;

    /**
     * The JSON serialiser, used to turn the envelope's payload into the bytes that are
     * signed and sent.
     */
    private final ObjectMapper objectMapper;

    /**
     * Creates the listener.
     *
     * @param webhookService the webhook module's entry point
     * @param objectMapper   the JSON serialiser
     */
    public WebhookEventListener(WebhookService webhookService, ObjectMapper objectMapper) {
        this.webhookService = webhookService;
        this.objectMapper = objectMapper;
    }

    /**
     * Handles one platform event.
     *
     * @param envelope the event envelope, as received
     * @param headers  the message's Kafka headers
     */
    public void onEvent(EventEnvelope envelope, Headers headers) {

        if (envelope == null) {
            throw new IllegalArgumentException(
                    "the webhook envelope must not be null. A null message carries no event "
                            + "id, no tenant and no payload, so there is nothing to deliver.");
        }

        WebhookEventType eventType = mapEventType(envelope.eventType());

        if (eventType == null) {
            // NOT A WEBHOOK EVENT. This is most events the platform publishes.
            //
            // It is NOT a failure and NOT a skipped delivery: the bank subscribed to
            // particular events, and this is not one of them. Acknowledging it is correct,
            // and blocking the partition on it would hurt every other tenant.
            log.debug("the platform event '{}' is not a webhook event — nothing to deliver",
                    envelope.eventType());
            return;
        }

        UUID eventId = asUuid(envelope.eventId(), "eventId");
        UUID clientId = asUuid(envelope.clientId(), "clientId");

        String correlationId = correlationIdFromHeaders(headers);
        if (correlationId == null || correlationId.isBlank()) {
            correlationId = envelope.correlationId();
        }

        String payload = serialize(envelope);

        CorrelationIdHolder.set(correlationId);
        try {
            WebhookService.WebhookOutcome outcome = webhookService.deliver(
                    clientId, eventId, eventType, payload, correlationId);

            if (outcome.results().isEmpty()) {
                log.info("no webhook delivery was made for event {} of type {} for client {}: {}",
                        eventId, eventType.eventName(), clientId, outcome.note());
                return;
            }

            for (WebhookService.EndpointResult result : outcome.results()) {
                log.info("webhook delivery {} of event {} to {} for client {}: {}",
                        result.deliveryId(), eventId, result.endpointUrl(), clientId,
                        result.succeeded() ? "delivered" : "FAILED");
            }
        } finally {
            CorrelationIdHolder.clear();
        }
    }

    /**
     * Maps a platform event type onto the webhook module's own vocabulary.
     *
     * <p><strong>THE TWO VOCABULARIES ARE DELIBERATELY DIFFERENT, AND THE MAP IS
     * EXPLICIT.</strong> The platform's names describe what happened inside the platform
     * ({@code workflow.verdict_final}); the webhook module's names describe what the BANK
     * is being told ({@code case.decided}). A tenant subscribes to the latter. Keeping the
     * map in one method — with a comment for each entry — means a renamed topic does not
     * silently break the bank's subscription, and a new event type has to be added
     * deliberately.
     *
     * @param platformEventType the platform's event name
     * @return the webhook event type, or {@code null} when the event is not a webhook event
     */
    static WebhookEventType mapEventType(String platformEventType) {
        if (platformEventType == null) {
            return null;
        }
        return switch (platformEventType) {
            // The bank is told a case has been submitted and is being assessed.
            case "session.submitted" -> WebhookEventType.CASE_SUBMITTED;
            // The case reached a verdict.
            case "workflow.verdict_final" -> WebhookEventType.CASE_DECIDED;
            // The verdict was CORRECTED — the bank's first verdict was wrong.
            case "verdict.corrected" -> WebhookEventType.CASE_CORRECTED;
            default -> null;
        };
    }

    private UUID asUuid(Object value, String field) {
        if (value == null) {
            throw new IllegalArgumentException(
                    "the webhook envelope's '" + field + "' must not be null — the delivery "
                            + "needs it");
        }
        String raw = value.toString();
        if (raw.isBlank()) {
            throw new IllegalArgumentException(
                    "the webhook envelope's '" + field + "' must not be blank — the delivery "
                            + "needs it");
        }
        try {
            return UUID.fromString(raw);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(
                    "the webhook envelope's '" + field + "' must be a UUID, but was '" + raw
                            + "'", e);
        }
    }

    /**
     * Serialises the envelope into the bytes that are signed and sent.
     *
     * <p><strong>THE BYTES ARE SERIALISED ONCE.</strong> The signer computes the HMAC over
     * these exact bytes and the transport sends these exact bytes. If the payload were
     * serialised twice — once to sign and once to send — a difference in key order or
     * whitespace between the two would produce a delivery the bank rejects, while the
     * platform's own log says it was sent.
     *
     * @param envelope the envelope
     * @return the JSON text
     */
    private String serialize(EventEnvelope envelope) {
        try {
            return objectMapper.writeValueAsString(envelope);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(
                    "the webhook payload could not be serialised. It came from an event "
                            + "envelope that was already deserialised, so this is a defect "
                            + "rather than bad input.", e);
        }
    }

    /**
     * Reads the correlation ID off the message's headers.
     *
     * <p>The header first and the body second, for the same reason the audit listener
     * does it that way: the header is where the platform's publisher puts it, and it
     * survives a body that has been reshaped by an intermediary.
     *
     * @param headers the headers
     * @return the correlation ID, or {@code null}
     */
    private String correlationIdFromHeaders(Headers headers) {
        if (headers == null) {
            return null;
        }
        var header = headers.lastHeader(CORRELATION_ID_HEADER);
        if (header == null || header.value() == null) {
            return null;
        }
        return new String(header.value(), StandardCharsets.UTF_8);
    }
}
