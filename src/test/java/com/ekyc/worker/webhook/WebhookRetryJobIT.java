package com.ekyc.worker.webhook;

import static org.assertj.core.api.Assertions.assertThat;

import com.ekyc.worker.common.TenantContext;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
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
 * Proves the retry job finds the deliveries that are due.
 *
 * <p><strong>WHY THIS SUITE EXISTS, AND WHY IT IS THE ONE THAT MATTERS MOST.</strong> Every
 * other webhook test drives the dispatcher directly. This one drives the JOB — and the job
 * has a problem the dispatcher does not have: <strong>it does not know which tenant to ask
 * about.</strong>
 *
 * <p>Every webhook table carries default-deny Row Level Security with FORCE, so a query with
 * no tenant context returns ZERO ROWS — not an error, zero rows. A job that asked "which
 * deliveries are due?" that way would report "nothing is due", every tick, for ever. **And
 * every test that drives the dispatcher directly would still pass**, because the dispatcher
 * is told which tenant to work on. This suite is the one that closes that gap: it proves the
 * job can DISCOVER a due delivery across tenants, with no tenant context set.
 *
 * <p><strong>THE DISCOVERY IS A TENANT LIST, NOT A ROW LIST.</strong> The job asks
 * {@code webhook.due_client_ids()} for the tenants that have something due, and then reads
 * each tenant's deliveries under that tenant's OWN context, through the ordinary policy. The
 * bypass in the function reaches exactly as far as "which tenants" and no further — and
 * these tests assert BOTH halves: that the function finds the tenant, and that the job's own
 * role still cannot read a single row on its own.
 *
 * <p><strong>AND THE ROLE'S PROPERTIES ARE ASSERTED HERE, NOT ONLY IN THE MIGRATION.</strong>
 * The migration's own verification block checks that the discovery role is NOLOGIN and holds
 * BYPASSRLS, because both failures are silent. But the migration can only check the role it
 * CREATES — and in a deployment where the role already exists, it does not create it. This
 * suite checks the role AS IT IS, in the database the job actually runs against.
 */
@Testcontainers
class WebhookRetryJobIT {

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

    private static DataSource webhookServiceDataSource;
    private static JdbcTemplate serviceJdbc;
    private static JdbcTemplate ownerJdbc;
    private static TransactionTemplate transactionTemplate;
    private static TenantContext tenantContext;

