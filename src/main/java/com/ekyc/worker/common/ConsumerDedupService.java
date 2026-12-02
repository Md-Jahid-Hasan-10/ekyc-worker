package com.ekyc.worker.common;

import java.sql.Connection;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceUtils;

/**
 * Decides whether an event is a duplicate, by trying to record it and seeing whether it was
 * already there.
 *
 * <p><strong>Why this class exists.</strong> The outbox delivers at-least-once (task 5.3): a
 * publish can succeed and the process can die before {@code published_at} is set, so the same
 * event reaches a consumer more than once. A consumer that acts twice produces a twice-applied
 * side effect — a case advances a step twice, a document is stored twice, a notification is
 * sent twice. This service is what makes such a duplicate harmless.
 *
 * <p><strong>Insert-first-then-process.</strong> The decision is made by an INSERT whose
 * primary key is {@code (consumer_name, event_id)}:
 *
 * <ol>
 *   <li>the insert succeeds → nobody has processed this event for this consumer → process it;
 *   <li>the insert conflicts → someone has → it is a duplicate → skip it.
 * </ol>
 *
 * <p><strong>Why not SELECT then INSERT.</strong> That is a race, and a quiet one. Two
 * consumers — or two threads of the same consumer — can both SELECT "not seen", both decide to
 * process, and both INSERT. The second INSERT fails, but by then the work has already been done
 * twice. The outcome of the INSERT is the only decision point that cannot be raced, because the
 * database arbitrates it.
 *
 * <p><strong>Why the consumer's name is part of the key.</strong> Every module has consumers,
 * and every consumer sees the same event stream. If the key were {@code event_id} alone, the
 * first consumer to see an event would claim it for everybody, and every other consumer would
 * skip it as a duplicate. The consumer's name is what makes the key per-consumer: each
 * consumer deduplicates independently, and each processes the event exactly once.
 *
 * <p><strong>One table for every module</strong> (decision D15). There is a single
 * {@code shared.consumer_dedup} table, and the {@code consumer_name} column distinguishes the
 * consumers within it. There are no per-module tables: two tables would mean two retention
 * policies and two chances to forget the unique constraint.
 *
 * <p><strong>The dedup insert and the business work commit together.</strong> This service
 * joins the caller's transaction — it must not open one of its own. If the business work
 * rolls back, the dedup insert rolls back with it, and the event is retried. If the dedup
 * insert committed separately, a rolled-back business change would have marked the event as
 * processed, and the retry would be swallowed as a duplicate: the work would never happen,
 * and nothing would report it.
 *
 * <p>This is the same rule {@link OutboxWriter} follows, and for the same reason. See that
 * class's javadoc for how the transaction join works — the {@link JdbcTemplate} handed to this
 * service must be built on the same {@link DataSource} instance the caller's transaction
 * manager manages, or the insert commits on its own and the guarantee is gone.
 *
 * <p><strong>The dedup row is never deleted after processing.</strong> Deleting it would undo
 * the deduplication: the next delivery of the same event would look new and be processed
 * again. The table therefore grows, and the retention job (task 5.10) is what eventually
 * clears out rows older than the retention period.
 */
public class ConsumerDedupService {

    /**
     * The insert whose outcome IS the decision.
     *
     * <p>{@code ON CONFLICT DO NOTHING} makes the conflict a no-op rather than an error, so
     * the duplicate case does not have to be caught as an exception — the update count tells
     * us what happened: 1 row inserted means new, 0 rows means duplicate.
     *
     * <p>The conflict target is named explicitly rather than left to Postgres. The table has
     * exactly one unique constraint, the primary key, so the two would agree today — but if a
     * second unique constraint were ever added, a bare {@code ON CONFLICT DO NOTHING} would
     * silently start treating a different violation as a duplicate. Naming the constraint
     * pins the meaning: this insert conflicts, and only this insert conflicts, when the event
     * has already been seen by this consumer.
     */
    private static final String INSERT_SQL = """
            INSERT INTO shared.consumer_dedup (consumer_name, event_id, client_id)
            VALUES (?, ?, ?)
            ON CONFLICT ON CONSTRAINT consumer_dedup_pkey DO NOTHING
            """;

