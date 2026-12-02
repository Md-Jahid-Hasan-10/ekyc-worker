package com.ekyc.worker.common;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Claims unpublished {@code shared.outbox} rows so a publisher can send them.
 *
 * <p><strong>The poller's only job is to decide who owns which row.</strong> It does not
 * publish, and it does not hold a transaction open across a publish. It claims a batch of
 * rows — atomically, so two pollers never claim the same row — and hands them to the
 * publisher.
 *
 * <p><strong>Why claiming is necessary at all.</strong> The worker may run more than one
 * instance, and a poll may run more than one thread. Without a claim, two pollers would read
 * the same unpublished rows and both publish them: every event would be delivered twice.
 * That is not a rare edge case, it is the normal case on a two-pod deployment.
 *
 * <p><strong>How the claim works.</strong> Two statements, in ONE short transaction:
 *
 * <ol>
 *   <li>{@code SELECT ... FOR UPDATE SKIP LOCKED} picks the candidate rows. {@code SKIP
 *       LOCKED} is the load-bearing word: a row another poller is already claiming is
 *       skipped rather than waited for, so the two pollers get DISJOINT sets and neither
 *       blocks the other.
 *   <li>{@code UPDATE ... RETURNING *} marks the claimed rows with a {@code locked_until}
 *       lease and increments {@code attempts}.
 * </ol>
 *
 * <p><strong>Two independent mechanisms keep the pollers apart, and both are needed.</strong>
 * {@code SKIP LOCKED} stops two pollers that are claiming <em>at the same moment</em> from
 * picking the same row: the second one skips the row the first has locked. The
 * {@code locked_until} lease stops a second poller from picking a row that was claimed
 * <em>earlier</em> — by this poller, or by one that has since died. Removing either one
 * breaks a different guarantee, and the two failures look nothing alike:
 *
 * <ul>
 *   <li>without {@code SKIP LOCKED}, two concurrent pollers both claim the whole batch and
 *       every event is published twice;
 *   <li>without the lease filter, a row that was already claimed is claimed again on the
 *       next poll, so it is published once per poll interval.
 * </ul>
 *
 * <p>The transaction commits <strong>before</strong> the publisher sends anything. If the
 * claim were still open when the publish happened, the row would be locked for the whole
 * Kafka round trip, and a slow broker would stall every other poller.
 *
 * <p><strong>Why {@code attempts} is incremented at claim time, not at failure time.</strong>
 * A row that is claimed and then kills the process — a crash, an OOM kill, a node loss —
 * never reaches the failure path, so nothing would ever increment its attempt count. Such a
 * row would be reclaimed forever and never be given up on. Incrementing at claim time means
 * every claim counts, however the claim ended, and the row eventually reaches its maximum
 * attempts and is routed to the dead-letter topic.
 *
 * <p><strong>The lease.</strong> {@code locked_until} is a lease, not a lock. If a poller dies
 * mid-publish, the row's lease expires and another poller picks it up. The lease is
 * deliberately shorter than the maximum publish attempt, so a slow publish does not get
 * overtaken by another poller while it is still in flight.
 */
public class OutboxPoller {

    private static final Logger log = LoggerFactory.getLogger(OutboxPoller.class);

    /**
     * The rows a single poll claims.
     *
     * <p>Large enough to keep the broker busy, small enough that a single poll's work
     * finishes quickly. A batch that is too large sits half-claimed for a long time, and
     * every row in it waits for the slowest publish in the batch.
     */
    public static final int DEFAULT_BATCH_SIZE = 100;

    /**
     * How long a claimed row is reserved for.
     *
     * <p>The lease must outlive a normal publish and expire quickly after a crash. Sixty
     * seconds is comfortably longer than a Kafka publish to a healthy broker, and short
     * enough that a crashed poller's rows are picked up within a minute.
     */
    public static final Duration DEFAULT_LEASE = Duration.ofSeconds(60);

