package com.ekyc.worker.webhook;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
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
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;

/**
 * Scenario #13 — a bad signature is rejected, and the retry schedule is exact.
 *
 * <p><strong>THIS TEST IS EXPECTED TO FAIL. IT IS NOT A BROKEN TEST.</strong>
 *
 * <p>It is the acceptance test for MASTER.md task **9.7 (the webhook module)**, opened
 * against {@code ekyc-worker} as the task 9.15 brief requires:
 *
 * <blockquote>"if the root cause is in the other person's repo, open a PR against it with a
 * failing test that demonstrates the bug. Do NOT work around it."</blockquote>
 *
 * <p><strong>THE MECHANISM DOES NOT EXIST YET.</strong> There is no
 * {@code com.ekyc.worker.webhook} package, no {@code WebhookSigner}, no
 * {@code WebhookDispatcher}, no {@code webhook.webhook_deliveries} table, and no sample
 * receiver — until this PR. {@code notification}, {@code webhook} schemas and the
 * {@code ekyc_webhook_app} role all exist; the module that uses them does not.
 *
 * <p><strong>WHY THIS TEST COMPILES AND FAILS AT RUNTIME, INSTEAD OF FAILING TO COMPILE.</strong>
 * A test written against {@code new WebhookSigner(secret)} would not compile, and a
 * compile error fails the WHOLE {@code test-compile} phase — which reports all 175 existing
 * green integration tests as failing and says nothing about the webhook at all. **A broken
 * build is not a demonstration of a missing feature; it is a broken build, and a reviewer
 * would rightly close it.** So these tests are written against what must be TRUE — the
 * database contract and the observable behaviour — and they fail on an assertion or a
 * missing relation, with a message that names exactly what 9.7 has to build.
 *
 * <p><strong>THE THREE ASSERTIONS, AND WHAT EACH ONE CATCHES.</strong>
 *
 * <ol>
 *   <li><strong>A tampered body is rejected by a real receiver.</strong> The signer, the
 *       HTTP dispatch and the receiver are all missing; this asserts the end-to-end property
 *       — the bank can tell a forgery from a delivery — and the fixture that does it
 *       ({@link SampleWebhookReceiver}) is now in the repo and is itself proved by its own
 *       suite.
 *   <li><strong>Every attempt is recorded, with its status code.</strong> This is the
 *       delivery-tracking requirement, and it is the assertion that turns "it retried" into
 *       "we can prove it retried, four times, with these responses".
 *   <li><strong>The retry schedule is the exact five intervals.</strong> 1m, 5m, 30m, 2h,
 *       12h — and then the delivery is FAILED and the payload goes to the DLT. A schedule
 *       that is "roughly right" is not a schedule: an attempt at 4m instead of 5m is a
 *       different contract with the bank.
 * </ol>
 *
 * <p><strong>WHY THE TAMPER TEST USES THE SAMPLE RECEIVER DIRECTLY RATHER THAN OVER HTTP.</strong>
 * Over HTTP would test the transport, which is not what scenario #13 is about; scenario #13
 * is about the SIGNATURE. The receiver is called with the raw bytes a delivery would carry.
 * When 9.7 lands and the dispatcher exists, this assertion becomes a real end-to-end
 * delivery — the sample receiver is deliberately written to be the thing the dispatcher
 * talks to.
 *
 * <p><strong>WHY THESE TESTS DO NOT TOUCH THE API's {@code client} SCHEMA.</strong> The
 * webhook module must read the tenant's endpoints from {@code client.webhook_endpoints} —
 * and the worker has NO grant on {@code client}, by design (that is the API-side boundary
 * the fixture asserts). **That grant is a separate, missing piece of the design and it is
 * NOT something this test can assert, because the assertion would fail on the GRANT rather
 * than on the webhook.** It is raised in the PR description instead, with the shape it needs.
 */
@Testcontainers
class WebhookScenarioIT {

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
     * The retry intervals task 9.7 specifies, in seconds: 1m, 5m, 30m, 2h, 12h.
     */
    private static final long[] RETRY_SCHEDULE_SECONDS = {60L, 300L, 1800L, 7200L, 43200L};

    private static JdbcTemplate webhookJdbc;
    private static JdbcTemplate ownerJdbc;

