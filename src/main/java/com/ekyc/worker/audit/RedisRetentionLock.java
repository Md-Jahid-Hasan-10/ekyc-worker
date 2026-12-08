package com.ekyc.worker.audit;

import java.time.Duration;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * A Redis lock that keeps exactly one worker's retention job running at a time.
 *
 * <p><strong>Why the job needs a lock at all.</strong> The retention job runs on every
 * worker instance, on a timer. Retention DELETES rows. Two instances running it at once
 * would both select the same expired rows and both try to delete them — the second
 * delete would simply affect fewer rows, so nothing would be corrupted. But the job
 * logs how many rows it deleted, and that number is what a retention compliance report
 * is built from. Two instances deleting the same rows would each report a number, and
 * the sum would double-count. So one instance at a time.
 *
 * <p><strong>Why Redis and not a Postgres advisory lock.</strong> MASTER.md 5.10 says
 * Redis. The worker's own {@link AuditService} uses a Postgres advisory lock for a
 * different job, and there is a real argument for that choice there — the advisory lock
 * is taken in the same transaction as the write, so it cannot be lost independently of
 * the work. Here the lock has to span MANY transactions and a whole pass over the
 * tenants, so it has to be held outside any single transaction. That is exactly the
 * shape a Redis lock is good at, and it is why the two jobs use different mechanisms
 * rather than the plan being inconsistent.
 *
 * <p><strong>The lease, and why a fixed one is not enough.</strong> A Redis lock has to
 * expire, or a crashed worker would hold it forever. But if the lease is fixed and the
 * job outlives it, the lock expires while the job is still running — and a second
 * instance starts while the first is still deleting. That is the failure a fixed lease
 * invites, and it is the one that actually breaks the "one at a time" guarantee.
 *
 * <p>So the lock here is a lease that is <strong>renewed</strong> as the job proceeds,
 * and the renewal is done with a compare-and-set against the lock's own token. If the
 * renewal fails, the lock was lost — the job stops rather than continuing without it.
 *
 * <p><strong>Why the token matters.</strong> The lock is released with a
 * compare-and-delete against the token. If the lease expired and another instance took
 * the lock, a blind delete would remove <em>the other instance's</em> lock, and both
 * would run. The token makes the release safe: it only deletes a lock it still owns.
 */
public class RedisRetentionLock {

    private static final Logger log = LoggerFactory.getLogger(RedisRetentionLock.class);

    /**
     * The lock's key.
     *
     * <p>One lock for the whole retention pass, not one per tenant: the pass visits
     * every tenant, and the point is that only one pass runs at a time.
     */
    public static final String LOCK_KEY = "ekyc:lock:audit-retention";

    /**
     * The lock's key for the AUDIT CHAIN VERIFICATION job.
     *
     * <p>A DIFFERENT key from {@link #LOCK_KEY}, and it has to be: the two jobs guard
     * different things, and a shared key would mean one job's pass blocks the other's.
     * That is not a performance question — it is a correctness one. If the retention
     * pass held the key, the verification pass would skip, and the compliance control
     * would silently stop running for as long as the retention pass took.
     */
    public static final String VERIFICATION_LOCK_KEY = "ekyc:lock:audit-chain-verification";

    private final StringRedisTemplate redis;
    private final Duration lease;
    private final String key;
    private final String token = UUID.randomUUID().toString();

    /**
     * Creates the lock on the RETENTION key.
     *
     * @param redis the Redis template
     * @param lease how long the lock is held before it expires
     */
    public RedisRetentionLock(StringRedisTemplate redis, Duration lease) {
        this(redis, lease, LOCK_KEY);
    }

    /**
     * Creates the lock on a given key.
     *
     * @param redis the Redis template
     * @param lease how long the lock is held before it expires
     * @param key   the Redis key the lock is taken on
     */
    public RedisRetentionLock(StringRedisTemplate redis, Duration lease, String key) {
        this.redis = redis;
        this.lease = lease;
        this.key = key;
    }

    /**
     * Tries to take the lock.
     *
     * @return true if the lock was taken, false if another instance holds it
     */
    public boolean tryAcquire() {
        Boolean acquired = redis.opsForValue().setIfAbsent(key, token, lease);
        if (Boolean.TRUE.equals(acquired)) {
            log.debug("audit retention: acquired the lock on {}", key);
            return true;
        }
        log.info("audit retention: another instance holds the lock on {}; skipping this run", key);
        return false;
    }

    /**
     * Renews the lease.
     *
     * <p><strong>Renewal fails if the lock was lost</strong> — either because the lease
     * expired and someone else took it, or because Redis is unreachable. Both mean the
     * same thing to the caller: this instance may no longer assume it holds the lock.
     *
     * @return true if the lock is still held by this instance
     */
    public boolean renew() {
        // A compare-and-set on the value: SET key token XX KEEPTTL-style semantics
        // expressed as a Lua script, because SETNX alone cannot renew conditionally.
        //
        // The script:
        //   1. read the current value
        //   2. if it is not our token, return 0 (we lost it)
        //   3. otherwise, set it to our token again with a fresh lease, and return 1
        //
        // It must be one script, not two commands: between the read and the write
        // another client could take the lock, and this instance would then extend a
        // lock it no longer owns.
        Long renewed = redis.execute(
                RENEW_SCRIPT,
                java.util.List.of(key),
                token,
                String.valueOf(lease.toMillis()));

        if (Long.valueOf(1L).equals(renewed)) {
            return true;
        }

        log.warn("audit retention: the lock on {} could not be renewed — it was lost or "
                + "Redis is unreachable. The job will stop rather than run without the lock.", key);
        return false;
    }

    /**
     * Releases the lock, if this instance still holds it.
     *
     * <p>A compare-and-delete against the token, for the same reason the renewal is
     * conditional: a blind delete would remove another instance's lock.
     */
    public void release() {
        redis.execute(RELEASE_SCRIPT, java.util.List.of(key), token);
        log.debug("audit retention: released the lock on {}", key);
    }

    /**
     * Renews the lock if it is still held by this instance.
     *
     * <pre>
     *   if redis.call('GET', KEYS[1]) == ARGV[1] then
     *     redis.call('SET', KEYS[1], ARGV[1], 'PX', ARGV[2])
     *     return 1
     *   end
     *   return 0
     */
    private static final org.springframework.data.redis.core.script.RedisScript<Long> RENEW_SCRIPT =
            new org.springframework.data.redis.core.script.DefaultRedisScript<>(
                    "if redis.call('GET', KEYS[1]) == ARGV[1] then "
                            + "redis.call('SET', KEYS[1], ARGV[1], 'PX', ARGV[2]) "
                            + "return 1 "
                            + "end "
                            + "return 0",
                    Long.class);

    /**
     * Deletes the lock only if it is still held by this instance.
     *
     * <pre>
     *   if redis.call('GET', KEYS[1]) == ARGV[1] then
     *     redis.call('DEL', KEYS[1])
     *     return 1
     *   end
     *   return 0
     */
    private static final org.springframework.data.redis.core.script.RedisScript<Long> RELEASE_SCRIPT =
            new org.springframework.data.redis.core.script.DefaultRedisScript<>(
                    "if redis.call('GET', KEYS[1]) == ARGV[1] then "
                            + "redis.call('DEL', KEYS[1]) "
                            + "return 1 "
                            + "end "
                            + "return 0",
                    Long.class);
}
