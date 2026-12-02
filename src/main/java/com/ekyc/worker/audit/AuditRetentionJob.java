package com.ekyc.worker.audit;

import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * The scheduled job that enforces audit retention.
 *
 * <p><strong>What one run does.</strong> Find the tenants that have audit rows, and for
 * each one, delete the rows that are past that tenant's retention period.
 *
 * <p><strong>Why it is a thin layer.</strong> The substance is in
 * {@link AuditRetentionService} — the floor, the batching, the delete. This class is the
 * schedule, the lock, and the logging. That split is the same one
 * {@link com.ekyc.worker.common.OutboxPublishJob} uses, and it is deliberate: the
 * scheduling and the locking are the parts that are hard to test, so they are kept
 * thin enough to test by calling the service directly, and the part with the rules in
 * it is a plain object with no Spring in it.
 *
 * <p><strong>Why the lock is taken around the whole pass and not per tenant.</strong> A
 * per-tenant lock would let two instances work on different tenants at the same time,
 * which is faster. But the job's output is a per-run count, and a run that was done by
 * two instances at once has no single owner — so the run is claimed as a whole.
 *
 * <p><strong>Why the lock is renewed.</strong> The lease is finite so a crashed worker
 * cannot hold it forever. But a job that outlives its lease would keep running without
 * the lock, and a second instance would start. So the lease is renewed as the job goes,
 * and if the renewal fails the job stops — it would rather leave work undone than
 * delete rows without the lock it was supposed to hold.
 */
public class AuditRetentionJob {

    private static final Logger log = LoggerFactory.getLogger(AuditRetentionJob.class);

    private final AuditRetentionService service;
    private final RedisRetentionLock lock;

    public AuditRetentionJob(AuditRetentionService service, RedisRetentionLock lock) {
        this.service = service;
        this.lock = lock;
    }

    /**
     * Runs one retention pass.
     *
     * <p>The interval is one hour. Retention is a coarse-grained obligation measured in
     * years; running it every hour costs almost nothing and means a tenant's expired
     * events are removed well within the day rather than lingering for a week.
     *
     * <p>The schedule is a {@code fixedDelay}, not a {@code fixedRate}: the next run
     * starts an hour after the previous one FINISHED, so a run that takes longer than
     * its interval cannot overlap itself.
     */
    @Scheduled(fixedDelayString = "${ekyc.audit.retention-interval-ms:3600000}")
    public void purgeExpiredAuditEvents() {
        if (!lock.tryAcquire()) {
            return;
        }

        try {
            runUnderLock();
        } finally {
            // The lock is released even if the pass failed. A retention pass that
            // throws is a bug to fix, not a reason to block every future run until
            // the lease expires.
            lock.release();
        }
    }

    /**
     * The pass, under the lock.
     *
     * <p>Package-private and separate from the scheduled method so a test can run the
     * pass without taking the lock — the lock's behaviour is tested against Redis
     * separately.
     */
    void runUnderLock() {
        List<UUID> tenants = service.tenantsWithAuditEvents();

        if (tenants.isEmpty()) {
            log.debug("audit retention: no tenants have audit rows; nothing to purge");
            return;
        }

        int totalDeleted = 0;

        for (UUID clientId : tenants) {
            // Renew BEFORE each tenant. The lock covers the whole pass, so the lease
            // has to keep covering it; renewing per tenant is the natural cadence,
            // because a tenant's purge is the unit of work.
            if (!lock.renew()) {
                log.warn("audit retention: stopping the pass — the lock was lost, and "
                        + "another instance may be running");
                return;
            }

            int deleted = service.purgeExpiredEvents(clientId);
            totalDeleted += deleted;

            if (deleted > 0) {
                log.info("audit retention: deleted {} expired audit row(s) for client {}",
                        deleted, clientId);
            }
        }

        log.info("audit retention: pass complete — {} tenant(s), {} row(s) deleted",
                tenants.size(), totalDeleted);
    }
}
