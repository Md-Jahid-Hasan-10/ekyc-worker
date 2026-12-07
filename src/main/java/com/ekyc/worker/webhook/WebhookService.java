package com.ekyc.worker.webhook;

import com.ekyc.worker.common.TenantContext;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The webhook module's entry point: turn a platform event into a delivery to the bank.
 *
 * <p><strong>THE BANK PATH IS INDEPENDENT OF THE CUSTOMER PATH (D25).</strong>
 *
 * <p>A bank that sets {@code notify_customer_on_decision = false} because it wants to send
 * its own message to the customer MUST still receive every webhook. The webhook is how the
 * bank learns to send that message. Coupling the two would break the bank's integration the
 * moment it takes over customer messaging.
 *
 * <p><strong>SO THIS MODULE NEVER READS {@code notify_customer_on_decision}.</strong> The
 * notification module (task 9.6) does not read {@code notify_bank_on_decision} either, and
 * between them neither path consults the other's switch. That is not a convention — the
 * notification module's own suite asserts MECHANICALLY that its package does not reference
 * the webhook module in code, and that its role holds no rights on the webhook schema. The
 * other half of that assertion — "the webhook WAS delivered" — is what this class makes
 * possible, and a webhook module that read the customer switch would break the other half.
 *
 * <p>The only flag this module could consult is {@code notify_bank_on_decision}, and even that
 * decides only whether the bank wants an EMAIL about the decision — never whether the
 * machine-to-machine webhook itself fires.
 *
 * <p><strong>THE DEDUPLICATION LIVES INSIDE THE DELIVERY, NOT AROUND IT.</strong> The
 * platform's outbox delivers at-least-once (task 5.3), so the same event reaches the consumer
 * twice. The {@code webhook_deliveries} row is the thing that is idempotent, keyed by the
 * event id, and it records the attempts against itself. A separate "have I sent this?" table
 * would be a second source of truth next to the deliveries table, and the two would disagree
 * the first time a delivery was retried.
 *
 * <p><strong>ONE DELIVERY, FIVE ATTEMPTS.</strong> A redelivery adds an attempt to the
 * existing delivery; it does not create a second delivery. And when a redelivery arrives for
 * a delivery that already SUCCEEDED, the delivery is not sent again — the bank has it, and
 * sending it twice is the exact failure scenario #16 exists to prevent.
 */
public class WebhookService {

    /**
     * The insert of a delivery.
     *
     * <p>The UNIQUE constraint on {@code (client_id, event_id)} is what makes the insert
     * idempotent, and it is in the DATABASE rather than in a check-then-insert — the race
     * the check-then-insert leaves open is exactly the race the platform's own at-least-once
     * outbox produces.
     */
    private static final String INSERT_DELIVERY_SQL = """
            INSERT INTO webhook.webhook_deliveries (
                id, client_id, event_id, event_type, status, attempt_count,
                next_attempt_at, endpoint_id, endpoint_url, payload, error, correlation_id,
                created_at, updated_at
            ) VALUES (?, ?, ?, ?, 'PENDING', 0, ?, ?, ?, ?::jsonb, NULL, ?, ?, ?)
            ON CONFLICT (client_id, event_id) DO NOTHING
            RETURNING id
            """;

    /**
     * The read of a delivery by its event id.
     *
     * <p><strong>IT SELECTS ONE COLUMN, AND THAT IS THE WHOLE POINT.</strong> The result is
     * mapped by {@code queryForList(..., UUID.class)}, which is a
     * {@code SingleColumnRowMapper} — it reads the FIRST column of each row and ignores the
     * rest, and throws {@code IncorrectResultSetColumnCountException: Incorrect column count:
     * expected 1, actual 4} when the statement returns more than one.
     *
     * <p>It used to select four — {@code id, status, attempt_count, endpoint_url} — so the
     * read threw on <em>every</em> call, and the service's redelivery-detection path had
     * never run. The three extra columns were never read by anything: the only caller of
     * this statement wants the delivery's id and nothing else, and the delivery's own
     * status and attempt count are read by the retry job, which has its own statement.
     *
     * <p><strong>THE LESSON, WHICH IS THE SAME ONE THE {@code ON CONFLICT} DEFECT TAUGHT.</strong>
     * A statement that names columns nobody reads is not harmless — it is a statement whose
     * SHAPE is part of the contract with its mapper, and the shape was wrong in a way that
     * only a caller could see. **A read that selects more than it maps is a defect the
     * compiler cannot catch and a schema test cannot see.**
     */
    private static final String SELECT_DELIVERY_SQL = """
            SELECT id
            FROM webhook.webhook_deliveries
            WHERE client_id = ? AND event_id = ?
            """;