    /**
     * The candidate rows, claimed with {@code FOR UPDATE SKIP LOCKED}.
     *
     * <p>{@code locked_until IS NULL OR locked_until < now()} skips rows another poller is
     * currently holding. {@code published_at IS NULL} skips rows that are already done.
     * {@code attempts < ?} skips rows that have used up their attempts — those have been
     * given up on and routed to the dead-letter topic, and retrying them forever would fill
     * the log without ever succeeding. {@code ORDER BY created_at} publishes in the order the
     * events happened — an event that happened first is published first.
     */
    private static final String CLAIM_CANDIDATES_SQL = """
            SELECT id
            FROM shared.outbox
            WHERE published_at IS NULL
              AND attempts < ?
              AND (locked_until IS NULL OR locked_until < now())
            ORDER BY created_at
            LIMIT ?
            FOR UPDATE SKIP LOCKED
            """;

    /**
     * The claim itself: take the lease and count the attempt.
     *
     * <p>{@code RETURNING *} hands back exactly the rows this statement claimed, so the
     * publisher has the row contents and not merely their ids.
     */
    private static final String CLAIM_SQL = """
            UPDATE shared.outbox
            SET locked_until = now() + (? || ' milliseconds')::interval,
                attempts = attempts + 1
            WHERE id = ANY (?)
              AND published_at IS NULL
              AND attempts < ?
            RETURNING id, event_id, aggregate_type, aggregate_id, topic, event_type,
                      payload::text AS payload, correlation_id, client_id, environment,
                      created_at, attempts
            """;

    private static final RowMapper<OutboxRow> ROW_MAPPER = (rs, rowNum) -> new OutboxRow(
            rs.getObject("id", UUID.class),
            rs.getObject("event_id", UUID.class),
            rs.getString("aggregate_type"),
            rs.getObject("aggregate_id", UUID.class),
            rs.getString("topic"),
            rs.getString("event_type"),
            rs.getString("payload"),
            rs.getObject("correlation_id", UUID.class),
            rs.getObject("client_id", UUID.class),
            rs.getString("environment"),
            rs.getTimestamp("created_at").toInstant(),
            rs.getInt("attempts"));

    private final JdbcTemplate jdbc;

    private final TransactionTemplate transactionTemplate;

    private final int batchSize;

    private final Duration lease;

    private final int maxAttempts;

    /**
     * Creates a poller with the default batch size and lease.
     */
    public OutboxPoller(JdbcTemplate jdbc, TransactionTemplate transactionTemplate) {
        this(jdbc, transactionTemplate, DEFAULT_BATCH_SIZE, DEFAULT_LEASE,
                OutboxPublisher.DEFAULT_MAX_ATTEMPTS);
    }

    /**
     * Creates a poller.
     *
     * @param jdbc               the PUBLISHER's template — the role with UPDATE on the outbox
     * @param transactionTemplate runs the claim in its own short transaction
     * @param batchSize          how many rows one poll claims
     * @param lease              how long a claimed row is reserved for
     * @param maxAttempts        how many times a row may be claimed before it is given up on
     */
    public OutboxPoller(
            JdbcTemplate jdbc,
            TransactionTemplate transactionTemplate,
            int batchSize,
            Duration lease,
            int maxAttempts) {
        this.jdbc = jdbc;
        this.transactionTemplate = transactionTemplate;
        this.batchSize = batchSize;
        this.lease = lease;
        this.maxAttempts = maxAttempts;
    }

    /**
     * Claims a batch of unpublished rows.
     *
     * <p>The claim is committed before this method returns, so the rows are already reserved
     * when the publisher starts sending them.
     *
     * @return the claimed rows, oldest first; empty when there is nothing to publish
     */
    public List<OutboxRow> claimBatch() {
        List<OutboxRow> claimed = transactionTemplate.execute(status -> {
            List<UUID> candidates = jdbc.query(
                    CLAIM_CANDIDATES_SQL,
                    (rs, rowNum) -> rs.getObject("id", UUID.class),
                    maxAttempts,
                    batchSize);

            if (candidates.isEmpty()) {
                return List.of();
            }

            return jdbc.query(
                    CLAIM_SQL,
                    ROW_MAPPER,
                    String.valueOf(lease.toMillis()),
                    candidates.toArray(new UUID[0]),
                    maxAttempts);
        });

        if (claimed == null || claimed.isEmpty()) {
            return List.of();
        }

        log.debug("claimed {} outbox row(s)", claimed.size());
        return claimed;
    }
}
