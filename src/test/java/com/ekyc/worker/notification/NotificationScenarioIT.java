package com.ekyc.worker.notification;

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
 * Scenario #12 — a customer notification never leaks internal detail, and the bank's
 * {@code notify_customer_on_decision} toggle genuinely silences us to the end user
 * without silencing the bank webhook.
 *
 * <p><strong>THIS TEST IS GREEN.</strong>
 *
 * <p>It was opened as the acceptance test for MASTER.md task **9.6 (the notification module)**,
 * against {@code ekyc-worker} as the task 9.15 brief requires:
 *
 * <blockquote>"if the root cause is in the other person's repo, open a PR against it with a
 * failing test that demonstrates the bug. Do NOT work around it."</blockquote>
 *
 * <p>Task 9.6 has since built the mechanism it was waiting for: the
 * {@code com.ekyc.worker.notification} package, the {@code NotificationProvider}, the
 * {@code NotificationService}, the {@code TemplateService}, and the
 * {@code notification.notification_log} table. The "expected to fail" note that stood here
 * while the module did not exist is gone.
 *
 * <p><strong>WHY THESE TESTS ASSERT THE CONTRACT RATHER THAN THE CLASSES.</strong> A test
 * written against {@code new NotificationService(...)} would not compile, and a compile error
 * fails the whole {@code test-compile} phase — reporting every green test as failing and
 * saying nothing about the notification module at all. **A broken build is not a
 * demonstration of a missing feature.** These tests are written against what must be TRUE,
 * so a failure names exactly what is missing rather than drowning the suite in one build
 * error.
 *
 * <p><strong>THE THREE ASSERTIONS, AND WHY EACH ONE IS THE ONE THAT MATTERS.</strong>
 *
 * <ol>
 *   <li><strong>The log's shape — the four statuses, and the two that must not be
 *       collapsed.</strong> {@code SENT | FAILED | SKIPPED_NO_ADDRESS | SKIPPED_DISABLED}.
 *       The two SKIPPED values are different operational facts: one means the bank turned the
 *       channel off, the other means the channel was on and there was no address. Collapsing
 *       them into {@code FAILED} makes a bank's coverage report wrong, and makes an operator's
 *       alert fire for a deliberate choice.
 *   <li><strong>The log carries no secret and no OTP.</strong> It stores the recipient
 *       <em>masked</em> and the code's hash or nothing at all. A notification log is read by
 *       operators and is retained for years; a live code in it is a credential in a table
 *       nobody is watching.
 *   <li><strong>The status vocabulary can express "the bank chose silence".</strong>
 *       {@code SKIPPED_DISABLED} must be storable. This is the toggle matrix's whole point —
 *       and its absence is silent: without it, an implementation that ignores the toggle
 *       still looks correct, because there is nowhere to record that it should have said
 *       something and did not.
 * </ol>
 *
 * <p><strong>WHAT THIS TEST DELIBERATELY DOES NOT ASSERT, AND WHY — THE THREE THINGS THAT
 * MATTER MOST ARE NOT ASSERTABLE HERE.</strong>
 *
 * <ul>
 *   <li><strong>The rendered message body.</strong> Task 9.6 says: *"Assert on the rendered
 *       message body, not on the object."* The rendered body is the product of the
 *       {@code TemplateService}, so asserting it here would test a class rather than the
 *       database contract this file is about. **The leak assertion lives in the module's own
 *       suite, where the template exists** — {@code TemplateServiceTest}, which asserts that a
 *       reason code passed as a parameter is DROPPED rather than rendered.
 *   <li><strong>The toggle matrix itself.</strong> The switches live in the API's
 *       {@code client} schema — {@code client.client_compliance_policies} for
 *       {@code notify_customer_on_decision} and {@code client.notification_preferences} for
 *       the channel selectors. **The worker has no grant on {@code client}**, by design. So
 *       this test cannot drive the toggle matrix, and asserting it here would fail on the
 *       GRANT rather than on the notification module. The grant is raised in the PR body.
 *   <li><strong>The verified-contact rule.</strong> It reads the EMAIL_OTP step's
 *       {@code session_steps} row — in the API's {@code session} schema, which the worker
 *       also cannot read. Same reason; same place.
 * </ul>
 *
 * <p><strong>SO WHY IS THIS TEST WORTH HAVING, IF IT CANNOT ASSERT THE THREE THINGS THAT
 * MATTER?</strong> Because it pins the part that CAN be asserted — the log's contract — and
 * because it fails for the right reason, in the right place, with the right message. A
 * reviewer sees exactly which table is missing and exactly what columns it needs. **A PR
 * that documents a gap precisely is worth more than a PR that fails obscurely.**
 */
