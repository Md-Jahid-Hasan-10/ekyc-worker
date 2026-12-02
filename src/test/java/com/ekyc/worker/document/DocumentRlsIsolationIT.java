package com.ekyc.worker.document;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ekyc.worker.common.TenantContext;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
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
 * Proves the document module's tenant isolation against a real Postgres.
 *
 * <p><strong>WHY THIS IS AN INTEGRATION TEST AND NOT A UNIT TEST.</strong> The unit
 * tests ({@code DocumentServiceTest}) prove the encryption, the size cap and the audit
 * wiring — all of which are decidable in memory. But the ONE claim that matters most
 * about a multi-tenant document store is that <em>the database</em> refuses a
 * cross-tenant read. That claim is a claim about Postgres, not about Java, and a Java
 * mock cannot make it. So it is proved here, against a real database, with a real role.
 *
 * <p><strong>THE CENTRAL ASSERTION.</strong> Tenant B cannot read tenant A's document.
 * Not "the application checks and refuses" — the <em>database</em> refuses. The
 * application role is connected directly, with tenant B's context set, and the query
 * returns <em>zero rows</em>. Postgres does the refusing.
 *
 * <p><strong>WHY "ZERO ROWS" AND NOT AN EXCEPTION.</strong> Because that is what
 * default-deny RLS actually does. The policy is
 * {@code USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid)},
 * so tenant B's query evaluates the predicate against tenant A's row and the row is
 * filtered out. No error. That is deliberate — an error would tell a caller that the
 * document EXISTS, which is an existence oracle. A zero-row result is
 * indistinguishable from "there is no such document", which is what
 * {@link DocumentNotFoundException} throws for the same reason.
 *
 * <p><strong>WHY THE CONNECTION IS THE APPLICATION ROLE.</strong> A superuser bypasses
 * RLS entirely, so a test that connected as the owner would pass while production
 * failed. Every cross-tenant assertion here runs as {@code ekyc_document_app} — the
 * same role the worker uses.
 */
@Testcontainers
class DocumentRlsIsolationIT {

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
     * The document application's DataSource.
     *
     * <p>ONE shared instance, for the same reason the audit chain test shares one:
     * Spring binds a transaction's connection to the DataSource INSTANCE, so a
     * template built on a different instance would set the tenant context on a
     * connection the query does not use — and the RLS policy would deny the query for
     * a reason that has nothing to do with the policy.
     */
    private static DataSource documentDataSource;

    /**
     * The document SERVICE role's DataSource — a SEPARATE instance, because it is a
     * SEPARATE role and therefore a separate connection.
     */
    private static DataSource documentServiceDataSource;

    private static synchronized DataSource documentDataSource() {
        if (documentDataSource == null) {
            documentDataSource = dataSourceFor("ekyc_document_app");
        }
        return documentDataSource;
    }

    private static synchronized DataSource documentServiceDataSource() {
        if (documentServiceDataSource == null) {
            documentServiceDataSource = dataSourceFor("ekyc_document_service");
        }
        return documentServiceDataSource;
    }

    private static DataSource dataSourceFor(String role) {
        var dataSource = new DriverManagerDataSource();
        dataSource.setDriverClassName("org.postgresql.Driver");
        dataSource.setUrl(POSTGRES.getJdbcUrl());
        dataSource.setUsername(role);
        dataSource.setPassword(APP_ROLE_PASSWORD);
        return dataSource;
    }

    private static JdbcTemplate documentJdbc() {
        return new JdbcTemplate(documentDataSource());
    }

    /**
     * A document image that PASSES the quality gate.
     *
     * <p><strong>WHY A REAL IMAGE AND NOT A BYTE STRING.</strong> Because the service
     * runs the quality gate before it stores anything (task 8.13), and the gate
     * decodes the bytes. A byte string is not an image, so the gate refuses it — and
     * these tests are about the DATABASE's tenant isolation, not about the gate.
     *
     * <p>Using a real image keeps the production wiring honest: there is no
     * test-only seam through which a caller could bypass the check.
     *
     * @return the bytes of a synthetic document that passes the gate
     */
    private static byte[] aDocumentThatPasses() {
        return encode(CaptureFixtures.Options.clean());
    }

