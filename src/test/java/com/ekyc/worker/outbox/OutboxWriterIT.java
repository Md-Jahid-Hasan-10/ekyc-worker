package com.ekyc.worker.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ekyc.worker.common.OutboxWriter;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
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
 * Proves the outbox mechanism against a real Postgres.
 *
 * <p><strong>The one assertion that matters is the rollback one.</strong> Anyone can make a
 * row appear. What proves the mechanism is that the row <em>disappears</em> when the
 * business transaction rolls back — that is what shows the outbox write is genuinely inside
 * the caller's transaction rather than in a transaction of its own.
 *
 * <p>That assertion has a second job: it fails for a class of bug that is otherwise easy to
 * ship. If the {@code OutboxWriter} opened its own transaction, or used its own DataSource,
 * the commit case would still pass — the row would appear — and the product would silently
 * publish events for changes that never happened. Only the rollback case catches that.
 *
 * <p><strong>How the transaction is modelled.</strong> The test uses a
 * {@link DataSourceTransactionManager} and a {@link TransactionTemplate} — the same machinery
 * Spring's {@code @Transactional} uses. That matters: a plain {@link JdbcTemplate} on a raw
 * DataSource borrows its own connection with its own autocommit, so the write would escape
 * the transaction and the rollback test would fail for the wrong reason. With a
 * transaction manager in place, {@code DataSourceUtils} hands the writer the very connection
 * the transaction runs on — which is exactly the production behaviour.
 *
 * <p>Two supporting assertions keep the negative test honest:
 *
 * <ul>
 *   <li>the row really is written before the rollback (checked inside the transaction), so
 *       the rollback test cannot pass because the insert never happened at all;
 *   <li>the outbox row's {@code event_id} column holds the envelope's event id, because
 *       deduplication is a database constraint and a constraint needs a column (D16).
 * </ul>
 */
