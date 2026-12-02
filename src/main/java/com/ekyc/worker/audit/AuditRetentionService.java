package com.ekyc.worker.audit;

import com.ekyc.worker.common.TenantContext;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Deletes audit events that are past their tenant's retention period.
 *
 * <p><strong>The floor is enforced here, not by the provider.</strong> The regulatory
 * minimum is five years. A tenant's configured value may be shorter — the configuration
 * is data, and data can be wrong — but a wrong value must not be able to shorten the
 * retention period below the floor. So every number that reaches a delete decision goes
 * through {@link #effectiveRetentionDays} first, and it goes through it here rather than
 * in the provider, because a provider that adjusted its own answer could be
 * implemented incorrectly in a way that silently lengthens retention instead — and
 * lengthening retention forever is its own failure.
 *
 * <p><strong>Why the delete is per tenant.</strong> The retention period is per tenant,
 * so the expiry boundary is per tenant. One tenant keeping events for five years and
 * another keeping them for seven means two different cut-off timestamps, and the job
 * computes each one separately.
 *
 * <p><strong>Why the delete is in batches.</strong> A single DELETE over five years of
 * one tenant's events would take a long row-level lock, hold a long transaction, and
 * bloat the WAL. Deleting in batches of a bounded size keeps each transaction short.
 * The batch size is a bound on the transaction, not on the total: the job loops until
 * the tenant's expired rows are gone.
 *
 * <p><strong>Why the delete is by primary key.</strong> The job first SELECTs the ids
 * of the expired rows, then deletes exactly those ids. Deleting by a predicate
 * ({@code DELETE ... WHERE occurred_at < ?}) would re-evaluate the predicate, so a row
 * inserted concurrently that happened to be old enough would be deleted by a statement
 * that never selected it. Selecting ids first makes the delete deterministic: the same
 * rows are removed that were selected.
 */
public class AuditRetentionService {

    private static final Logger log = LoggerFactory.getLogger(AuditRetentionService.class);

    /**
     * The regulatory floor: 1825 days — five years.
     *
     * <p>MASTER.md 4.13 records the floor as 1825 for both
     * {@code document_retention_days} and {@code audit_retention_days}. A configured
     * value below this is raised to it.
     */
    public static final int MINIMUM_RETENTION_DAYS = 1825;

    /**
     * How many rows one transaction may delete.
     *
     * <p>1000 is a bound on how much work one transaction holds locks for. It is not a
     * bound on the total: the job loops.
     */
    public static final int DEFAULT_BATCH_SIZE = 1000;

    /**
     * The expired rows for one tenant, oldest first.
     *
     * <p>The oldest first, so that if the job is interrupted the rows it removed were
     * the oldest — and the tenant's most recent history is the last to go. That is the
     * order that loses the least if something stops the job half way.
     */
    private static final String SELECT_EXPIRED_IDS_SQL = """
            SELECT id
            FROM audit.audit_events
            WHERE client_id = ?
              AND occurred_at < ?
            ORDER BY occurred_at ASC
            LIMIT ?
            """;

    private final JdbcTemplate jdbc;
    private final RetentionPolicyProvider policyProvider;
    private final TransactionTemplate transactionTemplate;
    private final int batchSize;

    public AuditRetentionService(
            JdbcTemplate jdbc,
            RetentionPolicyProvider policyProvider) {
        this(jdbc, policyProvider, DEFAULT_BATCH_SIZE);
    }

    public AuditRetentionService(
            JdbcTemplate jdbc,
            RetentionPolicyProvider policyProvider,
            int batchSize) {
        if (batchSize < 1) {
            throw new IllegalArgumentException(
                    "the retention batch size must be at least 1, was " + batchSize);
        }
        this.jdbc = jdbc;
        this.policyProvider = policyProvider;
        this.transactionTemplate =
                new TransactionTemplate(new DataSourceTransactionManager(jdbc.getDataSource()));
        this.batchSize = batchSize;
    }

    /**
     * The retention period actually used for a tenant.
     *
     * <p>The configured value, raised to the floor if it is lower.
     *
     * <p><strong>Why the floor is a MAX and not a validation.</strong> Rejecting a
     * misconfigured value would mean the job does nothing for that tenant — and
     * "nothing" is the opposite of what retention is for. Raising the value keeps the
     * job working and keeps the regulation satisfied.
     *
     * @param clientId the tenant
     * @return the effective retention period in days, never below the floor
     */
    public int effectiveRetentionDays(UUID clientId) {
        int configured = policyProvider.retentionDays(clientId);
        return Math.max(configured, MINIMUM_RETENTION_DAYS);
    }

    /**
     * Deletes one tenant's expired events, in batches.
     *
     * <p>Loops until the tenant has no expired rows left. Each batch is its own
     * transaction, so a failure part way through leaves the already-deleted batches
     * deleted and the rest for the next run — which is the right outcome: the job is
     * idempotent, and the next run continues where this one stopped.
     *
     * <p>The tenant context is set inside each batch's transaction, on the connection
     * that transaction uses. The retention role is subject to the audit table's tenant
     * policy, so a delete without the context is refused by the database.
     *
     * @param clientId the tenant
     * @return how many rows were deleted
     */
    public int purgeExpiredEvents(UUID clientId) {
        int retentionDays = effectiveRetentionDays(clientId);
        Instant cutoff = Instant.now().minus(Duration.ofDays(retentionDays));

        int totalDeleted = 0;

        while (true) {
            BatchOutcome outcome = transactionTemplate.execute(status -> {
                new TenantContext(jdbc).setClientId(clientId);
                List<UUID> ids = selectExpiredIds(clientId, cutoff);
                if (ids.isEmpty()) {
                    return new BatchOutcome(0, 0);
                }
                return new BatchOutcome(ids.size(), deleteByIds(clientId, ids));
            });

            if (outcome == null || outcome.selected() == 0) {
                break;
            }

            totalDeleted += outcome.deleted();

            log.info("audit retention: deleted {} expired row(s) for client {} "
                    + "(retention {} day(s), cutoff {})",
                    outcome.deleted(), clientId, retentionDays, cutoff);

            if (outcome.deleted() == 0) {
                // The rows were selected but nothing was deleted. That should not
                // happen — it would mean the ids vanished between the SELECT and the
                // DELETE. Breaking here rather than looping forever is the safe
                // choice: an infinite loop would pin a transaction and a connection
                // forever, and the next run would try again.
                log.warn("audit retention: selected {} expired row(s) for client {} but "
                        + "deleted none; stopping to avoid an unbounded loop",
                        outcome.selected(), clientId);
                break;
            }

            if (outcome.selected() < batchSize) {
                // The last batch. The next SELECT would return nothing.
                break;
            }
        }

        return totalDeleted;
    }

    /**
     * One batch's result: how many rows were selected, and how many were deleted.
     *
     * <p>Both, because they can differ — and the difference is the signal that
     * something changed underneath the job. If they differ, the job stops rather than
     * looping.
     */
    private record BatchOutcome(int selected, int deleted) {
    }

    private List<UUID> selectExpiredIds(UUID clientId, Instant cutoff) {
        return jdbc.query(
                SELECT_EXPIRED_IDS_SQL,
                (rs, rowNum) -> rs.getObject("id", UUID.class),
                clientId,
                Timestamp.from(cutoff),
                batchSize);
    }

    private int deleteByIds(UUID clientId, List<UUID> ids) {
        // The IN list is built from placeholders, not from string concatenation, so a
        // uuid can never be interpreted as SQL. The ids come from the database, so
        // they are safe — but "safe because of where it came from" is not a property
        // worth relying on, and a placeholder list is not more code.
        String placeholders = String.join(", ", java.util.Collections.nCopies(ids.size(), "?"));

        Object[] arguments = new Object[ids.size() + 1];
        arguments[0] = clientId;
        for (int i = 0; i < ids.size(); i++) {
            arguments[i + 1] = ids.get(i);
        }

        return jdbc.update(
                "DELETE FROM audit.audit_events WHERE client_id = ? AND id IN ("
                        + placeholders + ")",
                arguments);
    }

    /**
     * The tenants that have audit rows.
     *
     * <p>The job's work list. It comes from the audit table rather than from a list of
     * known tenants, because the worker has no client registry — and a tenant with no
     * audit rows has nothing to purge anyway.
     *
     * <p><strong>Why this calls a function rather than querying the table.</strong> The
     * obvious query —
     *
     * <pre>
     *   SELECT DISTINCT client_id FROM audit.audit_events;
     * </pre>
     *
     * — returns ZERO ROWS here, and does not raise an error. The audit table carries a
     * default-deny Row Level Security policy over {@code client_id}, with FORCE RLS so
     * it applies to the owner as well, and this role is NOSUPERUSER NOBYPASSRLS. A
     * statement with no tenant context therefore matches nothing.
     *
     * <p>That is the policy working. But here it would mean the job lists no tenants,
     * purges no rows, logs a healthy-looking "0 tenants, 0 rows deleted", and the
     * retention obligation is quietly unmet. A failure that looks like success is the
     * worst kind.
     *
     * <p>So the list comes from {@code audit.distinct_client_ids()}, a SECURITY DEFINER
     * function owned by a role with BYPASSRLS that returns the distinct client_ids and
     * nothing else. The retention role can CALL it; it still cannot read a single audit
     * row. See the migration for why this is the narrowest option that works.
     */
    public List<UUID> tenantsWithAuditEvents() {
        return jdbc.query(
                "SELECT client_id FROM audit.distinct_client_ids() ORDER BY client_id",
                (rs, rowNum) -> rs.getObject("client_id", UUID.class));
    }

}