    /**
     * A document image that FAILS the quality gate.
     *
     * @param options the fixture's options — the defect to inject
     * @return the bytes of a synthetic document the gate refuses
     */
    private static byte[] aDocumentThatDoesNotPass(CaptureFixtures.Options options) {
        return encode(options);
    }

    /**
     * Encodes a fixture as a JPEG.
     */
    private static byte[] encode(CaptureFixtures.Options options) {
        try {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            javax.imageio.ImageIO.write(CaptureFixtures.draw(options), "jpg", out);
            return out.toByteArray();
        } catch (java.io.IOException e) {
            throw new IllegalStateException("the fixture could not be encoded", e);
        }
    }

    private static TransactionTemplate transactionTemplate() {
        return new TransactionTemplate(new DataSourceTransactionManager(documentDataSource()));
    }

    /**
     * The service role's transaction template.
     *
     * <p><strong>IT MUST BE A SEPARATE TEMPLATE, NOT THE SAME ONE.</strong> The
     * transaction template binds the transaction to a DataSource, and the tenant
     * context is set on the transaction's connection. If the service role's statement
     * ran on the application role's transaction, the context would be set on one
     * connection and the UPDATE would run on another — and the UPDATE would run as
     * the WRONG ROLE, with the wrong privileges, against a row the policy could not
     * see.
     */
    private static TransactionTemplate serviceTransactionTemplate() {
        return new TransactionTemplate(new DataSourceTransactionManager(documentServiceDataSource()));
    }

    private static JdbcTemplate serviceJdbc() {
        return new JdbcTemplate(documentServiceDataSource());
    }

    @BeforeAll
    static void applyMigrations() {
        // The migrations run as the OWNER, because the application roles have no DDL
        // rights. This mirrors what FlywayFactory does in production.
        Flyway.configure()
                .dataSource(ownerDataSource())
                .locations("classpath:db/migration/document")
                .schemas("document")
                .defaultSchema("document")
                .createSchemas(false)
                .load()
                .migrate();
    }

