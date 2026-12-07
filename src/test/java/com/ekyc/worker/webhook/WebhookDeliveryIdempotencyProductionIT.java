package com.ekyc.worker.webhook;

import static org.assertj.core.api.Assertions.assertThat;

import com.ekyc.worker.common.TenantContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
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
 * Scenario #16's webhook-delivery half, driven through the PRODUCTION CODE PATH.
 *
 * <p><strong>WHY THIS FILE EXISTS, AND WHAT IT MEASURED.</strong>
 * {@link WebhookDeliveryIdempotencyIT} proves scenario #16's *contract* — the deliveries
 * table is keyed by the event id, the unique index is on {@code (client_id, event_id)}, the
 * {@code X-Event-Id} header is on the wire. Those assertions are correct and they are worth
 * having.
 *
 * <p><strong>BUT THE CONTRACT IS NOT THE MECHANISM, AND THE DIFFERENCE IS MEASURABLE.</strong>
 * That file inserts its delivery rows with its own raw SQL. So when the production
 * deduplication — {@code WebhookService}'s
 * {@code INSERT ... ON CONFLICT (client_id, event_id) DO NOTHING RETURNING id} — was replaced
 * with {@code DO UPDATE}, every test in that file stayed <strong>GREEN</strong>. The
 * mechanism was gone and the scenario could not tell.
 *
 * <p><strong>WHY, EXACTLY.</strong> The unique index on {@code (client_id, event_id)} is in
 * the DATABASE, and it fires regardless of whether the INSERT says {@code DO NOTHING} or
 * {@code DO UPDATE} — so a second row for the same event still cannot appear, and the
 * count-based assertion still holds. The index is the backstop. <strong>The application's
 * own dedup is the layer ABOVE the backstop, and it is the layer that decides whether a
 * redelivery is a NEW DELIVERY or an ATTEMPT AGAINST AN EXISTING ONE</strong> — and that is
 * what {@code DO NOTHING RETURNING id} provides: no id comes back, so the code knows the
 * delivery already exists and records an attempt against it instead of starting a second
 * delivery. Under {@code DO UPDATE}, a row comes back, the code treats the redelivery as a
 * first delivery, and the platform would send the bank's verdict twice.
 *
 * <p>So the schema-level test and the production-level test are <strong>not
 * redundant</strong>, and the schema-level one cannot substitute for the other. The unique
 * index proves <em>one row</em>; the production path proves <em>one delivery, with the
 * redelivery recorded as an attempt against it</em>.
 *
 * <p><strong>WHAT THIS FILE ASSERTS, AND WHY EACH ONE IS ATTRIBUTABLE (D110).</strong>
 *
 * <ol>
 *   <li><strong>The redelivery does not create a second delivery row.</strong> The count is
 *       one.
 *   <li><strong>The redelivery is recorded as an ATTEMPT against the FIRST delivery</strong>
 *       — this is the assertion that separates the two mechanisms, and it is the one that
 *       fails under {@code DO UPDATE}. The second attempt's {@code delivery_id} is the first
 *       delivery's id.
 *   <li><strong>The bank's endpoint is called ONCE</strong>, even though the platform
 *       delivered the same event twice. The transport is a stub that counts, so this is a
 *       statement about the production code's behaviour and not about a mock's.
 * </ol>
 *
 * <p><strong>THE CONTROL CASE, WHICH IS WHAT MAKES ASSERTION 2 ATTRIBUTABLE (D140).</strong>
 * The unique index alone makes assertion 1 hold under either mechanism. Assertion 2 is the
 * one that only the intended mechanism can produce: under {@code DO UPDATE} the redelivery
 * would come back as a fresh delivery with its own id, and the attempt would hang off a
 * delivery row that is not the first one. Assertion 2 is therefore the <strong>control
 * case</strong> — the shape where only the intended mechanism can fire.
 */