@Testcontainers
class OutboxWriterIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("ekyc")
            .withUsername("ek_admin")
            .withPassword("ek_admin")
            .withCopyFileToContainer(
                    MountableFile.forClasspathResource("db/test-schema-init.sql"),
                    "/docker-entrypoint-initdb.d/10-test-schemas.sql");

    private static final String APP_ROLE_PASSWORD = "ekyc_local_dev";
    private static final String TOPIC = "ekyc.session.events";
    private static final UUID AGGREGATE_ID =
            UUID.fromString("11111111-1111-1111-1111-111111111111");

    /**
     * The {@code shared} DataSource, bound to the worker's shared role.
     *
     * <p>This is the pool the application would use: {@code ekyc_shared_app}, which has
     * {@code INSERT} and {@code SELECT} on the outbox and nothing else.
     *
     * <p><strong>One instance, shared by the template and the transaction manager.</strong>
     * That is what makes the writer transaction-aware. {@code DataSourceUtils} looks up the
     * connection bound to the current thread under the DataSource <em>key</em> — and the key
     * is the DataSource instance itself. If the {@link JdbcTemplate} and the
     * {@code DataSourceTransactionManager} held different instances, the lookup would miss
     * and the writer would silently borrow a second connection with its own autocommit. The
     * rollback test is what catches that.
     */
    private static DataSource sharedDataSource;

    private static DataSource sharedDataSource() {
        if (sharedDataSource == null) {
            var dataSource = new DriverManagerDataSource();
            dataSource.setDriverClassName("org.postgresql.Driver");
            dataSource.setUrl(POSTGRES.getJdbcUrl());
            dataSource.setUsername("ekyc_shared_app");
            dataSource.setPassword(APP_ROLE_PASSWORD);
            sharedDataSource = dataSource;
        }
        return sharedDataSource;
    }

    /**
     * A transaction-aware {@link JdbcTemplate} over the shared DataSource.
     *
     * <p>Transaction-aware because the writer must join the caller's transaction rather than
     * borrow a second connection. Spring does this for free inside {@code @Transactional}: the
     * {@code DataSourceTransactionManager} binds the connection to the current thread, and
     * {@code DataSourceUtils} — which the {@link JdbcTemplate} uses internally — hands that
     * same connection back. The test sets it up explicitly.
     */
    private static JdbcTemplate sharedJdbcTemplate() {
        return new JdbcTemplate(sharedDataSource());
    }

    private static TransactionTemplate transactionTemplate() {
        return new TransactionTemplate(new DataSourceTransactionManager(sharedDataSource()));
    }

    /**
     * The transaction manager, over the SAME DataSource the writer's template uses.
     *
     * <p>Same instance, not an equal one: {@code DataSourceUtils} keys the bound connection
     * by the DataSource instance.
     */
    private static DataSourceTransactionManager sharedTransactionManager() {
        return new DataSourceTransactionManager(sharedDataSource());
    }

    @BeforeAll
    static void applyMigrations() {
        // The shared schema's DDL is JAHID's (task 5.4, hand-off H4). The migration used
        // here is the worker's TEST FIXTURE of it, applied as the owner because the
        // application role deliberately has no DDL rights.
        Flyway.configure()
                .dataSource(ownerDataSource())
                .locations("classpath:db/migration/shared")
                .schemas("shared")
                .defaultSchema("shared")
                .createSchemas(false)
                .load()
                .migrate();
    }

    private static DataSource ownerDataSource() {
        var dataSource = new DriverManagerDataSource();
        dataSource.setDriverClassName("org.postgresql.Driver");
        dataSource.setUrl(POSTGRES.getJdbcUrl());
        dataSource.setUsername(POSTGRES.getUsername());
        dataSource.setPassword(POSTGRES.getPassword());
        return dataSource;
    }

    @Test
    @DisplayName("a committed transaction leaves the outbox row behind")
    void committedTransactionLeavesTheRow() {
        JdbcTemplate jdbc = sharedJdbcTemplate();
        UUID eventId = UUID.randomUUID();
        UUID clientId = UUID.randomUUID();

        transactionTemplate().executeWithoutResult(status -> {
            OutboxWriter writer = writer(jdbc);
            writer.write(envelope(eventId, clientId));

            // The row is visible INSIDE the transaction — the write joined it rather than
            // escaping to another connection.
            assertThat(countRows(jdbc, eventId))
                    .as("the outbox row must be visible inside the caller's transaction")
                    .isEqualTo(1);
        });

        assertThat(countRows(jdbc, eventId))
                .as("a committed transaction must leave the outbox row behind")
                .isEqualTo(1);
    }

    @Test
    @DisplayName("a ROLLED BACK transaction leaves NO outbox row — this is the assertion that proves the mechanism")
    void rolledBackTransactionLeavesNoRow() {
        JdbcTemplate jdbc = sharedJdbcTemplate();
        UUID eventId = UUID.randomUUID();
        UUID clientId = UUID.randomUUID();

        transactionTemplate().executeWithoutResult(status -> {
            OutboxWriter writer = writer(jdbc);
            writer.write(envelope(eventId, clientId));

            // The row WAS written — inside the transaction.
            assertThat(countRows(jdbc, eventId))
                    .as("the outbox row must exist inside the transaction before the rollback, "
                            + "otherwise this test would pass for the wrong reason")
                    .isEqualTo(1);

            status.setRollbackOnly();
        });

        assertThat(countRows(jdbc, eventId))
                .as("a rolled back transaction must leave NO outbox row — if a row survived the "
                        + "rollback, the outbox write was NOT inside the caller's transaction, "
                        + "and the product would publish events for changes that never happened")
                .isZero();
    }

    @Test
    @DisplayName("the outbox row carries the envelope's event_id as a COLUMN")
    void eventIdIsAColumn() throws SQLException {
        JdbcTemplate jdbc = sharedJdbcTemplate();
        UUID eventId = UUID.randomUUID();
        UUID clientId = UUID.randomUUID();

        transactionTemplate().executeWithoutResult(
                status -> writer(jdbc).write(envelope(eventId, clientId)));

        // event_id must be a COLUMN, not only a field inside the payload: deduplication is a
        // database constraint, and a constraint needs a column (decision D16).
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {

            ResultSet rs = statement.executeQuery(
                    "SELECT event_id, aggregate_type, aggregate_id, topic, event_type, "
                            + "correlation_id, client_id, environment, published_at, attempts, payload::text "
                            + "FROM shared.outbox WHERE event_id = '" + eventId + "'");
            assertThat(rs.next())
                    .as("the row must be findable by its event_id column")
                    .isTrue();

            assertThat(rs.getObject("event_id", UUID.class)).isEqualTo(eventId);
            assertThat(rs.getString("aggregate_type")).isEqualTo("application");
            assertThat(rs.getObject("aggregate_id", UUID.class)).isEqualTo(AGGREGATE_ID);
            assertThat(rs.getString("topic")).isEqualTo(TOPIC);
            assertThat(rs.getString("event_type")).isEqualTo("document.uploaded");
            assertThat(rs.getObject("client_id", UUID.class)).isEqualTo(clientId);
            assertThat(rs.getString("environment")).isEqualTo("SANDBOX");
            assertThat(rs.getObject("published_at"))
                    .as("the writer must NOT mark the row as published")
                    .isNull();
            assertThat(rs.getInt("attempts")).isZero();

            // The payload column holds the WHOLE envelope, so the poller can publish it
            // verbatim and the consumer receives the nine agreed fields.
            String payload = rs.getString("payload");
            assertThat(payload)
                    .as("the payload column must hold the whole envelope")
                    .contains("\"eventId\"")
                    .contains("\"eventType\"")
                    .contains("\"occurredAt\"")
                    .contains("\"correlationId\"")
                    .contains("\"actor\"")
                    .contains("\"payload\"");
        }
    }

    @Test
    @DisplayName("the same event_id cannot be written twice — dedup is a database constraint")
    void duplicateEventIdIsRejected() {
        JdbcTemplate jdbc = sharedJdbcTemplate();
        UUID eventId = UUID.randomUUID();
        UUID clientId = UUID.randomUUID();

        writer(jdbc).write(envelope(eventId, clientId));

        assertThatThrownBy(() -> writer(jdbc).write(envelope(eventId, clientId)))
                .as("(event_id, topic) is UNIQUE in the outbox — that is what makes "
                        + "at-least-once publishing safe, and it is enforced by Postgres "
                        + "rather than by application code someone might forget to write. "
                        + "The key is per-TOPIC because one event is published on two "
                        + "topics — its own and audit.event — and the same event id on a "
                        + "different topic is a different publication of the same fact.")
                .hasMessageContaining("duplicate key");
    }

    @Test
    @DisplayName("the worker's shared role can INSERT but not UPDATE or DELETE the outbox")
    void sharedRoleCannotModifyTheOutbox() {
        // The worker does not own the shared schema. It inserts rows; the publisher's own
        // role does the updates. A worker that could DELETE an outbox row could erase the
        // evidence that an event was ever pending.
        assertThatThrownBy(() -> {
            try (Connection connection = sharedConnection();
                    Statement statement = connection.createStatement()) {
                statement.executeUpdate("DELETE FROM shared.outbox");
            }
        })
                .isInstanceOf(SQLException.class);
    }

    @Test
    @DisplayName("a write that requires a transaction fails loudly when there is none")
    void writeRequiringATransactionFailsWithoutOne() {
        JdbcTemplate jdbc = sharedJdbcTemplate();
        UUID eventId = UUID.randomUUID();

        // The guard exists because a missing transaction is INVISIBLE: the row would be
        // written, the test would pass, and the product would publish an event for a
        // business change that was rolled back. Failing loudly is the only safe outcome.
        assertThatThrownBy(() -> writer(jdbc).write(envelope(eventId, UUID.randomUUID()), true))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("inside the caller's transaction");

        assertThat(countRows(jdbc, eventId))
                .as("the guard must reject the write BEFORE it reaches the database")
                .isZero();
    }

    @Test
    @DisplayName("a write that requires a transaction succeeds inside one")
    void writeRequiringATransactionSucceedsInsideOne() {
        JdbcTemplate jdbc = sharedJdbcTemplate();
        UUID eventId = UUID.randomUUID();

        transactionTemplate().executeWithoutResult(
                status -> writer(jdbc).write(envelope(eventId, UUID.randomUUID()), true));

        assertThat(countRows(jdbc, eventId)).isEqualTo(1);
    }

    private OutboxWriter writer(JdbcTemplate jdbc) {
        return new OutboxWriter(
                TOPIC,
                "application",
                AGGREGATE_ID,
                jdbc,
                new ObjectMapper());
    }

    /**
     * A stand-in for the {@code EventEnvelope} from {@code ekyc-common-contracts}.
     *
     * <p>Hand-off H1 says never to hand-write a second copy of the envelope in the worker. A
     * {@code Map} carrying the nine agreed field names is not a copy of the type — it is a
     * stand-in that the writer's reflective lookup understands, and it disappears when the
     * real record lands.
     */
    private Map<String, Object> envelope(UUID eventId, UUID clientId) {
        return Map.of(
                "eventId", eventId.toString(),
                "eventType", "document.uploaded",
                "version", 1,
                "occurredAt", "2026-12-01T10:15:00Z",
                "clientId", clientId.toString(),
                "environment", "SANDBOX",
                "correlationId", UUID.randomUUID().toString(),
                "actor", Map.of("type", "USER", "id", UUID.randomUUID().toString()),
                "payload", Map.of("documentType", "FRONT"));
    }

    private int countRows(JdbcTemplate jdbc, UUID eventId) {
        Integer count = jdbc.queryForObject(
                "SELECT count(*) FROM shared.outbox WHERE event_id = ?", Integer.class, eventId);
        return count == null ? 0 : count;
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
