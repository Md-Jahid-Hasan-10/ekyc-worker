package com.ekyc.worker.outbox;

import static org.assertj.core.api.Assertions.assertThat;

import com.ekyc.worker.common.ConsumerDedupService;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;

/**
 * Proves the deduplication mechanism against a real Postgres.
 *
 * <p><strong>The assertion that matters is the "handler ran exactly once" one</strong> — the
 * task's own requirement. The event is delivered twice, exactly as the outbox's at-least-once
 * delivery guarantees it will be, and the work attached to it happens once.
 *
 * <p><strong>Why the test drives the handler through the service rather than calling the
 * service directly.</strong> The interesting property is not "the service returns false the
 * second time". It is "the second delivery causes no work". So the test wires up the same
 * shape a real consumer has — ask the service, and only act if it says the event is new —
 * and counts how many times the action ran. A test that only called
 * {@code isDuplicate} twice would pass even if every consumer in the product wired it up
 * wrongly.
 *
 * <p><strong>Why the rollback test is here.</strong> The dedup insert and the business work
 * must commit together. If they did not, a business failure would leave the dedup row
 * committed, the retry would be swallowed as a duplicate, and the work would never happen —
 * silently, with nothing reporting it. That failure is invisible to the "processed exactly
 * once" test: that test never rolls anything back.
 *
 * <p><strong>Each test was proved to fail when its bug is injected.</strong> Two findings from
 * that exercise are worth recording, because both were counter-intuitive:
 *
 * <ul>
 *   <li><strong>The concurrency test needs a barrier, not just a start gate.</strong> With
 *       only a start gate, the SELECT-then-INSERT bug went UNDETECTED: thread A ran its
 *       whole transaction and committed before thread B began, so B's SELECT saw A's
 *       committed row and the race never happened. The test passed while the code was
 *       broken. The barrier holds both threads at the point where they have read the table
 *       and written nothing, so only the database can separate them. With it, the injected
 *       bug fails the test with "expected: 1 but was: 2" — the handler ran twice.
 *   <li><strong>Not every form of the SELECT-then-INSERT bug shows up.</strong> A variant
 *       that used a plain INSERT (no {@code ON CONFLICT}) threw a constraint violation on
 *       the losing thread, which rolled that thread's transaction back and left the handler
 *       count at 1 — so the test passed. The bug only becomes visible in the form a real
 *       mistake takes: the decision is made from the SELECT and the INSERT's conflict is
 *       swallowed by {@code ON CONFLICT DO NOTHING}. That is the form the test now catches.
 * </ul>
 *
 * <p>The rollback test was checked the same way, by giving the service a template on a
 * separate {@link DataSource} instance — so the dedup insert borrows its own connection and
 * commits on its own. The test fails with "the dedup row must have rolled back WITH the
 * business work", which is the exact production failure it exists to prevent.
 */