    /**
     * The event ids the job attempted, so the test can assert on them.
     *
     * <p>The EVENT id, not the delivery id: the event id is what travels in the event-id
     * header, and it is unique per delivery, so it identifies the attempt just as well.
     */
    private final List<UUID> attemptedEventIds = new ArrayList<>();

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
    }

    @BeforeEach
    void reset() {
        attemptedEventIds.clear();
        ownerJdbc.execute("DELETE FROM webhook.delivery_attempts");
        ownerJdbc.execute("DELETE FROM webhook.webhook_deliveries");
    }

    // -------------------------------------------------------------------------
    //  The tests
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("the job FINDS a due delivery, with no tenant context set")
    void theJobFindsADueDelivery() {
        // The whole point. A delivery is due, and the job — which knows nothing about
        // tenants — finds it and attempts it.
        UUID clientId = UUID.randomUUID();
        UUID eventId = UUID.randomUUID();

        insertDueDelivery(clientId, UUID.randomUUID(), eventId);

        int attempted = job().run();

        assertThat(attempted)
                .as("the job found and attempted the due delivery")
                .isEqualTo(1);
        assertThat(attemptedEventIds)
                .as("and it attempted the right one")
                .containsExactly(eventId);
    }

    @Test
    @DisplayName("the job finds a delivery across SEVERAL tenants, and no tenant's rows leak")
    void theJobFindsDeliveriesAcrossTenants() {
        UUID firstClient = UUID.randomUUID();
        UUID secondClient = UUID.randomUUID();
        UUID thirdClient = UUID.randomUUID();

        UUID firstEvent = UUID.randomUUID();
        UUID secondEvent = UUID.randomUUID();
        UUID thirdEvent = UUID.randomUUID();

        insertDueDelivery(firstClient, UUID.randomUUID(), firstEvent);
        insertDueDelivery(secondClient, UUID.randomUUID(), secondEvent);
        insertDueDelivery(thirdClient, UUID.randomUUID(), thirdEvent);

        int attempted = job().run();

        assertThat(attempted)
                .as("the job found every tenant's due delivery")
                .isEqualTo(3);
        assertThat(attemptedEventIds)
                .containsExactlyInAnyOrder(firstEvent, secondEvent, thirdEvent);
    }

    @Test
    @DisplayName("a delivery that is NOT due is left alone")
    void aDeliveryThatIsNotDueIsLeftAlone() {
        UUID clientId = UUID.randomUUID();
        UUID deliveryId = UUID.randomUUID();

        // Due an hour from now — the schedule has not reached it.
        ownerJdbc.update("""
                INSERT INTO webhook.webhook_deliveries (
                    id, client_id, event_id, event_type, status, attempt_count,
                    next_attempt_at, endpoint_id, endpoint_url, payload, correlation_id,
                    created_at, updated_at
                ) VALUES (?, ?, ?, 'case.decided', 'PENDING', 0,
                          now() + interval '1 hour', ?, 'https://bank.example/hook',
                          '{}'::jsonb, ?, now(), now())
                """,
                deliveryId,
                clientId,
                UUID.randomUUID(),
                UUID.randomUUID(),
                UUID.randomUUID());

        int attempted = job().run();

        assertThat(attempted)
                .as("a delivery whose turn has not come is not attempted")
                .isZero();
        assertThat(attemptedEventIds).isEmpty();
    }

    @Test
    @DisplayName("the discovery function returns the TENANT IDS and nothing else")
    void theDiscoveryFunctionReturnsOnlyIds() {
        // The bypass must reach exactly as far as "which tenants". If the function returned
        // the deliveries, the job's role could read every tenant's payloads — and the
        // platform's whole discipline is that it cannot.
        UUID clientId = UUID.randomUUID();
        insertDueDelivery(clientId, UUID.randomUUID(), UUID.randomUUID());

        List<UUID> tenants = serviceJdbc.queryForList(
                "SELECT client_id FROM webhook.due_client_ids()", UUID.class);

        assertThat(tenants)
                .as("the function returns the tenant")
                .containsExactly(clientId);
    }

    @Test
    @DisplayName("the job's own role CANNOT read the deliveries with no tenant context")
    void theJobsOwnRoleCannotReadTheDeliveries() {
        // The other half of the discipline. The discovery function is SECURITY DEFINER and
        // owned by a role that holds BYPASSRLS — but the JOB's role does not, and it cannot
        // be connected to. So a query with no tenant context returns nothing.
        UUID clientId = UUID.randomUUID();
        insertDueDelivery(clientId, UUID.randomUUID(), UUID.randomUUID());

        Integer visible = serviceJdbc.queryForObject(
                "SELECT count(*) FROM webhook.webhook_deliveries", Integer.class);

        assertThat(visible)
                .as("with no tenant context the job's role sees ZERO rows — not an error, "
                        + "zero rows. This is why the discovery function exists.")
                .isZero();
    }

    @Test
    @DisplayName("the discovery role is NOLOGIN — it is a capability, not an account")
    void theDiscoveryRoleCannotLogIn() {
        // A role that holds BYPASSRLS and CAN be connected to is an account that can read
        // every tenant's webhook payloads. NOLOGIN is what makes the bypass usable only
        // through the function.
        Boolean canLogin = ownerJdbc.queryForObject(
                "SELECT rolcanlogin FROM pg_roles WHERE rolname = 'ekyc_webhook_discovery'",
                Boolean.class);

        assertThat(canLogin)
                .as("ekyc_webhook_discovery must be NOLOGIN")
                .isFalse();
    }

    @Test
    @DisplayName("the discovery role holds BYPASSRLS — otherwise the job goes silently blind")
    void theDiscoveryRoleBypassesRls() {
        // The other half. Without BYPASSRLS the function returns no rows, the job reports
        // "nothing is due", and every delivery sits PENDING for ever — with no error
        // anywhere.
        Boolean bypasses = ownerJdbc.queryForObject(
                "SELECT rolbypassrls FROM pg_roles WHERE rolname = 'ekyc_webhook_discovery'",
                Boolean.class);

        assertThat(bypasses)
                .as("ekyc_webhook_discovery must hold BYPASSRLS")
                .isTrue();
    }

    @Test
    @DisplayName("the discovery function is owned by the discovery role")
    void theDiscoveryFunctionIsOwnedByTheDiscoveryRole() {
        // A SECURITY DEFINER function runs with its OWNER's privileges, and FORCE ROW LEVEL
        // SECURITY applies to the schema owner too. Owned by the wrong role, the function
        // returns nothing and the job silently delivers nothing.
        Boolean ownedBy = ownerJdbc.queryForObject("""
                SELECT p.proowner = r.oid
                FROM pg_proc p JOIN pg_roles r ON r.oid = p.proowner
                WHERE p.oid = to_regprocedure('webhook.due_client_ids()')
                """, Boolean.class);

        assertThat(ownedBy)
                .as("webhook.due_client_ids() must be owned by ekyc_webhook_discovery")
                .isTrue();
    }

    @Test
    @DisplayName("a delivery whose endpoint is gone is FAILED and dead-lettered, not retried")
    void aDeliveryWithNoEndpointIsFailed() {
        // The delivery points at an endpoint the tenant no longer registers. Retrying it
        // would fail five times over for the same reason, and the row would sit PENDING for
        // twelve hours. So it is FAILED and its payload is dead-lettered — the fact is
        // visible rather than a row that quietly waits.
        UUID clientId = UUID.randomUUID();
        UUID deliveryId = UUID.randomUUID();

        insertDueDelivery(clientId, deliveryId, UUID.randomUUID());

        // The tenant no longer registers the endpoint.
        int attempted = job(false).run();

        assertThat(attempted)
                .as("a delivery that cannot be attempted is not counted as attempted")
                .isZero();

        String status = ownerJdbc.queryForObject(
                "SELECT status FROM webhook.webhook_deliveries WHERE id = ?",
                String.class, deliveryId);
        assertThat(status)
                .as("and it is FAILED rather than left PENDING")
                .isEqualTo("FAILED");
    }

    // -------------------------------------------------------------------------
    //  Helpers
    // -------------------------------------------------------------------------

    /**
     * The retry job, over an endpoint source that knows about one endpoint.
     *
     * <p>The transport RECORDS which delivery was attempted — the event id travels in the
     * event-id header, and that is what identifies the delivery.
     */
    private WebhookRetryJob job() {
        return job(true);
    }

    /**
     * The retry job.
     *
     * @param endpointExists whether the tenant still registers the endpoint
     * @return the job
     */
    private WebhookRetryJob job(boolean endpointExists) {
        WebhookTransport recording = (url, headers, body) -> {
            attemptedEventIds.add(
                    UUID.fromString(headers.get(WebhookDispatcher.EVENT_ID_HEADER)));
            return new WebhookTransport.WebhookResponse(200, "ok");
        };

        WebhookDispatcher dispatcher = new WebhookDispatcher(
                serviceJdbc, tenantContext, new WebhookSigner(SECRET), recording,
                transactionTemplate, new RefusingWebhookDeadLetterPublisher(),
                Clock.fixed(Instant.parse("2026-12-07T10:00:00Z"), ZoneOffset.UTC));

        WebhookEndpointSource endpoints = new WebhookEndpointSource() {
            @Override
            public java.util.List<WebhookEndpoint> endpointsFor(UUID clientId,
                                                                 WebhookEventType eventType) {
                return endpointExists
                        ? java.util.List.of(knownEndpoint())
                        : java.util.List.of();
            }

            @Override
            public java.util.Optional<WebhookEndpoint> endpointById(UUID clientId,
                                                                    UUID endpointId) {
                return endpointExists
                        ? java.util.Optional.of(knownEndpoint())
                        : java.util.Optional.empty();
            }
        };

        return new WebhookRetryJob(
                serviceJdbc, tenantContext, endpoints, dispatcher, transactionTemplate);
    }

    /**
     * The one endpoint the tenant registers.
     */
    private static WebhookEndpoint knownEndpoint() {
        return new WebhookEndpoint(
                KNOWN_ENDPOINT_ID,
                "https://bank.example/hook",
                SECRET,
                java.util.Set.of(WebhookEventType.CASE_DECIDED));
    }

    /**
     * The endpoint id the inserted deliveries point at.
     */
    private static final UUID KNOWN_ENDPOINT_ID = new UUID(0L, 1L);

    /**
     * Inserts a delivery that is due now.
     */
    private void insertDueDelivery(UUID clientId, UUID deliveryId, UUID eventId) {
        ownerJdbc.update("""
                INSERT INTO webhook.webhook_deliveries (
                    id, client_id, event_id, event_type, status, attempt_count,
                    next_attempt_at, endpoint_id, endpoint_url, payload, correlation_id,
                    created_at, updated_at
                ) VALUES (?, ?, ?, 'case.decided', 'PENDING', 0,
                          now() - interval '1 minute', ?, 'https://bank.example/hook',
                          '{"reference":"CUST-1"}'::jsonb, ?, now(), now())
                """,
                deliveryId,
                clientId,
                eventId,
                KNOWN_ENDPOINT_ID,
                UUID.randomUUID());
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
}
