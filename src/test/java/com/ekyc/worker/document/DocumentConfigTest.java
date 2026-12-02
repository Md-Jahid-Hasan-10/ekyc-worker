package com.ekyc.worker.document;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

/**
 * The document configuration's tests.
 *
 * <p><strong>WHY THESE TESTS EXIST.</strong> Because of what they prove about the
 * SWAP:
 *
 * <ul>
 *   <li>the KMS swap is a configuration change — a property, not a code change and
 *       not a rebuild;
 *   <li>the storage swap is a configuration change, the same way;
 *   <li>an UNRECOGNISED value is a startup failure, not a silent fallback;
 *   <li>the {@code prod} profile refuses to start with the local provider, because
 *       the local provider says it is not production ready.
 * </ul>
 *
 * <p>The last one is the important one. MASTER.md's task 4.10 calls the prod-profile
 * guard "the single most damaging mistake in this product: a pilot bank trusting a
 * non-production result", and the document module's local key management is exactly
 * that class of provider: the master key lives in a configuration value, so the
 * documents are unreadable the moment that value is rotated and readable to anyone
 * who has ever read it.
 *
 * <p>These tests use {@link MockEnvironment} rather than a full Spring context, so
 * they are fast — the same reason MASTER.md's task 4.10 asks for
 * {@code ApplicationContextRunner} rather than a full {@code @SpringBootTest}.
 */
class DocumentConfigTest {

    /**
     * Builds a configuration with the given properties and the given active profiles.
     */
    private DocumentConfig config(DocumentProperties properties, String... profiles) {
        MockEnvironment environment = new MockEnvironment();
        environment.setActiveProfiles(profiles);
        return new DocumentConfig(properties, environment);
    }

    @Test
    @DisplayName("the local provider is chosen by a property")
    void theLocalProviderIsChosenByAProperty() {
        DocumentProperties properties = new DocumentProperties();
        properties.setKeyManagement("local");

        KeyManagementProvider provider = config(properties).keyManagementProvider();

        assertThat(provider).isInstanceOf(LocalKeyManagement.class);
        assertThat(provider.name()).isEqualTo("local");
    }

    @Test
    @DisplayName("the AWS KMS provider is chosen by a property")
    void theAwsKmsProviderIsChosenByAProperty() {
        DocumentProperties properties = new DocumentProperties();
        properties.setKeyManagement("aws-kms");
        properties.getAws().setKeyId("alias/ekyc-documents");
        properties.getAws().setAccessKeyId("AKIAEXAMPLE");
        properties.getAws().setSecretAccessKey("secret");

        KeyManagementProvider provider = config(properties).keyManagementProvider();

        assertThat(provider).isInstanceOf(AwsKmsKeyManagement.class);
        assertThat(provider.name()).isEqualTo("aws-kms");
    }

    @Test
    @DisplayName("the local provider declares itself NOT production ready")
    void theLocalProviderIsNotProductionReady() {
        DocumentProperties properties = new DocumentProperties();
        properties.setKeyManagement("local");

        KeyManagementProvider provider = config(properties).keyManagementProvider();

        // The declaration is what the prod guard reads. If this returned true, the
        // guard would let the local provider through in production and the whole
        // mechanism would be decorative.
        assertThat(provider.productionReady()).isFalse();
    }

    @Test
    @DisplayName("the AWS KMS provider declares itself production ready")
    void theAwsKmsProviderIsProductionReady() {
        DocumentProperties properties = new DocumentProperties();
        properties.setKeyManagement("aws-kms");
        properties.getAws().setKeyId("alias/ekyc-documents");
        properties.getAws().setAccessKeyId("AKIAEXAMPLE");
        properties.getAws().setSecretAccessKey("secret");

        KeyManagementProvider provider = config(properties).keyManagementProvider();

        assertThat(provider.productionReady()).isTrue();
    }

    @Test
    @DisplayName("the prod profile refuses to start with the local provider")
    void theProdProfileRefusesTheLocalProvider() {
        DocumentProperties properties = new DocumentProperties();
        properties.setKeyManagement("local");

        DocumentConfig config = config(properties, "prod");

        assertThatThrownBy(config::keyManagementProvider)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("local")
                .hasMessageContaining("not")
                .hasMessageContaining("production ready");
    }

    @Test
    @DisplayName("the prod profile starts with the AWS KMS provider")
    void theProdProfileAcceptsTheAwsKmsProvider() {
        DocumentProperties properties = new DocumentProperties();
        properties.setKeyManagement("aws-kms");
        properties.getAws().setKeyId("alias/ekyc-documents");
        properties.getAws().setAccessKeyId("AKIAEXAMPLE");
        properties.getAws().setSecretAccessKey("secret");

        DocumentConfig config = config(properties, "prod");

        assertThat(config.keyManagementProvider().productionReady()).isTrue();
    }

    @Test
    @DisplayName("the sandbox profile starts with the local provider")
    void theSandboxProfileAcceptsTheLocalProvider() {
        DocumentProperties properties = new DocumentProperties();
        properties.setKeyManagement("local");

        DocumentConfig config = config(properties, "sandbox");

        assertThat(config.keyManagementProvider()).isInstanceOf(LocalKeyManagement.class);
    }

    @Test
    @DisplayName("no profile at all starts with the local provider")
    void noProfileStartsWithTheLocalProvider() {
        DocumentProperties properties = new DocumentProperties();
        properties.setKeyManagement("local");

        assertThat(config(properties).keyManagementProvider())
                .isInstanceOf(LocalKeyManagement.class);
    }

