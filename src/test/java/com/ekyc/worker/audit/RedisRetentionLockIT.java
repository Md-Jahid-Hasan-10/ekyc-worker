package com.ekyc.worker.audit;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

/**
 * Proves the retention lock keeps one pass running at a time — and that it does not
 * become the reason a pass never finishes.
 *
 * <p><strong>The lock is the part of the retention job most likely to be wrong
 * silently.</strong> If it always succeeds, every worker instance runs the pass and
 * the "how many rows did we delete" number is double-counted. If it never succeeds, the
 * job never runs and nothing is ever purged. Both look like a working system from the
 * outside: the audit table keeps growing, and nobody is told why.
 *
 * <p><strong>Why the lease is renewed.</strong> A Redis lock has to expire, or a
 * crashed worker would hold it forever. But a fixed lease that the job outlives is the
 * other failure: the lock expires mid-pass, a second instance takes it, and both
 * delete. So the lease is renewed, and the renewal is conditional on still owning the
 * lock — a renewal that succeeded for a lock someone else now holds would be the
 * worst possible outcome.
 */
@Testcontainers
class RedisRetentionLockIT {

    @Container
    static final GenericContainer<?> REDIS =
            new GenericContainer<>(DockerImageName.parse("redis:7-alpine"))
                    .withExposedPorts(6379);

    private static StringRedisTemplate redisTemplate;

    private static synchronized StringRedisTemplate redisTemplate() {
        if (redisTemplate == null) {
            var factory = new LettuceConnectionFactory(
                    new RedisStandaloneConfiguration(REDIS.getHost(), REDIS.getMappedPort(6379)));
            factory.afterPropertiesSet();
            redisTemplate = new StringRedisTemplate(factory);
            redisTemplate.afterPropertiesSet();
        }
        return redisTemplate;
    }

    @BeforeEach
    void clearTheLock() {
        redisTemplate().delete(RedisRetentionLock.LOCK_KEY);
    }

    /**
     * Sleeps, and fails the test if the wait is interrupted.
     *
     * <p>These tests are about TIME — a lease that is renewed, and a lease that is not.
     * That cannot be asserted without waiting for real time to pass. The waits are kept
     * short (seconds) and are the only slow part of the suite.
     */
    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("interrupted while waiting for the lease to expire", e);
        }
    }

    @Test
    @DisplayName("the FIRST instance takes the lock and a second one does not")
    void onlyOneInstanceHoldsTheLock() {
        var first = new RedisRetentionLock(redisTemplate(), Duration.ofMinutes(5));
        var second = new RedisRetentionLock(redisTemplate(), Duration.ofMinutes(5));

        assertThat(first.tryAcquire())
                .as("the first instance must take the lock")
                .isTrue();
        assertThat(second.tryAcquire())
                .as("a second instance must NOT be able to take a held lock. If it could, "
                        + "every worker would run the retention pass and the deleted-row "
                        + "count would be double-counted")
                .isFalse();
    }

    @Test
    @DisplayName("the lock is released, and then another instance can take it")
    void theLockIsReleased() {
        var first = new RedisRetentionLock(redisTemplate(), Duration.ofMinutes(5));
        var second = new RedisRetentionLock(redisTemplate(), Duration.ofMinutes(5));

        assertThat(first.tryAcquire()).isTrue();
        assertThat(second.tryAcquire()).isFalse();

        first.release();

        assertThat(second.tryAcquire())
                .as("after the holder releases the lock, another instance must be able to "
                        + "take it. A lock that is never released would stop the job after "
                        + "its first run")
                .isTrue();
    }

    @Test
    @DisplayName("releasing a lock this instance does NOT hold does not free another "
            + "instance's lock")
    void releasingALockYouDoNotHoldDoesNotStealIt() {
        var holder = new RedisRetentionLock(redisTemplate(), Duration.ofMinutes(5));
        var other = new RedisRetentionLock(redisTemplate(), Duration.ofMinutes(5));

        assertThat(holder.tryAcquire()).isTrue();

        // `other` never acquired the lock. It must not be able to delete the holder's.
        other.release();

        assertThat(new RedisRetentionLock(redisTemplate(), Duration.ofMinutes(5)).tryAcquire())
                .as("an instance that does not hold the lock must not be able to release it. "
                        + "A blind delete would free another instance's lock and let both "
                        + "run at once")
                .isFalse();
    }

    @Test
    @DisplayName("the lease is renewed, and the lock survives past its original expiry")
    void theLeaseIsRenewed() {
        var holder = new RedisRetentionLock(redisTemplate(), Duration.ofSeconds(2));
        var other = new RedisRetentionLock(redisTemplate(), Duration.ofSeconds(2));

        assertThat(holder.tryAcquire()).isTrue();

        // Let a good part of the ORIGINAL lease elapse. The lock is now on its way to
        // expiring — and the renewal below is what keeps it alive.
        sleep(1500);

        assertThat(holder.renew())
                .as("the holder must be able to renew its own lock")
                .isTrue();

        // Now wait past the ORIGINAL expiry (2s from the acquire, so 1s from here is
        // past it). The renewal reset the TTL to a full lease at the moment of the
        // renewal, so the lock is still held. Without the renewal it would be gone.
        sleep(1000);

        assertThat(other.tryAcquire())
                .as("the renewed lease must keep the lock held past the original expiry. A "
                        + "lock that expires mid-pass would let a second instance start "
                        + "while the first is still deleting")
                .isFalse();
    }

    @Test
    @DisplayName("WITHOUT a renewal the lock DOES expire — so the renewal test above is "
            + "not passing for the wrong reason")
    void withoutARenewalTheLockExpires() {
        var holder = new RedisRetentionLock(redisTemplate(), Duration.ofSeconds(2));
        var other = new RedisRetentionLock(redisTemplate(), Duration.ofSeconds(2));

        assertThat(holder.tryAcquire()).isTrue();

        // Wait past the lease. Nothing renews it, so it must be gone. This is the
        // control for `theLeaseIsRenewed`: if the lock did NOT expire here, that test
        // would pass even with the renewal broken, and would be proving nothing.
        sleep(2500);

        assertThat(other.tryAcquire())
                .as("an unrenewed lease must expire, so a crashed worker does not hold the "
                        + "lock forever. This is the control case for the renewal test — "
                        + "if it failed, that test would pass for the wrong reason")
                .isTrue();
    }

    @Test
    @DisplayName("a renewal on a lock this instance does NOT hold fails, rather than "
            + "silently taking it over")
    void renewingALockYouDoNotHoldFails() {
        var holder = new RedisRetentionLock(redisTemplate(), Duration.ofMinutes(5));
        var other = new RedisRetentionLock(redisTemplate(), Duration.ofMinutes(5));

        assertThat(holder.tryAcquire()).isTrue();

        assertThat(other.renew())
                .as("an instance that does not hold the lock must NOT be able to renew it. "
                        + "It would then believe it holds the lock while another instance "
                        + "also holds it")
                .isFalse();
    }
}
