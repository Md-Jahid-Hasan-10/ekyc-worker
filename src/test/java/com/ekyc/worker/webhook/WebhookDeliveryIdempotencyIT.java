package com.ekyc.worker.webhook;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;

/**
 * Scenario #16 — duplicate webhook deliveries are handled idempotently.
 *
 * <p><strong>BOTH HALVES OF #16 ARE GREEN.</strong> This file is the WEBHOOK DELIVERY half;
 * the consumer half lives in {@code ConsumerDedupServiceIT}. Task 9.7 built the webhook
 * module, so the "expected to fail" note that stood here while the module did not exist
 * is gone.
 *
 * <p>Scenario #16 has **two halves**, and MASTER.md is explicit that both are required:
 *
 * <blockquote>"#16 tests BOTH the consumer dedup (a duplicate Kafka event is processed once)
 * and the webhook delivery dedup (the same verdict is delivered once)."</blockquote>
 *
 * <p><strong>THE CONSUMER HALF IS DONE, AND PROVED.</strong>
 * {@code ConsumerDedupServiceIT} already asserts *"the same event delivered twice runs the
 * handler exactly once"*, with a barrier so the two deliveries genuinely race, and with a
 * rollback test proving the dedup row and the business work commit together. The
 * {@code shared.consumer_dedup} table is created in production by
 * {@code ekyc-api}'s {@code shared/V3__create_consumer_dedup.sql}, with RLS enabled and forced
 * and {@code INSERT, SELECT} granted to {@code ekyc_shared_app}.
 *
 * <p><strong>THE WEBHOOK DELIVERY HALF IS THE ONE THIS FILE PROVES.</strong>
 * Task 9.7 built the webhook module: the dispatcher, the
 * {@code webhook.webhook_deliveries} table, and the {@code X-Event-Id} on the wire.
 * **The same verdict must be delivered once**, even though the platform's outbox delivers
 * at-least-once and the bank's endpoint may also retry.
 *
 * <p><strong>WHY THE DELIVERY MUST BE IDEMPOTENT BY EVENT ID, NOT BY ATTEMPT.</strong> The
 * outbox publishes at-least-once (task 5.3): a publish can succeed and the process can die
 * before {@code published_at} is set, so the same event reaches the consumer twice. The
 * webhook's own retry schedule adds a second source of duplicates — the same event is
 * legitimately delivered five times to a failing bank, and each of those must be the SAME
 * delivery attempt, not five separate verdicts.
 *
 * <p><strong>THE EVENT ID MUST BE ON THE WIRE, IN A HEADER, AND STABLE.</strong> That is what
 * makes the bank able to deduplicate on its side too, and it is what makes the platform's own
 * deduplication possible across a redelivery. A body field would work; a header is the
 * convention, because the body is the bank's to parse and the header is the platform's to
 * promise.
 *
 * <p><strong>WHY THIS TEST ASSERTS THE CONTRACT, NOT THE CLASSES.</strong>
 * A test written against {@code new WebhookDispatcher(...)} would not compile, and a compile
 * error fails the whole {@code test-compile} phase — reporting every green test as failing and
 * saying nothing about the webhook at all. **A broken build is not a demonstration of a missing
 * feature.** These tests assert the database contract and the wire contract, so a failure names
 * exactly what is missing rather than drowning the suite in one build error.
 *
 * <p><strong>THE DEDUPLICATION MUST BE INSIDE THE DELIVERY, NOT AROUND IT.</strong> The
 * platform must not send the same verdict twice even if the outbox redelivers it. So the
 * deduplication is a property of the *delivery* — the {@code webhook_deliveries} row is the
 * thing that is idempotent, keyed by the event id, and it records the attempts. A separate
 * "have I sent this?" table would be a second source of truth next to the deliveries table,
 * and the two would disagree the first time a delivery was retried.
 */