    @Test
    @DisplayName("an unknown key management provider is a startup failure")
    void anUnknownProviderIsAStartupFailure() {
        DocumentProperties properties = new DocumentProperties();
        properties.setKeyManagement("vault");

        // A silent fallback would encrypt production documents with a development
        // key because a property was misspelled. That is exactly the failure the
        // check exists to prevent.
        assertThatThrownBy(() -> config(properties).keyManagementProvider())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("vault")
                .hasMessageContaining("local")
                .hasMessageContaining("aws-kms");
    }

    @Test
    @DisplayName("an unknown storage backend is a startup failure")
    void anUnknownStorageBackendIsAStartupFailure() {
        DocumentProperties properties = new DocumentProperties();
        properties.setStorage("gcs");

        assertThatThrownBy(() -> config(properties).documentStorageService(null, null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("gcs")
                .hasMessageContaining("postgres")
                .hasMessageContaining("s3");
    }

    // ---------------------------------------------------------------------
    // The STORAGE swap — task 8.8's other half.
    //
    // The key management swap above is proved. The storage swap needs its own
    // proofs, because it is a DIFFERENT swap with a DIFFERENT risk: moving
    // document blobs out of the primary database into object storage (risk
    // R13) is a swap that happens WITHOUT a rebuild, so a deployment that
    // thinks it made the swap but did not would keep filling the primary
    // database with BYTEA columns.
    // ---------------------------------------------------------------------

    @Test
    @DisplayName("the postgres storage backend is chosen by a property")
    void thePostgresBackendIsChosenByAProperty() {
        DocumentProperties properties = new DocumentProperties();
        properties.setStorage("postgres");

        DocumentStorageService storage = config(properties).documentStorageService(
                new org.springframework.jdbc.core.JdbcTemplate(
                        new org.springframework.jdbc.datasource.DriverManagerDataSource()),
                new com.ekyc.worker.common.TenantContext(
                        new org.springframework.jdbc.core.JdbcTemplate(
                                new org.springframework.jdbc.datasource.DriverManagerDataSource())));

        assertThat(storage).isInstanceOf(PostgresDocumentStorage.class);
        assertThat(storage.name()).isEqualTo("postgres");
    }

    @Test
    @DisplayName("the S3 storage backend is chosen by a property")
    void theS3BackendIsChosenByAProperty() {
        DocumentProperties properties = new DocumentProperties();
        properties.setStorage("s3");
        properties.getS3().setEndpoint("https://s3.example.test");
        properties.getS3().setRegion("ap-southeast-1");
        properties.getS3().setBucket("ekyc-documents");
        properties.getS3().setAccessKeyId("AKIAEXAMPLE");
        properties.getS3().setSecretAccessKey("secret");

        DocumentStorageService storage = config(properties).documentStorageService(null, null);

        assertThat(storage).isInstanceOf(S3DocumentStorage.class);
        assertThat(storage.name()).isEqualTo("s3");
    }

    @Test
    @DisplayName("BOTH storage backends are production ready")
    void bothStorageBackendsAreProductionReady() {
        // The BYTEA backend is production ready because it is the backend that
        // actually protects the data — the encryption, the RLS and the audit are
        // the same either way. What it does NOT do is protect the primary
        // database's SIZE, which is what risk R13 is about — and that is a
        // capacity problem, not a correctness one.
        DocumentProperties postgres = new DocumentProperties();
        postgres.setStorage("postgres");
        assertThat(config(postgres).documentStorageService(null, null).productionReady())
                .isTrue();

        DocumentProperties s3 = new DocumentProperties();
        s3.setStorage("s3");
        s3.getS3().setEndpoint("https://s3.example.test");
        s3.getS3().setRegion("ap-southeast-1");
        s3.getS3().setBucket("ekyc-documents");
        s3.getS3().setAccessKeyId("AKIAEXAMPLE");
        s3.getS3().setSecretAccessKey("secret");
        assertThat(config(s3).documentStorageService(null, null).productionReady())
                .isTrue();
    }

    @Test
    @DisplayName("the storage swap does NOT change the key management provider")
    void theStorageSwapDoesNotChangeTheKeyManagementProvider() {
        // The two swaps are INDEPENDENT. A deployment can move its documents to
        // object storage while keeping the local key management provider, or
        // move to KMS while keeping the BYTEA backend.
        //
        // This matters because a swap that was accidentally coupled would mean
        // moving to object storage ALSO forced a KMS migration — and a KMS
        // migration cannot be done by changing a property alone, because the
        // existing documents' wrapped keys were wrapped under the OLD master
        // key and have to be re-wrapped one at a time.
        DocumentProperties properties = new DocumentProperties();
        properties.setStorage("s3");
        properties.setKeyManagement("local");
        properties.getS3().setEndpoint("https://s3.example.test");
        properties.getS3().setRegion("ap-southeast-1");
        properties.getS3().setBucket("ekyc-documents");
        properties.getS3().setAccessKeyId("AKIAEXAMPLE");
        properties.getS3().setSecretAccessKey("secret");

        DocumentConfig config = config(properties);

        assertThat(config.keyManagementProvider()).isInstanceOf(LocalKeyManagement.class);
        assertThat(config.documentStorageService(null, null)).isInstanceOf(S3DocumentStorage.class);
    }
}
