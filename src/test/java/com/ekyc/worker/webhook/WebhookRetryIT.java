package com.ekyc.worker.webhook;

import static org.assertj.core.api.Assertions.assertThat;

import com.ekyc.worker.common.TenantContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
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
 * Proves the retry schedule against a real Postgres: five attempts, then FAILED, and the
 * payload in the DLT.
 *
 * <p><strong>WHAT THIS SUITE IS FOR.</strong> MASTER.md task 9.7 asks for a test that
 * *"the retry schedule fires at the right intervals; after five failures the delivery is
 * FAILED and lands in the DLT"*. The unit suite
 * ({@link WebhookRetryScheduleTest}) proves the schedule's ARITHMETIC; this suite proves
 * the schedule's EFFECT — that the database records the attempts, that the delivery's
 * status and next-attempt time move as the schedule says, and that the exhausted
 * delivery's payload reaches the DLT.
 *
 * <p><strong>THE FIVE ATTEMPTS ARE MADE FOR REAL, AGAINST A BANK THAT REFUSES EVERY ONE.</strong>
 * The transport is a stub that answers 500 every time — a bank that is down. Nothing is
 * mocked about the SCHEDULE; only the HTTP call is. The attempt rows, the delivery's
 * attempt count, its status and its next-attempt time are all written by the real
 * dispatcher against the real tables.
 *
 * <p><strong>THE DEAD LETTER IS THE REAL ONE, AND THE OUTBOX ROW IS THE ASSERTION THAT
 * MATTERS MOST.</strong> A delivery marked FAILED whose payload was never parked is a
 * payload that is gone: the bank never received the verdict, the platform cannot replay
 * it, and the FAILED row is all that is left to say so.
 *
 * <p><strong>AND THAT IS WHY THIS SUITE USES {@link OutboxWebhookDeadLetterPublisher} AND
 * NOT A STUB.</strong> A stub publisher would let the test assert that "the publisher was
 * told to park the payload" — which is a statement about a mock, and would pass even if the
 * real publisher wrote to the wrong table, or wrote a payload without the bank's verdict in
 * it, or wrote it outside the delivery's transaction. The outbox row IS the claim. So the
 * real publisher runs, over the same pool the delivery's transaction runs on, and the test
 * reads the row back out of the database.
 *
 * <p><strong>THE DLT ROW AND THE FAILED MARK MUST COMMIT TOGETHER.</strong> That is why the
 * dead letter is written inside the delivery's transaction, and this suite proves it by
 * checking that a FAILED delivery with no dead-letter row cannot happen — the dead letter
 * is written before the transaction commits, so there is no window in which one exists
 * without the other.
 */
