package com.ekyc.worker.audit;

import com.ekyc.worker.observability.WorkerMetrics;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * The scheduled job that verifies the audit hash chain.
 *
 * <p><strong>What one run does.</strong> Walk every tenant's audit chain and prove it is
 * intact, and record the answer in the gauge the alerting rules read.
 *
 * <p><strong>Why this job exists at all.</strong> The platform's audit trail is
 * <em>tamper-evident</em>, and tamper-evidence is a property of the trail only for as
 * long as somebody CHECKS it. The chain's hashes can be recomputed and compared; the
 * question is whether anyone ever does. Before this job, nobody did: the verification
 * code existed and had no caller, and the gauge it fed started at "verified" — so the
 * alert that was written to fire on a broken chain could never fire, and a broken chain
 * would have looked exactly like a healthy one.
 *
 * <p><strong>WHY THE GAUGE IS SET HERE AND NOT IN THE SERVICE.</strong> The gauge is a
 * platform-wide value — one number answering "is ANY tenant's chain broken" — and the
 * pass is the thing that knows the answer for all tenants at once. Setting it per tenant
 * would mean the last tenant verified decided the platform's answer, and a chain broken
 * for tenant A would be masked by a chain verified for tenant B.
 *
 * <p><strong>WHY THE GAUGE IS SET TO 0 WHEN THE PASS COULD NOT RUN.</strong> "Not
 * verified" and "verified" are different states, and the gauge has to distinguish them.
 * A gauge that reads 1 when the pass errored out would report a compliance control as
 * passing when it did not run — and the most likely way for it to error out (a
 * misconfigured role, a database problem) is a way that affects EVERY tenant at once, so
 * the false pass would be total rather than partial.
 *
 * <p><strong>WHY THE LOCK IS TAKEN AROUND THE WHOLE PASS.</strong> The same reason the
 * retention job takes one: the pass's output is a single per-run verdict, and a verdict
 * produced by two instances at once has no single owner.
 *
 * <p><strong>WHY THE INTERVAL IS FIVE MINUTES.</strong> The chain is the platform's
 * record of what it did, and the question "is it intact" is worth asking often — but a
 * pass reads every row of every tenant's chain, so the cost is real. Five minutes is
 * the compromise: a broken chain is on the dashboard within minutes of appearing, and
 * the read is bounded by the size of the trail rather than by the interval.
 *
 * <p><strong>WHY A {@code fixedDelay} AND NOT A {@code fixedRate}.</strong> The next run
 * starts five minutes after the previous one FINISHED, so a pass that takes longer than
 * its interval cannot overlap itself.
 */
public class AuditChainVerificationJob {

    private static final Logger log = LoggerFactory.getLogger(AuditChainVerificationJob.class);

    private final AuditChainVerificationService service;
    private final RedisRetentionLock lock;
    private final WorkerMetrics metrics;

    /**
     * Creates the job.
     *
     * @param service the verification service
     * @param lock    the lock that keeps one pass running at a time
     * @param metrics the platform's meters; may be null in tests
     */
    public AuditChainVerificationJob(
            AuditChainVerificationService service, RedisRetentionLock lock, WorkerMetrics metrics) {
        this.service = service;
        this.lock = lock;
        this.metrics = metrics;
    }

    /**
     * Runs one verification pass.
     */
    @Scheduled(fixedDelayString = "${ekyc.audit.verification-interval-ms:300000}")
    public void verifyAuditChains() {
        if (!lock.tryAcquire()) {
            return;
        }

        try {
            runUnderLock();
        } finally {
            // The lock is released even if the pass failed. A verification pass that
            // throws is a bug to fix, not a reason to block every future run until the
            // lease expires.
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
        AuditChainVerificationService.PassResult result;

        try {
            result = service.verifyAllChains();
        } catch (RuntimeException e) {
            // The pass could not run at all. The gauge must read 0 — "not verified" —
            // because the alternative is a compliance control that reports success
            // without having run.
            log.error("audit chain verification: the pass could not run", e);
            recordVerified(false);
            return;
        }

        recordVerified(result.allVerified());

        if (result.allVerified()) {
            log.info("audit chain verification: pass complete — {} tenant(s), all chains verified",
                    result.tenants());
        } else {
            // The failure is already logged per tenant, with the tenant and the reason.
            // This line is the summary: how many, and how many did not.
            log.error("audit chain verification: pass complete — {} tenant(s), "
                            + "{} verified, {} BROKEN, {} could not be verified",
                    result.tenants(), result.verified(), result.broken(), result.errored());
        }
    }

    /**
     * Records the pass's verdict in the gauge.
     *
     * <p>A missing metrics object changes nothing — the same rule the rest of the
     * worker follows. A missing meter must never stop a verification from running.
     */
    private void recordVerified(boolean verified) {
        if (metrics != null) {
            metrics.setAuditChainVerified(verified);
        }
    }
}
