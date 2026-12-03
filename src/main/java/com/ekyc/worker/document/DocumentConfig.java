package com.ekyc.worker.document;

import com.ekyc.worker.audit.AuditEventWriter;
import com.ekyc.worker.common.TenantContext;
import java.util.Arrays;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Wires the document module.
 *
 * <p><strong>WHY THE PROVIDERS ARE CHOSEN BY A PROPERTY.</strong> MASTER.md's task 8.8
 * is explicit that the KMS swap and the storage swap must both be configuration
 * changes. So this class reads two properties and picks an implementation:
 *
 * <ul>
 *   <li>{@code ekyc.document.key-management} — {@code local} or {@code aws-kms};
 *   <li>{@code ekyc.document.storage} — {@code postgres} or {@code s3}.
 * </ul>
 *
 * <p>An unknown value is a startup failure with a message naming the valid options,
 * rather than a silent fallback to the default. A silent fallback is how a
 * production deployment ends up encrypting with the local key because a property was
 * misspelled.
 *
 * <p><strong>WHY THE PROD PROFILE IS GUARDED HERE.</strong> MASTER.md's task 4.10
 * puts a {@code ProdProfileProviderGuard} in the API, and it names the providers it
 * covers: SMS, email, OCR, liveness, face-match and screening. The KMS and the
 * document storage are the worker's equivalent, and they are guarded here for the
 * same reason.
 *
 * <p>The reason is stated in MASTER.md's own words: the guard "prevents the single most
 * damaging mistake in this product: a pilot bank trusting a non-production result."
 * A document encrypted with the local master key is encrypted with a key that lives
 * in a configuration file — so the documents are unreadable the moment that
 * configuration file is rotated, and readable to anyone who has ever read it.
 *
 * <p>So the {@code prod} profile refuses to start when the key management provider
 * says it is not production ready. The check is by DECLARATION rather than by class
 * name, which is why {@link KeyManagementProvider#productionReady()} exists: a new
 * implementation that forgets to override it returns {@code false} by default and is
 * therefore refused, which is the safe direction to fail in.
 */
@Configuration
@EnableConfigurationProperties(DocumentProperties.class)
public class DocumentConfig {

    /**
     * The logger.
     */
    private static final Logger log = LoggerFactory.getLogger(DocumentConfig.class);

    /**
     * The profile that must not run a non-production provider.
     */
    public static final String PROD_PROFILE = "prod";

    /**
     * The document module's properties.
     */
    private final DocumentProperties properties;

    /**
     * The active environment, used to detect the {@code prod} profile.
     */
    private final Environment environment;

    /**
     * Creates the configuration.
     *
     * @param properties  the document module's properties
     * @param environment the active environment
     */
    public DocumentConfig(DocumentProperties properties, Environment environment) {
        this.properties = properties;
        this.environment = environment;
    }

    /**
     * The encryption service.
     *
     * <p>A stateless singleton — it holds only a {@link java.security.SecureRandom},
     * which is thread-safe.
     *
     * @return the encryption service
     */
    @Bean
    public DocumentEncryptionService documentEncryptionService() {
        return new DocumentEncryptionService();
    }

    /**
     * The key management provider, chosen by the {@code key-management} property.
     *
     * @return the provider
     */
    @Bean
    public KeyManagementProvider keyManagementProvider() {
        String choice = properties.getKeyManagement();
        KeyManagementProvider provider;

        if (LocalKeyManagement.NAME.equals(choice)) {
            provider = new LocalKeyManagement(
                    LocalKeyManagement.deriveMasterKey(properties.getLocalMasterKeyPassphrase()),
                    properties.getKeyVersion());
        } else if (AwsKmsKeyManagement.NAME.equals(choice)) {
            DocumentProperties.Aws aws = properties.getAws();
            provider = new AwsKmsKeyManagement(
                    aws.getRegion(),
                    aws.getKeyId(),
                    aws.getAccessKeyId(),
                    aws.getSecretAccessKey(),
                    aws.getSessionToken(),
                    properties.getKeyVersion());
        } else {
            throw new IllegalStateException(
                    "unknown key management provider '" + choice + "'. Valid values are "
                            + Arrays.toString(new String[] {
                                    LocalKeyManagement.NAME, AwsKmsKeyManagement.NAME})
                            + ". The value is checked rather than defaulted, because a "
                            + "misspelled property that silently fell back to the local "
                            + "provider would encrypt production documents with a "
                            + "development key.");
        }

        guardAgainstNonProductionProvider(provider);

        log.info("the document module is using the {} key management provider", provider.name());
        return provider;
    }

    /**
     * The tenant-context helper for the {@code document} schema.
     *
     * <p><strong>WHY IT IS A SEPARATE BEAN FROM THE AUDIT CONSUMER'S.</strong> The
     * worker has more than one {@link TenantContext}: the audit consumer has one over
     * the audit consumer's DataSource, and the document schema needs one over the
     * document DataSource. They are not interchangeable, because the
     * {@code set_config} a helper runs has to land on the connection the statement
     * will use — and the RLS policy governs THAT connection.
     *
     * <p>So the document module's helper is built over the {@code document} schema's
     * own {@link JdbcTemplate}, and it is named distinctly so that no component can
     * pick up the wrong one.
     *
     * @param documentJdbc the {@code document} schema's {@link JdbcTemplate}
     * @return the tenant-context helper
     */
    @Bean
    public TenantContext documentTenantContext(
            @Qualifier("documentJdbcTemplate") JdbcTemplate documentJdbc) {
        return new TenantContext(documentJdbc);
    }

    /**
     * The storage backend, chosen by the {@code storage} property.
     *
     * @param documentJdbc          the {@code document} schema's {@link JdbcTemplate}
     * @param documentTenantContext the tenant-context helper
     * @return the storage backend
     */
    @Bean
    public DocumentStorageService documentStorageService(
            @Qualifier("documentJdbcTemplate") JdbcTemplate documentJdbc,
            @Qualifier("documentTenantContext") TenantContext documentTenantContext) {
        String choice = properties.getStorage();
        DocumentStorageService storage;

        if (PostgresDocumentStorage.NAME.equals(choice)) {
            storage = new PostgresDocumentStorage(
                    documentJdbc,
                    documentTenantContext,
                    LocalKeyManagement.deriveMasterKey(properties.getDownloadSigningSecret()),
                    properties.getDownloadBaseUrl());
        } else if (S3DocumentStorage.NAME.equals(choice)) {
            DocumentProperties.S3 s3 = properties.getS3();
            storage = new S3DocumentStorage(
                    s3.getEndpoint(),
                    s3.getRegion(),
                    s3.getBucket(),
                    s3.getAccessKeyId(),
                    s3.getSecretAccessKey(),
                    s3.getSessionToken());
        } else {
            throw new IllegalStateException(
                    "unknown document storage backend '" + choice + "'. Valid values are "
                            + Arrays.toString(new String[] {
                                    PostgresDocumentStorage.NAME, S3DocumentStorage.NAME})
                            + ". The value is checked rather than defaulted, because a "
                            + "misspelled property that silently fell back to the BYTEA "
                            + "backend would put document blobs in the primary database "
                            + "when the deployment was configured for object storage.");
        }

        guardAgainstNonProductionProvider(storage);

        log.info("the document module is using the {} storage backend", storage.name());
        return storage;
    }

    /**
     * The quality gate.
     *
     * <p>A stateless singleton — it holds only the thresholds, which are read from the
     * contracts jar's {@code capture-quality.json} at construction.
     *
     * @return the quality gate
     */
    @Bean
    public QualityGate qualityGate() {
        return new QualityGate();
    }

    /**
     * The document service.
     *
     * <p><strong>THE QUALIFIER ON THE AUDIT WRITER IS LOAD-BEARING.</strong> Task 8.12
     * added a second {@link AuditEventWriter} bean — {@code ocrServiceAuditWriter},
     * over the OCR correction service's pool. With two beans of the type, an
     * unqualified injection is ambiguous and the context refuses to start:
     *
     * <pre>
     *   NoUniqueBeanDefinitionException: No qualifying bean of type
     *   'com.ekyc.worker.audit.AuditEventWriter' available: expected single matching
     *   bean but found 2: auditEventWriter,ocrServiceAuditWriter
     * </pre>
     *
     * <p>The document service wants the audit consumer's writer — the one over the
     * audit consumer's pool — because that is the writer whose transaction the
     * document service's own writes join. The OCR one belongs to a different pool
     * and a different transaction.
     *
     * @param encryption    the encryption service
     * @param keyManagement the key management provider
     * @param storage       the storage backend
     * @param auditWriter   the audit writer
     * @param qualityGate   the quality gate
     * @return the document service
     */
    @Bean
    public DocumentService documentService(
            DocumentEncryptionService encryption,
            KeyManagementProvider keyManagement,
            DocumentStorageService storage,
            @Qualifier("auditEventWriter") AuditEventWriter auditWriter,
            QualityGate qualityGate) {
        return new DocumentService(encryption, keyManagement, storage, auditWriter, qualityGate);
    }

    /**
     * Refuses to start the {@code prod} profile with a provider that says it is not
     * production ready.
     *
     * @param provider the provider to check
     */
    private void guardAgainstNonProductionProvider(KeyManagementProvider provider) {
        if (!provider.productionReady() && isProdProfile()) {
            throw new IllegalStateException(
                    "the '" + PROD_PROFILE + "' profile refuses to start with the '"
                            + provider.name() + "' key management provider: it is not "
                            + "production ready. Documents encrypted with it cannot be "
                            + "decrypted after the deployment's configuration is rotated, "
                            + "and anyone who can read the configuration can decrypt them. "
                            + "Set ekyc.document.key-management to '"
                            + AwsKmsKeyManagement.NAME + "'.");
        }
    }

    /**
     * Refuses to start the {@code prod} profile with a storage backend that says it is
     * not production ready.
     *
     * @param storage the storage backend to check
     */
    private void guardAgainstNonProductionProvider(DocumentStorageService storage) {
        if (!storage.productionReady() && isProdProfile()) {
            throw new IllegalStateException(
                    "the '" + PROD_PROFILE + "' profile refuses to start with the '"
                            + storage.name() + "' document storage backend: it is not "
                            + "production ready.");
        }
    }

    /**
     * Whether the {@code prod} profile is active.
     *
     * @return {@code true} if it is
     */
    private boolean isProdProfile() {
        return Arrays.asList(environment.getActiveProfiles()).contains(PROD_PROFILE);
    }
}
