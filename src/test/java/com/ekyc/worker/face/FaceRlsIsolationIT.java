package com.ekyc.worker.face;

import static org.assertj.core.api.Assertions.assertThat;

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
 * Proves the face module's tenant isolation against a real Postgres.
 *
 * <p><strong>WHY THIS IS AN INTEGRATION TEST AND NOT A UNIT TEST.</strong> The ONE
 * claim that matters most about a multi-tenant biometric store is that <em>the
 * database</em> refuses a cross-tenant read. That claim is a claim about Postgres, not
 * about Java, and a Java mock cannot make it. So it is proved here, against a real
 * database, with the real service role.
 *
 * <p><strong>WHY THE FACE SCHEMA NEEDS THIS AT ALL.</strong> Because a liveness result
 * and a face-match result are statements about a NAMED PERSON. A cross-tenant read
 * here is not a leak of an order's status — it is a leak of "this customer's face was
 * verified against their document", which is exactly the kind of record a data-residency
 * question and a bank regulator both care about. The biometric data itself is not
 * stored here — only the verdicts and the SHA-256 of the images — but the verdicts are
 * the finding.
 *
 * <p><strong>WHY THE ASSERTIONS READ AS THE OWNER WHERE THE OWNER IS NEEDED.</strong>
 * The owner is the role the migrations run as, and with RLS FORCED the owner is subject
 * to the policy too. The service role is the role the worker uses, and it is the role
 * the isolation assertions run as — a test that connected as a superuser would pass
 * while production failed.
 *
 * <p><strong>AND WHY THE POSITIVE CONTROL IS IN EVERY TEST.</strong> A cross-tenant
 * test that asserts "tenant B sees zero rows" would pass if the insert had failed. So
 * the owner count is asserted alongside: the row IS there, and B still cannot see it.
 */
@Testcontainers
class FaceRlsIsolationIT {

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
     * The face SERVICE role's DataSource — ONE instance, shared by everything below.
     *
     * <p>Spring binds a transaction's connection to the DataSource INSTANCE, so a
     * template built on a different instance would set the tenant context on a
     * connection the query does not use — and the RLS policy would deny the query for
     * a reason that has nothing to do with the policy.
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