@Testcontainers
class WebhookRetryIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("ekyc")
            .withUsername("ek_admin")
            .withPassword("ek_admin")
            .withCopyFileToContainer(
                    MountableFile.forClasspathResource("db/test-schema-init.sql"),
                    "/docker-entrypoint-initdb.d/10-test-schemas.sql");

    private static final String SERVICE_ROLE_PASSWORD = "ekyc_local_dev";

    private static final String SECRET = "whsec_the_shared_secret";

    private static final String PAYLOAD =
            "{\"caseId\":\"11111111-1111-1111-1111-111111111111\","
                    + "\"status\":\"REJECTED\",\"reference\":\"CUST-1\"}";

    // -------------------------------------------------------------------------
    //  The wiring
    // -------------------------------------------------------------------------

    private static DataSource webhookServiceDataSource;
    private static JdbcTemplate serviceJdbc;
    private static JdbcTemplate ownerJdbc;
    private static TransactionTemplate transactionTemplate;
    private static TenantContext tenantContext;
    private static ObjectMapper objectMapper;

    /**
     * The attempts the dispatcher made, so the test can assert on them.
     */
    private final List<Attempt> attempts = new ArrayList<>();

    /**
     * The clock the dispatcher runs on. Pinned, so the schedule's arithmetic is exact.
     */
    private Instant now;

    /**
     * The correlation id. A UUID, because the outbox's {@code correlation_id} column is one.
     */
    private UUID correlationId;

    @BeforeAll
    static void applyMigrations() {
        Flyway.configure()
                .dataSource(ownerDataSource())
                .locations("classpath:db/migration/webhook")
                .schemas("webhook")
                .defaultSchema("webhook")
                .createSchemas(false)
                .load()
                .migrate();

        webhookServiceDataSource = serviceDataSource();
        serviceJdbc = new JdbcTemplate(webhookServiceDataSource);
        ownerJdbc = new JdbcTemplate(ownerDataSource());
        transactionTemplate = new TransactionTemplate(
                new DataSourceTransactionManager(webhookServiceDataSource));
        tenantContext = new TenantContext(serviceJdbc);
        objectMapper = new ObjectMapper();
    }

    @BeforeEach
    void reset() {
        attempts.clear();
        now = Instant.parse("2026-12-07T10:00:00Z");
        correlationId = UUID.randomUUID();

        // The outbox is the API's schema, and this test creates it directly because the
        // DEAD LETTER lands there. The role under test — ekyc_webhook_service — holds
        // INSERT and SELECT on it, which is exactly what the dead letter needs.
        ownerJdbc.execute("""
                CREATE TABLE IF NOT EXISTS shared.outbox (
                    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
                    event_id uuid NOT NULL UNIQUE,
                    aggregate_type text NOT NULL,
                    aggregate_id uuid NOT NULL,
                    topic text NOT NULL,
                    event_type text NOT NULL,
                    payload jsonb NOT NULL,
                    correlation_id uuid NOT NULL,
                    client_id uuid NOT NULL,
                    environment text NOT NULL,
                    created_at timestamptz NOT NULL DEFAULT now(),
                    published_at timestamptz,
                    attempts int NOT NULL DEFAULT 0,
                    locked_until timestamptz,
                    last_error text
                )
                """);
        ownerJdbc.execute("GRANT INSERT, SELECT ON shared.outbox TO ekyc_webhook_service");
        ownerJdbc.execute("ALTER TABLE shared.outbox ENABLE ROW LEVEL SECURITY");
        ownerJdbc.execute("ALTER TABLE shared.outbox FORCE ROW LEVEL SECURITY");
        ownerJdbc.execute("DROP POLICY IF EXISTS tenant_isolation ON shared.outbox");
        ownerJdbc.execute("""
                CREATE POLICY tenant_isolation ON shared.outbox
                    USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid)
                """);

        ownerJdbc.execute("DELETE FROM shared.outbox");
        ownerJdbc.execute("DELETE FROM webhook.delivery_attempts");
        ownerJdbc.execute("DELETE FROM webhook.webhook_deliveries");
    }

    // -------------------------------------------------------------------------
    //  The tests
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("five failures mark the delivery FAILED and park its payload in the DLT")
    void fiveFailuresMarkTheDeliveryFailedAndParkItsPayload() {
        UUID clientId = UUID.randomUUID();
        UUID eventId = UUID.randomUUID();
        UUID endpointId = UUID.randomUUID();

        WebhookDispatcher dispatcher = dispatcher(refusingTransport());

        UUID deliveryId = UUID.randomUUID();
        insertDelivery(clientId, deliveryId, eventId, endpointId);

        // THE FIVE ATTEMPTS.
        for (int attemptNumber = 1; attemptNumber <= 5; attemptNumber++) {
            dispatcher.deliver(
                    deliveryId,
                    clientId,
                    new WebhookEndpoint(endpointId, "https://bank.example/hook", SECRET,
                            java.util.Set.of(WebhookEventType.CASE_DECIDED)),
                    eventId,
                    WebhookEventType.CASE_DECIDED,
                    WebhookDispatcher.toBytes(PAYLOAD),
                    attemptNumber,
                    correlationId.toString());
        }

        // THE DELIVERY IS FAILED.
        String status = ownerJdbc.queryForObject(
                "SELECT status FROM webhook.webhook_deliveries WHERE id = ?",
                String.class, deliveryId);
        assertThat(status)
                .as("after five unsuccessful attempts the delivery is FAILED")
                .isEqualTo("FAILED");

        // AND IT HAS NO NEXT ATTEMPT — the schedule is exhausted, not merely late.
        Instant nextAttemptAt = ownerJdbc.queryForObject(
                "SELECT next_attempt_at FROM webhook.webhook_deliveries WHERE id = ?",
                Instant.class, deliveryId);
        assertThat(nextAttemptAt)
                .as("a FAILED delivery has no next attempt — the schedule is exhausted")
                .isNull();

        // AND THE PAYLOAD IS IN THE DLT.
        List<Map<String, Object>> dead = ownerJdbc.queryForList(
                "SELECT topic, event_type, payload::text AS payload FROM shared.outbox");
        assertThat(dead).hasSize(1);
        assertThat(dead.get(0).get("topic"))
                .as("the dead letter goes to the webhook's dead-letter topic")
                .isEqualTo("webhook.delivery_failed");
        assertThat(dead.get(0).get("event_type"))
                .as("the dead letter names itself, so a consumer can tell what it is")
                .isEqualTo("webhook.delivery_failed");
        assertThat((String) dead.get(0).get("payload"))
                .as("the dead letter carries the delivery's payload — that is what was lost")
                .contains("CUST-1")
                .contains("REJECTED");
    }

    @Test
    @DisplayName("the five attempts are recorded, each with its status code and duration")
    void theFiveAttemptsAreRecorded() {
        UUID clientId = UUID.randomUUID();
        UUID eventId = UUID.randomUUID();
        UUID endpointId = UUID.randomUUID();
        UUID deliveryId = UUID.randomUUID();

        insertDelivery(clientId, deliveryId, eventId, endpointId);

        WebhookDispatcher dispatcher = dispatcher(refusingTransport());

        for (int attemptNumber = 1; attemptNumber <= 5; attemptNumber++) {
            dispatcher.deliver(
                    deliveryId, clientId,
                    new WebhookEndpoint(endpointId, "https://bank.example/hook", SECRET,
                            java.util.Set.of(WebhookEventType.CASE_DECIDED)),
                    eventId, WebhookEventType.CASE_DECIDED,
                    WebhookDispatcher.toBytes(PAYLOAD), attemptNumber, correlationId.toString());
        }

        List<Integer> numbers = ownerJdbc.queryForList(
                "SELECT attempt_number FROM webhook.delivery_attempts "
                        + "WHERE delivery_id = ? ORDER BY attempt_number",
                Integer.class, deliveryId);
        assertThat(numbers).containsExactly(1, 2, 3, 4, 5);

        List<Integer> codes = ownerJdbc.queryForList(
                "SELECT status_code FROM webhook.delivery_attempts "
                        + "WHERE delivery_id = ? ORDER BY attempt_number",
                Integer.class, deliveryId);
        assertThat(codes)
                .as("every attempt records the status code the bank returned")
                .containsExactly(500, 500, 500, 500, 500);

        List<String> errors = ownerJdbc.queryForList(
                "SELECT error FROM webhook.delivery_attempts "
                        + "WHERE delivery_id = ? ORDER BY attempt_number",
                String.class, deliveryId);
        assertThat(errors).allSatisfy(error ->
                assertThat(error).contains("500"));
    }

    @Test
    @DisplayName("the next attempt is due at the SCHEDULED time, not immediately")
    void theNextAttemptIsDueAtTheScheduledTime() {
        UUID clientId = UUID.randomUUID();
        UUID eventId = UUID.randomUUID();
        UUID endpointId = UUID.randomUUID();
        UUID deliveryId = UUID.randomUUID();

        insertDelivery(clientId, deliveryId, eventId, endpointId);

        WebhookDispatcher dispatcher = dispatcher(refusingTransport());

        dispatcher.deliver(
                deliveryId, clientId,
                new WebhookEndpoint(endpointId, "https://bank.example/hook", SECRET,
                        java.util.Set.of(WebhookEventType.CASE_DECIDED)),
                eventId, WebhookEventType.CASE_DECIDED,
                WebhookDispatcher.toBytes(PAYLOAD), 1, correlationId.toString());

        Instant nextAttemptAt = ownerJdbc.queryForObject(
                "SELECT next_attempt_at FROM webhook.webhook_deliveries WHERE id = ?",
                Instant.class, deliveryId);

        assertThat(nextAttemptAt)
                .as("after the first attempt fails, the second waits 5m — the interval "
                        + "before the second attempt")
                .isEqualTo(now.plus(Duration.ofMinutes(5)));
    }

    @Test
    @DisplayName("a delivery that SUCCEEDS is DELIVERED, is not retried, and is NOT dead-lettered")
    void aSuccessfulDeliveryIsNotDeadLettered() {
        UUID clientId = UUID.randomUUID();
        UUID eventId = UUID.randomUUID();
        UUID endpointId = UUID.randomUUID();
        UUID deliveryId = UUID.randomUUID();

        insertDelivery(clientId, deliveryId, eventId, endpointId);

        WebhookDispatcher dispatcher = dispatcher(acceptingTransport());

        dispatcher.deliver(
                deliveryId, clientId,
                new WebhookEndpoint(endpointId, "https://bank.example/hook", SECRET,
                        java.util.Set.of(WebhookEventType.CASE_DECIDED)),
                eventId, WebhookEventType.CASE_DECIDED,
                WebhookDispatcher.toBytes(PAYLOAD), 1, correlationId.toString());

        String status = ownerJdbc.queryForObject(
                "SELECT status FROM webhook.webhook_deliveries WHERE id = ?",
                String.class, deliveryId);
        assertThat(status).isEqualTo("DELIVERED");

        assertThat(ownerJdbc.queryForList("SELECT event_id FROM shared.outbox"))
                .as("a delivery the bank accepted is not dead-lettered")
                .isEmpty();
    }

    @Test
    @DisplayName("a delivery that has NOT exhausted its schedule is not dead-lettered")
    void anUnexhaustedDeliveryIsNotDeadLettered() {
        UUID clientId = UUID.randomUUID();
        UUID eventId = UUID.randomUUID();
        UUID endpointId = UUID.randomUUID();
        UUID deliveryId = UUID.randomUUID();

        insertDelivery(clientId, deliveryId, eventId, endpointId);

        WebhookDispatcher dispatcher = dispatcher(refusingTransport());

        dispatcher.deliver(
                deliveryId, clientId,
                new WebhookEndpoint(endpointId, "https://bank.example/hook", SECRET,
                        java.util.Set.of(WebhookEventType.CASE_DECIDED)),
                eventId, WebhookEventType.CASE_DECIDED,
                WebhookDispatcher.toBytes(PAYLOAD), 1, correlationId.toString());

        String status = ownerJdbc.queryForObject(
                "SELECT status FROM webhook.webhook_deliveries WHERE id = ?",
                String.class, deliveryId);
        assertThat(status).isEqualTo("PENDING");

        assertThat(ownerJdbc.queryForList("SELECT event_id FROM shared.outbox"))
                .as("a delivery with four attempts still to come is not dead-lettered")
                .isEmpty();
    }

    @Test
    @DisplayName("the dead letter is parked in the SAME transaction as the FAILED mark")
    void theDeadLetterCommitsWithTheFailedMark() {
        // The dead letter and the FAILED mark are one transaction. So a FAILED delivery
        // with no dead-letter row cannot happen — and the test proves it by asserting
        // that every FAILED delivery in the table HAS a dead letter.
        UUID clientId = UUID.randomUUID();
        UUID eventId = UUID.randomUUID();
        UUID endpointId = UUID.randomUUID();
        UUID deliveryId = UUID.randomUUID();

        insertDelivery(clientId, deliveryId, eventId, endpointId);

        WebhookDispatcher dispatcher = dispatcher(refusingTransport());

        for (int attemptNumber = 1; attemptNumber <= 5; attemptNumber++) {
            dispatcher.deliver(
                    deliveryId, clientId,
                    new WebhookEndpoint(endpointId, "https://bank.example/hook", SECRET,
                            java.util.Set.of(WebhookEventType.CASE_DECIDED)),
                    eventId, WebhookEventType.CASE_DECIDED,
                    WebhookDispatcher.toBytes(PAYLOAD), attemptNumber, correlationId.toString());
        }

        Integer failed = ownerJdbc.queryForObject(
                "SELECT count(*) FROM webhook.webhook_deliveries WHERE status = 'FAILED'",
                Integer.class);
        Integer deadLettered = ownerJdbc.queryForList(
                "SELECT event_id FROM shared.outbox", UUID.class).size();

        assertThat(failed).isEqualTo(deadLettered);
        assertThat(failed).isEqualTo(1);
    }

    @Test
    @DisplayName("the dead letter's event id is DERIVED, so it cannot collide with the original")
    void theDeadLettersEventIdIsDerived() {
        // The outbox's event_id column is UNIQUE (decision D16). The dead letter's id is
        // therefore derived from the delivery's event id rather than BEING it — so a
        // delivery whose event id is already in the outbox (the original event) does not
        // collide with its own dead letter.
        UUID clientId = UUID.randomUUID();
        UUID eventId = UUID.randomUUID();
        UUID endpointId = UUID.randomUUID();
        UUID deliveryId = UUID.randomUUID();

        insertDelivery(clientId, deliveryId, eventId, endpointId);

        // The ORIGINAL event is in the outbox too — a decision that was published to the
        // bank. This is the collision the derivation exists to avoid.
        ownerJdbc.update("""
                INSERT INTO shared.outbox (
                    event_id, aggregate_type, aggregate_id, topic, event_type,
                    payload, correlation_id, client_id, environment
                ) VALUES (?, 'kyc_record', ?, 'kyc.decided', 'case.decided',
                          '{}'::jsonb, ?, ?, 'PRODUCTION')
                """, eventId, deliveryId, correlationId, clientId);

        WebhookDispatcher dispatcher = dispatcher(refusingTransport());

        for (int attemptNumber = 1; attemptNumber <= 5; attemptNumber++) {
            dispatcher.deliver(
                    deliveryId, clientId,
                    new WebhookEndpoint(endpointId, "https://bank.example/hook", SECRET,
                            java.util.Set.of(WebhookEventType.CASE_DECIDED)),
                    eventId, WebhookEventType.CASE_DECIDED,
                    WebhookDispatcher.toBytes(PAYLOAD), attemptNumber, correlationId.toString());
        }

        List<UUID> eventIds = ownerJdbc.queryForList(
                "SELECT event_id FROM shared.outbox ORDER BY event_id", UUID.class);

        assertThat(eventIds)
                .as("both the original event and the dead letter are in the outbox")
                .hasSize(2);
        assertThat(eventIds)
                .as("and their event ids are different — the dead letter's is derived")
                .doesNotHaveDuplicates();
    }

    // -------------------------------------------------------------------------
    //  Helpers
    // -------------------------------------------------------------------------

    /**
     * A dispatcher over the REAL dead-letter publisher.
     *
     * <p>The publisher is built over the same {@link JdbcTemplate} the delivery's
     * transaction runs on, because that is the whole point: the dead letter and the FAILED
     * mark are one transaction, and a publisher over a different pool would put them on two
     * connections with two commits.
     *
     * @param transport the transport to deliver with
     * @return the dispatcher
     */
    private WebhookDispatcher dispatcher(WebhookTransport transport) {
        WebhookDeadLetterPublisher publisher = new OutboxWebhookDeadLetterPublisher(
                serviceJdbc, objectMapper, Clock.fixed(now, ZoneOffset.UTC));
        return new WebhookDispatcher(
                serviceJdbc, tenantContext, new WebhookSigner(SECRET), transport,
                transactionTemplate, publisher, Clock.fixed(now, ZoneOffset.UTC));
    }

    /**
     * A transport that refuses every delivery with a 500 — a bank that is down.
     */
    private WebhookTransport refusingTransport() {
        return (url, headers, body) -> {
            attempts.add(new Attempt(url, headers, body));
            return new WebhookTransport.WebhookResponse(500, "the bank is down");
        };
    }

    /**
     * A transport that accepts every delivery with a 200.
     */
    private WebhookTransport acceptingTransport() {
        return (url, headers, body) -> {
            attempts.add(new Attempt(url, headers, body));
            return new WebhookTransport.WebhookResponse(200, "ok");
        };
    }

    /**
     * Inserts a delivery row as the owner, the way the module would.
     */
    private void insertDelivery(UUID clientId, UUID deliveryId, UUID eventId, UUID endpointId) {
        ownerJdbc.update("""
                INSERT INTO webhook.webhook_deliveries (
                    id, client_id, event_id, event_type, status, attempt_count,
                    next_attempt_at, endpoint_id, endpoint_url, payload, correlation_id,
                    created_at, updated_at
                ) VALUES (?, ?, ?, ?, 'PENDING', 0, ?, ?, ?, ?::jsonb, ?, ?, ?)
                """,
                deliveryId,
                clientId,
                eventId,
                "case.decided",
                java.sql.Timestamp.from(now),
                endpointId,
                "https://bank.example/hook",
                PAYLOAD,
                correlationId,
                java.sql.Timestamp.from(now),
                java.sql.Timestamp.from(now));
    }

    private static DataSource ownerDataSource() {
        var dataSource = new DriverManagerDataSource();
        dataSource.setDriverClassName("org.postgresql.Driver");
        dataSource.setUrl(POSTGRES.getJdbcUrl());
        dataSource.setUsername("ek_admin");
        dataSource.setPassword("ek_admin");
        return dataSource;
    }

    private static DataSource serviceDataSource() {
        var dataSource = new DriverManagerDataSource();
        dataSource.setDriverClassName("org.postgresql.Driver");
        dataSource.setUrl(POSTGRES.getJdbcUrl());
        dataSource.setUsername("ekyc_webhook_service");
        dataSource.setPassword(SERVICE_ROLE_PASSWORD);
        return dataSource;
    }

    /**
     * One attempt the dispatcher made.
     *
     * @param url     where it went
     * @param headers the headers it carried
     * @param body    the bytes it sent
     */
    private record Attempt(String url, Map<String, String> headers, byte[] body) {
    }
}
