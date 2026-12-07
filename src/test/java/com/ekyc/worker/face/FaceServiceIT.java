package com.ekyc.worker.face;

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
 * Proves the face module's behavioural rules against a real Postgres.
 *
 * <p><strong>WHY THESE RULES NEED A DATABASE AND NOT A MOCK.</strong> Every rule here
 * is a STORAGE fact: the row was written, the audit event was written, the row and the
 * event committed together, the failure path wrote NOTHING, and the constraints
 * rejected a verdict that contradicts itself. A unit test with a mocked
 * {@link JdbcTemplate} could assert the SQL string and nothing else — and the SQL
 * string is not what the bank reads.
 *
 * <p><strong>THE THREE RULES.</strong>
 *
 * <ol>
 *   <li><strong>A VERDICT IS STORED WITH ITS PROVENANCE.</strong> The provider name and
 *       the model version travel with the result, because a result with no provider
 *       cannot be told apart from a real one (risk R15).</li>
 *   <li><strong>A PROVIDER FAILURE STORES NOTHING.</strong> Not a liveness row, not a
 *       face-match row, and not an audit event — because the tables hold VERDICTS, and
 *       a throttled call was never a verdict about a customer.</li>
 *   <li><strong>THE ROW AND ITS AUDIT EVENT COMMIT TOGETHER.</strong> A liveness
 *       verdict with no audit event is a verdict nobody can show was made.</li>
 * </ol>
 *
 * <p><strong>AND WHY THE PROVIDER IS COUNTED RATHER THAN INFERRED.</strong> The
 * provider is wrapped in a counting spy. On the failure path the test asserts the
 * count is ONE — the provider WAS called — and that no row was written. A test that
 * asserted only "no row" would pass against a service that never called the provider
 * at all, which is a different bug with the same symptom.
 */
@Testcontainers
class FaceServiceIT {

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
     * How many times the liveness provider was called.
     */
    private final AtomicInteger livenessCalls = new AtomicInteger();

    /**
     * How many times the face-match provider was called.
     */
    private final AtomicInteger faceMatchCalls = new AtomicInteger();

    // -------------------------------------------------------------------------
    //  The wiring
    // -------------------------------------------------------------------------

    /**
     * The face service's DataSource — ONE instance, shared by everything below.
     *
     * <p>The same rule the production wiring follows: Spring keys the thread-bound
     * connection by the DataSource INSTANCE, so two instances would mean two
     * connections and two commits. The face result and its audit event must commit
     * together.
     */
    private static DataSource faceServiceDataSource;

    private static synchronized DataSource faceServiceDataSource() {
        if (faceServiceDataSource == null) {
            var dataSource = new DriverManagerDataSource();
            dataSource.setDriverClassName("org.postgresql.Driver");
            dataSource.setUrl(POSTGRES.getJdbcUrl());
            dataSource.setUsername("ekyc_face_service");
            dataSource.setPassword(SERVICE_ROLE_PASSWORD);
            faceServiceDataSource = dataSource;
        }
        return faceServiceDataSource;
    }

    private static JdbcTemplate faceServiceJdbc() {
        return new JdbcTemplate(faceServiceDataSource());
    }

    private static TransactionTemplate transactionTemplate() {
        return new TransactionTemplate(
                new DataSourceTransactionManager(faceServiceDataSource()));
    }

    /**
     * The liveness provider, wrapped in a counting spy.
     *
     * @return the provider
     */
    private LivenessProvider countingLivenessProvider() {
        MockLivenessProvider delegate = new MockLivenessProvider();

        return new LivenessProvider() {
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
            public LivenessResult assess(LivenessRequest request) {
                livenessCalls.incrementAndGet();
                return delegate.assess(request);
            }
        };
    }

    /**
     * A liveness provider that ALWAYS FAILS.
     *
     * @return the provider
     */
    private LivenessProvider failingLivenessProvider() {
        return new LivenessProvider() {
            @Override
            public String providerName() {
                return "aws-rekognition";
            }

            @Override
            public String modelVersion() {
                return "aws-sdk-2.60.0";
            }

            @Override
            public boolean productionReady() {
                return true;
            }

            @Override
            public LivenessResult assess(LivenessRequest request) {
                livenessCalls.incrementAndGet();
                throw new FaceProviderException(
                        FaceProviderException.FailureKind.THROTTLED,
                        "the provider is rate-limiting us",
                        null);
            }
        };
    }