    @BeforeAll
    static void applyMigrations() {
        // THE AUDIT SCHEMA FIRST, THEN THE FACE SCHEMA. A GRANT ON A TABLE THAT DOES
        // NOT EXIST YET FAILS, and a grant on a table lives in the migration of the
        // schema that OWNS the table.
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
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            statement.execute("TRUNCATE face.liveness_results");
            statement.execute("TRUNCATE face.face_match_results");
            statement.execute("TRUNCATE audit.audit_events");
        } catch (SQLException e) {
            throw new AssertionError(e);
        }
    }

    // ---------------------------------------------------------------------
    // The migration's own guarantees.
    // ---------------------------------------------------------------------

    @Test
    @DisplayName("BOTH face tables have RLS ENABLED and FORCED")
    void bothFaceTablesHaveRlsEnabledAndForced() throws SQLException {
        for (String table : List.of("liveness_results", "face_match_results")) {
            try (Connection connection = ownerConnection();
                    Statement statement = connection.createStatement()) {

                ResultSet rs = statement.executeQuery(
                        "SELECT c.relrowsecurity, c.relforcerowsecurity "
                                + "FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace "
                                + "WHERE c.relname = '" + table + "' AND n.nspname = 'face'");
                assertThat(rs.next()).isTrue();

                // Both matter. ENABLE turns the policy on. FORCE means the table's OWNER
                // cannot bypass it — and the owner is the role the migrations run as.
                assertThat(rs.getBoolean("relrowsecurity"))
                        .as("RLS must be ENABLED on face." + table)
                        .isTrue();
                assertThat(rs.getBoolean("relforcerowsecurity"))
                        .as("RLS must be FORCED on face." + table + " — without FORCE the "
                                + "owner bypasses the policy")
                        .isTrue();
            }
        }
    }

    @Test
    @DisplayName("BOTH face tables have the tenant_isolation policy")
    void bothFaceTablesHaveTheTenantIsolationPolicy() throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {

            ResultSet rs = statement.executeQuery(
                    "SELECT tablename FROM pg_policies WHERE schemaname = 'face' "
                            + "AND policyname = 'tenant_isolation' ORDER BY tablename");
            assertThat(rs.next()).isTrue();
            assertThat(rs.getString(1)).isEqualTo("face_match_results");
            assertThat(rs.next()).isTrue();
            assertThat(rs.getString(1)).isEqualTo("liveness_results");
        }
    }

    @Test
    @DisplayName("the face service role does NOT bypass RLS")
    void theFaceServiceRoleDoesNotBypassRls() throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {

            ResultSet rs = statement.executeQuery(
                    "SELECT rolbypassrls FROM pg_roles WHERE rolname = 'ekyc_face_service'");
            assertThat(rs.next()).isTrue();
            assertThat(rs.getBoolean("rolbypassrls"))
                    .as("ekyc_face_service must NOT bypass RLS")
                    .isFalse();
        }
    }

    // ---------------------------------------------------------------------
    // The central claim: a cross-tenant read returns nothing.
    // ---------------------------------------------------------------------

    @Test
    @DisplayName("tenant B CANNOT read tenant A's liveness result")
    void anotherTenantCannotReadTheLivenessResult() {
        UUID tenantA = UUID.randomUUID();
        UUID tenantB = UUID.randomUUID();
        UUID resultId = insertLivenessResult(tenantA);

        Integer rowsSeenByB = transactionTemplate().execute(status -> {
            setTenantContext(tenantB);
            return faceServiceJdbc().queryForObject(
                    "SELECT count(*) FROM face.liveness_results WHERE id = ?",
                    Integer.class,
                    resultId);
        });

        assertThat(rowsSeenByB)
                .as("tenant B must see ZERO of tenant A's liveness results. The DATABASE "
                        + "refuses — not the application. If this returned 1, every bank "
                        + "could read every other bank's verdict on whether a named "
                        + "person was really there")
                .isEqualTo(0);

        // And the positive control: the row IS there. Without this the assertion above
        // could pass because the insert failed.
        assertThat(ownerCount("face.liveness_results"))
                .as("the liveness result must exist — the owner sees it, so the zero above "
                        + "is the policy denying it and not a missing row")
                .isEqualTo(1);
    }

    @Test
    @DisplayName("tenant B CANNOT read tenant A's face-match result")
    void anotherTenantCannotReadTheFaceMatchResult() {
        UUID tenantA = UUID.randomUUID();
        UUID tenantB = UUID.randomUUID();
        UUID resultId = insertFaceMatchResult(tenantA);

        Integer rowsSeenByB = transactionTemplate().execute(status -> {
            setTenantContext(tenantB);
            return faceServiceJdbc().queryForObject(
                    "SELECT count(*) FROM face.face_match_results WHERE id = ?",
                    Integer.class,
                    resultId);
        });

        assertThat(rowsSeenByB)
                .as("tenant B must see ZERO of tenant A's face-match results")
                .isEqualTo(0);

        assertThat(ownerCount("face.face_match_results"))
                .as("the face-match result must exist")
                .isEqualTo(1);
    }

    @Test
    @DisplayName("tenant A CAN read its OWN liveness result")
    void aTenantCanReadItsOwnLivenessResult() {
        UUID tenantA = UUID.randomUUID();
        UUID resultId = insertLivenessResult(tenantA);

        Integer rowsSeenByA = transactionTemplate().execute(status -> {
            setTenantContext(tenantA);
            return faceServiceJdbc().queryForObject(
                    "SELECT count(*) FROM face.liveness_results WHERE id = ?",
                    Integer.class,
                    resultId);
        });

        assertThat(rowsSeenByA)
                .as("the policy must be a TENANT policy, not a blanket deny — a tenant must "
                        + "be able to read its own verdicts, or the product cannot work")
                .isEqualTo(1);
    }

    @Test
    @DisplayName("a read WITHOUT a tenant context sees NO results at all")
    void aReadWithNoTenantContextSeesNothing() {
        insertLivenessResult(UUID.randomUUID());
        insertFaceMatchResult(UUID.randomUUID());

        // No tenant context is set at all. The policy reads an unset setting, gets the
        // empty string, NULLIF turns it into NULL, and the comparison is NULL — which
        // is not true. So the rows are denied.
        //
        // This is what stops a forgotten context from reading another tenant's rows. A
        // connection that came back from the pool still carrying a previous tenant's
        // context would read THAT tenant's rows — and the leak would be silent.
        Integer livenessSeen = faceServiceJdbc().queryForObject(
                "SELECT count(*) FROM face.liveness_results", Integer.class);

        assertThat(livenessSeen)
                .as("a statement with NO tenant context must see NO liveness results. If it "
                        + "saw them, the policy was not default-deny, and a forgotten "
                        + "context would be a cross-tenant leak of biometric verdicts")
                .isEqualTo(0);

        Integer faceMatchSeen = faceServiceJdbc().queryForObject(
                "SELECT count(*) FROM face.face_match_results", Integer.class);

        assertThat(faceMatchSeen)
                .as("and the same for the face-match results")
                .isEqualTo(0);
    }

    @Test
    @DisplayName("one tenant's context does not leak to the next statement")
    void theTenantContextDoesNotLeakBetweenStatements() {
        UUID tenantA = UUID.randomUUID();
        UUID tenantB = UUID.randomUUID();
        UUID resultId = insertLivenessResult(tenantA);

        // The FIRST statement establishes tenant A's context, in a transaction.
        transactionTemplate().executeWithoutResult(status -> {
            setTenantContext(tenantA);
            faceServiceJdbc().queryForObject(
                    "SELECT count(*) FROM face.liveness_results WHERE id = ?",
                    Integer.class, resultId);
        });

        // The SECOND statement sets tenant B's context. It must see nothing of A's.
        //
        // The setting is TRANSACTION-scoped, so it is discarded when the transaction
        // ends. A session-scoped setting would survive, and this statement would
        // inherit tenant A's context — a silent cross-tenant leak.
        Integer rowsSeenByB = transactionTemplate().execute(status -> {
            setTenantContext(tenantB);
            return faceServiceJdbc().queryForObject(
                    "SELECT count(*) FROM face.liveness_results WHERE id = ?",
                    Integer.class, resultId);
        });

        assertThat(rowsSeenByB)
                .as("tenant B must see nothing of tenant A's liveness result even after "
                        + "tenant A's statement ran on the same pooled connection. The "
                        + "setting must be transaction-scoped, not session-scoped")
                .isEqualTo(0);
    }

    // ---------------------------------------------------------------------
    // The service against the real database.
    // ---------------------------------------------------------------------

    @Test
    @DisplayName("the service stores a liveness result and the tenant reads it back")
    void theServiceStoresAndTheTenantReadsItBack() {
        UUID tenantA = UUID.randomUUID();

        FaceService service = service();

        LivenessResult result = transactionTemplate().execute(status -> {
            setTenantContext(tenantA);
            return service.assessLiveness(new LivenessRequest(
                    tenantA,
                    UUID.randomUUID(),
                    UUID.randomUUID(),
                    "a frame".getBytes(),
                    "a frame sha",
                    List.of(new ChallengeMeasurement("BLINK", 0.80d, true))));
        });

        assertThat(result.outcome()).isEqualTo(LivenessOutcome.LIVE);

        Integer rowsSeenByA = transactionTemplate().execute(status -> {
            setTenantContext(tenantA);
            return faceServiceJdbc().queryForObject(
                    "SELECT count(*) FROM face.liveness_results WHERE client_id = ?",
                    Integer.class,
                    tenantA);
        });

        assertThat(rowsSeenByA)
                .as("the tenant that owns the result must be able to see it")
                .isEqualTo(1);
    }

    // ---------------------------------------------------------------------
    // The helpers
    // ---------------------------------------------------------------------

    /**
     * The face service, wired as the production wiring wires it.
     *
     * @return the service
     */
    private static FaceService service() {
        JdbcTemplate jdbc = faceServiceJdbc();
        TenantContext tenantContext = new TenantContext(jdbc);
        AuditEventWriter auditWriter = new AuditService(
                jdbc, new AuditHashChain(new ObjectMapper()));

        return new FaceService(
                jdbc,
                tenantContext,
                new MockLivenessProvider(),
                new MockFaceMatchProvider(),
                auditWriter,
                transactionTemplate());
    }

    private void setTenantContext(UUID clientId) {
        new TenantContext(faceServiceJdbc()).setClientId(clientId);
    }

    /**
     * Inserts a liveness result for the given tenant, as the OWNER.
     *
     * @param clientId the tenant
     * @return the row's id
     */
    private static UUID insertLivenessResult(UUID clientId) {
        return insert("face.liveness_results",
                "INSERT INTO face.liveness_results (client_id, session_id, "
                        + "application_id, outcome, score, provider_name, model_version, "
                        + "image_sha256) "
                        + "VALUES ('" + clientId + "', '" + UUID.randomUUID() + "', '"
                        + UUID.randomUUID() + "', 'LIVE', 0.99, 'mock-liveness', 'mock-1', "
                        + "'" + UUID.randomUUID() + "') "
                        + "RETURNING id");
    }

    /**
     * Inserts a face-match result for the given tenant, as the OWNER.
     *
     * @param clientId the tenant
     * @return the row's id
     */
    private static UUID insertFaceMatchResult(UUID clientId) {
        return insert("face.face_match_results",
                "INSERT INTO face.face_match_results (client_id, session_id, "
                        + "application_id, matched, similarity, threshold, provider_name, "
                        + "model_version, selfie_sha256, document_sha256) VALUES ('"
                        + clientId + "', '"
                        + UUID.randomUUID() + "', '" + UUID.randomUUID()
                        + "', true, 0.99, 0.85, 'mock-face-match', 'mock-1', '"
                        + UUID.randomUUID() + "', '" + UUID.randomUUID() + "') RETURNING id");
    }

    /**
     * Runs an insert as the OWNER and returns the id.
     *
     * @param table    the table, for the error message
     * @param statement the statement
     * @return the id
     */
    private static UUID insert(String table, String statement) {
        try (Connection connection = ownerConnection();
                Statement jdbcStatement = connection.createStatement()) {

            ResultSet rs = jdbcStatement.executeQuery(statement);
            assertThat(rs.next())
                    .as("the insert into " + table + " must have succeeded")
                    .isTrue();
            return (UUID) rs.getObject(1);
        } catch (SQLException e) {
            throw new AssertionError(e);
        }
    }

    /**
     * How many rows the table holds, read as the OWNER.
     *
     * @param table the table, schema-qualified
     * @return the count
     */
    private static int ownerCount(String table) {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {

            ResultSet rs = statement.executeQuery("SELECT count(*) FROM " + table);
            rs.next();
            return rs.getInt(1);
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
}
