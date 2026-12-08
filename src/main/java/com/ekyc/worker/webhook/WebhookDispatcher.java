package com.ekyc.worker.webhook;

import com.ekyc.worker.common.TenantContext;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Makes the delivery, records the attempt, and schedules the retry.
 *
 * <p><strong>THE ORDER OF THE THREE THINGS, AND WHY IT IS THIS ORDER.</strong>
 *
 * <ol>
 *   <li><strong>Sign the exact bytes that will be sent.</strong> The payload is serialised
 *       ONCE, and the resulting byte array is both signed and POSTed. A signer and a
 *       sender that disagreed about the bytes would produce deliveries the bank rejects,
 *       with nothing in the platform's logs to explain why.</li>
 *   <li><strong>Make the call OUTSIDE the transaction.</strong> The bank's endpoint is a third
 *       party, and holding a database transaction open across a network call is how a
 *       connection pool runs dry.</li>
 *   <li><strong>Record the attempt and the outcome IN a transaction.</strong> The attempt row
 *       and the delivery's updated status must commit together — an attempt recorded without
 *       the delivery's new attempt count would leave the two disagreeing, and the next
 *       attempt would be numbered off the wrong count.</li>
 * </ol>
 *
 * <p><strong>WHY A NON-2xx IS A FAILURE AND NOT AN ERROR.</strong> The bank answered. A 500
 * from the bank is a failure of the delivery, and it is retried on the schedule — but it is
 * not a crash of the platform, and it must not take the worker down with it. A delivery to a
 * bank that is down is a normal, expected condition that the retry schedule exists for.
 */
public class WebhookDispatcher {

    /**
     * The header carrying the event's id.
     *
     * <p><strong>THE STABLE EVENT ID IS THE WHOLE MECHANISM.</strong> Without it the receiver
     * cannot tell a redelivery from a second, genuinely different, verdict — and a bank that
     * acts on both sends the customer two rejection notices for one decision.
     *
     * <p>A header rather than a body field: the body is the bank's to parse, and the header
     * is the platform's to promise.
     */
    public static final String EVENT_ID_HEADER = "X-Event-Id";

    /**
     * The header carrying the event's type.
     */
    public static final String EVENT_TYPE_HEADER = "X-Ekyc-Event";

    /**
     * The header carrying the correlation id.
     */
    public static final String CORRELATION_ID_HEADER = "X-Correlation-Id";

    /**
     * The insert of one attempt.
     */
    private static final String INSERT_ATTEMPT_SQL = """
            INSERT INTO webhook.delivery_attempts (
                client_id, delivery_id, attempt_number, status_code,
                response_snippet, duration_ms, error, created_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
            """;

    /**
     * The update of a delivery's progress after an attempt.
     *
     * <p>It updates the attempt count, the status, the next attempt time and the error — and
     * it does NOT touch the payload. The payload is what the delivery WAS, and it must not
     * change because the delivery was retried: the bank's first attempt and its fifth
     * attempt must carry the SAME verdict, or a bank that compares them sees a different
     * decision on the retry than on the original.
     */
    private static final String UPDATE_DELIVERY_SQL = """
            UPDATE webhook.webhook_deliveries
            SET attempt_count = ?,
                status = ?,
                next_attempt_at = ?,
                error = ?,
                updated_at = ?
            WHERE id = ? AND client_id = ?
            """;

    private final JdbcTemplate jdbc;
    private final TenantContext tenantContext;
    private final WebhookSigner signer;
    private final WebhookTransport transport;
    private final TransactionTemplate transactionTemplate;
    private final WebhookDeadLetterPublisher deadLetterPublisher;
    private final Clock clock;

    /**
     * Creates a dispatcher.
     *
     * @param jdbc               the {@link JdbcTemplate} bound to the webhook schema's role
     * @param tenantContext      the tenant-context helper, over the same pool
     * @param signer             the signer
     * @param transport          the HTTP transport
     * @param transactionTemplate the transaction template, over the same pool
     */
    public WebhookDispatcher(JdbcTemplate jdbc,
                             TenantContext tenantContext,
                             WebhookSigner signer,
                             WebhookTransport transport,
                             TransactionTemplate transactionTemplate) {
        this(jdbc, tenantContext, signer, transport, transactionTemplate,
                new RefusingWebhookDeadLetterPublisher(), Clock.systemUTC());
    }

    /**
     * Creates a dispatcher with a dead-letter publisher.
     *
     * @param jdbc               the {@link JdbcTemplate} bound to the webhook schema's role
     * @param tenantContext      the tenant-context helper, over the same pool
     * @param signer             the signer
     * @param transport          the HTTP transport
     * @param transactionTemplate the transaction template, over the same pool
     * @param deadLetterPublisher where an exhausted delivery's payload is parked
     */
    public WebhookDispatcher(JdbcTemplate jdbc,
                             TenantContext tenantContext,
                             WebhookSigner signer,
                             WebhookTransport transport,
                             TransactionTemplate transactionTemplate,
                             WebhookDeadLetterPublisher deadLetterPublisher) {
        this(jdbc, tenantContext, signer, transport, transactionTemplate, deadLetterPublisher,
                Clock.systemUTC());
    }