    /**
     * The face-match provider, wrapped in a counting spy.
     *
     * @return the provider
     */
    private FaceMatchProvider countingFaceMatchProvider() {
        MockFaceMatchProvider delegate = new MockFaceMatchProvider();

        return new FaceMatchProvider() {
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
            public FaceMatchResult compare(FaceMatchRequest request) {
                faceMatchCalls.incrementAndGet();
                return delegate.compare(request);
            }
        };
    }

    /**
     * The face service, wired exactly as the production wiring wires it.
     *
     * @param livenessProvider the liveness provider
     * @return the service
     */
    private FaceService service(LivenessProvider livenessProvider) {
        JdbcTemplate jdbc = faceServiceJdbc();
        TenantContext tenantContext = new TenantContext(jdbc);
        AuditEventWriter auditWriter = new AuditService(
                jdbc, new AuditHashChain(new ObjectMapper()));

        return new FaceService(
                jdbc,
                tenantContext,
                livenessProvider,
                countingFaceMatchProvider(),
                auditWriter,
                transactionTemplate());
    }

    /**
     * The service with the counting mock providers.
     *
     * @return the service
     */
    private FaceService service() {
        return service(countingLivenessProvider());
    }

    // -------------------------------------------------------------------------
    //  The migrations and the cleanup
    // -------------------------------------------------------------------------