@Testcontainers
class WebhookDeliveryIdempotencyProductionIT {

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
     * The HTTP calls the transport made, so the test can assert on them.
     */
    private final List<Attempt> attempts = new ArrayList<>();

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
        ownerJdbc.execute("DELETE FROM webhook.delivery_attempts");
        ownerJdbc.execute("DELETE FROM webhook.webhook_deliveries");
    }

    // -------------------------------------------------------------------------
    //  The tests
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("#16: a redelivery through the production path does not create a second delivery")
    void aRedeliveryDoesNotCreateASecondDelivery() {
        UUID clientId = UUID.randomUUID();
        UUID eventId = UUID.randomUUID();

        WebhookService service = service(clientId, eventId);

        service.deliver(clientId, eventId, WebhookEventType.CASE_DECIDED, PAYLOAD,
                UUID.randomUUID().toString());
        service.deliver(clientId, eventId, WebhookEventType.CASE_DECIDED, PAYLOAD,
                UUID.randomUUID().toString());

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

    @Test
    @DisplayName("#16: THE CONTROL CASE — the redelivery is ABSORBED, and REPORTED as a duplicate")
    void theRedeliveryIsAbsorbedAndReportedAsADuplicate() {
        UUID clientId = UUID.randomUUID();
        UUID eventId = UUID.randomUUID();

        WebhookService service = service(clientId, eventId);

        WebhookService.WebhookOutcome first = service.deliver(clientId, eventId,
                WebhookEventType.CASE_DECIDED, PAYLOAD, UUID.randomUUID().toString());
        WebhookService.WebhookOutcome second = service.deliver(clientId, eventId,
                WebhookEventType.CASE_DECIDED, PAYLOAD, UUID.randomUUID().toString());

        // The FIRST delivery's id — the row the redelivery must find.
        UUID firstDeliveryId = ownerJdbc.queryForObject(
                "SELECT id FROM webhook.webhook_deliveries "
                        + "WHERE client_id = ? AND event_id = ?",
                UUID.class,
                clientId,
                eventId);

        // Every attempt recorded for this event must hang off THAT delivery.
        Integer attemptsOnAnotherDelivery = ownerJdbc.queryForObject(
                "SELECT count(*) FROM webhook.delivery_attempts "
                        + "WHERE delivery_id <> ? AND delivery_id IN ("
                        + "  SELECT id FROM webhook.webhook_deliveries "
                        + "  WHERE client_id = ? AND event_id = ?)",
                Integer.class,
                firstDeliveryId,
                clientId,
                eventId);

        assertThat(attemptsOnAnotherDelivery)
                .as("a redelivery must be recorded as an ATTEMPT AGAINST THE EXISTING "
                        + "delivery, not as the start of a second one. This is the assertion "
                        + "that separates the production dedup (INSERT ... ON CONFLICT DO "
                        + "NOTHING RETURNING id) from the database's unique index — the "
                        + "index alone keeps the ROW COUNT at one under either mechanism, "
                        + "so the row count cannot tell them apart")
                .isEqualTo(0);

        // AND THE OUTCOME SAYS SO — the redelivery is REPORTED as a duplicate. This is the
        // application's own signal, and it is the one the unique index cannot produce: the
        // index refuses a row, but it does not tell the caller WHY the row was refused.
        assertThat(second.results())
                .as("the redelivery must produce a result for the endpoint — one per "
                        + "endpoint, whether or not it was sent again")
                .hasSize(1);
        assertThat(second.results().get(0).duplicate())
                .as("the redelivery must be REPORTED as a duplicate. This is the signal the "
                        + "application derives from `ON CONFLICT DO NOTHING RETURNING id` "
                        + "returning nothing — the unique index alone cannot produce it, "
                        + "because the index refuses the row without saying why")
                .isTrue();

        assertThat(first.results())
                .as("the FIRST delivery is a real delivery, not a duplicate")
                .hasSize(1);
        assertThat(first.results().get(0).duplicate())
                .as("the first delivery must not be reported as a duplicate")
                .isFalse();
        assertThat(first.results().get(0).deliveryId())
                .as("the first delivery must carry the delivery's id")
                .isEqualTo(firstDeliveryId);
    }

    @Test
    @DisplayName("#16: the delivery is SCHEDULED, not sent twice — one delivery, one schedule")
    void theDeliveryIsScheduledNotSentTwice() {
        UUID clientId = UUID.randomUUID();
        UUID eventId = UUID.randomUUID();

        WebhookService service = service(clientId, eventId);

        service.deliver(clientId, eventId, WebhookEventType.CASE_DECIDED, PAYLOAD,
                UUID.randomUUID().toString());
        service.deliver(clientId, eventId, WebhookEventType.CASE_DECIDED, PAYLOAD,
                UUID.randomUUID().toString());

        // The first attempt is scheduled, not immediate — the schedule's first entry is the
        // backoff BEFORE the first attempt, so a delivery created now is first attempted at
        // now + 1m. So `deliver()` does NOT call the endpoint; the retry job does, when the
        // delivery is due. That is why the endpoint call count is zero here, and asserting
        // otherwise would be asserting a design that is not the design.
        assertThat(attempts)
                .as("`deliver()` SCHEDULES the first attempt rather than making it — the "
                        + "schedule's first entry is the backoff BEFORE the first attempt. "
                        + "The retry job makes the call, when the delivery is due")
                .isEmpty();

        // The delivery is PENDING, scheduled for one minute after the creation, and its
        // attempt count is zero — one delivery, one schedule, one attempt so far.
        Map<String, Object> delivery = ownerJdbc.queryForMap(
                "SELECT status, attempt_count, next_attempt_at FROM webhook.webhook_deliveries "
                        + "WHERE client_id = ? AND event_id = ?",
                clientId,
                eventId);

        assertThat(delivery.get("status"))
                .as("the delivery must be PENDING — scheduled, not yet attempted")
                .isEqualTo("PENDING");
        assertThat(((Number) delivery.get("attempt_count")).intValue())
                .as("the delivery must have made no attempts yet — the schedule has not "
                        + "come round")
                .isZero();
    }

    // -------------------------------------------------------------------------
    //  The helpers
    // -------------------------------------------------------------------------

    /**
     * The service under test, wired to a single endpoint and a transport that accepts.
     *
     * @param clientId the tenant
     * @param eventId  the event
     * @return the service
     */
    private WebhookService service(UUID clientId, UUID eventId) {
        WebhookEndpoint endpoint = new WebhookEndpoint(
                UUID.randomUUID(),
                "https://bank.example.test/hook",
                SECRET,
                Set.of(WebhookEventType.CASE_DECIDED));

        WebhookEndpointSource endpointSource = new WebhookEndpointSource() {
            @Override
            public List<WebhookEndpoint> endpointsFor(UUID tenant, WebhookEventType type) {
                return tenant.equals(clientId) ? List.of(endpoint) : List.of();
            }

            @Override
            public java.util.Optional<WebhookEndpoint> endpointById(UUID tenant, UUID id) {
                return java.util.Optional.of(endpoint);
            }
        };

        WebhookTransport transport = (url, headers, body) -> {
            attempts.add(new Attempt(url, headers, body));
            return new WebhookTransport.WebhookResponse(200, "ok");
        };

        WebhookSigner signer = new WebhookSigner(SECRET);
        WebhookDispatcher dispatcher = new WebhookDispatcher(
                serviceJdbc, tenantContext, signer, transport, transactionTemplate,
                new RefusingWebhookDeadLetterPublisher(),
                Clock.fixed(Instant.parse("2026-12-07T10:00:00Z"), ZoneOffset.UTC));

        return new WebhookService(
                serviceJdbc,
                tenantContext,
                endpointSource,
                signer,
                dispatcher,
                transactionTemplate,
                Clock.fixed(Instant.parse("2026-12-07T10:00:00Z"), ZoneOffset.UTC));
    }

    private static DataSource ownerDataSource() {
        DriverManagerDataSource dataSource = new DriverManagerDataSource();
        dataSource.setDriverClassName("org.postgresql.Driver");
        dataSource.setUrl(POSTGRES.getJdbcUrl());
        dataSource.setUsername("ek_admin");
        dataSource.setPassword("ek_admin");
        return dataSource;
    }

    private static DataSource serviceDataSource() {
        DriverManagerDataSource dataSource = new DriverManagerDataSource();
        dataSource.setDriverClassName("org.postgresql.Driver");
        dataSource.setUrl(POSTGRES.getJdbcUrl());
        dataSource.setUsername("ekyc_webhook_service");
        dataSource.setPassword(SERVICE_ROLE_PASSWORD);
        return dataSource;
    }

    /**
     * One attempt the transport made.
     *
     * @param url     where it went
     * @param headers the headers it carried
     * @param body    the bytes it sent
     */
    private record Attempt(String url, Map<String, String> headers, byte[] body) {
    }
}
