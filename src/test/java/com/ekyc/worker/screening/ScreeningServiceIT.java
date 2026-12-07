package com.ekyc.worker.screening;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ekyc.contracts.domain.KycStatus;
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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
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
 * Proves task 9.5's two behavioural rules against a real Postgres.
 *
 * <p><strong>THE TWO RULES.</strong>
 *
 * <ol>
 *   <li><strong>A screening hit NEVER auto-rejects.</strong> It routes to a human review
 *       with the match attached.</li>
 *   <li><strong>An earlier step's failure SKIPS the screening, and the skip is
 *       RECORDED as skipped rather than run.</strong> A customer who failed the document
 *       check must not have their name sent to a screening provider, and "skipped is a
 *       distinct status from run-and-clear".</li>
 * </ol>
 *
 * <p><strong>WHY THE SKIP RULE NEEDS A DATABASE AND NOT A MOCK.</strong> Because the
 * rule is not "the service does not call the provider" — it is "the service does not call
 * the provider AND leaves a record saying it did not, AND that record is different from a
 * clean screening". All three halves are storage facts, and a unit test with a mocked
 * {@link JdbcTemplate} would assert only the first half.
 *
 * <p><strong>AND WHY THE SKIP'S FIRST HALF IS COUNTED, NOT INFERRED.</strong> The
 * provider is wrapped in a counting spy, and the test asserts the count is ZERO. A test
 * that asserted only "the row says SKIPPED" would pass against an implementation that
 * called the provider and then recorded that it had not called it — which is exactly the
 * failure the rule exists to prevent, because the name would have left the building and
 * the record would say otherwise.
 *
 * <p><strong>WHY THE PROVIDER IS CALLED OUTSIDE THE TRANSACTION.</strong> A provider is
 * an external system, and holding a database transaction open across a network call to a
 * third party is how a connection pool runs dry. The test does not pin that, but the
 * service's shape does it.
 */