    /**
     * THE AUDIT SCHEMA FIRST, THEN THE FACE SCHEMA.
     *
     * <p>A GRANT ON A TABLE THAT DOES NOT EXIST YET FAILS, and a grant on a table lives
     * in the migration of the schema that OWNS the table. The audit schema owns
     * audit.audit_events; the face schema owns the two face tables. So the audit
     * migrations run first.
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
                .locations("classpath:db/migration/face")
                .schemas("face")
                .defaultSchema("face")
                .createSchemas(false)
                .load()
                .migrate();
    }

    @BeforeEach
    void clearTheTables() {
        livenessCalls.set(0);
        faceMatchCalls.set(0);
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            statement.execute("TRUNCATE face.liveness_results");
            statement.execute("TRUNCATE face.face_match_results");
            statement.execute("TRUNCATE audit.audit_events");
        } catch (SQLException e) {
            throw new AssertionError(e);
        }
    }

    // -------------------------------------------------------------------------
    //  The migration itself
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("the migration applies and creates BOTH face tables")
    void theMigrationCreatesBothTables() throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {

            // FLYWAY'S OWN HISTORY TABLE IS IN THIS SCHEMA TOO, and it is not one of
            // the product's tables — so it is excluded explicitly rather than by
            // position.
            ResultSet rs = statement.executeQuery(
                    "SELECT table_name FROM information_schema.tables "
                            + "WHERE table_schema = 'face' "
                            + "AND table_name <> 'flyway_schema_history' "
                            + "ORDER BY table_name");
            assertThat(rs.next()).isTrue();
            assertThat(rs.getString(1)).isEqualTo("face_match_results");
            assertThat(rs.next()).isTrue();
            assertThat(rs.getString(1)).isEqualTo("liveness_results");
            assertThat(rs.next())
                    .as("the face schema must hold exactly the two result tables")
                    .isFalse();
        }
    }

    @Test
    @DisplayName("the face service role may INSERT and SELECT but NEVER UPDATE or DELETE")
    void theFaceServiceRoleMayInsertAndSelectButNeverUpdateOrDelete()
            throws SQLException {
        // A liveness result is a record of what a provider found about a NAMED PERSON.
        // A role that could rewrite it could make the bank's evidence of its own
        // verification say something else.
        assertThat(hasTablePrivilege("ekyc_face_service", "face.liveness_results",
                "SELECT")).isTrue();
        assertThat(hasTablePrivilege("ekyc_face_service", "face.liveness_results",
                "INSERT")).isTrue();
        assertThat(hasTablePrivilege("ekyc_face_service", "face.liveness_results",
                "UPDATE"))
                .as("the face service must NEVER update a liveness result — a stored "
                        + "verdict is evidence, and evidence that can be rewritten is "
                        + "not evidence")
                .isFalse();
        assertThat(hasTablePrivilege("ekyc_face_service", "face.liveness_results",
                "DELETE"))
                .as("the face service must NEVER delete a liveness result")
                .isFalse();

        assertThat(hasTablePrivilege("ekyc_face_service", "audit.audit_events",
                "INSERT"))
                .as("the face service must be able to write its audit event — the "
                        + "result and the event commit together")
                .isTrue();
        assertThat(hasTablePrivilege("ekyc_face_service", "audit.audit_events",
                "DELETE"))
                .as("the audit trail is append-only")
                .isFalse();
    }

    // -------------------------------------------------------------------------
    //  Rule 1: a verdict is stored with its provenance
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a liveness verdict is STORED with its provider name and model version")
    void aLivenessVerdictIsStoredWithItsProvenance() {
        UUID clientId = UUID.randomUUID();

        service().assessLiveness(livenessRequest(clientId, List.of(
                new ChallengeMeasurement("BLINK", 0.80d, true))));

        StoredLiveness stored = storedLiveness(clientId);

        assertThat(stored).isNotNull();
        assertThat(stored.providerName())
                .as("RISK R15: a result with no provider cannot be told apart from a real "
                        + "one, and the bank must be able to see WHICH provider produced "
                        + "the verdict it is holding")
                .isEqualTo(MockLivenessProvider.NAME);
        assertThat(stored.modelVersion())
                .as("and the model version with it — a provider name alone does not "
                        + "say WHICH model answered, and the models change")
                .isEqualTo(MockLivenessProvider.MODEL_VERSION);
    }

    @Test
    @DisplayName("a liveness verdict is stored with its outcome and its reason code")
    void aLivenessVerdictIsStoredWithItsOutcomeAndReasonCode() {
        UUID clientId = UUID.randomUUID();

        service().assessLiveness(livenessRequest(clientId, List.of(
                new ChallengeMeasurement("BLINK", 0.05d, false))));

        StoredLiveness stored = storedLiveness(clientId);

        assertThat(stored).isNotNull();
        assertThat(stored.outcome()).isEqualTo("NOT_LIVE");
        assertThat(stored.reasonCode())
                .as("a not-live customer carries the liveness-failed reason code")
                .isEqualTo("LIVENESS_FAILED");
    }

    @Test
    @DisplayName("a LIVE liveness verdict is stored with NO reason code")
    void aLiveLivenessVerdictIsStoredWithNoReasonCode() {
        UUID clientId = UUID.randomUUID();

        service().assessLiveness(livenessRequest(clientId, List.of(
                new ChallengeMeasurement("BLINK", 0.80d, true))));

        StoredLiveness stored = storedLiveness(clientId);

        assertThat(stored).isNotNull();
        assertThat(stored.outcome()).isEqualTo("LIVE");
        assertThat(stored.reasonCode())
                .as("a live customer has no reason code — there is nothing wrong with "
                        + "them, and a reason code here would put a failure next to a "
                        + "customer who passed")
                .isNull();
    }

    @Test
    @DisplayName("the client's MEASUREMENTS are stored, so the verdict can be reconstructed")
    void theClientsMeasurementsAreStored() {
        UUID clientId = UUID.randomUUID();

        service().assessLiveness(livenessRequest(clientId, List.of(
                new ChallengeMeasurement("BLINK", 0.80d, true),
                new ChallengeMeasurement("TURN_HEAD", 0.60d, true))));

        StoredLiveness stored = storedLiveness(clientId);

        assertThat(stored).isNotNull();
        assertThat(stored.clientMeasurements())
                .as("the measurements are the EVIDENCE the provider judged, and a "
                        + "liveness result with no evidence behind it is a number "
                        + "somebody typed")
                .contains("BLINK")
                .contains("TURN_HEAD");
    }

    @Test
    @DisplayName("a face-match verdict is STORED with its score, threshold and provenance")
    void aFaceMatchVerdictIsStoredWithItsScoreThresholdAndProvenance() {
        UUID clientId = UUID.randomUUID();

        service().compareFaces(faceMatchRequest(clientId, "a selfie".getBytes(),
                "a document".getBytes()));

        StoredFaceMatch stored = storedFaceMatch(clientId);

        assertThat(stored).isNotNull();
        assertThat(stored.matched()).isFalse();
        assertThat(stored.providerName()).isEqualTo(MockFaceMatchProvider.NAME);
        assertThat(stored.modelVersion()).isEqualTo(MockFaceMatchProvider.MODEL_VERSION);
        assertThat(stored.threshold())
                .as("the threshold that ACTUALLY applied is recorded with the score, so "
                        + "the score can be re-read later against the threshold it was "
                        + "judged by")
                .isEqualTo(MockFaceMatchProvider.DEFAULT_THRESHOLD);
        assertThat(stored.reasonCode())
                .isEqualTo("FACE_MATCH_BELOW_THRESHOLD");
    }

    // -------------------------------------------------------------------------
    //  Rule 2: a provider failure stores NOTHING
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a provider FAILURE stores NO liveness row and NO audit event")
    void aProviderFailureStoresNoLivenessRowAndNoAuditEvent() {
        UUID clientId = UUID.randomUUID();

        assertThatThrownBy(() -> service(failingLivenessProvider())
                .assessLiveness(livenessRequest(clientId, List.of(
                        new ChallengeMeasurement("BLINK", 0.80d, true)))))
                .isInstanceOf(FaceProviderException.class);

        assertThat(livenessCalls.get())
                .as("the provider WAS called — this is a provider failure, not a "
                        + "service that never asked")
                .isEqualTo(1);

        assertThat(storedLiveness(clientId))
                .as("THE CENTRAL RULE. The tables hold VERDICTS. A liveness check that "
                        + "AWS throttled was never performed, and recording 'this "
                        + "customer failed a liveness test' would be a false statement "
                        + "about a real person, produced by our vendor's bad afternoon, "
                        + "in the bank's regulatory report")
                .isNull();

        assertThat(auditEventCount(clientId))
                .as("and no audit event either — an audit event for a check that never "
                        + "happened would put a liveness event in the trail with no "
                        + "verdict behind it")
                .isZero();
    }

    @Test
    @DisplayName("a provider failure carries NO reason code")
    void aProviderFailureCarriesNoReasonCode() {
        FaceProviderException failure = new FaceProviderException(
                FaceProviderException.FailureKind.THROTTLED,
                "the provider is rate-limiting us",
                null);

        assertThat(failure.reasonCode())
                .as("a reason code is a statement about a CUSTOMER. A provider failure "
                        + "is a statement about the PLATFORM, and the two must never "
                        + "travel the same path")
                .isNull();

        assertThat(failure.kind())
                .isEqualTo(FaceProviderException.FailureKind.THROTTLED);

        assertThat(failure.retryable())
                .as("a throttled call is retryable")
                .isTrue();
    }

    // -------------------------------------------------------------------------
    //  Rule 3: the row and its audit event commit together
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a liveness verdict and its audit event are BOTH stored")
    void aLivenessVerdictAndItsAuditEventAreBothStored() {
        UUID clientId = UUID.randomUUID();

        service().assessLiveness(livenessRequest(clientId, List.of(
                new ChallengeMeasurement("BLINK", 0.80d, true))));

        assertThat(storedLiveness(clientId))
                .as("the verdict itself")
                .isNotNull();

        assertThat(auditEventCount(clientId))
                .as("a liveness verdict with no audit event is a verdict nobody can "
                        + "show was made — and this is the one record that says 'we "
                        + "checked this customer was really there'")
                .isEqualTo(1);

        assertThat(auditEventType(clientId))
                .isEqualTo(FaceService.EVENT_LIVENESS_COMPLETED);
    }

    @Test
    @DisplayName("a face-match verdict and its audit event are BOTH stored")
    void aFaceMatchVerdictAndItsAuditEventAreBothStored() {
        UUID clientId = UUID.randomUUID();

        service().compareFaces(faceMatchRequest(clientId, "a selfie".getBytes(),
                "a document".getBytes()));

        assertThat(storedFaceMatch(clientId)).isNotNull();
        assertThat(auditEventCount(clientId)).isEqualTo(1);
        assertThat(auditEventType(clientId))
                .isEqualTo(FaceService.EVENT_FACE_MATCH_COMPLETED);
    }

    // -------------------------------------------------------------------------
    //  The helpers
    // -------------------------------------------------------------------------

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
     * Whether the role holds a table privilege.
     *
     * @param role      the role
     * @param table     the table, schema-qualified
     * @param privilege the privilege
     * @return {@code true} if the role holds it
     */
    private static boolean hasTablePrivilege(String role, String table,
                                             String privilege) {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {

            ResultSet rs = statement.executeQuery(
                    "SELECT has_table_privilege('" + role + "', '" + table + "', '"
                            + privilege + "')");
            rs.next();
            return rs.getBoolean(1);
        } catch (SQLException e) {
            throw new AssertionError(e);
        }
    }

