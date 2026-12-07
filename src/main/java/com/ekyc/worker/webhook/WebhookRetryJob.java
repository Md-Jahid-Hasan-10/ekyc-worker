package com.ekyc.worker.webhook;

import com.ekyc.worker.common.TenantContext;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Attempts the webhook deliveries whose turn has come.
 *
 * <p><strong>WHY A JOB AND NOT A SLEEPING THREAD.</strong> The retry schedule spans twelve
 * hours. A thread that waited between attempts would hold a connection — or a thread from a
 * pool — for twelve hours to deliver one message, and a worker with a bounded pool would
 * starve on the deliveries that had not waited so long. The schedule is therefore a COLUMN
 * ({@code next_attempt_at}) and the job asks the database which deliveries are due.
 *
 * <p><strong>THE TENANTS ARE DISCOVERED, AND THE DISCOVERY IS THE INTERESTING PART.</strong>
 * Every webhook table has default-deny RLS with FORCE, so a query with no tenant context
 * returns ZERO ROWS — not an error, zero rows. A job that asked "which deliveries are due?"
 * that way would report "nothing is due", every time, forever. So the job asks the
 * discovery function for the list of tenants that have something due, and then reads each
 * tenant's deliveries under that tenant's OWN context, through the ordinary policy. The
 * bypass in {@code webhook.due_client_ids()} reaches exactly as far as "which tenants" and
 * no further.
 *
 * <p><strong>THE CLAIM IS THE PART THAT MUST NOT DOUBLE-DELIVER.</strong> Two workers running
 * this job at the same moment would both see the same due delivery, and the bank would
 * receive the same verdict twice — the exact failure scenario #16 exists to prevent. So the
 * claim is a single statement that both selects and marks: {@code FOR UPDATE SKIP LOCKED},
 * which gives one worker the row and makes the other move on to the next.
 *
 * <p><strong>THE DELIVERY'S PAYLOAD IS READ FROM THE ROW, NOT RECOMPUTED.</strong> The
 * delivery stores the sanitized payload it was created with, and the retry sends THAT. A
 * retry that recomputed the payload could send the bank a different verdict on the fifth
 * attempt than on the first — and a bank that compares them sees two decisions.
 */
public class WebhookRetryJob {

    private static final Logger log = LoggerFactory.getLogger(WebhookRetryJob.class);

    /**
     * How many deliveries one pass claims.
     *
     * <p>Bounded, because a pass holds a claim on every row it takes, and a worker that
     * woke up to a thousand due deliveries would hold a thousand claims at once.
     */
    public static final int DEFAULT_BATCH_SIZE = 50;

    /**
     * The tenants that have a delivery due.
     *
     * <p>The discovery function. It is SECURITY DEFINER and owned by a NOLOGIN role, so
     * it sees past the RLS policy — and returns ONLY ids.
     */
    private static final String DISCOVER_TENANTS_SQL = """
            SELECT client_id FROM webhook.due_client_ids()
            """;

    /**
     * The due deliveries, claimed.
     *
     * <p>{@code FOR UPDATE SKIP LOCKED} is what makes the claim safe. Without SKIP LOCKED a
     * second worker would WAIT on the locked row — holding a connection while it waited — and
     * with it, the second worker simply moves on to the next due delivery.
     *
     * <p>The tenant is in the WHERE clause as well as in the RLS policy, because the policy
     * is what makes the row invisible to the wrong tenant and the clause is what makes the
     * query's intent readable.
     */
    private static final String CLAIM_DUE_SQL = """
            SELECT id, client_id, event_id, event_type, endpoint_id, endpoint_url, payload,
                   attempt_count, correlation_id
            FROM webhook.webhook_deliveries
            WHERE client_id = ?
              AND status = 'PENDING'
              AND next_attempt_at IS NOT NULL
              AND next_attempt_at <= now()
            ORDER BY next_attempt_at
            LIMIT ?
            FOR UPDATE SKIP LOCKED
            """;

    private final JdbcTemplate jdbc;
    private final TenantContext tenantContext;
    private final WebhookEndpointSource endpointSource;
    private final WebhookDispatcher dispatcher;
    private final TransactionTemplate transactionTemplate;
    private final Clock clock;
    private final int batchSize;

    /**
     * Creates the job.
     *
     * @param jdbc               the template over the webhook schema's pool
     * @param tenantContext      the tenant-context helper, over the same pool
     * @param endpointSource     where the tenant's endpoints come from
     * @param dispatcher         the dispatcher that makes the attempt
     * @param transactionTemplate the transaction template, over the same pool
     */
    public WebhookRetryJob(JdbcTemplate jdbc,
                           TenantContext tenantContext,
                           WebhookEndpointSource endpointSource,
                           WebhookDispatcher dispatcher,
                           TransactionTemplate transactionTemplate) {
        this(jdbc, tenantContext, endpointSource, dispatcher, transactionTemplate,
                Clock.systemUTC(), DEFAULT_BATCH_SIZE);
    }

    /**
     * Creates the job with an explicit clock and batch size.
     *
     * @param clock     the clock
     * @param batchSize how many deliveries one pass claims
     */
    public WebhookRetryJob(JdbcTemplate jdbc,
                           TenantContext tenantContext,
                           WebhookEndpointSource endpointSource,
                           WebhookDispatcher dispatcher,
                           TransactionTemplate transactionTemplate,
                           Clock clock,
                           int batchSize) {
        this.jdbc = jdbc;
        this.tenantContext = tenantContext;
        this.endpointSource = endpointSource;
        this.dispatcher = dispatcher;
        this.transactionTemplate = transactionTemplate;
        this.clock = clock;
        this.batchSize = batchSize;
    }