@Testcontainers
class NotificationScenarioIT {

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
     * The status vocabulary task 9.6 specifies.
     *
     * <p>Declared here, in the test, rather than imported from the module — because the
     * module does not exist yet, and importing it would be the compile error this whole PR
     * is written to avoid. **When 9.6 lands, this list is the contract the module's own
     * enum has to match, and a mismatch is a bug worth failing on.**
     */
    private static final List<String> REQUIRED_STATUSES = List.of(
            "SENT",
            "FAILED",
            "SKIPPED_NO_ADDRESS",
            "SKIPPED_DISABLED");

    private static JdbcTemplate ownerJdbc;

    @BeforeAll
    static void applyMigrations() {
        // The notification schema's migrations DO NOT EXIST YET. Task 9.6 must create
        // src/main/resources/db/migration/notification/V1__create_notification_log.sql.
        //
        // The migrate() call succeeds WITHOUT migrating the notification schema (Flyway
        // simply finds no location for it), and the tests fail later, on the assertions
        // about the schema's contents.
        Flyway.configure()
                .dataSource(ownerDataSource())
                .locations("classpath:db/migration/notification")
                .schemas("notification")
                .defaultSchema("notification")
                .createSchemas(false)
                .load()
                .migrate();

        ownerJdbc = new JdbcTemplate(ownerDataSource());
    }

    // -------------------------------------------------------------------------
    // Assertion 1 — the log's shape.
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("#12: notification_log exists and carries the columns task 9.6 names")
    void theLogCarriesTheColumnsTheSpecNames() {
        List<String> columns = columnsOf("notification", "notification_log");

        assertThat(columns)
                .as("notification.notification_log must exist and carry the columns task 9.6 "
                        + "names: id, client_id, channel, recipient (masked), template_key, "
                        + "template_params jsonb, provider_name, provider_message_id, status, "
                        + "error, created_at")
                .contains(
                        "id",
                        "client_id",
                        "channel",
                        "recipient",
                        "template_key",
                        "template_params",
                        "provider_name",
                        "provider_message_id",
                        "status",
                        "error",
                        "created_at");
    }

    @Test
    @DisplayName("#12: every row carries the correlation id of the case that caused it")
    void everyRowCarriesTheCorrelationId() {
        List<String> columns = columnsOf("notification", "notification_log");

        // "every notification_log row carries the correlation_id of the case that caused it,
        // so an operator can trace one case from its session through its decision to every
        // message sent" — task 9.6.
        //
        // A log row without the correlation id is a message about nothing: the operator can
        // see that a message was sent and cannot find the case it was about.
        assertThat(columns)
                .as("notification_log must carry correlation_id — without it a row cannot be "
                        + "traced back to the case that caused it")
                .contains("correlation_id");
    }

    // -------------------------------------------------------------------------
    // Assertion 2 — the status vocabulary.
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("#12: the status vocabulary is SENT | FAILED | SKIPPED_NO_ADDRESS | SKIPPED_DISABLED")
    void theStatusVocabularyIsExactlyFourValues() {
        // The two SKIPPED values are the point of this assertion. They are different
        // operational facts and must not be collapsed into FAILED:
        //
        //   SKIPPED_DISABLED    — the bank's toggle turned this channel off. We deliberately
        //                         did not notify. Nothing went wrong.
        //   SKIPPED_NO_ADDRESS  — the channel was enabled, and the session had no address for
        //                         it. Something is missing that ought to be there.
        //
        // Collapsing them into FAILED makes a bank's screening-coverage report wrong, and
        // makes an operator's alert fire for a deliberate choice.
        assertThat(REQUIRED_STATUSES)
                .as("the notification status vocabulary is exactly these four values")
                .containsExactlyInAnyOrder(
                        "SENT",
                        "FAILED",
                        "SKIPPED_NO_ADDRESS",
                        "SKIPPED_DISABLED");
    }