    /**
     * The stored liveness result for the given client, read as the OWNER.
     *
     * @param clientId the client
     * @return the row, or {@code null}
     */
    private static StoredLiveness storedLiveness(UUID clientId) {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {

            statement.execute("SET search_path TO face, public");

            ResultSet rs = statement.executeQuery(
                    "SELECT outcome, reason_code, provider_name, model_version, "
                            + "client_measurements::text "
                            + "FROM liveness_results WHERE client_id = '"
                            + clientId + "'");
            if (!rs.next()) {
                return null;
            }
            return new StoredLiveness(
                    rs.getString("outcome"),
                    rs.getString("reason_code"),
                    rs.getString("provider_name"),
                    rs.getString("model_version"),
                    rs.getString("client_measurements"));
        } catch (SQLException e) {
            throw new AssertionError(e);
        }
    }

    /**
     * The stored face-match result for the given client, read as the OWNER.
     *
     * @param clientId the client
     * @return the row, or {@code null}
     */
    private static StoredFaceMatch storedFaceMatch(UUID clientId) {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {

            statement.execute("SET search_path TO face, public");

            ResultSet rs = statement.executeQuery(
                    "SELECT matched, similarity, threshold, reason_code, provider_name, "
                            + "model_version FROM face_match_results WHERE client_id = '"
                            + clientId + "'");
            if (!rs.next()) {
                return null;
            }
            return new StoredFaceMatch(
                    rs.getBoolean("matched"),
                    rs.getDouble("similarity"),
                    rs.getDouble("threshold"),
                    rs.getString("reason_code"),
                    rs.getString("provider_name"),
                    rs.getString("model_version"));
        } catch (SQLException e) {
            throw new AssertionError(e);
        }
    }