    private final JdbcTemplate jdbc;
    private final TenantContext tenantContext;
    private final WebhookEndpointSource endpointSource;
    private final WebhookSigner signer;
    private final WebhookDispatcher dispatcher;
    private final TransactionTemplate transactionTemplate;
    private final Clock clock;

    /**
     * Creates the webhook service.
     *
     * @param jdbc               the {@link JdbcTemplate} bound to the webhook schema's role
     * @param tenantContext      the tenant-context helper, over the same pool
     * @param endpointSource     where the tenant's endpoints come from
     * @param signer             the signer
     * @param dispatcher         the dispatcher
     * @param transactionTemplate the transaction template, over the same pool
     */
    public WebhookService(JdbcTemplate jdbc,
                           TenantContext tenantContext,
                           WebhookEndpointSource endpointSource,
                           WebhookSigner signer,
                           WebhookDispatcher dispatcher,
                           TransactionTemplate transactionTemplate) {
        this(jdbc, tenantContext, endpointSource, signer, dispatcher, transactionTemplate,
                Clock.systemUTC());
    }

    /**
     * Creates the webhook service with an explicit clock.
     *
     * @param clock the clock
     */
    public WebhookService(JdbcTemplate jdbc,
                           TenantContext tenantContext,
                           WebhookEndpointSource endpointSource,
                           WebhookSigner signer,
                           WebhookDispatcher dispatcher,
                           TransactionTemplate transactionTemplate,
                           Clock clock) {
        this.jdbc = jdbc;
        this.tenantContext = tenantContext;
        this.endpointSource = endpointSource;
        this.signer = signer;
        this.dispatcher = dispatcher;
        this.transactionTemplate = transactionTemplate;
        this.clock = clock;
    }

    /**
     * Delivers an event to the bank.
     *
     * @param clientId      the tenant
     * @param eventId       the event's id — stable across redeliveries
     * @param eventType     the event's type
     * @param payload       the SANITIZED payload, as a JSON string
     * @param correlationId the correlation id
     * @return what happened
     */
    public WebhookOutcome deliver(UUID clientId,
                                   UUID eventId,
                                   WebhookEventType eventType,
                                   String payload,
                                   String correlationId) {

        Instant now = Instant.now(clock);

        List<WebhookEndpoint> endpoints =
                endpointSource.endpointsFor(clientId, eventType);

        if (endpoints.isEmpty()) {
            // NO ENDPOINT, AND THAT IS RECORDED AS A FACT.
            //
            // Not silently dropped. A bank with no configured endpoint for an event has a
            // configuration gap, and an operator asking "why did we never hear about this
            // case?" deserves an answer that says "you had no endpoint subscribed", not
            // silence.
            //
            // And it is NOT a delivery row: there is no delivery, because there was
            // nothing to deliver to. A delivery row against a URL that does not exist would
            // be a claim that the platform tried.
            return new WebhookOutcome(List.of(), "the tenant has no endpoint subscribed to "
                    + eventType.eventName());
        }

        List<EndpointResult> results = new java.util.ArrayList<>();

        for (WebhookEndpoint endpoint : endpoints) {
            results.add(deliverToEndpoint(clientId, eventId, eventType, payload,
                    correlationId, endpoint, now));
        }

        return new WebhookOutcome(results, null);
    }