    /**
     * Creates a dispatcher with an explicit clock.
     *
     * <p>Present so that the tests can pin the timestamps. The production wiring uses the
     * system clock.
     *
     * @param clock the clock
     */
    public WebhookDispatcher(JdbcTemplate jdbc,
                             TenantContext tenantContext,
                             WebhookSigner signer,
                             WebhookTransport transport,
                             TransactionTemplate transactionTemplate,
                             Clock clock) {
        this(jdbc, tenantContext, signer, transport, transactionTemplate,
                new RefusingWebhookDeadLetterPublisher(), clock);
    }

    /**
     * Creates a dispatcher with a dead-letter publisher and an explicit clock.
     *
     * @param deadLetterPublisher where an exhausted delivery's payload is parked
     * @param clock               the clock
     */
    public WebhookDispatcher(JdbcTemplate jdbc,
                             TenantContext tenantContext,
                             WebhookSigner signer,
                             WebhookTransport transport,
                             TransactionTemplate transactionTemplate,
                             WebhookDeadLetterPublisher deadLetterPublisher,
                             Clock clock) {
        this.jdbc = jdbc;
        this.tenantContext = tenantContext;
        this.signer = signer;
        this.transport = transport;
        this.transactionTemplate = transactionTemplate;
        this.deadLetterPublisher = deadLetterPublisher;
        this.clock = clock;
    }

    /**
     * Delivers a payload to an endpoint, and records what happened.
     *
     * @param deliveryId the delivery this attempt belongs to
     * @param clientId   the tenant
     * @param endpoint   where to deliver, and what to sign with
     * @param eventId    the event id — stable across redeliveries
     * @param eventType  the event's type
     * @param payload    the sanitized payload, as the exact bytes to send
     * @param attemptNumber which attempt this is, 1-based
     * @param correlationId the correlation id
     * @return what happened
     */
    public WebhookAttemptResult deliver(UUID deliveryId,
                                        UUID clientId,
                                        WebhookEndpoint endpoint,
                                        UUID eventId,
                                        WebhookEventType eventType,
                                        byte[] payload,
                                        int attemptNumber,
                                        String correlationId) {

        Instant now = Instant.now(clock);

        // THE BYTES ARE SIGNED AND SENT.
        //
        // One byte array, used for both. If the signer hashed a re-serialisation of the
        // payload, and the transport sent a different serialisation, the bank would reject
        // every delivery — and the platform's logs would show a successful send.
        // THE SIGNATURE IS COMPUTED WITH THE ENDPOINT'S OWN SECRET.
        //
        // The bank verifies a delivery with the secret it was handed when it created this
        // endpoint, so the secret used here has to be that one. Signing with a
        // platform-wide secret produces a well-formed delivery that every bank that
        // actually verifies REJECTS — while the platform's own log says "delivered".
        //
        // See WebhookSigner's class javadoc for why there are two signing methods and why
        // this one is the correct one.
        WebhookSigner.Signature signature =
                signer.signWith(payload, endpoint.secret(), now);

        Map<String, String> headers = new LinkedHashMap<>();
        headers.put(WebhookSigner.SIGNATURE_HEADER, signature.signature());
        headers.put(WebhookSigner.TIMESTAMP_HEADER, signature.timestamp());
        headers.put(EVENT_ID_HEADER, eventId.toString());
        headers.put(EVENT_TYPE_HEADER, eventType.eventName());
        if (correlationId != null) {
            headers.put(CORRELATION_ID_HEADER, correlationId);
        }
        headers.put("Content-Type", "application/json");

        // THE CALL IS OUTSIDE THE TRANSACTION.
        //
        // The bank's endpoint is a third party. Holding a transaction open across a network
        // call to a third party is how a connection pool runs dry.
        Long durationMs = null;
        Integer statusCode = null;
        String responseSnippet = null;
        String error = null;

        long startedAt = System.nanoTime();
        try {
            WebhookTransport.WebhookResponse response =
                    transport.post(endpoint.url(), headers, payload);
            statusCode = response.statusCode();
            responseSnippet = response.body();
            durationMs = elapsedMillis(startedAt);

            if (!response.isSuccess()) {
                error = "the bank answered with status " + response.statusCode();
            }
        } catch (Exception e) {
            // A TRANSPORT FAILURE. THE CALL NEVER ARRIVED.
            //
            // This is not a crash of the platform — the bank may be down, and the retry
            // schedule exists for exactly that. It is recorded as a failed attempt with no
            // status code, and the delivery is rescheduled.
            durationMs = elapsedMillis(startedAt);
            error = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        }

        boolean succeeded = statusCode != null && statusCode >= 200 && statusCode < 300;

        // THE OUTCOME IS RECORDED IN A TRANSACTION.
        //
        // The attempt row and the delivery's updated progress commit together. An attempt
        // recorded without the delivery's new attempt count would leave the two disagreeing,
        // and the next attempt would be numbered off the wrong count.
        recordOutcome(clientId, deliveryId, eventId, eventType, payload, attemptNumber,
                statusCode, responseSnippet, durationMs, error, succeeded, now, correlationId);

        return new WebhookAttemptResult(
                deliveryId,
                attemptNumber,
                statusCode,
                succeeded,
                durationMs,
                error,
                succeeded ? null : nextAttemptTime(now, attemptNumber));
    }

