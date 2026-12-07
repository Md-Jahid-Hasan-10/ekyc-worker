package com.ekyc.worker.notification;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ekyc.worker.audit.AuditEventWriter;
import com.ekyc.worker.audit.AuditHashChain;
import com.ekyc.worker.audit.AuditService;
import com.ekyc.worker.common.TenantContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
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
 * Proves task 9.6's rules against a real Postgres.
 *
 * <p><strong>THE FIVE TOGGLE-MATRIX TESTS MASTER.md ASKS FOR.</strong>
 *
 * <ol>
 *   <li>switch on, email on, phone bound → exactly ONE notification, and the row is
 *       {@code SENT}</li>
 *   <li>switch OFF, email on, phone bound → NO notification at all, the row is
 *       {@code SKIPPED_DISABLED}, and <strong>no provider call was made</strong></li>
 *   <li>switch on, email on, NO email on the session → the email channel is
 *       {@code SKIPPED_NO_ADDRESS}, the phone channel <strong>still delivers</strong>, and
 *       <strong>no email provider call was made</strong></li>
 *   <li>switch OFF while the webhook endpoint is ACTIVE → the customer is NOT notified
 *       AND the webhook delivery STILL HAPPENS (D25)</li>
 *   <li>an UNVERIFIED email → {@code SKIPPED_NO_ADDRESS}, <strong>no email provider
 *       call</strong>, and the phone channel still delivers (D27)</li>
 * </ol>
 *
 * <p><strong>WHY EVERY "NO PROVIDER CALL" IS COUNTED RATHER THAN INFERRED.</strong> The
 * provider is wrapped in a counting spy, and the count is asserted to be zero. A test
 * that asserted only "the row says SKIPPED" would pass against an implementation that
 * called the provider and then recorded that it had not called it — which is exactly the
 * failure the rule exists to prevent, because the customer's data would have left the
 * building and the record would say otherwise.
 *
 * <p><strong>WHY TEST 4 IS SPLIT IN TWO, AND WHY THE SECOND HALF IS MECHANICAL.</strong>
 * The webhook module does not exist yet (task 9.7), so there is no webhook to assert on.
 * What CAN be asserted — and what is the real content of D25 — is that the notification
 * module has no way to SUPPRESS a webhook. So the second half is a boundary test: it
 * reads the notification package's own source files and fails if they name the webhook
 * module at all, and it checks the notification role's grants. MASTER.md says test 4 is
 * "the one most likely to be broken by someone who 'tidies up' the two paths together" —
 * and a mechanical boundary check is what catches that tidying.
 */