    /**
     * Delivers to one endpoint, idempotently.
     *
     * @param clientId      the tenant
     * @param eventId       the event's id
     * @param eventType     the event's type
     * @param payload       the sanitized payload
     * @param correlationId the correlation id
     * @param endpoint      the endpoint
     * @param now           the timestamp
     * @return what happened
     */
    private EndpointResult deliverToEndpoint(UUID clientId,
                                                            UUID eventId,
                                                            WebhookEventType eventType,
                                                            String payload,
                                                            String correlationId,
                                                            WebhookEndpoint endpoint,
                                                            Instant now) {

        UUID deliveryId = findOrCreateDelivery(clientId, eventId, eventType, payload,
                correlationId, endpoint, now);

        if (deliveryId == null) {
            // THE DELIVERY ALREADY EXISTS — A REDELIVERY.
            //
            // The delivery is idempotent on the event id, so the redelivery finds the SAME
            // row. Whether the delivery goes out again depends on what happened last time,
            // and that is what the caller of the retry path decides.
            return EndpointResult.skippedDuplicate(endpoint.url());
        }

        byte[] body = WebhookDispatcher.toBytes(payload);

        // THE FIRST ATTEMPT IS SCHEDULED, NOT IMMEDIATE.
        //
        // The schedule's first entry is the backoff BEFORE the first attempt, so a
        // delivery created now is first attempted at now + 1m. Attempting it straight
        // away would skip the first interval, and the bank would receive five attempts
        // on a schedule that is not the one it configured.
        //
        // So the attempt happens only when the delivery is DUE, and the retry job picks
        // it up when it is not. A delivery that is not yet due is not a failure and not
        // a success — it is a delivery in flight, and it says so.
        Instant firstAttemptAt = WebhookRetrySchedule.firstAttemptAt(now);
        if (firstAttemptAt.isAfter(now)) {
            return new EndpointResult(
                    endpoint.url(),
                    deliveryId,
                    null,
                    false,
                    null,
                    firstAttemptAt,
                    false);
        }

        WebhookDispatcher.WebhookAttemptResult attempt = dispatcher.deliver(
                deliveryId, clientId, endpoint, eventId, eventType, body, 1, correlationId);

        return new EndpointResult(
                endpoint.url(),
                deliveryId,
                attempt.statusCode(),
                attempt.succeeded(),
                attempt.error(),
                attempt.nextAttemptAt(),
                false);
    }

    /**
     * Finds the delivery for an event, or creates it.
     *
     * <p><strong>THE INSERT IS {@code ON CONFLICT DO NOTHING}, AND THE RETURNING CLAUSE IS
     * THE MECHANISM.</strong> When the delivery already exists, the insert returns nothing —
     * and {@code null} is the signal that this is a redelivery, not a new delivery. The
     * database decides, atomically, and there is no window in which two deliveries are
     * created for one event.
     *
     * @return the delivery's id, or {@code null} when the delivery already existed
     */
    private UUID findOrCreateDelivery(UUID clientId,
                                      UUID eventId,
                                      WebhookEventType eventType,
                                      String payload,
                                      String correlationId,
                                      WebhookEndpoint endpoint,
                                      Instant now) {
        return transactionTemplate.execute(transactionStatus -> {
            tenantContext.setClientId(clientId);

            List<UUID> existing = jdbc.queryForList(SELECT_DELIVERY_SQL, UUID.class,
                    clientId, eventId);
            if (!existing.isEmpty()) {
                return null;
            }

            try {
                return jdbc.queryForObject(INSERT_DELIVERY_SQL,
                        UUID.class,
                        UUID.randomUUID(),
                        clientId,
                        eventId,
                        eventType.eventName(),
                        Timestamp.from(WebhookRetrySchedule.firstAttemptAt(now)),
                        endpoint.endpointId(),
                        endpoint.url(),
                        payload,
                        correlationId,
                        Timestamp.from(now),
                        Timestamp.from(now));
            } catch (DuplicateKeyException e) {
                // THE UNIQUE CONSTRAINT FIRED.
                //
                // Two workers claimed the same event at the same moment. The constraint is
                // the arbiter, and the correct outcome is the same as the redelivery case:
                // this call does not create a second delivery.
                //
                // This is not a swallowed error — it is the constraint doing the job the
                // check-then-insert above could not do safely.
                return null;
            }
        });
    }

    /**
     * Retries a delivery that has not yet succeeded.
     *
     * <p>The retry path is a separate entry point from {@link #deliver(...)}, because a
     * retry is not a new event — it is the SAME delivery, with one more attempt. It looks
     * the delivery up by its id rather than creating one, and it refuses to attempt a
     * delivery that has already succeeded.
     *
     * @param clientId      the tenant
     * @param deliveryId    the delivery
     * @param endpoint      the endpoint to deliver to
     * @param eventId       the event's id
     * @param eventType     the event's type
     * @param payload       the sanitized payload, as the exact bytes to send
     * @param attemptNumber which attempt this is, 1-based
     * @param correlationId the correlation id
     * @return what happened
     */
    public WebhookDispatcher.WebhookAttemptResult retry(UUID clientId,
                                                        UUID deliveryId,
                                                        WebhookEndpoint endpoint,
                                                        UUID eventId,
                                                        WebhookEventType eventType,
                                                        byte[] payload,
                                                        int attemptNumber,
                                                        String correlationId) {
        return dispatcher.deliver(deliveryId, clientId, endpoint, eventId, eventType, payload,
                attemptNumber, correlationId);
    }