    private final JdbcTemplate jdbc;

    /**
     * Creates a dedup service.
     *
     * @param jdbc the {@code shared} schema's {@link JdbcTemplate}; the caller's transaction
     *             runs on it
     */
    public ConsumerDedupService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Records that {@code consumerName} is about to process {@code eventId}, and reports
     * whether the event is new.
     *
     * <p><strong>The return value is the decision.</strong> {@code false} means the event has
     * already been processed by this consumer and the caller must NOT process it. {@code true}
     * means it is new and the caller should.
     *
     * <p>When this returns {@code true}, the dedup row exists but is not yet committed — it
     * commits with the caller's business work. If that work rolls back, so does the row, and
     * the event will be delivered and processed again.
     *
     * @param consumerName the name of the consumer, e.g. {@code "audit-consumer"}; it is part
     *                     of the primary key, so two consumers each process the event once
     * @param eventId      the event's id — the idempotency key
     * @param clientId     the tenant the event belongs to; stored so a consumer can scope its
     *                     lookups by tenant, and NOT NULL in the table
     * @return {@code true} if this is the first time this consumer has seen the event
     */
    public boolean isDuplicate(String consumerName, UUID eventId, UUID clientId) {
        int inserted = jdbc.update(INSERT_SQL, consumerName, eventId, clientId);

        // 1 row inserted = nobody had seen it = new event. 0 rows = the conflict clause
        // swallowed the insert = this consumer has already processed it.
        return inserted == 0;
    }

    /**
     * Whether this event has already been processed by this consumer, without recording
     * anything.
     *
     * <p><strong>This does not decide anything — it only reports.</strong> A SELECT followed by
     * a later INSERT is the race this class exists to avoid, and this method is the read half
     * of it. It exists for the cases where the answer is genuinely needed on its own: a
     * diagnostic, a reconciliation report, a test asserting what the table holds.
     *
     * <p><strong>Never use this to decide whether to process an event.</strong> Two consumers
     * can both read {@code false} here and both proceed, and the loser of the INSERT race will
     * have already done the work. The decision must come from
     * {@link #isDuplicate(String, UUID, UUID)}.
     *
     * @param consumerName the consumer's name
     * @param eventId      the event's id
     * @return {@code true} if a row for this consumer and event already exists
     */
    public boolean hasProcessed(String consumerName, UUID eventId) {
        Integer count = jdbc.queryForObject(
                "SELECT count(*) FROM shared.consumer_dedup WHERE consumer_name = ? AND event_id = ?",
                Integer.class,
                consumerName,
                eventId);

        return count != null && count > 0;
    }

    /**
     * Whether a transaction is running on this service's DataSource.
     *
     * <p>Used by the tests, and by any caller that wants to assert it is inside a transaction
     * before it does work that must not be committed on its own. It is the same check
     * {@link OutboxWriter} performs, and it asks the same question: is the connection this
     * service would use the one bound to the current transaction?
     *
     * <p><strong>TODO (task 5.10, {@code AuditRetentionJob}).</strong> The dedup table grows
     * forever, because a dedup row is never deleted after processing — deleting it would undo
     * the deduplication, and the next delivery of the same event would look new and be
     * processed again.
     *
     * <p>The retention job is what eventually clears out rows older than the configured
     * retention period. It needs {@code DELETE} on {@code shared.consumer_dedup}, which the
     * worker's role does not have — so that grant is a change to ekyc-api's migration (a PR
     * to Jahid), not a change in this repo. Until it lands, the table grows without bound.
     * That is a known, accepted gap: an over-large table is a smaller problem than a consumer
     * role that can erase the record of which events it has processed.
     */
    public boolean isTransactionActive() {
        DataSource dataSource = jdbc.getDataSource();
        if (dataSource == null) {
            return false;
        }

        Connection connection = DataSourceUtils.getConnection(dataSource);
        try {
            return DataSourceUtils.isConnectionTransactional(connection, dataSource);
        } finally {
            DataSourceUtils.releaseConnection(connection, dataSource);
        }
    }
}