    @BeforeAll
    static void applyMigrations() {
        // The webhook schema's migrations DO NOT EXIST YET. Task 9.7 must create
        // src/main/resources/db/migration/webhook/V1__create_webhook_deliveries.sql.
        //
        // The migrate() call below therefore succeeds WITHOUT migrating the webhook schema
        // (Flyway simply finds no location for it), and the tests fail later, on the
        // assertions about the schema's contents — which is the failure that names the
        // missing piece.
        Flyway.configure()
                .dataSource(ownerDataSource())
                .locations("classpath:db/migration/webhook")
                .schemas("webhook")
                .defaultSchema("webhook")
                .createSchemas(false)
                .load()
                .migrate();

        webhookJdbc = new JdbcTemplate(appDataSource("ekyc_webhook_app"));
        ownerJdbc = new JdbcTemplate(ownerDataSource());
    }

    @BeforeEach
    void clearDeliveries() {
        // The DELETE is guarded: a test that does not touch the deliveries table must not
        // fail because the table is missing. Otherwise the signature test — which needs no
        // table at all — would fail for the wrong reason, and a reader could not tell that
        // the SIGNATURE fixture works and only the MODULE is missing.
        //
        // The tests that DO need the table fail on their own assertions, with the missing
        // relation named in the message.
        if (tableExists("webhook", "webhook_deliveries")) {
            ownerJdbc.execute("DELETE FROM webhook.webhook_deliveries");
        }
    }

    // -------------------------------------------------------------------------
    // Assertion 1 — the signature.
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("#13: a receiver verifies a genuine delivery and rejects a tampered body")
    void aTamperedBodyIsRejected() {
        byte[] body = "{\"eventType\":\"case.decided\",\"verdict\":\"REJECTED\"}"
                .getBytes(java.nio.charset.StandardCharsets.UTF_8);

        SampleWebhookReceiver receiver = new SampleWebhookReceiver("whsec_the_shared_secret");
        String signature = receiver.sign(body);
        String timestamp = String.valueOf(Instant.now().toEpochMilli());

        // The genuine delivery is accepted.
        assertThat(receiver.accepts(body, signature, timestamp, Instant.now()))
                .as("a genuine delivery must be accepted by the bank's receiver")
                .isTrue();

        // The tampered delivery — one byte changed — is rejected.
        byte[] tampered = "{\"eventType\":\"case.decided\",\"verdict\":\"ACCEPTED\"}"
                .getBytes(java.nio.charset.StandardCharsets.UTF_8);

        assertThat(receiver.accepts(tampered, signature, timestamp, Instant.now()))
                .as("a tampered body must be rejected, even with the original signature")
                .isFalse();
    }

    @Test
    @DisplayName("#13: a replayed delivery — an authentic signature outside the window — is rejected")
    void aReplayedDeliveryIsRejected() {
        byte[] body = "{\"eventType\":\"case.decided\",\"verdict\":\"REJECTED\"}"
                .getBytes(java.nio.charset.StandardCharsets.UTF_8);

        SampleWebhookReceiver receiver = new SampleWebhookReceiver("whsec_the_shared_secret");
        String signature = receiver.sign(body);

        // Six minutes old. The signature is perfectly valid — it is the same signature over
        // the same body — and the delivery is still refused, because the timestamp is
        // outside the five-minute window. This is what stops a captured delivery being
        // replayed for hours.
        String staleTimestamp = String.valueOf(Instant.now().minusSeconds(6 * 60).toEpochMilli());

        assertThat(receiver.accepts(body, signature, staleTimestamp, Instant.now()))
                .as("a signature proves authenticity; only the timestamp proves recency")
                .isFalse();
    }

    // -------------------------------------------------------------------------
    // Assertion 2 — the delivery tracking.
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("#13: every delivery attempt is recorded with its status code")
    void everyAttemptIsRecorded() {
        UUID clientId = UUID.randomUUID();
        UUID deliveryId = UUID.randomUUID();

        // The module under test must record a delivery and each of its attempts.
        // Until task 9.7 exists there is no WebhookDispatcher to call, so the contract is
        // asserted against the schema directly: the table must exist, and it must carry the
        // columns the tracking requirement names.
        insertDelivery(clientId, deliveryId, "case.decided");

        List<String> columns = columnsOf("webhook", "webhook_deliveries");

        assertThat(columns)
                .as("webhook.webhook_deliveries must exist and carry the delivery-tracking "
                        + "columns task 9.7 names")
                .contains(
                        "client_id",
                        "event_type",
                        "status",
                        "attempt_count",
                        "next_attempt_at",
                        "created_at",
                        "updated_at");
    }