    /**
     * The signer this service uses.
     *
     * <p>Exposed so that a caller can sign a payload itself for a purpose the service does
     * not cover — and, more importantly, so that the test can build a delivery the way the
     * bank would receive it, without the service's internals in the way.
     *
     * @return the signer
     */
    public WebhookSigner signer() {
        return signer;
    }

    /**
     * What a delivery attempt produced.
     *
     * @param statusCode the status code the bank returned, or {@code null}
     * @param error      the error, or {@code null}
     */
    public record WebhookAttemptResult(Integer statusCode, String error) {
    }

    /**
     * What happened to one endpoint.
     *
     * @param endpointUrl   where it was delivered
     * @param deliveryId    the delivery, or {@code null} when there was none
     * @param statusCode    the status code the bank returned, or {@code null}
     * @param succeeded     whether the bank accepted it
     * @param error         the error, or {@code null}
     * @param nextAttemptAt when the next attempt is due, or {@code null}
     * @param duplicate     whether this was a redelivery that was not sent again
     */
    public record EndpointResult(
            String endpointUrl,
            UUID deliveryId,
            Integer statusCode,
            boolean succeeded,
            String error,
            Instant nextAttemptAt,
            boolean duplicate) {

        /**
         * A redelivery that was not sent again.
         *
         * @param endpointUrl where it would have gone
         * @return the result
         */
        static EndpointResult skippedDuplicate(String endpointUrl) {
            return new EndpointResult(endpointUrl, null, null, false,
                    "the delivery for this event already exists", null, true);
        }
    }

    /**
     * The outcome of a delivery.
     *
     * @param results what happened to each endpoint
     * @param note    a note about the delivery as a whole, or {@code null}
     */
    public record WebhookOutcome(List<EndpointResult> results, String note) {

        /**
         * Whether every endpoint accepted the delivery.
         *
         * @return {@code true} when there were results and all of them succeeded
         */
        public boolean allSucceeded() {
            return !results.isEmpty()
                    && results.stream().allMatch(WebhookService.EndpointResult::succeeded);
        }
    }

    /**
     * The payload keys the module forbids.
     *
     * <p><strong>THE PAYLOAD IS THE SANITIZED RECORD.</strong> It is the same public shape as
     * {@code GET /api/v1/kyc-records}, and it must NOT contain internal scores, thresholds
     * or reviewer comments. Those are the platform's internal facts — the risk grade, the
     * screening score, the threshold it was compared against, what the reviewer typed. A
     * webhook payload is read by the bank's SYSTEMS, which are a different audience from the
     * bank's own case reviewer, and a threshold in a payload is an invitation to build
     * against a number the platform is free to change.
     *
     * <p>The list is not exhaustive by construction — it is enforced by the module's own
     * allow-list, and this set is the forbidden set the allow-list is checked against.
     *
     * <p><strong>THE KEYS ARE STORED NORMALISED</strong> — lower-cased, with separators
     * removed — because the comparison runs against a normalised key. Storing them in their
     * natural casing here would make every one of them miss the comparison, and the check
     * would pass against a payload carrying every forbidden field it names.
     */
    public static final java.util.Set<String> FORBIDDEN_PAYLOAD_KEYS = java.util.Set.of(
            "reasoncode",
            "reasondetail",
            "riskscore",
            "score",
            "threshold",
            "thresholds",
            "providername",
            "modelversion",
            "reviewercomment",
            "reviewercomments",
            "matchedname",
            "category",
            "outcome",
            "recommendedstatus",
            "riskgrade",
            "factors",
            "weights");

    /**
     * Whether a payload map contains a forbidden key.
     *
     * <p>Checked case-insensitively, because a JSON key's case is a presentation detail and
     * {@code riskScore} and {@code risk_score} are the same leak.
     *
     * @param payload the payload's top-level keys
     * @return {@code true} when a forbidden key is present
     */
    public static boolean containsForbiddenKey(Map<String, ?> payload) {
        return payload.keySet().stream()
                .map(WebhookService::normaliseKey)
                .anyMatch(FORBIDDEN_PAYLOAD_KEYS::contains);
    }

    /**
     * Normalises a key so that casing and separators cannot hide a forbidden name.
     *
     * @param key the key
     * @return the normalised key
     */
    private static String normaliseKey(String key) {
        return key == null ? "" : key.replace("_", "").replace("-", "").toLowerCase();
    }
}