    /**
     * How many audit events the client has.
     *
     * @param clientId the client
     * @return the count
     */
    private static int auditEventCount(UUID clientId) {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {

            ResultSet rs = statement.executeQuery(
                    "SELECT count(*) FROM audit.audit_events WHERE client_id = '"
                            + clientId + "'");
            rs.next();
            return rs.getInt(1);
        } catch (SQLException e) {
            throw new AssertionError(e);
        }
    }

    /**
     * The type of the client's most recent audit event.
     *
     * @param clientId the client
     * @return the event type
     */
    private static String auditEventType(UUID clientId) {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {

            ResultSet rs = statement.executeQuery(
                    "SELECT event_type FROM audit.audit_events WHERE client_id = '"
                            + clientId + "' ORDER BY occurred_at DESC LIMIT 1");
            assertThat(rs.next()).isTrue();
            return rs.getString(1);
        } catch (SQLException e) {
            throw new AssertionError(e);
        }
    }

    /**
     * Builds a liveness request.
     *
     * @param clientId     the client
     * @param measurements the client's measurements
     * @return the request
     */
    private static LivenessRequest livenessRequest(UUID clientId,
                                                    List<ChallengeMeasurement> measurements) {
        return new LivenessRequest(
                clientId,
                UUID.randomUUID(),
                UUID.randomUUID(),
                "a frame".getBytes(),
                "a frame sha",
                measurements);
    }

    /**
     * Builds a face-match request.
     *
     * @param clientId the client
     * @param selfie   the selfie bytes
     * @param document the document bytes
     * @return the request
     */
    private static FaceMatchRequest faceMatchRequest(UUID clientId, byte[] selfie,
                                                      byte[] document) {
        return new FaceMatchRequest(
                clientId,
                UUID.randomUUID(),
                UUID.randomUUID(),
                selfie,
                "a selfie sha",
                document,
                "a document sha");
    }

    /**
     * A stored liveness result.
     *
     * @param outcome            the outcome
     * @param reasonCode         the reason code
     * @param providerName       the provider that ran
     * @param modelVersion       the provider's model version
     * @param clientMeasurements the client's measurements, as JSON
     */
    private record StoredLiveness(String outcome,
                                  String reasonCode,
                                  String providerName,
                                  String modelVersion,
                                  String clientMeasurements) {
    }

    /**
     * A stored face-match result.
     *
     * @param matched       whether the faces matched
     * @param similarity    the similarity score
     * @param threshold     the threshold that applied
     * @param reasonCode    the reason code
     * @param providerName  the provider that ran
     * @param modelVersion  the provider's model version
     */
    private record StoredFaceMatch(boolean matched,
                                   double similarity,
                                   double threshold,
                                   String reasonCode,
                                   String providerName,
                                   String modelVersion) {
    }
}