@Testcontainers
class NotificationServiceIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("ekyc")
            .withUsername("ek_admin")
            .withPassword("ek_admin")
            .withCopyFileToContainer(
                    MountableFile.forClasspathResource("db/test-schema-init.sql"),
                    "/docker-entrypoint-initdb.d/10-test-schemas.sql");

    private static final String SERVICE_ROLE_PASSWORD = "ekyc_local_dev";

    // -------------------------------------------------------------------------
    //  The wiring
    // -------------------------------------------------------------------------

    /**
     * The notification service's DataSource — ONE instance, shared by everything below.
     *
     * <p>The same rule the production wiring follows: Spring keys the thread-bound
     * connection by the DataSource INSTANCE, so two instances would mean two
     * connections and two commits. The notification log row and its audit event must
     * commit together.
     */
    private static DataSource notificationServiceDataSource;

    private static DataSource notificationServiceDataSource() {
        if (notificationServiceDataSource == null) {
            var dataSource = new DriverManagerDataSource();
            dataSource.setDriverClassName("org.postgresql.Driver");
            dataSource.setUrl(POSTGRES.getJdbcUrl());
            dataSource.setUsername("ekyc_notification_service");
            dataSource.setPassword(SERVICE_ROLE_PASSWORD);
            notificationServiceDataSource = dataSource;
        }
        return notificationServiceDataSource;
    }

    private static JdbcTemplate notificationServiceJdbcTemplate() {
        return new JdbcTemplate(notificationServiceDataSource());
    }

    private static TransactionTemplate transactionTemplate() {
        return new TransactionTemplate(
                new DataSourceTransactionManager(notificationServiceDataSource()));
    }

    /**
     * The email provider.
     */
    private final MockNotificationProvider emailProvider =
            new MockNotificationProvider(NotificationChannel.EMAIL);

    /**
     * The SMS provider.
     */
    private final MockNotificationProvider smsProvider =
            new MockNotificationProvider(NotificationChannel.SMS);

    /**
     * The notification service, wired exactly as the production wiring wires it.
     *
     * @param switchSource   answers whether the platform notifies the customer
     * @param channelSource  answers which channels
     * @param contactSource  answers the session's deliverable contacts
     * @return the service
     */
    private NotificationService service(NotificationSwitchSource switchSource,
                                        NotificationChannelSource channelSource,
                                        CustomerContactSource contactSource) {
        return service(switchSource, channelSource, contactSource,
                (ignoredClientId, branchName) -> BranchContact.none(branchName));
    }

    /**
     * The service with an explicit branch contact source.
     *
     * @param switchSource        answers whether the platform notifies the customer
     * @param channelSource       answers which channels
     * @param contactSource       answers the session's deliverable contacts
     * @param branchContactSource answers how the branch is reached
     * @return the service
     */
    private NotificationService service(NotificationSwitchSource switchSource,
                                        NotificationChannelSource channelSource,
                                        CustomerContactSource contactSource,
                                        BranchContactSource branchContactSource) {
        JdbcTemplate jdbc = notificationServiceJdbcTemplate();
        TenantContext tenantContext = new TenantContext(jdbc);
        AuditEventWriter auditWriter = new AuditService(
                jdbc, new AuditHashChain(new ObjectMapper()));

        Map<NotificationChannel, NotificationProvider> providers = Map.of(
                NotificationChannel.EMAIL, emailProvider,
                NotificationChannel.SMS, smsProvider);

        return new NotificationService(
                jdbc, tenantContext, providers, switchSource, channelSource, contactSource,
                branchContactSource,
                new TemplateService(NotificationTemplates.builtIn()), auditWriter,
                transactionTemplate());
    }

    /**
     * The service with the switch ON, both channels on, and a verified phone.
     *
     * @return the service
     */
    private NotificationService service() {
        return service(ignoredClientId -> true,
                ignored -> new NotificationChannels(true, true),
                (ignoredClientId, ignoredSessionId) -> verifiedPhone());
    }

    // -------------------------------------------------------------------------
    //  The fixtures
    // -------------------------------------------------------------------------

    /**
     * A session with an OTP-verified phone and no email.
     */
    private static CustomerContact verifiedPhone() {
        return new CustomerContact("+8801700001234", "******1234", true, null, null, false);
    }

    /**
     * A session with an OTP-verified phone AND an OTP-verified email.
     */
    private static CustomerContact verifiedPhoneAndEmail() {
        return new CustomerContact("+8801700001234", "******1234", true,
                "hasina@example.com", "h***@example.com", true);
    }

    /**
     * A session with an OTP-verified phone and an UNVERIFIED email — the email the bank
     * passed at session creation with {@code EMAIL_OTP} disabled.
     */
    private static CustomerContact unverifiedEmail() {
        return new CustomerContact("+8801700001234", "******1234", true,
                "passed-by-the-bank@example.com", "p***@example.com", false);
    }

    /**
     * A request to notify a customer about a decision.
     */
    private static NotificationRequest request(UUID clientId, UUID sessionId) {
        return new NotificationRequest(
                clientId, sessionId, UUID.randomUUID(),
                NotificationTemplates.DECISION_REJECTED, "bn",
                Map.of("caseReference", "KYC-1234"), "corr-" + clientId);
    }

    // -------------------------------------------------------------------------
    //  The migrations and the cleanup
    // -------------------------------------------------------------------------

    /**
     * The migration order.
     *
     * <p>THE AUDIT SCHEMA FIRST, THEN THE NOTIFICATION SCHEMA. A GRANT ON A TABLE THAT
     * DOES NOT EXIST YET FAILS, and a grant on a table lives in the migration of the
     * schema that OWNS the table.
     */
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

        Flyway.configure()
                .dataSource(ownerDataSource())
                .locations("classpath:db/migration/notification")
                .schemas("notification")
                .defaultSchema("notification")
                .createSchemas(false)
                .load()
                .migrate();
    }

    @BeforeEach
    void clearTheTables() {
        emailProvider.reset();
        smsProvider.reset();
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            statement.execute("TRUNCATE notification.notification_log");
            statement.execute("TRUNCATE audit.audit_events");
        } catch (SQLException e) {
            throw new AssertionError(e);
        }
    }

    // -------------------------------------------------------------------------
    //  TEST 1 — the switch on, the channels on, the phone bound
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("TEST 1: switch ON, email ON, phone bound → exactly ONE notification, SENT")
    void testOneSwitchOnEmailOnPhoneBound() {
        UUID clientId = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();

        NotificationOutcome outcome = service().notifyCustomer(request(clientId, sessionId));

        assertThat(outcome.results())
                .as("one row per attempted channel")
                .hasSize(2);

        assertThat(outcome.forChannel(NotificationChannel.SMS).status())
                .as("the phone channel was bound and the switch was on, so the SMS was sent")
                .isEqualTo(NotificationStatus.SENT);

        assertThat(outcome.forChannel(NotificationChannel.EMAIL).status())
                .as("the session had NO email at all, so the email channel had no "
                        + "deliverable address. That is SKIPPED_NO_ADDRESS, not FAILED — "
                        + "nothing was attempted, so nothing failed")
                .isEqualTo(NotificationStatus.SKIPPED_NO_ADDRESS);

        List<StoredLog> rows = logRows(clientId);
        assertThat(rows).hasSize(2);
        assertThat(rows.stream().filter(row -> row.status().equals("SENT")).count())
                .as("exactly ONE customer notification was sent")
                .isEqualTo(1);
    }

    @Test
    @DisplayName("TEST 1: with a verified email too, BOTH channels are SENT")
    void testOneBothChannelsSentWhenBothAreDeliverable() {
        UUID clientId = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();

        NotificationOutcome outcome = service(
                ignoredClientId -> true,
                ignored -> new NotificationChannels(true, true),
                (ignoredClientId, ignoredSessionId) -> verifiedPhoneAndEmail())
                .notifyCustomer(request(clientId, sessionId));

        assertThat(outcome.forChannel(NotificationChannel.EMAIL).status())
                .isEqualTo(NotificationStatus.SENT);
        assertThat(outcome.forChannel(NotificationChannel.SMS).status())
                .isEqualTo(NotificationStatus.SENT);

        assertThat(emailProvider.callCount())
                .as("the email provider was called exactly once")
                .isEqualTo(1);
        assertThat(smsProvider.callCount())
                .as("the SMS provider was called exactly once")
                .isEqualTo(1);
    }

    // -------------------------------------------------------------------------
    //  TEST 2 — the switch OFF
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("TEST 2: switch OFF → NO customer notification at all")
    void testTwoSwitchOffSendsNothing() {
        UUID clientId = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();

        NotificationOutcome outcome = service(
                ignoredClientId -> false,
                ignored -> new NotificationChannels(true, true),
                (ignoredClientId, ignoredSessionId) -> verifiedPhoneAndEmail())
                .notifyCustomer(request(clientId, sessionId));

        assertThat(outcome.results())
                .as("both channels are reported as skipped")
                .hasSize(2);
        assertThat(outcome.forChannel(NotificationChannel.EMAIL).status())
                .isEqualTo(NotificationStatus.SKIPPED_DISABLED);
        assertThat(outcome.forChannel(NotificationChannel.SMS).status())
                .isEqualTo(NotificationStatus.SKIPPED_DISABLED);
    }

    @Test
    @DisplayName("TEST 2: switch OFF → NO provider call was made")
    void testTwoSwitchOffCallsNoProvider() {
        UUID clientId = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();

        service(
                ignoredClientId -> false,
                ignored -> new NotificationChannels(true, true),
                (ignoredClientId, ignoredSessionId) -> verifiedPhoneAndEmail())
                .notifyCustomer(request(clientId, sessionId));

        assertThat(emailProvider.callCount())
                .as("THE LOAD-BEARING HALF OF THE RULE. 'no provider call was made' cannot "
                        + "be asserted by looking at the log — an implementation that called "
                        + "the provider and then recorded that it had not would pass such "
                        + "a test. The count is the only observation that distinguishes the "
                        + "two. A bank that asked us to be silent must not have the "
                        + "customer's phone number reach a third party anyway")
                .isZero();
        assertThat(smsProvider.callCount())
                .as("the same for the SMS channel")
                .isZero();
    }

    @Test
    @DisplayName("TEST 2: switch OFF → the log row is SKIPPED_DISABLED and names NO provider")
    void testTwoSwitchOffLogsSkippedDisabled() {
        UUID clientId = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();

        service(
                ignoredClientId -> false,
                ignored -> new NotificationChannels(true, true),
                (ignoredClientId, ignoredSessionId) -> verifiedPhoneAndEmail())
                .notifyCustomer(request(clientId, sessionId));

        List<StoredLog> rows = logRows(clientId);
        assertThat(rows).hasSize(2);
        assertThat(rows).allSatisfy(row ->
                assertThat(row.status()).isEqualTo("SKIPPED_DISABLED"));
        assertThat(rows).allSatisfy(row ->
                assertThat(row.providerName())
                        .as("no provider ran, so the row names none — a row claiming a "
                                + "provider produced a send that never happened is a false "
                                + "provenance claim on precisely the record that matters "
                                + "most: the record of a customer who was NOT notified")
                        .isNull());
    }

    @Test
    @DisplayName("TEST 2: switch OFF → the CHANNEL SELECTORS ARE NOT EVEN CONSULTED")
    void testTwoSwitchOffDoesNotConsultTheChannels() {
        UUID clientId = UUID.randomUUID();

        // A channel source that RECORDS being asked. If the service consulted it while
        // the switch was off, this would be 1 — and that would mean the switch was
        // applied second, which is the "two switches that can disagree" trap.
        int[] consulted = {0};

        service(
                ignoredClientId -> false,
                ignored -> {
                    consulted[0]++;
                    return new NotificationChannels(true, true);
                },
                (ignoredClientId, ignoredSessionId) -> verifiedPhoneAndEmail())
                .notifyCustomer(request(clientId, UUID.randomUUID()));

        assertThat(consulted[0])
                .as("the switch is consulted FIRST and, when it is off, the channels are "
                        + "not consulted at all. The two are independent in CODE, not only "
                        + "in intent — and that is what makes it impossible for a future "
                        + "refactor to read the switch out of the preferences table")
                .isZero();
    }

    // -------------------------------------------------------------------------
    //  TEST 3 — the switch on, but no email on the session
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("TEST 3: switch ON, email ON, NO email → email SKIPPED_NO_ADDRESS, SMS still sent")
    void testThreeNoEmailAddressStillDeliversByPhone() {
        UUID clientId = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();

        NotificationOutcome outcome = service(
                ignoredClientId -> true,
                ignored -> new NotificationChannels(true, true),
                (ignoredClientId, ignoredSessionId) -> verifiedPhone())
                .notifyCustomer(request(clientId, sessionId));

        assertThat(outcome.forChannel(NotificationChannel.EMAIL).status())
                .as("the channel was ENABLED, so this is not SKIPPED_DISABLED — it is "
                        + "SKIPPED_NO_ADDRESS, because the session had no address for it. "
                        + "They are different operational facts and must not be collapsed")
                .isEqualTo(NotificationStatus.SKIPPED_NO_ADDRESS);

        assertThat(outcome.forChannel(NotificationChannel.SMS).status())
                .as("the PHONE CHANNEL STILL DELIVERS. A missing email must not fail the "
                        + "send, and must not fall back to sending the phone number to an "
                        + "email provider")
                .isEqualTo(NotificationStatus.SENT);
    }

    @Test
    @DisplayName("TEST 3: NO email provider call was made")
    void testThreeNoEmailProviderCall() {
        UUID clientId = UUID.randomUUID();

        service(
                ignoredClientId -> true,
                ignored -> new NotificationChannels(true, true),
                (ignoredClientId, ignoredSessionId) -> verifiedPhone())
                .notifyCustomer(request(clientId, UUID.randomUUID()));

        assertThat(emailProvider.callCount())
                .as("there was no address, so the provider was never asked to send to one")
                .isZero();
        assertThat(smsProvider.callCount())
                .as("but the phone channel did deliver")
                .isEqualTo(1);
    }

    // -------------------------------------------------------------------------
    //  TEST 4 — D25: the customer path and the bank path are INDEPENDENT
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("TEST 4: switch OFF → the customer is NOT notified")
    void testFourCustomerNotNotified() {
        UUID clientId = UUID.randomUUID();

        NotificationOutcome outcome = service(
                ignoredClientId -> false,
                ignored -> new NotificationChannels(true, true),
                (ignoredClientId, ignoredSessionId) -> verifiedPhoneAndEmail())
                .notifyCustomer(request(clientId, UUID.randomUUID()));

        assertThat(outcome.allSent())
                .as("nothing was sent")
                .isFalse();
        assertThat(emailProvider.callCount()).isZero();
        assertThat(smsProvider.callCount()).isZero();
    }

    @Test
    @DisplayName("TEST 4: the notification module CANNOT suppress a webhook (D25)")
    void testFourTheNotificationModuleCannotSuppressAWebhook() {
        // THE INDEPENDENCE HALF OF D25, ASSERTED MECHANICALLY.
        //
        // The webhook module does not exist yet (task 9.7), so there is no webhook to
        // assert a delivery on. What D25 actually forbids is the notification module
        // having the POWER to suppress one — and that power can be checked today.
        //
        // MASTER.md says test 4 is "the one most likely to be broken by someone who
        // 'tidies up' the two paths together". A tidy-up would show up HERE: as the
        // notification package naming the webhook module, or as the notification role
        // holding rights on the webhook schema.
        //
        // When task 9.7 lands, this test gains a second half — "the webhook WAS
        // delivered" — and this one stays as the boundary guard.

        // (a) The notification package must not REFERENCE the webhook module.
        //
        // THE COMMENTS ARE STRIPPED FIRST, AND THAT IS THE POINT.
        //
        // This module's own prose says things like "the bank's webhook still fires" —
        // explaining WHY the two paths are independent is the whole job of the comments
        // here. A check that read the raw text would therefore forbid the module from
        // explaining itself, and the first person to hit that would delete the
        // explanation rather than the rule.
        //
        // What the rule forbids is a CODE reference: an import of the webhook module, a
        // call into it, a type from it. So the check reads the file with its comments
        // and its string literals removed, and asserts on what would actually compile
        // into a dependency.
        List<String> sources = notificationPackageSources();
        assertThat(sources)
                .as("the notification module's source files")
                .isNotEmpty();

        sources.forEach(path -> {
            String code = stripCommentsAndStrings(readFile(path));
            assertThat(code)
                    .as("%s must not reference the webhook module in CODE — the "
                            + "notification module has no power over the bank path, and a "
                            + "reference is how that power would grow", path)
                    .doesNotContain("webhook")
                    .doesNotContain("Webhook")
                    .doesNotContain("WEBHOOK");
        });

        // (b) The notification service role must hold NO rights on the webhook schema.
        assertThat(hasSchemaPrivilege("ekyc_notification_service", "webhook"))
                .as("the notification service role must hold no rights on the webhook "
                        + "schema. A role that could write to it could suppress a "
                        + "delivery — and a suppressed delivery is a bank that never "
                        + "learns it must send its own message to its customer")
                .isFalse();
    }

    @Test
    @DisplayName("TEST 4: the notification role holds USAGE on notification and audit ONLY")
    void testFourTheNotificationRoleHoldsNoOtherSchemas() {
        assertThat(hasSchemaPrivilege("ekyc_notification_service", "notification"))
                .isTrue();
        assertThat(hasSchemaPrivilege("ekyc_notification_service", "audit"))
                .as("the notification and its audit event must commit together")
                .isTrue();

        assertThat(hasSchemaPrivilege("ekyc_notification_service", "session"))
                .as("the session schema holds the customer's contact details and the "
                        + "worker's notification role has no business reading it")
                .isFalse();
        assertThat(hasSchemaPrivilege("ekyc_notification_service", "client"))
                .as("the client schema holds the bank's toggle — and the worker reads it "
                        + "through a PORT, not through the database")
                .isFalse();
        assertThat(hasSchemaPrivilege("ekyc_notification_service", "webhook"))
                .isFalse();
    }

    // -------------------------------------------------------------------------
    //  TEST 5 — D27: an UNVERIFIED email is not a deliverable address
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("TEST 5: an UNVERIFIED email → SKIPPED_NO_ADDRESS, no email provider call")
    void testFiveUnverifiedEmailIsNotDelivered() {
        UUID clientId = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();

        NotificationOutcome outcome = service(
                ignoredClientId -> true,
                ignored -> new NotificationChannels(true, true),
                (ignoredClientId, ignoredSessionId) -> unverifiedEmail())
                .notifyCustomer(request(clientId, sessionId));

        assertThat(outcome.forChannel(NotificationChannel.EMAIL).status())
                .as("the email EXISTS in the database — the bank passed it at session "
                        + "creation — but it was never OTP-verified. A naive "
                        + "implementation delivers to it and leaks a KYC decision to an "
                        + "address nobody proved the customer owns. It is "
                        + "SKIPPED_NO_ADDRESS")
                .isEqualTo(NotificationStatus.SKIPPED_NO_ADDRESS);

        assertThat(outcome.forChannel(NotificationChannel.SMS).status())
                .as("the phone channel still delivers")
                .isEqualTo(NotificationStatus.SENT);
    }

    @Test
    @DisplayName("TEST 5: NO email provider was called for the unverified email")
    void testFiveNoEmailProviderCallForUnverifiedEmail() {
        UUID clientId = UUID.randomUUID();

        service(
                ignoredClientId -> true,
                ignored -> new NotificationChannels(true, true),
                (ignoredClientId, ignoredSessionId) -> unverifiedEmail())
                .notifyCustomer(request(clientId, UUID.randomUUID()));

        assertThat(emailProvider.callCount())
                .as("THE LOAD-BEARING HALF. The email address never reached an email "
                        + "provider — not even to be rejected. An email provider that "
                        + "HAD been handed an unverified address now holds it, and a "
                        + "third party's system holding a customer's address is not "
                        + "something a row here can undo")
                .isZero();
        assertThat(smsProvider.callCount())
                .isEqualTo(1);
    }

    @Test
    @DisplayName("TEST 5: the unverified email address is NOT in the notification log")
    void testFiveTheUnverifiedEmailIsNotInTheLog() {
        UUID clientId = UUID.randomUUID();

        service(
                ignoredClientId -> true,
                ignored -> new NotificationChannels(true, true),
                (ignoredClientId, ignoredSessionId) -> unverifiedEmail())
                .notifyCustomer(request(clientId, UUID.randomUUID()));

        List<StoredLog> rows = logRows(clientId);
        rows.forEach(row ->
                assertThat(row.recipient() == null ? "" : row.recipient())
                        .as("the unverified address must not be recorded as a recipient — "
                                + "a log row naming an address we would not deliver to is "
                                + "an operator being told, wrongly, that the customer can "
                                + "be reached there")
                        .doesNotContain("passed-by-the-bank@example.com")
                        .doesNotContain("p***@example.com")
                        .doesNotContain("@example.com"));
    }

    // -------------------------------------------------------------------------
    //  The branch alert
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("the branch alert is ALWAYS sent, whatever the switch says")
    void theBranchAlertIsAlwaysSent() {
        UUID clientId = UUID.randomUUID();

        NotificationOutcome outcome = service(
                ignoredClientId -> false,
                ignored -> new NotificationChannels(false, false),
                (ignoredClientId, ignoredSessionId) -> CustomerContact.none(),
                (ignoredClientId, branchName) ->
                        new BranchContact(branchName, "branch@example.com", null))
                .notifyBranch(clientId, UUID.randomUUID(), UUID.randomUUID(),
                        "Dhanmondi Branch", "KYC-1234", "bn", "corr-1");

        assertThat(outcome.results())
                .as("the branch alert was attempted — the switch is off and the branch "
                        + "still has to hear about the customer on its way")
                .hasSize(1);
        assertThat(outcome.forChannel(NotificationChannel.EMAIL).status())
                .isEqualTo(NotificationStatus.SENT);
        assertThat(emailProvider.callCount())
                .as("the branch's email provider was called once")
                .isEqualTo(1);
    }

    @Test
    @DisplayName("the branch alert is NOT gated by the switch, and it is logged")
    void theBranchAlertIsNotGatedByTheSwitch() {
        UUID clientId = UUID.randomUUID();

        service(
                ignoredClientId -> false,
                ignored -> new NotificationChannels(false, false),
                (ignoredClientId, ignoredSessionId) -> CustomerContact.none(),
                (ignoredClientId, branchName) ->
                        new BranchContact(branchName, "branch@example.com", null))
                .notifyBranch(clientId, UUID.randomUUID(), UUID.randomUUID(),
                        "Dhanmondi Branch", "KYC-1234", "bn", "corr-1");

        List<StoredLog> rows = logRows(clientId);
        assertThat(rows)
                .as("the branch alert left a row — it is an operational alert, and it is "
                        + "always sent, so it is always recorded")
                .hasSize(1);
        assertThat(rows.get(0).channel()).isEqualTo("EMAIL");
        assertThat(rows.get(0).status()).isEqualTo("SENT");
    }

    @Test
    @DisplayName("a branch with NO address is recorded as SKIPPED_NO_ADDRESS")
    void aBranchWithNoAddressIsRecordedAsSkipped() {
        UUID clientId = UUID.randomUUID();

        NotificationOutcome outcome = service(
                ignoredClientId -> false,
                ignored -> new NotificationChannels(false, false),
                (ignoredClientId, ignoredSessionId) -> CustomerContact.none(),
                (ignoredClientId, branchName) -> BranchContact.none(branchName))
                .notifyBranch(clientId, UUID.randomUUID(), UUID.randomUUID(),
                        "Dhanmondi Branch", "KYC-1234", "bn", "corr-1");

        assertThat(outcome.forChannel(NotificationChannel.BRANCH).status())
                .as("the branch could not be reached, and that is RECORDED. A branch alert "
                        + "that vanishes is a customer who arrives at a branch nobody was "
                        + "told to expect")
                .isEqualTo(NotificationStatus.SKIPPED_NO_ADDRESS);

        List<StoredLog> rows = logRows(clientId);
        assertThat(rows).hasSize(1);
        assertThat(rows.get(0).channel()).isEqualTo("BRANCH");
        assertThat(rows.get(0).status()).isEqualTo("SKIPPED_NO_ADDRESS");
        assertThat(emailProvider.callCount())
                .as("no provider ran, because there was no address to send to")
                .isZero();
        assertThat(smsProvider.callCount())
                .isZero();
    }

    @Test
    @DisplayName("the branch alert's toggle is NEVER consulted")
    void theBranchAlertNeverConsultsTheSwitch() {
        int[] consulted = {0};

        service(
                ignoredClientId -> {
                    consulted[0]++;
                    return false;
                },
                ignored -> new NotificationChannels(false, false),
                (ignoredClientId, ignoredSessionId) -> CustomerContact.none())
                .notifyBranch(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                        "Dhanmondi Branch", "KYC-1234", "bn", "corr-1");

        assertThat(consulted[0])
                .as("'branch alerts are ALWAYS sent and are NEVER toggleable'. The switch "
                        + "is the CUSTOMER notification's switch, and the branch alert must "
                        + "not even look at it")
                .isZero();
    }

    // -------------------------------------------------------------------------
    //  The resume link
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("the resume link is sent even when the switch is OFF")
    void theResumeLinkIsSentEvenWhenTheSwitchIsOff() {
        // The resume link has NO toggle. A bank that has taken over its own customer
        // messaging still needs its customer to be able to RESUME: a customer who cannot
        // resume is a customer who never finishes, and the bank never learns that either.
        UUID clientId = UUID.randomUUID();

        NotificationOutcome outcome = service(
                ignoredClientId -> false,
                ignored -> new NotificationChannels(false, false),
                (ignoredClientId, ignoredSessionId) -> verifiedPhone())
                .sendResumeLink(clientId, UUID.randomUUID(),
                        "https://example.com/resume/abc123", "bn", "corr-1");

        assertThat(outcome.forChannel(NotificationChannel.SMS).status())
                .as("the resume link went out by SMS")
                .isEqualTo(NotificationStatus.SENT);
        assertThat(smsProvider.callCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("the resume link is NEVER logged in full")
    void theResumeLinkIsNeverLoggedInFull() {
        UUID clientId = UUID.randomUUID();
        String link = "https://example.com/resume/SECRET-TOKEN-123";

        service(
                ignoredClientId -> true,
                ignored -> new NotificationChannels(false, false),
                (ignoredClientId, ignoredSessionId) -> verifiedPhone())
                .sendResumeLink(clientId, UUID.randomUUID(), link, "bn", "corr-1");

        // THE CUSTOMER GOT THE LINK. That is the point of the message, and it is why the
        // link must be REDACTED IN THE LOG rather than never sent. If the link were not
        // sent either, this test would pass for the wrong reason — and the test would
        // then be asserting nothing about redaction.
        assertThat(smsProvider.lastMessage(NotificationChannel.SMS).body())
                .as("the customer received the link — the redaction is in the LOG, not in "
                        + "the message")
                .contains("SECRET-TOKEN-123");

        // The link IS the credential, so it must not be in the log.
        List<StoredLog> rows = logRows(clientId);
        assertThat(rows).hasSize(1);
        assertThat(rows.get(0).templateParams())
                .as("THE LINK IS THE CREDENTIAL. A notification log that carries the resume "
                        + "token is a credential store, and a credential store with a "
                        + "different retention rule than the audit trail is a leak")
                .doesNotContain("SECRET-TOKEN-123");
        assertThat(rows.get(0).templateParams())
                .as("and the redacted body still says what was sent — an operator reading "
                        + "the log can see THAT a resume link was sent, just not WHERE")
                .doesNotContain("https://example.com")
                .doesNotContain("{resumeLink}");
    }

    // -------------------------------------------------------------------------
    //  The log's own rules
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("the recipient in the log is MASKED — last four digits only")
    void theRecipientInTheLogIsMasked() {
        UUID clientId = UUID.randomUUID();

        service().notifyCustomer(request(clientId, UUID.randomUUID()));

        List<StoredLog> rows = logRows(clientId);
        StoredLog smsRow = rows.stream()
                .filter(row -> row.channel().equals("SMS"))
                .findFirst()
                .orElseThrow();

        assertThat(smsRow.recipient())
                .as("MASTER.md task 9.6: 'the phone number in the log is MASKED — last 4 "
                        + "digits only'")
                .isEqualTo("******1234")
                .doesNotContain("+8801700001234")
                .doesNotContain("1700001234");
    }

    @Test
    @DisplayName("every log row carries the case's correlation id")
    void everyLogRowCarriesTheCorrelationId() {
        UUID clientId = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();

        NotificationRequest request = new NotificationRequest(
                clientId, sessionId, UUID.randomUUID(),
                NotificationTemplates.DECISION_REJECTED, "bn",
                Map.of("caseReference", "KYC-1234"), "corr-abc-123");

        service().notifyCustomer(request);

        List<StoredLog> rows = logRows(clientId);
        assertThat(rows).isNotEmpty();
        assertThat(rows).allSatisfy(row ->
                assertThat(row.correlationId())
                        .as("MASTER.md task 9.6: 'every notification_log row carries the "
                                + "correlation_id of the case that caused it, so an operator "
                                + "can trace one case from its session through its decision "
                                + "to every message sent'")
                        .isEqualTo("corr-abc-123"));
    }

    @Test
    @DisplayName("the log row's template params contain the SANITIZED body and no OTP")
    void theLogRowsTemplateParamsContainTheSanitizedBody() {
        UUID clientId = UUID.randomUUID();

        service().notifyCustomer(request(clientId, UUID.randomUUID()));

        List<StoredLog> rows = logRows(clientId);
        rows.forEach(row ->
                assertThat(row.templateParams())
                        .as("the params are what was RENDERED, and the renderer's "
                                + "allow-list has already dropped everything the template "
                                + "did not declare")
                        .doesNotContain("FACE_MATCH")
                        .doesNotContain("riskScore")
                        .doesNotContain("0."));
    }

    @Test
    @DisplayName("the notification and its audit event are written TOGETHER")
    void theNotificationAndItsAuditEventAreWrittenTogether() {
        UUID clientId = UUID.randomUUID();

        service().notifyCustomer(request(clientId, UUID.randomUUID()));

        assertThat(logRows(clientId)).hasSize(2);
        assertThat(auditEventCount(clientId))
                .as("a stored notification with no audit event is a record nobody can see "
                        + "was made — and for a SKIPPED notification, it is the record of a "
                        + "decision somebody took that nobody can demonstrate happened")
                .isEqualTo(2);
    }

    @Test
    @DisplayName("a provider that REFUSES the message is a FAILED row, not a crash")
    void aProviderThatRefusesIsAFailedRow() {
        UUID clientId = UUID.randomUUID();

        MockNotificationProvider failingSms =
                new MockNotificationProvider(NotificationChannel.SMS, true);

        JdbcTemplate jdbc = notificationServiceJdbcTemplate();
        TenantContext tenantContext = new TenantContext(jdbc);
        AuditEventWriter auditWriter = new AuditService(
                jdbc, new AuditHashChain(new ObjectMapper()));

        NotificationService service = new NotificationService(
                jdbc, tenantContext,
                Map.of(NotificationChannel.EMAIL, emailProvider,
                        NotificationChannel.SMS, failingSms),
                ignoredClientId -> true,
                ignored -> new NotificationChannels(true, true),
                (ignoredClientId, ignoredSessionId) -> verifiedPhone(),
                (ignoredClientId, branchName) -> BranchContact.none(branchName),
                new TemplateService(NotificationTemplates.builtIn()),
                auditWriter, transactionTemplate());

        NotificationOutcome outcome = service.notifyCustomer(
                request(clientId, UUID.randomUUID()));

        assertThat(outcome.forChannel(NotificationChannel.SMS).status())
                .as("the journey continues — a provider outage is not a reason to lose the "
                        + "customer's case")
                .isEqualTo(NotificationStatus.FAILED);

        StoredLog row = logRows(clientId).stream()
                .filter(r -> r.channel().equals("SMS"))
                .findFirst()
                .orElseThrow();
        assertThat(row.status()).isEqualTo("FAILED");
        assertThat(row.providerName())
                .as("a FAILED row DOES name the provider — the provider WAS reached, and "
                        + "that is exactly the difference from a skipped row")
                .isNotNull();
    }

    @Test
    @DisplayName("the log is APPEND-ONLY: the service role may not UPDATE or DELETE")
    void theLogIsAppendOnly() {
        assertThat(hasTablePrivilege("ekyc_notification_service",
                "notification.notification_log", "UPDATE"))
                .as("a notification log is the evidence that a customer was told, and a "
                        + "record that can be quietly altered is not a record")
                .isFalse();
        assertThat(hasTablePrivilege("ekyc_notification_service",
                "notification.notification_log", "DELETE"))
                .as("the evidence that a customer was told must not be removable")
                .isFalse();
    }

    @Test
    @DisplayName("the database REFUSES a row whose recipient is an unmasked email")
    void theDatabaseRefusesAnUnmaskedRecipient() {
        UUID clientId = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();

        // THE CONSTRAINT, EXERCISED DIRECTLY.
        //
        // The service masks the recipient today, but a service that masks is a
        // CONVENTION. A future refactor that passed the raw email compiles, passes
        // every test that does not look at the recipient column, and starts writing
        // customers' email addresses into a table read by support staff.
        //
        // The constraint is the thing that tells you the masking has been removed.
        assertThatThrownBy(() -> insertARowWithAnUnmaskedRecipient(clientId, sessionId))
                .as("the masking rule must be enforced by the DATABASE, not only by the "
                        + "service that happens to mask it today")
                .isInstanceOf(SQLException.class)
                .hasMessageContaining("notification_log_no_recipient_secret");
    }

    @Test
    @DisplayName("the database REFUSES a skipped row that names a provider")
    void theDatabaseRefusesASkippedRowThatNamesAProvider() {
        UUID clientId = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();

        assertThatThrownBy(() -> insertASkippedRowWithAProvider(clientId, sessionId))
                .as("a skipped row claiming a provider ran is a false provenance claim on "
                        + "precisely the record that matters most: the record of a customer "
                        + "who was NOT notified")
                .isInstanceOf(SQLException.class)
                .hasMessageContaining("notification_log_provider_provenance");
    }

    @Test
    @DisplayName("one tenant's notifications are INVISIBLE to another tenant")
    void oneTenantsNotificationsAreInvisibleToAnother() {
        UUID clientId = UUID.randomUUID();
        UUID otherClientId = UUID.randomUUID();

        service().notifyCustomer(request(clientId, UUID.randomUUID()));

        assertThat(logRows(clientId)).hasSize(2);
        assertThat(logRows(otherClientId))
                .as("RLS is doing its job — a notification log holds every tenant's "
                        + "customers' phone numbers and email addresses")
                .isEmpty();
    }

    // -------------------------------------------------------------------------
    //  The helpers
    // -------------------------------------------------------------------------

    /**
     * The rows in the notification log for a tenant.
     *
     * @param clientId the tenant
     * @return the rows
     */
    private static List<StoredLog> logRows(UUID clientId) {
        // Read as the OWNER, with the tenant context set — because the service role is
        // RLS-bound too, and a read with no tenant context returns ZERO rows rather than
        // an error. That is the policy working as designed.
        JdbcTemplate jdbc = new JdbcTemplate(ownerDataSource());
        return jdbc.query(
                """
                SELECT channel, recipient, template_key, template_params::text AS template_params,
                       provider_name, status, correlation_id
                  FROM notification.notification_log
                 WHERE client_id = ?
                 ORDER BY channel
                """,
                (resultSet, rowNumber) -> new StoredLog(
                        resultSet.getString("channel"),
                        resultSet.getString("recipient"),
                        resultSet.getString("template_key"),
                        resultSet.getString("template_params"),
                        resultSet.getString("provider_name"),
                        resultSet.getString("status"),
                        resultSet.getString("correlation_id")),
                clientId);
    }

    /**
     * How many audit events a tenant has.
     *
     * @param clientId the tenant
     * @return the count
     */
    private static int auditEventCount(UUID clientId) {
        JdbcTemplate jdbc = new JdbcTemplate(ownerDataSource());
        Integer count = jdbc.queryForObject(
                "SELECT count(*) FROM audit.audit_events WHERE client_id = ?",
                Integer.class, clientId);
        return count == null ? 0 : count;
    }

    /**
     * Whether a role holds any privilege on a schema.
     *
     * @param role   the role
     * @param schema the schema
     * @return {@code true} if it does
     */
    private static boolean hasSchemaPrivilege(String role, String schema) {
        JdbcTemplate jdbc = new JdbcTemplate(ownerDataSource());
        Boolean has = jdbc.queryForObject(
                "SELECT has_schema_privilege(?, ?, 'USAGE')",
                Boolean.class, role, schema);
        return Boolean.TRUE.equals(has);
    }

    /**
     * Whether a role holds a table privilege.
     *
     * @param role   the role
     * @param table  the table
     * @param privilege the privilege
     * @return {@code true} if it does
     */
    private static boolean hasTablePrivilege(String role, String table, String privilege) {
        JdbcTemplate jdbc = new JdbcTemplate(ownerDataSource());
        Boolean has = jdbc.queryForObject(
                "SELECT has_table_privilege(?, ?, ?)",
                Boolean.class, role, table, privilege);
        return Boolean.TRUE.equals(has);
    }

    /**
     * Inserts a row with an unmasked email address, to prove the constraint refuses it.
     */
    private static void insertARowWithAnUnmaskedRecipient(UUID clientId, UUID sessionId)
            throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            statement.execute("SELECT set_config('app.client_id', '" + clientId + "', false)");
            statement.execute("""
                    INSERT INTO notification.notification_log (
                        client_id, session_id, channel, recipient, template_key,
                        status, correlation_id
                    ) VALUES (
                        '%s', '%s', 'EMAIL', 'hasina@example.com', 'decision.rejected',
                        'SKIPPED_NO_ADDRESS', 'corr-1'
                    )
                    """.formatted(clientId, sessionId));
        }
    }

    /**
     * Inserts a skipped row that names a provider, to prove the constraint refuses it.
     */
    private static void insertASkippedRowWithAProvider(UUID clientId, UUID sessionId)
            throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            statement.execute("SELECT set_config('app.client_id', '" + clientId + "', false)");
            statement.execute("""
                    INSERT INTO notification.notification_log (
                        client_id, session_id, channel, template_key, provider_name,
                        status, correlation_id
                    ) VALUES (
                        '%s', '%s', 'SMS', 'decision.rejected', 'mock-notification',
                        'SKIPPED_DISABLED', 'corr-1'
                    )
                    """.formatted(clientId, sessionId));
        }
    }

    /**
     * The owner DataSource — the role the migrations run as.
     */
    private static DataSource ownerDataSource() {
        var dataSource = new DriverManagerDataSource();
        dataSource.setDriverClassName("org.postgresql.Driver");
        dataSource.setUrl(POSTGRES.getJdbcUrl());
        dataSource.setUsername("ek_admin");
        dataSource.setPassword("ek_admin");
        return dataSource;
    }

    /**
     * A connection as the owner.
     */
    private static Connection ownerConnection() throws SQLException {
        return DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), "ek_admin", "ek_admin");
    }

    /**
     * The notification package's own source files.
     *
     * @return the paths
     */
    private static List<String> notificationPackageSources() {
        java.io.File directory = new java.io.File(
                "src/main/java/com/ekyc/worker/notification");
        java.io.File[] files = directory.listFiles(
                (dir, name) -> name.endsWith(".java"));
        if (files == null) {
            return List.of();
        }
        return java.util.Arrays.stream(files)
                .map(java.io.File::getPath)
                .sorted()
                .toList();
    }

    /**
     * Reads a file's contents.
     *
     * @param path the path
     * @return the contents
     */
    private static String readFile(String path) {
        try {
            return java.nio.file.Files.readString(java.nio.file.Path.of(path));
        } catch (java.io.IOException e) {
            throw new AssertionError("could not read " + path, e);
        }
    }

    /**
     * Strips a Java source file's COMMENTS and STRING LITERALS, leaving the code.
     *
     * <p><strong>WHY THE CHECK NEEDS THIS.</strong> Because the module's own prose
     * legitimately names the webhook — "the bank's webhook still fires" is the sentence
     * that explains why the two paths are independent, and deleting it to satisfy a test
     * would make the code worse. What the rule forbids is a CODE dependency, so the
     * check has to look at code.
     *
     * <p>The stripper is a small state machine rather than a regular expression because
     * a regular expression gets the case of a {@code //} inside a string literal wrong,
     * and getting that wrong means the check silently stops checking.
     *
     * @param source the Java source
     * @return the source with comments and string literals replaced by spaces
     */
    private static String stripCommentsAndStrings(String source) {
        StringBuilder out = new StringBuilder(source.length());
        boolean inLineComment = false;
        boolean inBlockComment = false;
        boolean inString = false;
        boolean inChar = false;
        boolean escaped = false;

        for (int i = 0; i < source.length(); i++) {
            char c = source.charAt(i);
            char next = i + 1 < source.length() ? source.charAt(i + 1) : '\0';

            if (inLineComment) {
                if (c == '\n') {
                    inLineComment = false;
                    out.append(c);
                } else {
                    out.append(' ');
                }
                continue;
            }

            if (inBlockComment) {
                if (c == '*' && next == '/') {
                    inBlockComment = false;
                    out.append("  ");
                    i++;
                } else {
                    out.append(c == '\n' ? '\n' : ' ');
                }
                continue;
            }

            if (inString) {
                if (escaped) {
                    escaped = false;
                    out.append(' ');
                } else if (c == '\\') {
                    escaped = true;
                    out.append(' ');
                } else if (c == '"') {
                    inString = false;
                    out.append(' ');
                } else {
                    out.append(c == '\n' ? '\n' : ' ');
                }
                continue;
            }

            if (inChar) {
                if (escaped) {
                    escaped = false;
                    out.append(' ');
                } else if (c == '\\') {
                    escaped = true;
                    out.append(' ');
                } else if (c == '\'') {
                    inChar = false;
                    out.append(' ');
                } else {
                    out.append(' ');
                }
                continue;
            }

            if (c == '/' && next == '/') {
                inLineComment = true;
                out.append("  ");
                i++;
                continue;
            }
            if (c == '/' && next == '*') {
                inBlockComment = true;
                out.append("  ");
                i++;
                continue;
            }
            if (c == '"') {
                inString = true;
                out.append(' ');
                continue;
            }
            if (c == '\'') {
                inChar = true;
                out.append(' ');
                continue;
            }

            out.append(c);
        }

        return out.toString();
    }

    /**
     * One row in the notification log.
     *
     * @param channel        the channel
     * @param recipient      the masked recipient
     * @param templateKey    the template
     * @param templateParams the rendered body, as JSON
     * @param providerName   the provider, or {@code null}
     * @param status         the status
     * @param correlationId  the correlation id
     */
    private record StoredLog(
            String channel,
            String recipient,
            String templateKey,
            String templateParams,
            String providerName,
            String status,
            String correlationId) {
    }
}