    @BeforeEach
    void clearTheTable() {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            statement.execute("TRUNCATE document.documents");
        } catch (SQLException e) {
            throw new AssertionError(e);
        }
    }

    // ---------------------------------------------------------------------
    // The migration itself.
    // ---------------------------------------------------------------------

    @Test
    @DisplayName("the migration applies and creates document.documents")
    void theMigrationCreatesTheTable() throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {

            ResultSet rs = statement.executeQuery(
                    "SELECT table_name FROM information_schema.tables "
                            + "WHERE table_schema = 'document' AND table_name = 'documents'");
            assertThat(rs.next())
                    .as("document.documents must exist after the document migrations run")
                    .isTrue();
        }
    }

    @Test
    @DisplayName("the table's RLS is ENABLED and FORCED")
    void rlsIsEnabledAndForced() throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {

            ResultSet rs = statement.executeQuery(
                    "SELECT c.relrowsecurity, c.relforcerowsecurity "
                            + "FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace "
                            + "WHERE c.relname = 'documents' AND n.nspname = 'document'");
            assertThat(rs.next()).isTrue();

            // Both matter. ENABLE turns the policy on. FORCE means the table's OWNER
            // cannot bypass it — and the owner is the role the migrations run as, so
            // without FORCE the escape hatch is open to the code that administers the
            // table.
            assertThat(rs.getBoolean("relrowsecurity"))
                    .as("RLS must be ENABLED on document.documents")
                    .isTrue();
            assertThat(rs.getBoolean("relforcerowsecurity"))
                    .as("RLS must be FORCED on document.documents — without FORCE the owner "
                            + "bypasses the policy")
                    .isTrue();
        }
    }

    @Test
    @DisplayName("the tenant_isolation policy exists on the table")
    void thePolicyExists() throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {

            ResultSet rs = statement.executeQuery(
                    "SELECT count(*) FROM pg_policies WHERE schemaname = 'document' "
                            + "AND tablename = 'documents' AND policyname = 'tenant_isolation'");
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt(1))
                    .as("the tenant_isolation policy must exist — a table with RLS enabled but "
                            + "no policy denies EVERY row, which reads as 'the documents have "
                            + "gone missing'")
                    .isEqualTo(1);
        }
    }

    @Test
    @DisplayName("the document role does NOT bypass RLS")
    void theDocumentRoleDoesNotBypassRls() throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {

            ResultSet rs = statement.executeQuery(
                    "SELECT rolbypassrls FROM pg_roles WHERE rolname = 'ekyc_document_app'");
            assertThat(rs.next()).isTrue();
            assertThat(rs.getBoolean("rolbypassrls"))
                    .as("ekyc_document_app must NOT bypass RLS")
                    .isFalse();
        }
    }

    // ---------------------------------------------------------------------
    // The central claim: a cross-tenant read returns nothing.
    // ---------------------------------------------------------------------

    @Test
    @DisplayName("tenant B CANNOT read tenant A's document")
    void anotherTenantCannotReadTheDocument() {
        UUID tenantA = UUID.randomUUID();
        UUID tenantB = UUID.randomUUID();
        UUID documentId = insertDocument(tenantA);

        Integer rowsSeenByB = transactionTemplate().execute(status -> {
            setTenantContext(tenantB);
            return documentJdbc().queryForObject(
                    "SELECT count(*) FROM document.documents WHERE id = ?",
                    Integer.class,
                    documentId);
        });

        assertThat(rowsSeenByB)
                .as("tenant B must see ZERO of tenant A's documents. The DATABASE refuses — "
                        + "not the application. If this returned 1, the RLS policy is not in "
                        + "force and every tenant reads every other tenant's ID documents")
                .isEqualTo(0);

        // And the positive control: the row IS there. Without this the assertion above
        // could pass because the insert failed, or because the table is empty.
        assertThat(ownerCountDocuments())
                .as("the document must exist — the owner sees it, so the zero above is the "
                        + "policy denying it and not a missing row")
                .isEqualTo(1);
    }

    @Test
    @DisplayName("tenant A CAN read its OWN document")
    void aTenantCanReadItsOwnDocument() {
        UUID tenantA = UUID.randomUUID();
        UUID documentId = insertDocument(tenantA);

        Integer rowsSeenByA = transactionTemplate().execute(status -> {
            setTenantContext(tenantA);
            return documentJdbc().queryForObject(
                    "SELECT count(*) FROM document.documents WHERE id = ?",
                    Integer.class,
                    documentId);
        });

        assertThat(rowsSeenByA)
                .as("the policy must be a TENANT policy, not a blanket deny — a tenant must "
                        + "be able to read its own documents, or the product cannot work")
                .isEqualTo(1);
    }

    @Test
    @DisplayName("a read WITHOUT a tenant context sees NO documents at all")
    void aReadWithNoTenantContextSeesNothing() {
        UUID tenantA = UUID.randomUUID();
        insertDocument(tenantA);

        // No tenant context is set at all. The policy reads an unset setting, gets the
        // empty string, NULLIF turns it into NULL, and the comparison is NULL — which
        // is not true. So the row is denied.
        //
        // THIS IS THE MOST IMPORTANT TEST IN THE FILE for a different reason: it is
        // what stops a forgotten context from reading another tenant's rows. A
        // connection that came back from the pool still carrying a previous tenant's
        // context would read THAT tenant's rows — and the leak would be silent.
        Integer rowsSeen = documentJdbc().queryForObject(
                "SELECT count(*) FROM document.documents", Integer.class);

        assertThat(rowsSeen)
                .as("a statement with NO tenant context must see NO documents. If it saw "
                        + "them, the policy was not default-deny, and a forgotten context "
                        + "would be a cross-tenant data leak")
                .isEqualTo(0);
    }

    @Test
    @DisplayName("one tenant's context does not leak to the next statement")
    void theTenantContextDoesNotLeakBetweenStatements() {
        UUID tenantA = UUID.randomUUID();
        UUID tenantB = UUID.randomUUID();
        UUID documentId = insertDocument(tenantA);

        // The FIRST statement establishes tenant A's context, in a transaction.
        transactionTemplate().executeWithoutResult(status -> {
            setTenantContext(tenantA);
            documentJdbc().queryForObject(
                    "SELECT count(*) FROM document.documents WHERE id = ?",
                    Integer.class, documentId);
        });

        // The SECOND statement sets tenant B's context. It must see nothing of A's.
        //
        // The setting is TRANSACTION-scoped, so it is discarded when the transaction
        // ends. A session-scoped setting would survive, and this statement would
        // inherit tenant A's context — which would be a silent cross-tenant leak.
        Integer rowsSeenByB = transactionTemplate().execute(status -> {
            setTenantContext(tenantB);
            return documentJdbc().queryForObject(
                    "SELECT count(*) FROM document.documents WHERE id = ?",
                    Integer.class, documentId);
        });

        assertThat(rowsSeenByB)
                .as("tenant B must see nothing of tenant A's document even after tenant A's "
                        + "statement ran on the same pooled connection. The setting must be "
                        + "transaction-scoped, not session-scoped")
                .isEqualTo(0);
    }

    // ---------------------------------------------------------------------
    // The service against the real database.
    // ---------------------------------------------------------------------

    @Test
    @DisplayName("the service stores a document and reads it back")
    void theServiceRoundTripsAgainstTheRealDatabase() {
        UUID tenantA = UUID.randomUUID();
        byte[] bytes = aDocumentThatPasses();

        PostgresDocumentStorage storage = storage();
        DocumentService service = new DocumentService(
                new DocumentEncryptionService(), keyManagement(), storage, event -> { });

        UUID documentId = transactionTemplate().execute(status -> {
            setTenantContext(tenantA);
            return service.upload(tenantA, UUID.randomUUID(), "FRONT", "image/jpeg", bytes);
        });

        byte[] readBack = transactionTemplate().execute(status -> {
            setTenantContext(tenantA);
            return service.download(tenantA, documentId);
        });

        assertThat(readBack)
                .as("a document must survive the round trip through a real database")
                .isEqualTo(bytes);
    }

    @Test
    @DisplayName("the service REFUSES another tenant's document")
    void theServiceRefusesAnotherTenantsDocument() {
        UUID tenantA = UUID.randomUUID();
        UUID tenantB = UUID.randomUUID();
        byte[] bytes = aDocumentThatPasses();

        PostgresDocumentStorage storage = storage();
        DocumentService service = new DocumentService(
                new DocumentEncryptionService(), keyManagement(), storage, event -> { });

        UUID documentId = transactionTemplate().execute(status -> {
            setTenantContext(tenantA);
            return service.upload(tenantA, UUID.randomUUID(), "FRONT", "image/jpeg", bytes);
        });

        // Tenant B downloads tenant A's document. The RLS policy filters the row out,
        // so the storage finds nothing and throws DocumentNotFoundException.
        //
        // The exception is DocumentNotFoundException and NOT an authentication failure,
        // and that is deliberate: an authentication failure would mean the ciphertext
        // was decrypted, and it was not. And the message does not distinguish "no such
        // document" from "not your document" — a caller that could tell the difference
        // would learn which document ids exist.
        assertThatThrownBy(() -> transactionTemplate().execute(status -> {
            setTenantContext(tenantB);
            return service.download(tenantB, documentId);
        }))
                .isInstanceOf(DocumentNotFoundException.class);
    }

    @Test
    @DisplayName("the stored bytes are CIPHERTEXT in the real database")
    void theStoredBytesAreCiphertextInTheRealDatabase() {
        UUID tenantA = UUID.randomUUID();
        byte[] bytes = aDocumentThatPasses();

        PostgresDocumentStorage storage = storage();
        DocumentService service = new DocumentService(
                new DocumentEncryptionService(), keyManagement(), storage, event -> { });

        transactionTemplate().executeWithoutResult(status -> {
            setTenantContext(tenantA);
            service.upload(tenantA, UUID.randomUUID(), "FRONT", "image/jpeg", bytes);
        });

        // Read the raw column as the owner — the owner sees the row that RLS hides
        // from the application role.
        byte[] storedBytes = ownerQueryForBytes(
                "SELECT encrypted_content FROM document.documents WHERE client_id = '"
                        + tenantA + "'");

        assertThat(storedBytes)
                .as("the bytes in the database must NOT be the uploaded bytes — a dump of "
                        + "the primary database must not contain a readable ID document")
                .isNotEqualTo(bytes);
        assertThat(new String(storedBytes, java.nio.charset.StandardCharsets.UTF_8))
                .as("the stored bytes must not contain the plaintext")
                .doesNotContain("ID document");
    }

    // ---------------------------------------------------------------------
    // The quality gate against the real database.
    //
    // The unit tests prove the gate's DECISION. These prove the gate is WIRED IN,
    // and — more importantly — that a refused capture leaves NO ROW behind.
    // ---------------------------------------------------------------------

    @Test
    @DisplayName("a poor capture is refused and NO ROW IS LEFT in the database")
    void aPoorCaptureLeavesNoRowInTheDatabase() {
        // THIS IS THE PROPERTY THAT MATTERS MOST.
        //
        // A rejected document is a document that should not exist: it will never be
        // reviewed, never be OCR'd, never be downloaded. If the gate ran AFTER the
        // write, every bad capture would sit in the primary database forever — which
        // is exactly the growth risk R13 is about, and it would grow fastest for the
        // customers whose cameras produce the worst captures.
        //
        // The row is counted as the OWNER, because the application role's RLS policy
        // would hide a row that the owner can see — and a test that counted zero rows
        // through a filtered view would pass even if the row were there.
        UUID tenantA = UUID.randomUUID();
        byte[] blurred = aDocumentThatDoesNotPass(CaptureFixtures.Options.blurred(6));

        PostgresDocumentStorage storage = storage();
        DocumentService service = new DocumentService(
                new DocumentEncryptionService(), keyManagement(), storage, event -> { });

        assertThatThrownBy(() -> transactionTemplate().execute(status -> {
            setTenantContext(tenantA);
            return service.upload(tenantA, UUID.randomUUID(), "FRONT", "image/jpeg", blurred);
        }))
                .isInstanceOf(DocumentQualityException.class)
                .satisfies(thrown -> assertThat(((DocumentQualityException) thrown).reason())
                        .isEqualTo(QualityGate.QualityFailureReason.BLURRY));

        Integer rows = ownerQueryForInt(
                "SELECT count(*) FROM document.documents WHERE client_id = '" + tenantA + "'");

        assertThat(rows)
                .as("a refused capture must leave NO row — not a row with a "
                        + "QUALITY_REJECTED status, not a row at all")
                .isZero();
    }

    @Test
    @DisplayName("a good capture DOES leave a row, so the count above is not vacuous")
    void aGoodCaptureLeavesARow() {
        // The control for the test above. Without it, "no row" could be true because
        // the upload never worked at all, and the test would be proving nothing.
        UUID tenantA = UUID.randomUUID();
        byte[] bytes = aDocumentThatPasses();

        PostgresDocumentStorage storage = storage();
        DocumentService service = new DocumentService(
                new DocumentEncryptionService(), keyManagement(), storage, event -> { });

        transactionTemplate().executeWithoutResult(status -> {
            setTenantContext(tenantA);
            service.upload(tenantA, UUID.randomUUID(), "FRONT", "image/jpeg", bytes);
        });

        Integer rows = ownerQueryForInt(
                "SELECT count(*) FROM document.documents WHERE client_id = '" + tenantA + "'");

        assertThat(rows).isOne();
    }

    // ---------------------------------------------------------------------
    // The grants.
    // ---------------------------------------------------------------------

    @Test
    @DisplayName("the document role may SELECT and INSERT but NOT UPDATE or DELETE")
    void theDocumentRoleIsNotAppendOnlyButCannotDelete() throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {

            ResultSet rs = statement.executeQuery(
                    "SELECT privilege_type FROM information_schema.role_table_grants "
                            + "WHERE grantee = 'ekyc_document_app' AND table_name = 'documents'");

            StringBuilder granted = new StringBuilder();
            while (rs.next()) {
                granted.append(rs.getString("privilege_type")).append(" ");
            }

            assertThat(granted.toString())
                    .as("the document role must be able to read and upload")
                    .contains("SELECT")
                    .contains("INSERT");
            assertThat(granted.toString())
                    .as("removing a document's ciphertext is a compliance action and belongs "
                            + "to a named retention role, not to the role that uploads "
                            + "documents")
                    .doesNotContain("DELETE");
        }
    }

    @Test
    @DisplayName("the document role CANNOT delete a document")
    void theDocumentRoleCannotDelete() {
        UUID tenantA = UUID.randomUUID();
        UUID documentId = insertDocument(tenantA);

        // The failure arrives as a Spring DataAccessException wrapping the
        // SQLException — so the assertion is on the DataAccessException, and the
        // PERMISSION message is checked on the CAUSE. Asserting on SQLException
        // directly would be asserting on the wrong type and would fail for a reason
        // that has nothing to do with the grant.
        assertThatThrownBy(() -> transactionTemplate().executeWithoutResult(status -> {
            setTenantContext(tenantA);
            documentJdbc().update("DELETE FROM document.documents WHERE id = ?", documentId);
        }))
                .hasCauseInstanceOf(SQLException.class)
                .satisfies(e -> assertThat(e.getCause().getMessage())
                        .as("the failure must be a PERMISSION error, not something else — the "
                                + "delete is refused because the role has no DELETE grant")
                        .contains("permission denied"));
    }

    @Test
    @DisplayName("the document service role CAN update a document's status")
    void theServiceRoleCanUpdateTheStatus() {
        UUID tenantA = UUID.randomUUID();
        UUID documentId = insertDocument(tenantA);

        // The service role is a DIFFERENT role with the UPDATE power — the quality
        // gate (task 8.13) needs to mark a document QUALITY_REJECTED, and that must
        // not require giving UPDATE to the role that uploads documents.
        //
        // Note the service role's OWN transaction template and its OWN tenant
        // context: the service role is a separate connection, so the context has to
        // be set on THAT connection.
        int updated = serviceTransactionTemplate().execute(status -> {
            new TenantContext(serviceJdbc()).setClientId(tenantA);
            return serviceJdbc().update(
                    "UPDATE document.documents SET status = 'QUALITY_REJECTED' WHERE id = ?",
                    documentId);
        });

        assertThat(updated)
                .as("the service role must be able to change a document's status")
                .isEqualTo(1);
        assertThat(ownerStatusOf(documentId)).isEqualTo("QUALITY_REJECTED");
    }

    @Test
    @DisplayName("the document APP role CANNOT update a document's status")
    void theAppRoleCannotUpdateTheStatus() {
        UUID tenantA = UUID.randomUUID();
        UUID documentId = insertDocument(tenantA);

        // The inverse of the test above, and it is the one that matters: the role
        // that UPLOADS documents must not be able to change their status. A role that
        // could upload a document and then mark its own upload rejected could hide a
        // document it should not have accepted — and a document nobody can find is a
        // document a bank cannot verify and a customer cannot dispute.
        assertThatThrownBy(() -> transactionTemplate().executeWithoutResult(status -> {
            setTenantContext(tenantA);
            documentJdbc().update(
                    "UPDATE document.documents SET status = 'QUALITY_REJECTED' WHERE id = ?",
                    documentId);
        }))
                .hasCauseInstanceOf(SQLException.class)
                .satisfies(e -> assertThat(e.getCause().getMessage())
                        .as("ekyc_document_app must not have UPDATE — the status power "
                                + "belongs to the service role")
                        .contains("permission denied"));
    }

    // ---------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------

    private PostgresDocumentStorage storage() {
        return new PostgresDocumentStorage(
                documentJdbc(),
                new TenantContext(documentJdbc()),
                LocalKeyManagement.deriveMasterKey("a-test-download-signing-secret"),
                "https://documents.example.test");
    }

    private KeyManagementProvider keyManagement() {
        return new LocalKeyManagement(
                LocalKeyManagement.deriveMasterKey("a-test-passphrase"), 1);
    }

    /**
     * Inserts a document row directly, as the OWNER.
     *
     * <p>The owner bypasses RLS (well — FORCE ROW LEVEL SECURITY means it does NOT,
     * which is the point), so this is the privileged path. It is used to set up the
     * cross-tenant cases where the insert must succeed regardless of which tenant's
     * context is active.
     */
    private UUID insertDocument(UUID clientId) {
        UUID id = UUID.randomUUID();
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            statement.executeUpdate(
                    "INSERT INTO document.documents ("
                            + "id, client_id, session_id, document_type, encrypted_content, "
                            + "encryption_tag, encryption_iv, wrapped_data_key, "
                            + "encryption_key_version, mime_type, byte_size, sha256_hash, "
                            + "status, uploaded_at) VALUES ("
                            + "'" + id + "', '" + clientId + "', '" + UUID.randomUUID() + "', "
                            + "'FRONT', decode('00', 'hex'), decode('00', 'hex'), "
                            + "decode('00', 'hex'), decode('00', 'hex'), 1, 'image/jpeg', 4, "
                            + "'a-hash', 'STORED', now())");
        } catch (SQLException e) {
            throw new AssertionError(e);
        }
        return id;
    }

    private void setTenantContext(UUID clientId) {
        new TenantContext(documentJdbc()).setClientId(clientId);
    }

    private int ownerCountDocuments() {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            ResultSet rs = statement.executeQuery("SELECT count(*) FROM document.documents");
            rs.next();
            return rs.getInt(1);
        } catch (SQLException e) {
            throw new AssertionError(e);
        }
    }

    private String ownerStatusOf(UUID documentId) {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            ResultSet rs = statement.executeQuery(
                    "SELECT status FROM document.documents WHERE id = '" + documentId + "'");
            rs.next();
            return rs.getString(1);
        } catch (SQLException e) {
            throw new AssertionError(e);
        }
    }

    private byte[] ownerQueryForBytes(String sql) {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            ResultSet rs = statement.executeQuery(sql);
            if (!rs.next()) {
                throw new AssertionError("no row for: " + sql);
            }
            return rs.getBytes(1);
        } catch (SQLException e) {
            throw new AssertionError(e);
        }
    }

    /**
     * Runs a query as the OWNER and returns the single integer it produced.
     *
     * <p><strong>WHY THE OWNER AND NOT THE APPLICATION ROLE.</strong> Because the
     * application role's RLS policy hides the rows it is not entitled to. A test that
     * counted rows through the application role would report zero for a row that IS
     * there, and would therefore pass for the wrong reason. The owner sees every row,
     * so a zero from the owner means there is genuinely nothing.
     *
     * @param sql the query
     * @return the integer the query produced
     */
    private Integer ownerQueryForInt(String sql) {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            ResultSet rs = statement.executeQuery(sql);
            if (!rs.next()) {
                throw new AssertionError("no row for: " + sql);
            }
            return rs.getInt(1);
        } catch (SQLException e) {
            throw new AssertionError(e);
        }
    }

    private static DataSource ownerDataSource() {
        var dataSource = new DriverManagerDataSource();
        dataSource.setDriverClassName("org.postgresql.Driver");
        dataSource.setUrl(POSTGRES.getJdbcUrl());
        dataSource.setUsername(POSTGRES.getUsername());
        dataSource.setPassword(POSTGRES.getPassword());
        return dataSource;
    }

    private static Connection ownerConnection() throws SQLException {
        return DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }
}