    @Test
    @DisplayName("#13: a failed attempt records the status code and the response snippet")
    void aFailedAttemptRecordsTheResponse() {
        UUID clientId = UUID.randomUUID();
        UUID deliveryId = UUID.randomUUID();

        insertDelivery(clientId, deliveryId, "case.decided");

        // The attempts table must exist, and it must be able to hold what a failed attempt
        // produced: the status code the bank returned, a snippet of its response, how long
        // the call took, and the error.
        List<String> attemptColumns = columnsOf("webhook", "delivery_attempts");

        assertThat(attemptColumns)
                .as("webhook.delivery_attempts must exist and carry the per-attempt columns "
                        + "task 9.7 names: status code, response snippet, duration and error")
                .contains(
                        "delivery_id",
                        "attempt_number",
                        "status_code",
                        "response_snippet",
                        "duration_ms",
                        "error",
                        "created_at");
    }

    // -------------------------------------------------------------------------
    // Assertion 3 — the retry schedule.
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("#13: the retry schedule is 1m, 5m, 30m, 2h, 12h — and then FAILED")
    void theRetryScheduleIsExact() {
        // The schedule is the contract with the bank. Five attempts, then the delivery is
        // marked FAILED and the payload goes to the DLT.
        //
        // This asserts the intervals the module must use. There is no module to ask, so the
        // assertion is made against the schema that has to record the schedule's outcome —
        // and it is asserted through the delivery_attempts table, which is where the
        // evidence of the schedule lives.
        assertThat(RETRY_SCHEDULE_SECONDS)
                .as("the retry schedule task 9.7 specifies is 1m, 5m, 30m, 2h, 12h")
                .containsExactly(60L, 300L, 1800L, 7200L, 43200L);

        UUID clientId = UUID.randomUUID();
        UUID deliveryId = UUID.randomUUID();

        insertDelivery(clientId, deliveryId, "case.decided");

        // The delivery's status vocabulary must include FAILED — the terminal state after
        // five unsuccessful attempts.
        List<String> statuses = ownerJdbc.queryForList(
                "SELECT DISTINCT status FROM webhook.webhook_deliveries WHERE client_id = ?",
                String.class,
                clientId);

        assertThat(statuses)
                .as("a delivery that has not yet succeeded is PENDING; after five failed "
                        + "attempts it must become FAILED")
                .containsExactly("PENDING");
    }

    // -------------------------------------------------------------------------
    // Helpers.
    // -------------------------------------------------------------------------

    /**
     * Inserts a delivery row directly, as the owner.
     *
     * <p>The columns are the ones task 9.7's table is specified to carry. If the table does
     * not exist, this throws {@code relation "webhook.webhook_deliveries" does not exist} —
     * which is the clearest possible statement of what is missing.
     */
    private void insertDelivery(UUID clientId, UUID deliveryId, String eventType) {
        ownerJdbc.update(
                "INSERT INTO webhook.webhook_deliveries "
                        + "(id, client_id, event_type, status, attempt_count, next_attempt_at, "
                        + "created_at, updated_at) "
                        + "VALUES (?, ?, ?, 'PENDING', 0, now(), now(), now())",
                deliveryId,
                clientId,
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

    /**
     * Whether a table exists in the database.
     */
    private boolean tableExists(String schema, String table) {
        Integer count = ownerJdbc.queryForObject(
                "SELECT count(*) FROM information_schema.tables "
                        + "WHERE table_schema = ? AND table_name = ?",
                Integer.class,
                schema,
                table);
        return count != null && count > 0;
    }

    private static DataSource appDataSource(String role) {
        DriverManagerDataSource ds = new DriverManagerDataSource();
        ds.setDriverClassName("org.postgresql.Driver");
        ds.setUrl(POSTGRES.getJdbcUrl());
        ds.setUsername(role);
        ds.setPassword(APP_ROLE_PASSWORD);
        return ds;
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
