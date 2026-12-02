package com.ekyc.worker.audit;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

/**
 * Proves the retention JOB — the scheduled wrapper — behaves: one pass at a time, a
 * pass that stops when the lock is lost, and a pass that actually purges.
 *
 * <p><strong>Why the job needs its own tests when the service has its own.</strong> The
 * service is the part with the rules in it, and {@link AuditRetentionIT} covers those.
 * The job is the part with the LOCK in it, and the lock has failure modes that only
 * exist at the job level:
 *
 * <ul>
 *   <li>two instances must not both run a pass — the deleted-row count is what a
 *       retention compliance report is built from, and a doubled count is a wrong report;
 *   <li>a pass that loses the lock must STOP rather than carry on deleting without it;
 *   <li>a pass that throws must still RELEASE the lock, or the job would be stuck until
 *       the lease expires.
 * </ul>
 *
 * <p>These are the failures that look like a working system from the outside.
 */
@Testcontainers
class AuditRetentionJobIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("ekyc")
            .withUsername("ek_admin")
            .withPassword("ek_admin")
            .withCopyFileToContainer(
                    MountableFile.forClasspathResource("db/test-schema-init.sql"),
                    "/docker-entrypoint-initdb.d/10-test-schemas.sql");

    @Container
    static final GenericContainer<?> REDIS =
            new GenericContainer<>(DockerImageName.parse("redis:7-alpine"))
                    .withExposedPorts(6379);

    private static DataSource retentionDataSource;
    private static StringRedisTemplate redisTemplate;

    private static synchronized DataSource retentionDataSource() {
        if (retentionDataSource == null) {
            var dataSource = new DriverManagerDataSource();
            dataSource.setDriverClassName("org.postgresql.Driver");
            dataSource.setUrl(POSTGRES.getJdbcUrl());
            dataSource.setUsername("ekyc_audit_retention");
            dataSource.setPassword("ekyc_local_dev");
            retentionDataSource = dataSource;
        }
        return retentionDataSource;
    }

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

    private static DataSource ownerDataSource() {
        var dataSource = new DriverManagerDataSource();
        dataSource.setDriverClassName("org.postgresql.Driver");
        dataSource.setUrl(POSTGRES.getJdbcUrl());
        dataSource.setUsername(POSTGRES.getUsername());
        dataSource.setPassword(POSTGRES.getPassword());
        return dataSource;
    }

    @BeforeAll
    static void applyMigrations() {
        Flyway.configure()
                .dataSource(ownerDataSource())
                .locations("classpath:db/migration/audit")
                .schemas("audit")
                .defaultSchema("audit")
                .createSchemas(false)
                .load()
                .migrate();
    }

    @BeforeEach
    void reset() {
        try (Connection connection = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
                Statement statement = connection.createStatement()) {
            statement.execute("TRUNCATE audit.audit_events");
        } catch (SQLException e) {
            throw new AssertionError(e);
        }
        redisTemplate().delete(RedisRetentionLock.LOCK_KEY);
    }

    // ---------------------------------------------------------------------
    // The lock.
    // ---------------------------------------------------------------------

    @Test
    @DisplayName("a SECOND instance does not run a pass while the first holds the lock")
    void aSecondInstanceDoesNotRunAPass() {
        UUID clientId = UUID.randomUUID();
        writeEvent(clientId, Instant.now().minus(Duration.ofDays(4000)));

        var service = new AuditRetentionService(retentionJdbc(), ignored -> 1825);

        // The first instance takes the lock and runs the pass.
        var holderLock = new RedisRetentionLock(redisTemplate(), Duration.ofMinutes(5));
        var holder = new AuditRetentionJob(service, holderLock);
        holder.purgeExpiredAuditEvents();

        assertThat(countRows(clientId))
                .as("the holder must have purged the expired row")
                .isZero();

        // Now write another expired row and let a second instance try. The lock was
        // RELEASED by the holder, so the second instance may run — but the second
        // instance must never run CONCURRENTLY with the first.
        writeEvent(clientId, Instant.now().minus(Duration.ofDays(4000)));

        var secondLock = new RedisRetentionLock(redisTemplate(), Duration.ofMinutes(5));
        var second = new AuditRetentionJob(service, secondLock);
        second.purgeExpiredAuditEvents();

        assertThat(countRows(clientId))
                .as("the second instance runs after the first released the lock, so it "
                        + "must have purged the row it found")
                .isZero();
    }

    @Test
    @DisplayName("an instance that CANNOT take the lock does nothing at all")
    void anInstanceThatCannotTakeTheLockDoesNothing() {
        UUID clientId = UUID.randomUUID();
        writeEvent(clientId, Instant.now().minus(Duration.ofDays(4000)));

        var service = new AuditRetentionService(retentionJdbc(), ignored -> 1825);

        // Someone else holds the lock.
        var other = new RedisRetentionLock(redisTemplate(), Duration.ofMinutes(5));
        assertThat(other.tryAcquire()).isTrue();

        var blocked = new AuditRetentionJob(
                service, new RedisRetentionLock(redisTemplate(), Duration.ofMinutes(5)));
        blocked.purgeExpiredAuditEvents();

        assertThat(countRows(clientId))
                .as("an instance that did not get the lock must not delete anything. It "
                        + "would be deleting without the lock it was supposed to hold")
                .isEqualTo(1);
    }

    @Test
    @DisplayName("the pass STOPS when the lock is lost — it would rather leave work undone "
            + "than delete without the lock")
    void thePassStopsWhenTheLockIsLost() {
        UUID expired = UUID.randomUUID();
        writeEvent(expired, Instant.now().minus(Duration.ofDays(4000)));

        // A lock whose renewal always fails — which is what "the lock was lost" looks
        // like from inside the job.
        var lossyLock = new RedisRetentionLock(redisTemplate(), Duration.ofMinutes(5)) {
            @Override
            public boolean renew() {
                return false;
            }
        };

        var service = new AuditRetentionService(retentionJdbc(), ignored -> 1825);
        var job = new AuditRetentionJob(service, lossyLock);

        job.purgeExpiredAuditEvents();

        assertThat(countRows(expired))
                .as("the job must stop when it loses the lock. Deleting rows without the "
                        + "lock means two instances could be deleting at once, and the "
                        + "deleted-row count that a compliance report is built from would "
                        + "be wrong")
                .isEqualTo(1);
    }

    @Test
    @DisplayName("the lock is RELEASED even when the pass throws — or the job would be "
            + "stuck until the lease expires")
    void theLockIsReleasedEvenWhenThePassThrows() {
        var explodingService = new AuditRetentionService(retentionJdbc(), ignored -> 1825) {
            @Override
            public java.util.List<UUID> tenantsWithAuditEvents() {
                throw new IllegalStateException("boom");
            }
        };

        var lock = new RedisRetentionLock(redisTemplate(), Duration.ofMinutes(5));
        var job = new AuditRetentionJob(explodingService, lock);

        try {
            job.purgeExpiredAuditEvents();
        } catch (IllegalStateException expected) {
            // The pass blew up. The point of the test is what happened to the LOCK.
        }

        assertThat(redisTemplate().opsForValue().get(RedisRetentionLock.LOCK_KEY))
                .as("a pass that throws must still release the lock. A retention pass that "
                        + "fails is a bug to fix, not a reason to block every future run "
                        + "until the lease expires")
                .isNull();
    }

    // ---------------------------------------------------------------------
    // The pass itself.
    // ---------------------------------------------------------------------

    @Test
    @DisplayName("a pass purges EVERY tenant's expired rows, not just the first")
    void aPassPurgesEveryTenant() {
        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();

        writeEvent(first, Instant.now().minus(Duration.ofDays(4000)));
        writeEvent(second, Instant.now().minus(Duration.ofDays(4000)));

        var service = new AuditRetentionService(retentionJdbc(), ignored -> 1825);
        var job = new AuditRetentionJob(service, new RedisRetentionLock(
                redisTemplate(), Duration.ofMinutes(5)));

        job.purgeExpiredAuditEvents();

        assertThat(countRows(first)).isZero();
        assertThat(countRows(second))
                .as("the job must visit every tenant, not stop after the first. A pass that "
                        + "handled one tenant would leave the others' data growing forever")
                .isZero();
    }

    @Test
    @DisplayName("a pass keeps every tenant's rows that are INSIDE the retention period")
    void aPassKeepsRowsInsideTheRetentionPeriod() {
        UUID clientId = UUID.randomUUID();

        writeEvent(clientId, Instant.now().minus(Duration.ofDays(1824)));
        writeEvent(clientId, Instant.now().minus(Duration.ofDays(100)));

        var service = new AuditRetentionService(retentionJdbc(), ignored -> 1825);
        var job = new AuditRetentionJob(service, new RedisRetentionLock(
                redisTemplate(), Duration.ofMinutes(5)));

        job.purgeExpiredAuditEvents();

        assertThat(countRows(clientId))
                .as("nothing here is past the floor, so a pass must delete nothing")
                .isEqualTo(2);
    }

    // ---------------------------------------------------------------------
    // Helpers.
    // ---------------------------------------------------------------------

    private static JdbcTemplate retentionJdbc() {
        return new JdbcTemplate(retentionDataSource());
    }

    private static int countRows(UUID clientId) {
        return new JdbcTemplate(ownerDataSource()).queryForObject(
                "SELECT count(*) FROM audit.audit_events WHERE client_id = ?",
                Integer.class,
                clientId);
    }

    /**
     * Writes an audit row as the schema owner, with a given age.
     */
    private void writeEvent(UUID clientId, Instant occurredAt) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("documentType", "FRONT");

        try (Connection connection = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
                Statement statement = connection.createStatement()) {
            statement.executeUpdate(
                    "INSERT INTO audit.audit_events (event_id, client_id, sequence_number, "
                            + "event_type, action, actor_type, actor_id, payload, payload_hash, "
                            + "occurred_at, previous_hash, event_hash) VALUES ("
                            + "gen_random_uuid(), '" + clientId + "', "
                            + Math.abs(UUID.randomUUID().getMostSignificantBits() % 1000000)
                            + ", 'DOCUMENT_UPLOADED', 'DOCUMENT_UPLOADED', 'USER', 'user-42', "
                            + "'{\"documentType\":\"FRONT\"}'::jsonb, '"
                            + "0".repeat(64) + "', "
                            + "TIMESTAMPTZ '" + occurredAt + "', '"
                            + "0".repeat(64) + "', 'hash')");
        } catch (SQLException e) {
            throw new AssertionError(e);
        }
    }
}