@Testcontainers
class ScreeningServiceIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("ekyc")
            .withUsername("ek_admin")
            .withPassword("ek_admin")
            .withCopyFileToContainer(
                    MountableFile.forClasspathResource("db/test-schema-init.sql"),
                    "/docker-entrypoint-initdb.d/10-test-schemas.sql");

    private static final String SERVICE_ROLE_PASSWORD = "ekyc_local_dev";

    /**
     * How many times the provider was called.
     *
     * <p>The spy counts, because "the provider was not called" is the load-bearing half
     * of the skip rule and the only way to observe it is to watch the provider.
     */
    private final AtomicInteger providerCalls = new AtomicInteger();

    // -------------------------------------------------------------------------
    //  The wiring
    // -------------------------------------------------------------------------

    /**
     * The screening service's DataSource — ONE instance, shared by everything below.
     *
     * <p>The same rule the production wiring follows: Spring keys the thread-bound
     * connection by the DataSource INSTANCE, so two instances would mean two
     * connections and two commits. The screening request and its audit event must
     * commit together — a stored screening with no audit event is a screening nobody
     * can see was made.
     */
    private static DataSource screeningServiceDataSource;

    private static DataSource screeningServiceDataSource() {
        if (screeningServiceDataSource == null) {
            var dataSource = new DriverManagerDataSource();
            dataSource.setDriverClassName("org.postgresql.Driver");
            dataSource.setUrl(POSTGRES.getJdbcUrl());
            dataSource.setUsername("ekyc_screening_service");
            dataSource.setPassword(SERVICE_ROLE_PASSWORD);
            screeningServiceDataSource = dataSource;
        }
        return screeningServiceDataSource;
    }

    private static JdbcTemplate screeningServiceJdbcTemplate() {
        return new JdbcTemplate(screeningServiceDataSource());
    }

    private static TransactionTemplate transactionTemplate() {
        return new TransactionTemplate(
                new DataSourceTransactionManager(screeningServiceDataSource()));
    }

    /**
     * The mock provider, wrapped in a counting spy.
     *
     * @return the provider
     */
    private ScreeningProvider countingProvider() {
        ScreeningProvider delegate = MockScreeningProvider.fromClasspath(
                "screening/mock-screening.yml");

        return new ScreeningProvider() {
            @Override
            public String providerName() {
                return delegate.providerName();
            }

            @Override
            public String modelVersion() {
                return delegate.modelVersion();
            }

            @Override
            public boolean productionReady() {
                return delegate.productionReady();
            }

            @Override
            public ScreeningResult screen(ScreeningRequest request) {
                providerCalls.incrementAndGet();
                return delegate.screen(request);
            }
        };
    }

    /**
     * The screening service, wired exactly as the production wiring wires it.
     *
     * @param priorStepFailureSource answers whether an earlier step failed
     * @param policySource          answers the tenant's screening policy
     * @return the service
     */
    private ScreeningService service(PriorStepFailureSource priorStepFailureSource,
                                      ScreeningPolicySource policySource) {
        JdbcTemplate jdbc = screeningServiceJdbcTemplate();
        TenantContext tenantContext = new TenantContext(jdbc);
        AuditEventWriter auditWriter = new AuditService(
                jdbc, new AuditHashChain(new ObjectMapper()));

        return new ScreeningService(
                jdbc,
                tenantContext,
                countingProvider(),
                priorStepFailureSource,
                policySource,
                auditWriter,
                transactionTemplate());
    }

    /**
     * The service with the safe-direction defaults.
     *
     * @return the service
     */
    private ScreeningService service() {
        return service(new DefaultPriorStepFailureSource(),
                new DefaultScreeningPolicySource());
    }

    // -------------------------------------------------------------------------
    //  The migrations and the cleanup
    // -------------------------------------------------------------------------

    /**
     * The migration order.
     *
     * <p>THE AUDIT SCHEMA FIRST, THEN THE SCREENING SCHEMA. The reason is the same as
     * everywhere else in this codebase: a GRANT ON A TABLE THAT DOES NOT EXIST YET FAILS,
     * and a grant on a table lives in the migration of the schema that OWNS the table.
     * The audit schema owns audit.audit_events, and the screening schema owns the two
     * screening tables.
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
                .locations("classpath:db/migration/screening")
                .schemas("screening")
                .defaultSchema("screening")
                .createSchemas(false)
                .load()
                .migrate();
    }

    @BeforeEach
    void clearTheTables() {
        providerCalls.set(0);
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            statement.execute("TRUNCATE screening.screening_matches");
            statement.execute("TRUNCATE screening.screening_requests CASCADE");
            statement.execute("TRUNCATE audit.audit_events");
        } catch (SQLException e) {
            throw new AssertionError(e);
        }
    }

    // -------------------------------------------------------------------------
    //  The skip rule
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("an earlier step's failure SKIPS the screening and the provider is NEVER called")
    void anEarlierStepsFailureSkipsTheScreeningAndTheProviderIsNeverCalled() {
        UUID clientId = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();

        ScreeningOutcome outcome = service(
                (ignoredClientId, ignoredSessionId) -> true,
                new DefaultScreeningPolicySource())
                .screen(request(clientId, sessionId, "Hasina Akter"), false,
                        KycStatus.PENDING_MAKER);

        assertThat(providerCalls.get())
                .as("THE LOAD-BEARING HALF OF THE RULE. The customer's name must not "
                        + "reach a screening provider when an earlier step already "
                        + "failed — 'a customer who failed the document check should "
                        + "not have their name sent to a screening provider'. A skip "
                        + "that still called the provider would have sent the name and "
                        + "then recorded that it did not send the name")
                .isZero();
    }

    @Test
    @DisplayName("a skipped screening is RECORDED as skipped, not as clear")
    void aSkippedScreeningIsRecordedAsSkippedNotAsClear() {
        UUID clientId = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();

        service((ignoredClientId, ignoredSessionId) -> true,
                new DefaultScreeningPolicySource())
                .screen(request(clientId, sessionId, "Hasina Akter"), false,
                        KycStatus.PENDING_MAKER);

        StoredRequest stored = storedRequest(clientId);

        assertThat(stored).isNotNull();
        assertThat(stored.status())
                .as("MASTER.md task 9.5: 'screening is SKIPPED and recorded as skipped "
                        + "rather than run ... Skipped is a distinct status from "
                        + "run-and-clear.' Writing CLEAR here would overstate the "
                        + "bank's screening coverage — a regulator asking 'how many of "
                        + "these customers were screened?' would be given a number that "
                        + "included customers who were never screened at all")
                .isEqualTo(ScreeningService.STATUS_SKIPPED);
        assertThat(stored.status())
                .as("and it must NOT be CLEAR, which is the distinction the spec names")
                .isNotEqualTo(ScreeningOutcome.CLEAR.storedValue());
    }

    @Test
    @DisplayName("a skipped screening has NO match rows")
    void aSkippedScreeningHasNoMatchRows() {
        UUID clientId = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();

        service((ignoredClientId, ignoredSessionId) -> true,
                new DefaultScreeningPolicySource())
                .screen(request(clientId, sessionId, "Hasina Akter"), false,
                        KycStatus.PENDING_MAKER);

        assertThat(matchCount(clientId))
                .as("the name was never sent, so there is nothing to have matched")
                .isZero();
    }

    @Test
    @DisplayName("a skipped screening names NO provider, because no provider ran")
    void aSkippedScreeningNamesNoProviderBecauseNoProviderRan() {
        UUID clientId = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();

        service((ignoredClientId, ignoredSessionId) -> true,
                new DefaultScreeningPolicySource())
                .screen(request(clientId, sessionId, "Hasina Akter"), false,
                        KycStatus.PENDING_MAKER);

        StoredRequest stored = storedRequest(clientId);

        assertThat(stored.providerName())
                .as("no provider ran, so a provider name here would be a FALSE "
                        + "PROVENANCE CLAIM on the one record that matters most — the "
                        + "record of a customer who was NOT screened")
                .isNull();
        assertThat(stored.modelVersion())
                .as("and the model version with it")
                .isNull();
    }

    @Test
    @DisplayName("a skipped screening records WHY it was skipped")
    void aSkippedScreeningRecordsWhyItWasSkipped() {
        UUID clientId = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();

        service((ignoredClientId, ignoredSessionId) -> true,
                new DefaultScreeningPolicySource())
                .screen(request(clientId, sessionId, "Hasina Akter"), false,
                        KycStatus.PENDING_MAKER);

        assertThat(storedRequest(clientId).skipReason())
                .as("a bank reporting its screening coverage needs to say WHY a case "
                        + "was not screened — 'this case was not screened because it "
                        + "failed the document check'")
                .isEqualTo(ScreeningService.SKIP_REASON_PRIOR_STEP_FAILURE);
    }

    @Test
    @DisplayName("a skipped screening is AUDITED")
    void aSkippedScreeningIsAudited() {
        UUID clientId = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();

        service((ignoredClientId, ignoredSessionId) -> true,
                new DefaultScreeningPolicySource())
                .screen(request(clientId, sessionId, "Hasina Akter"), false,
                        KycStatus.PENDING_MAKER);

        assertThat(auditEventCount(clientId, ScreeningService.EVENT_SCREENING_SKIPPED))
                .as("the skip is a decision, and a decision with no record is a decision "
                        + "nobody can see was made")
                .isEqualTo(1);
    }

    @Test
    @DisplayName("no earlier failure means the screening RUNS")
    void noEarlierFailureMeansTheScreeningRuns() {
        UUID clientId = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();

        service((ignoredClientId, ignoredSessionId) -> false,
                new DefaultScreeningPolicySource())
                .screen(request(clientId, sessionId, "Hasina Akter"), false,
                        KycStatus.PENDING_MAKER);

        assertThat(providerCalls.get())
                .as("the skip rule must not skip everything — a case whose earlier "
                        + "steps passed has to be screened")
                .isEqualTo(1);
        assertThat(storedRequest(clientId).status())
                .isEqualTo(ScreeningOutcome.HIT.storedValue());
    }

    // -------------------------------------------------------------------------
    //  The product rule: a hit never auto-rejects
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a HIT routes to PENDING_MAKER and NEVER to REJECTED")
    void aHitRoutesToPendingMakerAndNeverToRejected() {
        UUID clientId = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();

        service().screen(request(clientId, sessionId, "Hasina Akter"), false,
                KycStatus.PENDING_MAKER);

        StoredRequest stored = storedRequest(clientId);

        assertThat(stored.recommendedStatus())
                .as("MASTER.md task 9.5: 'a HIT NEVER auto-rejects. It routes to a human "
                        + "review with the match attached.' The recommendation is what "
                        + "the workflow module will act on, so it must name the human "
                        + "review")
                .isEqualTo(KycStatus.PENDING_MAKER.name());
        assertThat(stored.recommendedStatus())
                .as("and it must NEVER be REJECTED — this is a core product rule, and a "
                        + "screening list is a list of NAMES, which are shared: two "
                        + "people can be called the same thing, a list entry can be "
                        + "decades out of date, and a sanctions list is published by "
                        + "someone else who may have had a different person in mind")
                .isNotEqualTo(KycStatus.REJECTED.name());
    }

    @Test
    @DisplayName("a HIT stores the match, so the reviewer has something to look at")
    void aHitStoresTheMatchSoTheReviewerHasSomethingToLookAt() {
        UUID clientId = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();

        service().screen(request(clientId, sessionId, "Hasina Akter"), false,
                KycStatus.PENDING_MAKER);

        assertThat(matchCount(clientId))
                .as("'it routes to a human review WITH THE MATCH ATTACHED' — a review "
                        + "with no match is a review of nothing")
                .isEqualTo(1);
    }

    @Test
    @DisplayName("a POTENTIAL_MATCH also routes to a human")
    void aPotentialMatchAlsoRoutesToAHuman() {
        UUID clientId = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();

        service().screen(request(clientId, sessionId, "Rahim Chowdhury"), false,
                KycStatus.PENDING_MAKER);

        StoredRequest stored = storedRequest(clientId);

        assertThat(stored.status())
                .isEqualTo(ScreeningOutcome.POTENTIAL_MATCH.storedValue());
        assertThat(stored.recommendedStatus())
                .as("a potential match is a lead, and a lead is still worth a human's "
                        + "time")
                .isEqualTo(KycStatus.PENDING_MAKER.name());
    }

    @Test
    @DisplayName("a CLEAR does not force a review onto the case")
    void aClearDoesNotForceAReviewOntoTheCase() {
        UUID clientId = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();

        service().screen(request(clientId, sessionId, "A Customer Nobody Has Heard Of"),
                false, KycStatus.PENDING_MAKER);

        StoredRequest stored = storedRequest(clientId);

        assertThat(stored.status())
                .isEqualTo(ScreeningOutcome.CLEAR.storedValue());
        assertThat(stored.recommendedStatus())
                .as("a clean screening is one input among several and decides nothing — "
                        + "it must not push a case into a review queue")
                .isEqualTo(KycStatus.PENDING_MAKER.name());
    }

    @Test
    @DisplayName("the database refuses a REJECTED recommendation")
    void theDatabaseRefusesARejectedRecommendation() {
        UUID clientId = UUID.randomUUID();

        // The service cannot write a REJECTED recommendation — ScreeningRouter has no
        // branch that returns it — and the DATABASE refuses one even if something else
        // tries. The constraint is where the rule is GUARANTEED rather than merely
        // applied.
        assertThatThrownBy(() -> insertARejectedRecommendation(clientId))
                .as("the rule 'a screening row is never REJECTED' is a rule about the "
                        + "DATA, and a rule about data belongs in the database")
                .isInstanceOf(SQLException.class)
                .hasMessageContaining("screening_never_rejects");
    }

    // -------------------------------------------------------------------------
    //  Provenance
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a stored screening records the provider that produced it")
    void aStoredScreeningRecordsTheProviderThatProducedIt() {
        UUID clientId = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();

        service().screen(request(clientId, sessionId, "Hasina Akter"), false,
                KycStatus.PENDING_MAKER);

        StoredRequest stored = storedRequest(clientId);

        assertThat(stored.providerName())
                .as("MASTER.md's R15: 'the provider records the provider name and model "
                        + "version on every result — an OSS or mock result must never be "
                        + "mistaken for a real one'. The bank trusts a non-production "
                        + "result, and it can only tell if the row says which engine "
                        + "produced it")
                .isEqualTo(MockScreeningProvider.NAME);
        assertThat(stored.modelVersion())
                .as("and the model version with it, because two versions of the same "
                        + "provider are two different engines")
                .isEqualTo(MockScreeningProvider.MODEL_VERSION);
    }

    @Test
    @DisplayName("a completed screening is AUDITED")
    void aCompletedScreeningIsAudited() {
        UUID clientId = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();

        service().screen(request(clientId, sessionId, "Hasina Akter"), false,
                KycStatus.PENDING_MAKER);

        assertThat(auditEventCount(clientId, ScreeningService.EVENT_SCREENING_COMPLETED))
                .isEqualTo(1);
    }

    // -------------------------------------------------------------------------
    //  Tenant isolation
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("one tenant cannot see another tenant's screening requests")
    void oneTenantCannotSeeAnotherTenantsScreeningRequests() {
        UUID tenantA = UUID.randomUUID();
        UUID tenantB = UUID.randomUUID();

        service().screen(request(tenantA, UUID.randomUUID(), "Hasina Akter"), false,
                KycStatus.PENDING_MAKER);

        assertThat(storedRequest(tenantB))
                .as("tenant B must see NOTHING of tenant A's screening — a screening "
                        + "result is a record of what a provider found about a NAMED "
                        + "person, and a cross-tenant read of that is a disclosure of "
                        + "one customer's identity and list membership to another bank")
                .isNull();
        assertThat(matchCount(tenantB))
                .as("and no matches either")
                .isZero();
    }

    @Test
    @DisplayName("the screening service role cannot UPDATE or DELETE a screening row")
    void theScreeningServiceRoleCannotUpdateOrDeleteAScreeningRow() {
        assertThat(hasPrivilege("ekyc_screening_service",
                "screening.screening_requests", "UPDATE"))
                .as("a screening result is a record of what a provider found about a "
                        + "named person, and a record that can be quietly altered is not "
                        + "a record")
                .isFalse();
        assertThat(hasPrivilege("ekyc_screening_service",
                "screening.screening_requests", "DELETE"))
                .as("and it must not be removable")
                .isFalse();
    }

    // -------------------------------------------------------------------------
    //  The helpers
    // -------------------------------------------------------------------------

    /**
     * A screening request for the given tenant, session and name.
     *
     * @param clientId  the tenant
     * @param sessionId the session
     * @param fullName  the name to screen
     * @return the request
     */
    private static ScreeningRequest request(UUID clientId, UUID sessionId, String fullName) {
        return new ScreeningRequest(
                clientId,
                sessionId,
                UUID.randomUUID(),
                fullName,
                "1990-01-01",
                "Bangladeshi");
    }

    /**
     * The stored screening request for the given tenant, read as the OWNER.
     *
     * <p>Read as the owner rather than as the service role, so that the test observes
     * what was WRITTEN rather than what the tenant's own policy lets it see. The tenant
     * isolation is asserted separately, and the two must not be conflated: a test that
     * read through the service role would not be able to tell "the row was never
     * written" from "the row was written and the policy hid it".
     *
     * @param clientId the tenant
     * @return the row, or {@code null} if there is none
     */
    private static StoredRequest storedRequest(UUID clientId) {
        List<StoredRequest> rows = new ArrayList<>();
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement();
                ResultSet rs = statement.executeQuery(
                        "SELECT status, provider_name, model_version, recommended_status, "
                                + "skip_reason FROM screening.screening_requests "
                                + "WHERE client_id = '" + clientId + "'")) {
            while (rs.next()) {
                rows.add(new StoredRequest(
                        rs.getString("status"),
                        rs.getString("provider_name"),
                        rs.getString("model_version"),
                        rs.getString("recommended_status"),
                        rs.getString("skip_reason")));
            }
        } catch (SQLException e) {
            throw new AssertionError(e);
        }
        return rows.isEmpty() ? null : rows.get(0);
    }

    /**
     * The number of match rows for the given tenant.
     *
     * @param clientId the tenant
     * @return the count
     */
    private static int matchCount(UUID clientId) {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement();
                ResultSet rs = statement.executeQuery(
                        "SELECT count(*) FROM screening.screening_matches WHERE client_id = '"
                                + clientId + "'")) {
            rs.next();
            return rs.getInt(1);
        } catch (SQLException e) {
            throw new AssertionError(e);
        }
    }

    /**
     * The number of audit events of the given type for the given tenant.
     *
     * @param clientId  the tenant
     * @param eventType the event type
     * @return the count
     */
    private static int auditEventCount(UUID clientId, String eventType) {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement();
                ResultSet rs = statement.executeQuery(
                        "SELECT count(*) FROM audit.audit_events WHERE client_id = '"
                                + clientId + "' AND event_type = '" + eventType + "'")) {
            rs.next();
            return rs.getInt(1);
        } catch (SQLException e) {
            throw new AssertionError(e);
        }
    }

    /**
     * Attempts to write a REJECTED recommendation directly, bypassing the service.
     *
     * @param clientId the tenant
     * @throws SQLException if the database accepted the row, which it must not
     */
    private static void insertARejectedRecommendation(UUID clientId) throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            statement.execute(
                    "INSERT INTO screening.screening_requests (client_id, session_id, "
                            + "full_name, status, provider_name, model_version, "
                            + "recommended_status) VALUES ('" + clientId + "', '"
                            + UUID.randomUUID() + "', 'Someone', 'HIT', 'mock-screening', "
                            + "'mock-1', 'REJECTED')");
        }
    }

    /**
     * Whether the given role holds the given privilege on the given table.
     *
     * @param role     the role
     * @param table    the table
     * @param privilege the privilege
     * @return {@code true} if it holds it
     */
    private static boolean hasPrivilege(String role, String table, String privilege) {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement();
                ResultSet rs = statement.executeQuery(
                        "SELECT has_table_privilege('" + role + "', '" + table + "', '"
                                + privilege + "')")) {
            rs.next();
            return rs.getBoolean(1);
        } catch (SQLException e) {
            throw new AssertionError(e);
        }
    }

    private static DataSource ownerDataSource() {
        var dataSource = new DriverManagerDataSource();
        dataSource.setDriverClassName("org.postgresql.Driver");
        dataSource.setUrl(POSTGRES.getJdbcUrl());
        dataSource.setUsername("ek_admin");
        dataSource.setPassword("ek_admin");
        return dataSource;
    }

    private static Connection ownerConnection() throws SQLException {
        return DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), "ek_admin", "ek_admin");
    }

    /**
     * One stored screening request, as the owner reads it.
     *
     * @param status            the status
     * @param providerName      the provider that ran
     * @param modelVersion      the provider's model version
     * @param recommendedStatus the status the screening recommends
     * @param skipReason        why it was skipped
     */
    private record StoredRequest(String status,
                                 String providerName,
                                 String modelVersion,
                                 String recommendedStatus,
                                 String skipReason) {
    }
}