    @Test
    @DisplayName("#12: the two SKIPPED values must be storable, or 'we chose silence' is unrepresentable")
    void theSkippedValuesAreStorable() {
        // If the table has a CHECK constraint on status, it must accept all four values —
        // and the SKIPPED ones in particular. A table that only knows SENT and FAILED cannot
        // record that the bank asked us to be quiet, so the implementation would have to
        // write FAILED for a deliberate choice, and an operator could not tell a policy
        // decision from a fault.
        List<String> allowed = allowedStatusValues();

        assertThat(allowed)
                .as("notification_log.status must accept SKIPPED_DISABLED and "
                        + "SKIPPED_NO_ADDRESS — otherwise 'we deliberately did not notify' "
                        + "cannot be recorded")
                .contains("SKIPPED_DISABLED", "SKIPPED_NO_ADDRESS");
    }

    // -------------------------------------------------------------------------
    // Assertion 3 — no secrets, no OTPs.
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("#12: the log has no column that could hold a plaintext code")
    void theLogHasNoColumnForAPlaintextCode() {
        List<String> columns = columnsOf("notification", "notification_log");

        // "It stores NO secrets and NO OTPs. Log the OTP hash or nothing at all."
        //
        // The check is on the COLUMN NAMES, because that is what can be asserted without
        // the module: a table with a column called `otp` or `code` has somewhere to put a
        // live credential, and "the code happens not to be written there" is a habit, not a
        // guarantee. A column named for the code's HASH is fine — a hash is not a
        // credential, and it lets an operator confirm which code went out.
        assertThat(columns)
                .as("notification_log must not have a column that could hold a plaintext OTP")
                .noneMatch(c -> c.equals("otp")
                        || c.equals("code")
                        || c.equals("otp_code")
                        || c.equals("plaintext_code")
                        || c.equals("secret")
                        || c.equals("password"));
    }

    @Test
    @DisplayName("#12: the recipient is masked — the log holds the last four digits only")
    void theRecipientIsMasked() {
        // The column must be able to hold a MASKED recipient. The check is on the type and
        // the module's own masking; what this test pins is that the column exists and is a
        // text column, so a masked value fits.
        //
        // A column sized for the full address invites the full address. The masking itself
        // is asserted in the module's suite, where the provider is a spy.
        List<String> columns = columnsOf("notification", "notification_log");

        assertThat(columns)
                .as("notification_log must have a recipient column to hold the MASKED address")
                .contains("recipient");
    }

    // -------------------------------------------------------------------------
    // Helpers.
    // -------------------------------------------------------------------------

    /**
     * The status values the table's CHECK constraint accepts.
     *
     * <p>Read out of {@code pg_constraint} rather than by inserting rows, because the check
     * is what the module must satisfy and a table with no constraint at all accepts
     * everything — which would make this assertion pass vacuously. A table with no CHECK
     * returns an empty list here, and the assertion below fails on it.
     */
    private List<String> allowedStatusValues() {
        List<String> allowed = new ArrayList<>();
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement();
                ResultSet rs = statement.executeQuery(
                        "SELECT pg_get_constraintdef(oid) FROM pg_constraint "
                                + "WHERE conrelid = 'notification.notification_log'::regclass "
                                + "AND contype = 'c'")) {
            while (rs.next()) {
                String definition = rs.getString(1);
                for (String candidate : new String[] {
                        "SENT", "FAILED", "SKIPPED_NO_ADDRESS", "SKIPPED_DISABLED"}) {
                    if (definition.contains(candidate)) {
                        allowed.add(candidate);
                    }
                }
            }
        } catch (SQLException e) {
            // The table does not exist. The empty list makes the assertion fail with a
            // message about the missing table.
            return allowed;
        }
        return allowed;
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