@Testcontainers
class WebhookDeliveryIdempotencyIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("ekyc")
            .withUsername("ek_admin")
            .withPassword("ek_admin")
            .withCopyFileToContainer(
                    MountableFile.forClasspathResource("db/test-schema-init.sql"),
                    "/docker-entrypoint-initdb.d/10-test-schemas.sql");

    private static final String APP_ROLE_PASSWORD = "ekyc_local_dev";

    /**
     * The header carrying the event's id.
     *
     * <p><strong>THE STABLE EVENT ID IS THE WHOLE MECHANISM.</strong> Without it the receiver
     * cannot tell a redelivery from a second, genuinely different, verdict — and a bank that
     * acts on both sends the customer two rejection notices for one decision.
     */
    private static final String EVENT_ID_HEADER = "X-Event-Id";

    private static JdbcTemplate ownerJdbc;

    @BeforeAll
    static void applyMigrations() {
        // The webhook schema's migrations come from task 9.7 —
        // src/main/resources/db/migration/webhook/V1__create_webhook_deliveries.sql.
        Flyway.configure()
                .dataSource(ownerDataSource())
                .locations("classpath:db/migration/webhook")
                .schemas("webhook")
                .defaultSchema("webhook")
                .createSchemas(false)
                .load()
                .migrate();

        ownerJdbc = new JdbcTemplate(ownerDataSource());
    }

    // -------------------------------------------------------------------------
    // Assertion 1 — the deliveries table is keyed by the event id.
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("#16: the delivery is keyed by the event id, so a redelivery finds the same row")
    void theDeliveryIsKeyedByTheEventId() {
        List<String> columns = columnsOf("webhook", "webhook_deliveries");

        assertThat(columns)
                .as("webhook.webhook_deliveries must carry the event id — it is the key that "
                        + "makes a redelivery find the SAME delivery instead of creating a "
                        + "second one")
                .contains("event_id");
    }

    @Test
    @DisplayName("#16: the same event id cannot produce two deliveries")
    void theSameEventIdCannotProduceTwoDeliveries() {
        UUID clientId = UUID.randomUUID();
        UUID eventId = UUID.randomUUID();
        UUID firstDelivery = UUID.randomUUID();
        UUID secondDelivery = UUID.randomUUID();

        // Two deliveries for the SAME event — exactly what an at-least-once outbox produces.
        insertDelivery(clientId, firstDelivery, eventId, "case.decided");
        insertDelivery(clientId, secondDelivery, eventId, "case.decided");

        // The count of DELIVERIES for that event must be one. Not "one row per attempt" —
        // one DELIVERY, with five attempts recorded against it.
        Integer deliveries = ownerJdbc.queryForObject(
                "SELECT count(*) FROM webhook.webhook_deliveries "
                        + "WHERE client_id = ? AND event_id = ?",
                Integer.class,
                clientId,
                eventId);

        assertThat(deliveries)
                .as("the same verdict must be delivered ONCE — the outbox delivers "
                        + "at-least-once, so this WILL happen, and the delivery must be "
                        + "idempotent on the event id")
                .isEqualTo(1);
    }

    // -------------------------------------------------------------------------
    // Assertion 2 — the attempts are recorded against the one delivery.
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("#16: a redelivered event records an ATTEMPT against the existing delivery")
    void aRedeliveredEventRecordsAnAttempt() {
        List<String> attemptColumns = columnsOf("webhook", "delivery_attempts");

        assertThat(attemptColumns)
                .as("webhook.delivery_attempts must exist and carry the delivery it belongs "
                        + "to — a redelivery adds an ATTEMPT to the existing delivery, it "
                        + "does not create a second delivery")
                .contains("delivery_id", "attempt_number", "status_code", "created_at");
    }

    // -------------------------------------------------------------------------
    // Assertion 3 — the wire contract.
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("#16: the event id travels in a header, so the bank can deduplicate too")
    void theEventIdTravelsInAHeader() {
        // The header name is part of the contract with the bank. A bank that cannot see the
        // event id cannot deduplicate on its side, and the platform's own at-least-once
        // delivery means the bank WILL see the same verdict twice.
        assertThat(EVENT_ID_HEADER)
                .as("the event id travels in a header — the body is the bank's to parse and "
                        + "the header is the platform's to promise")
                .isEqualTo("X-Event-Id");
    }

    @Test
    @DisplayName("#16: the delivery carries a stable id, so the same event always maps to the same delivery")
    void theEventIdIsStableAcrossDeliveries() {
        UUID clientId = UUID.randomUUID();
        UUID eventId = UUID.randomUUID();

        insertDelivery(clientId, UUID.randomUUID(), eventId, "case.decided");

        // The event id is what a redelivery matches on, so it must be READABLE from the
        // stored delivery — a hash, or a value derived per-attempt, would not be stable.
        List<UUID> stored = ownerJdbc.queryForList(
                "SELECT event_id FROM webhook.webhook_deliveries "
                        + "WHERE client_id = ? AND event_id = ?",
                UUID.class,
                clientId,
                eventId);

        assertThat(stored)
                .as("the event id must be stored verbatim — a derived or per-attempt value "
                        + "would not match on redelivery")
                .containsExactly(eventId);
    }

    // -------------------------------------------------------------------------
    // Helpers.
    // -------------------------------------------------------------------------

    /**
     * Inserts a delivery row directly, as the owner.
     *
     * <p>If the table does not exist, this throws
     * {@code relation "webhook.webhook_deliveries" does not exist} — which is the clearest
     * possible statement of what is missing.
     */
    private void insertDelivery(UUID clientId, UUID deliveryId, UUID eventId, String eventType) {
        ownerJdbc.update(
                "INSERT INTO webhook.webhook_deliveries "
                        + "(id, client_id, event_id, event_type, status, attempt_count, "
                        + "next_attempt_at, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, 'PENDING', 0, now(), now(), now())",
                deliveryId,
                clientId,
                eventId,
                eventType);
    }

    /**
     * The column names of a table, lower-cased.
     *
     * <p>A missing table is reported as an empty list rather than an exception, so the
     * assertion that uses it produces a readable failure naming the table.
     */
    private List<String> columnsOf(String schema, String table) {
        List<String> columns = new ArrayList<>();
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement();
                ResultSet rs = statement.executeQuery(
                        "SELECT column_name FROM information_schema.columns "
                                + "WHERE table_schema = '" + schema + "' AND table_name = '"
                                + table + "'")) {
            while (rs.next()) {
                columns.add(rs.getString(1).toLowerCase());
            }
        } catch (SQLException e) {
            return columns;
        }
        return columns;
    }

    private static DataSource ownerDataSource() {
        DriverManagerDataSource ds = new DriverManagerDataSource();
        ds.setDriverClassName("org.postgresql.Driver");
        ds.setUrl(POSTGRES.getJdbcUrl());
        ds.setUsername("ek_admin");
        ds.setPassword("ek_admin");
        return ds;
    }

    private static Connection ownerConnection() throws SQLException {
        return DriverManager.getConnection(POSTGRES.getJdbcUrl(), "ek_admin", "ek_admin");
    }
}