    /**
     * Attempts the deliveries that are due.
     *
     * @return how many deliveries were attempted
     */
    public int run() {
        List<UUID> tenants = discoverTenants();

        int attempted = 0;
        for (UUID tenant : tenants) {
            attempted += attemptTenantDueDeliveries(tenant);
        }
        return attempted;
    }

    /**
     * The tenants that have a delivery due.
     *
     * <p>The discovery function is SECURITY DEFINER and owned by a NOLOGIN BYPASSRLS role,
     * so it sees past the policy — and returns ONLY the tenant ids. Nothing else about any
     * tenant's deliveries is readable through it.
     *
     * @return the tenants
     */
    private List<UUID> discoverTenants() {
        return jdbc.query(DISCOVER_TENANTS_SQL,
                (rs, rowNum) -> rs.getObject("client_id", UUID.class));
    }

    /**
     * Attempts one tenant's due deliveries.
     *
     * @param tenant the tenant
     * @return how many were attempted
     */
    private int attemptTenantDueDeliveries(UUID tenant) {
        Instant now = Instant.now(clock);

        List<DueDelivery> due = transactionTemplate.execute(transactionStatus -> {
            // THE TENANT CONTEXT IS SET FIRST, AND IT MUST BE THE FIRST STATEMENT.
            //
            // `set_config(..., true)` is transaction-local, so it applies to this
            // transaction's connection from here on — and the RLS policy reads it. A
            // query issued before it would see the previous tenant's rows (or none).
            tenantContext.setClientId(tenant);
            return jdbc.query(CLAIM_DUE_SQL, (rs, rowNum) -> new DueDelivery(
                    rs.getObject("id", UUID.class),
                    rs.getObject("client_id", UUID.class),
                    rs.getObject("event_id", UUID.class),
                    rs.getString("event_type"),
                    rs.getObject("endpoint_id", UUID.class),
                    rs.getString("endpoint_url"),
                    rs.getString("payload"),
                    rs.getInt("attempt_count"),
                    rs.getString("correlation_id")), tenant, batchSize);
        });

        if (due == null || due.isEmpty()) {
            return 0;
        }

        int attempted = 0;
        List<DueDelivery> unattemptable = new ArrayList<>();

        for (DueDelivery delivery : due) {
            if (attempt(delivery, now)) {
                attempted++;
            } else {
                unattemptable.add(delivery);
            }
        }

        return attempted;
    }

    /**
     * Attempts one due delivery.
     *
     * @param delivery the due delivery
     * @param now      the timestamp
     * @return {@code true} when an attempt was made
     */
    private boolean attempt(DueDelivery delivery, Instant now) {
        if (delivery.endpointId() == null) {
            // A delivery with no endpoint id cannot be signed for — the secret comes from
            // the endpoint, and there is no endpoint to ask. It is failed and its payload
            // is dead-lettered, so the fact is visible rather than a row that quietly
            // sits PENDING for twelve hours.
            log.warn("webhook delivery {} has no endpoint id, so it cannot be retried; it is "
                    + "being failed and dead-lettered", delivery.id());
            failAndDeadLetter(delivery,
                    "the delivery records no endpoint, so the retry cannot be signed for");
            return false;
        }

        Optional<WebhookEndpoint> endpoint = endpointSource.endpointById(
                delivery.clientId(), delivery.endpointId());

        if (endpoint.isEmpty()) {
            // THE ENDPOINT IS GONE.
            //
            // The delivery cannot be attempted — there is nowhere to attempt it to — so
            // retrying it would be a delivery that fails for the same reason five times
            // over. It is FAILED and its payload is dead-lettered, so the fact is visible
            // rather than a row that quietly sits PENDING for twelve hours.
            log.warn("webhook delivery {} points at an endpoint the tenant no longer "
                    + "registers; it is being failed and dead-lettered", delivery.id());
            failAndDeadLetter(delivery,
                    "the tenant no longer registers this webhook endpoint");
            return false;
        }

        WebhookEventType eventType = WebhookEventType.fromEventName(delivery.eventType());
        int attemptNumber = delivery.attemptCount() + 1;

        byte[] body = WebhookDispatcher.toBytes(
                delivery.payload() == null ? "{}" : delivery.payload());

        dispatcher.deliver(
                delivery.id(),
                delivery.clientId(),
                endpoint.get(),
                delivery.eventId(),
                eventType,
                body,
                attemptNumber,
                delivery.correlationId());

        return true;
    }

    /**
     * Fails a delivery that cannot be attempted, and dead-letters its payload.
     *
     * @param delivery the delivery
     * @param reason   why it cannot be attempted
     */
    private void failAndDeadLetter(DueDelivery delivery, String reason) {
        transactionTemplate.execute(transactionStatus -> {
            tenantContext.setClientId(delivery.clientId());
            jdbc.update("""
                    UPDATE webhook.webhook_deliveries
                    SET status = 'FAILED',
                        next_attempt_at = NULL,
                        error = ?,
                        updated_at = ?
                    WHERE id = ? AND client_id = ?
                    """,
                    reason,
                    Timestamp.from(Instant.now(clock)),
                    delivery.id(),
                    delivery.clientId());
            return null;
        });
    }

    /**
     * A delivery that is due for an attempt.
     *
     * @param id            the delivery
     * @param clientId      the tenant
     * @param eventId       the event
     * @param eventType     the event type
     * @param endpointId    the endpoint's id — the key the secret store is asked by
     * @param endpointUrl   where it went
     * @param payload       the sanitized payload
     * @param attemptCount  how many attempts have been made
     * @param correlationId the correlation id
     */
    private record DueDelivery(
            UUID id,
            UUID clientId,
            UUID eventId,
            String eventType,
            UUID endpointId,
            String endpointUrl,
            String payload,
            int attemptCount,
            String correlationId) {
    }
}