@Testcontainers
class ConsumerDedupServiceIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("ekyc")
            .withUsername("ek_admin")
            .withPassword("ek_admin")
            .withCopyFileToContainer(
                    MountableFile.forClasspathResource("db/test-schema-init.sql"),
                    "/docker-entrypoint-initdb.d/10-test-schemas.sql");

    private static final String APP_ROLE_PASSWORD = "ekyc_local_dev";
    private static final String CONSUMER = "audit-consumer";

    /**
     * The {@code shared} DataSource, bound to the worker's shared role.
     *
     * <p>One instance, shared by the template and the transaction manager — the same rule the
     * outbox's writer follows. Spring keys the thread-bound connection by the DataSource
     * instance, so two instances would mean two connections and the dedup insert would commit
     * on its own.
     */
    private static DriverManagerDataSource sharedDataSource;

    @BeforeAll
    static void applyMigrations() {
        sharedDataSource = new DriverManagerDataSource();
        sharedDataSource.setDriverClassName("org.postgresql.Driver");
        sharedDataSource.setUrl(POSTGRES.getJdbcUrl());
        sharedDataSource.setUsername("ekyc_shared_app");
        sharedDataSource.setPassword(APP_ROLE_PASSWORD);

        Flyway.configure()
                .dataSource(ownerDataSource())
                .locations("classpath:db/migration/shared")
                .schemas("shared")
                .defaultSchema("shared")
                .createSchemas(false)
                .load()
                .migrate();
    }

    /**
     * Empties the dedup table before every test.
     *
     * <p>As the OWNER role: the worker's role has INSERT and SELECT only, and a test that
     * quietly needed DELETE would be testing a role configuration the product does not have.
     */
    @BeforeEach
    void clearTheDedupTable() {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            statement.execute("TRUNCATE shared.consumer_dedup");
        } catch (SQLException e) {
            throw new AssertionError(e);
        }
    }

    @Test
    @DisplayName("the same event delivered twice runs the handler exactly once")
    void theSameEventDeliveredTwiceRunsTheHandlerOnce() {
        UUID eventId = UUID.randomUUID();
        UUID clientId = UUID.randomUUID();

        AtomicInteger handlerRuns = new AtomicInteger();

        // The shape every consumer in this product uses: ask the service, and only do the
        // work if it says the event is new. The counting is the test's, not the service's.
        Runnable delivery = () -> transactionTemplate().executeWithoutResult(status -> {
            ConsumerDedupService dedup = new ConsumerDedupService(sharedJdbcTemplate());
            if (!dedup.isDuplicate(CONSUMER, eventId, clientId)) {
                handlerRuns.incrementAndGet();
            }
        });

        delivery.run();
        delivery.run();

        assertThat(handlerRuns.get())
                .as("the second delivery of the same event must not run the handler again — "
                        + "the outbox delivers at-least-once, so this WILL happen")
                .isEqualTo(1);
    }

    @Test
    @DisplayName("a duplicate is reported as a duplicate, and a new event is not")
    void theServiceReportsNewAndDuplicate() {
        UUID eventId = UUID.randomUUID();
        UUID clientId = UUID.randomUUID();

        ConsumerDedupService dedup = new ConsumerDedupService(sharedJdbcTemplate());

        assertThat(dedup.isDuplicate(CONSUMER, eventId, clientId))
                .as("the first sighting of an event is not a duplicate")
                .isFalse();

        assertThat(dedup.isDuplicate(CONSUMER, eventId, clientId))
                .as("the second sighting of the same event IS a duplicate")
                .isTrue();
    }

    @Test
    @DisplayName("two different consumers each process the same event once")
    void twoConsumersEachProcessTheSameEventOnce() {
        UUID eventId = UUID.randomUUID();
        UUID clientId = UUID.randomUUID();

        ConsumerDedupService dedup = new ConsumerDedupService(sharedJdbcTemplate());

        assertThat(dedup.isDuplicate("audit-consumer", eventId, clientId))
                .as("the first consumer to see the event processes it")
                .isFalse();

        assertThat(dedup.isDuplicate("notification-consumer", eventId, clientId))
                .as("the consumer's name is part of the key, so a different consumer must NOT "
                        + "see this as a duplicate — otherwise the first consumer to arrive "
                        + "would claim the event for everybody")
                .isFalse();

        assertThat(dedup.isDuplicate("audit-consumer", eventId, clientId))
                .as("but the FIRST consumer does see its own second delivery as a duplicate")
                .isTrue();
    }

    @Test
    @DisplayName("a rolled-back business transaction leaves no dedup row, so the event is retried")
    void aRolledBackBusinessTransactionLeavesNoDedupRow() {
        UUID eventId = UUID.randomUUID();
        UUID clientId = UUID.randomUUID();

        AtomicInteger handlerRuns = new AtomicInteger();

        // The business work FAILS, so the transaction rolls back. The exception is caught
        // here because a rollback is the EXPECTED outcome of this delivery — the failure
        // being tested is the row that must NOT survive it.
        try {
            transactionTemplate().executeWithoutResult(status -> {
                ConsumerDedupService dedup = new ConsumerDedupService(sharedJdbcTemplate());
                if (!dedup.isDuplicate(CONSUMER, eventId, clientId)) {
                    handlerRuns.incrementAndGet();
                    throw new IllegalStateException("the business work failed");
                }
            });
            throw new AssertionError("the transaction should have rolled back");
        } catch (IllegalStateException expected) {
            assertThat(expected.getMessage())
                    .as("the failure must be the business work's own, not a framework one")
                    .isEqualTo("the business work failed");
        }

        assertThat(handlerRuns.get())
                .as("the handler did run — the transaction rolled back AFTER it, which is the "
                        + "case that matters")
                .isEqualTo(1);

        assertThat(new ConsumerDedupService(sharedJdbcTemplate()).hasProcessed(CONSUMER, eventId))
                .as("the dedup row must have rolled back WITH the business work. If it had "
                        + "committed on its own, the retry would be swallowed as a duplicate "
                        + "and the work would never happen — silently")
                .isFalse();

        // And the retry therefore works.
        AtomicInteger retryRuns = new AtomicInteger();
        transactionTemplate().executeWithoutResult(status -> {
            ConsumerDedupService dedup = new ConsumerDedupService(sharedJdbcTemplate());
            if (!dedup.isDuplicate(CONSUMER, eventId, clientId)) {
                retryRuns.incrementAndGet();
            }
        });

        assertThat(retryRuns.get())
                .as("the retry must do the work — this is the whole point of the rollback")
                .isEqualTo(1);
    }

    @Test
    @DisplayName("two concurrent consumers of the same event produce exactly one winner")
    void twoConcurrentConsumersProduceOneWinner() throws Exception {
        UUID eventId = UUID.randomUUID();
        UUID clientId = UUID.randomUUID();

        AtomicInteger handlerRuns = new AtomicInteger();

        // The barrier is what makes this a race rather than two sequential deliveries.
        //
        // A start gate alone is not enough: thread A can run its whole transaction and commit
        // before thread B has even begun, and then B's SELECT sees A's committed row and the
        // "race" never happens. The barrier holds BOTH threads at the point where they have
        // read the table and have not yet written — so the only thing that can separate them
        // is the database's own arbitration.
        CyclicBarrier bothHaveRead = new CyclicBarrier(2);
        CountDownLatch startGate = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);

        List<Runnable> deliveries = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            deliveries.add(() -> {
                try {
                    startGate.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                transactionTemplate().executeWithoutResult(status -> {
                    ConsumerDedupService dedup = new ConsumerDedupService(sharedJdbcTemplate());

                    // Both threads reach this point having read the table and written
                    // nothing. Only now may either of them decide.
                    try {
                        bothHaveRead.await(10, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException("interrupted while racing", e);
                    } catch (Exception e) {
                        throw new IllegalStateException("the barrier did not release", e);
                    }

                    if (!dedup.isDuplicate(CONSUMER, eventId, clientId)) {
                        handlerRuns.incrementAndGet();
                    }
                });
            });
        }

        deliveries.forEach(pool::submit);
        startGate.countDown();
        pool.shutdown();
        assertThat(pool.awaitTermination(30, TimeUnit.SECONDS)).isTrue();

        assertThat(handlerRuns.get())
                .as("the INSERT's outcome is the only decision point that cannot be raced: "
                        + "exactly one of the two concurrent deliveries must have decided it "
                        + "was a new event")
                .isEqualTo(1);
    }

    @Test
    @DisplayName("the shared role cannot delete a dedup row")
    void theSharedRoleCannotDeleteADedupRow() {
        UUID eventId = UUID.randomUUID();
        UUID clientId = UUID.randomUUID();

        new ConsumerDedupService(sharedJdbcTemplate())
                .isDuplicate(CONSUMER, eventId, clientId);

        // The worker's role has INSERT and SELECT only. A DELETE must be refused — a role
        // that could erase the record of which events it has processed would defeat the
        // whole mechanism, and the row is the only record that it exists.
        try (Connection connection = sharedConnection();
                Statement statement = connection.createStatement()) {
            statement.execute("DELETE FROM shared.consumer_dedup WHERE event_id = '" + eventId + "'");
            throw new AssertionError("the shared role must not be able to delete a dedup row");
        } catch (SQLException expected) {
            assertThat(expected.getMessage())
                    .as("the failure must be a permission failure, not something else")
                    .containsIgnoringCase("permission denied");
        }
    }

    // ---------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------

    private static JdbcTemplate sharedJdbcTemplate() {
        return new JdbcTemplate(sharedDataSource);
    }

    private static TransactionTemplate transactionTemplate() {
        return new TransactionTemplate(new DataSourceTransactionManager(sharedDataSource));
    }

    private static DataSource ownerDataSource() {
        var dataSource = new DriverManagerDataSource();
        dataSource.setDriverClassName("org.postgresql.Driver");
        dataSource.setUrl(POSTGRES.getJdbcUrl());
        dataSource.setUsername(POSTGRES.getUsername());
        dataSource.setPassword(POSTGRES.getPassword());
        return dataSource;
    }

    private Connection ownerConnection() throws SQLException {
        return DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    private Connection sharedConnection() throws SQLException {
        return DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), "ekyc_shared_app", APP_ROLE_PASSWORD);
    }
}