    /**
     * Records the attempt and the delivery's new progress.
     *
     * @param clientId       the tenant
     * @param deliveryId     the delivery
     * @param attemptNumber  which attempt
     * @param statusCode     the status code, or {@code null}
     * @param responseSnippet the response snippet, or {@code null}
     * @param durationMs     how long the call took
     * @param error          the error, or {@code null}
     * @param succeeded      whether the bank accepted the delivery
     * @param now            the timestamp
     */
    private void recordOutcome(UUID clientId,
                               UUID deliveryId,
                               UUID eventId,
                               WebhookEventType eventType,
                               byte[] payload,
                               int attemptNumber,
                               Integer statusCode,
                               String responseSnippet,
                               Long durationMs,
                               String error,
                               boolean succeeded,
                               Instant now,
                               String correlationId) {
        transactionTemplate.execute(transactionStatus -> {
            tenantContext.setClientId(clientId);

            jdbc.update(INSERT_ATTEMPT_SQL,
                    clientId,
                    deliveryId,
                    attemptNumber,
                    statusCode,
                    responseSnippet,
                    durationMs,
                    error,
                    Timestamp.from(now));

            WebhookDeliveryStatus status = succeeded
                    ? WebhookDeliveryStatus.DELIVERED
                    : (WebhookRetrySchedule.isExhausted(attemptNumber)
                            ? WebhookDeliveryStatus.FAILED
                            : WebhookDeliveryStatus.PENDING);

            Instant nextAttempt = succeeded ? null : nextAttemptTime(now, attemptNumber);

            jdbc.update(UPDATE_DELIVERY_SQL,
                    attemptNumber,
                    status.storedValue(),
                    nextAttempt == null ? null : Timestamp.from(nextAttempt),
                    error,
                    Timestamp.from(now),
                    deliveryId,
                    clientId);

            // THE DEAD LETTER, IN THE SAME TRANSACTION AS THE FAILED MARK.
            //
            // Two failures are possible here, and the order matters.
            //
            // If the dead letter were written OUTSIDE this transaction, the two could
            // disagree: a payload parked for a delivery that later succeeded, or — worse — a
            // delivery marked FAILED whose payload was never parked. The second is the one
            // that loses a verdict: the bank never received it, the platform cannot replay
            // it, and the FAILED row is all that is left to say so.
            //
            // So the dead letter is written HERE, on the same connection, inside the same
            // transaction. It commits with the FAILED mark or neither does.
            if (status == WebhookDeliveryStatus.FAILED) {
                deadLetterPublisher.publish(
                        clientId,
                        deliveryId,
                        eventId,
                        eventType,
                        payload,
                        error,
                        attemptNumber,
                        correlationId);
            }

            return null;
        });
    }

    /**
     * When the next attempt is due, or {@code null} when the schedule is exhausted.
     *
     * @param failedAt      when the attempt failed
     * @param attemptNumber the attempt that just failed
     * @return the next attempt time
     */
    private Instant nextAttemptTime(Instant failedAt, int attemptNumber) {
        return WebhookRetrySchedule.nextAttemptAt(failedAt, attemptNumber);
    }

    private static Long elapsedMillis(long startedAtNanos) {
        return (System.nanoTime() - startedAtNanos) / 1_000_000L;
    }

    /**
     * What one attempt produced.
     *
     * @param deliveryId     the delivery
     * @param attemptNumber  which attempt
     * @param statusCode     the status code the bank returned, or {@code null}
     * @param succeeded      whether the bank accepted the delivery
     * @param durationMs     how long the call took
     * @param error          the error, or {@code null}
     * @param nextAttemptAt  when the next attempt is due, or {@code null}
     */
    public record WebhookAttemptResult(
            UUID deliveryId,
            int attemptNumber,
            Integer statusCode,
            boolean succeeded,
            Long durationMs,
            String error,
            Instant nextAttemptAt) {
    }

    /**
     * Serialises a payload to the bytes that will be signed and sent.
     *
     * <p>Exposed so that the service and the dispatcher cannot disagree about the bytes. The
     * payload is serialised ONCE and the resulting array is both signed and POSTed.
     *
     * @param json the JSON text
     * @return the bytes
     */
    public static byte[] toBytes(String json) {
        return json.getBytes(StandardCharsets.UTF_8);
    }
}
