package com.ekyc.worker.document;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ekyc.worker.audit.AuditEvent;
import com.ekyc.worker.audit.AuditEventWriter;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/**
 * The document service's tests.
 *
 * <p><strong>WHY THESE ARE UNIT TESTS AND NOT INTEGRATION TESTS.</strong> Because the
 * three behaviours MASTER.md's task 8.7 names — a round-trip encrypt/decrypt, a wrong
 * client being unable to decrypt, and an oversized upload being rejected — are all
 * decidable without a database. The database's contribution is the RLS policy, and
 * that is proved by a separate integration test against a real Postgres.
 *
 * <p>The storage backend here is an in-memory stand-in that behaves like the real one
 * from the service's point of view: it holds what it is given and gives it back. That
 * is the whole contract the service depends on.
 */
class DocumentServiceTest {

    private final DocumentEncryptionService encryption = new DocumentEncryptionService();

    private InMemoryKeyManagement keyManagement;

    private InMemoryStorage storage;

    private RecordingAuditWriter audit;

    private DocumentService service;

    private UUID clientId;

    @BeforeEach
    void setUp() {
        keyManagement = new InMemoryKeyManagement();
        storage = new InMemoryStorage();
        audit = new RecordingAuditWriter();
        service = new DocumentService(encryption, keyManagement, storage, audit);
        clientId = UUID.randomUUID();
    }

    @Nested
    @DisplayName("the upload")
    class TheUpload {

        @Test
        @DisplayName("an upload can be downloaded and is the original bytes")
        void anUploadRoundTrips() {
            byte[] bytes = "the bytes of an ID document".getBytes(StandardCharsets.UTF_8);

            UUID id = service.upload(clientId, UUID.randomUUID(), "FRONT", "image/jpeg", bytes);

            assertThat(service.download(clientId, id)).isEqualTo(bytes);
        }

        @Test
        @DisplayName("the stored bytes are NOT the uploaded bytes")
        void theStoredBytesAreEncrypted() {
            byte[] bytes = "the bytes of an ID document".getBytes(StandardCharsets.UTF_8);

            UUID id = service.upload(clientId, UUID.randomUUID(), "FRONT", "image/jpeg", bytes);

            DocumentStorageService.StoredDocument stored = storage.stored.get(id);
            assertThat(stored.ciphertext()).isNotEqualTo(bytes);
            assertThat(new String(stored.ciphertext(), StandardCharsets.UTF_8))
                    .doesNotContain("ID document");
        }

        @Test
        @DisplayName("the upload is audited")
        void theUploadIsAudited() {
            service.upload(clientId, UUID.randomUUID(), "FRONT", "image/jpeg", "bytes".getBytes(StandardCharsets.UTF_8));

            assertThat(audit.events).hasSize(1);
            assertThat(audit.events.get(0).eventType()).isEqualTo(DocumentService.EVENT_DOCUMENT_UPLOADED);
            assertThat(audit.events.get(0).clientId()).isEqualTo(clientId);
        }

        @Test
        @DisplayName("the recorded hash is the hash of the PLAINTEXT")
        void theRecordedHashIsOverThePlaintext() {
            byte[] bytes = "the bytes of an ID document".getBytes(StandardCharsets.UTF_8);

            UUID id = service.upload(clientId, UUID.randomUUID(), "FRONT", "image/jpeg", bytes);

            assertThat(storage.stored.get(id).metadata().sha256Hash())
                    .isEqualTo(encryption.sha256Hex(bytes));
        }
    }

    @Nested
    @DisplayName("the size cap")
    class TheSizeCap {

        @Test
        @DisplayName("an oversized upload is rejected")
        void anOversizedUploadIsRejected() {
            // The cap is checked on the LENGTH, before the bytes are read — so this
            // test does not need to allocate 10 MB of bytes to prove the rejection
            // works. It is the shape of the API that matters.
            assertThatThrownBy(() -> service.checkUploadSize(DocumentService.MAX_UPLOAD_BYTES + 1))
                    .isInstanceOf(DocumentTooLargeException.class)
                    .hasMessageContaining("10485760");
        }

        @Test
        @DisplayName("the cap is 10 MB")
        void theCapIsTenMegabytes() {
            assertThat(DocumentService.MAX_UPLOAD_BYTES).isEqualTo(10L * 1024 * 1024);
            assertThat(DocumentService.MAX_UPLOAD_BYTES).isEqualTo(10_485_760L);
        }

        @Test
        @DisplayName("a document exactly at the cap is accepted")
        void aDocumentAtTheCapIsAccepted() {
            // The boundary is INCLUSIVE. A customer whose document is exactly 10 MB
            // must not be rejected by an off-by-one — and the test pins which side of
            // the line "exactly 10 MB" falls on.
            assertThatCode(() -> service.checkUploadSize(DocumentService.MAX_UPLOAD_BYTES))
                    .doesNotThrowAnyException();
        }

        @Test
        @DisplayName("a document one byte over the cap is rejected")
        void aDocumentOneByteOverTheCapIsRejected() {
            assertThatThrownBy(() -> service.checkUploadSize(DocumentService.MAX_UPLOAD_BYTES + 1))
                    .isInstanceOf(DocumentTooLargeException.class);
        }

        @Test
        @DisplayName("the upload method rejects an oversized document too")
        void theUploadMethodRejectsAnOversizedDocument() {
            // The service's public method is a backstop for callers that did not use
            // checkUploadSize. Both checks exist because both callers exist.
            byte[] oversized = new byte[(int) DocumentService.MAX_UPLOAD_BYTES + 1];
            assertThatThrownBy(() ->
                    service.upload(clientId, UUID.randomUUID(), "FRONT", "image/jpeg", oversized))
                    .isInstanceOf(DocumentTooLargeException.class);
        }

        @Test
        @DisplayName("a negative length is refused")
        void aNegativeLengthIsRefused() {
            assertThatThrownBy(() -> service.checkUploadSize(-1))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Nested
    @DisplayName("the wrong client")
    class TheWrongClient {

        @Test
        @DisplayName("another tenant cannot decrypt the document")
        void anotherTenantCannotDecrypt() {
            byte[] bytes = "the bytes of an ID document".getBytes(StandardCharsets.UTF_8);
            UUID id = service.upload(clientId, UUID.randomUUID(), "FRONT", "image/jpeg", bytes);

            UUID otherClient = UUID.randomUUID();
            byte[] otherTenantsKey = keyManagement.generateDataKey().plaintextKey();

            // The unwrap happens with the OTHER tenant's key, and it does not
            // authenticate. This is the encryption half of tenant isolation — the
            // database half is the RLS policy.
            DocumentStorageService.StoredDocument stored = storage.stored.get(id);
            assertThatThrownBy(() -> encryption.decrypt(
                    stored.ciphertext(), stored.tag(), stored.iv(), otherTenantsKey))
                    .isInstanceOf(DocumentAuthenticationException.class);
        }

        @Test
        @DisplayName("each tenant gets its own data key")
        void eachTenantGetsItsOwnDataKey() {
            byte[] bytes = "the bytes of an ID document".getBytes(StandardCharsets.UTF_8);

            UUID tenantAsDocument = service.upload(
                    clientId, UUID.randomUUID(), "FRONT", "image/jpeg", bytes);
            UUID tenantB = UUID.randomUUID();
            UUID tenantBsDocument = service.upload(
                    tenantB, UUID.randomUUID(), "FRONT", "image/jpeg", bytes);

            // Two tenants uploading THE SAME BYTES get two different ciphertexts,
            // because their data keys differ. If the wrapped keys were the same, one
            // tenant's key would decrypt the other's document.
            assertThat(storage.stored.get(tenantAsDocument).wrappedKey())
                    .isNotEqualTo(storage.stored.get(tenantBsDocument).wrappedKey());
            assertThat(storage.stored.get(tenantAsDocument).ciphertext())
                    .isNotEqualTo(storage.stored.get(tenantBsDocument).ciphertext());
        }
    }

    @Nested
    @DisplayName("the download audit")
    class TheDownloadAudit {

        @Test
        @DisplayName("the download is audited")
        void theDownloadIsAudited() {
            UUID id = service.upload(clientId, UUID.randomUUID(), "FRONT", "image/jpeg", "bytes".getBytes(StandardCharsets.UTF_8));

            service.auditDownload(clientId, id, "user-42");

            assertThat(audit.events).hasSize(2);
            AuditEvent download = audit.events.get(1);
            assertThat(download.eventType()).isEqualTo(DocumentService.EVENT_DOCUMENT_DOWNLOADED);
            assertThat(download.clientId()).isEqualTo(clientId);
            assertThat(download.actorId()).isEqualTo("user-42");
            assertThat(download.payload()).containsEntry("documentId", id.toString());
        }

        @Test
        @DisplayName("the audit entry names the document that was downloaded")
        void theAuditEntryNamesTheDocument() {
            UUID id = service.upload(clientId, UUID.randomUUID(), "FRONT", "image/jpeg", "bytes".getBytes(StandardCharsets.UTF_8));

            service.auditDownload(clientId, id, "user-42");

            assertThat(audit.events.get(1).payload()).containsEntry("documentId", id.toString());
        }
    }

    @Nested
    @DisplayName("the signed URL")
    class TheSignedUrl {

        @Test
        @DisplayName("the URL is short-lived")
        void theUrlIsShortLived() {
            // Five minutes. A URL for a customer's ID document is a credential, and a
            // credential that lasts a day is a credential that ends up in a proxy log.
            assertThat(DocumentService.DOWNLOAD_URL_LIFETIME).isEqualTo(Duration.ofMinutes(5));
        }

        @Test
        @DisplayName("the URL is generated for the document")
        void theUrlIsGenerated() {
            UUID id = service.upload(clientId, UUID.randomUUID(), "FRONT", "image/jpeg", "bytes".getBytes(StandardCharsets.UTF_8));

            assertThat(service.signedDownloadUrl(clientId, id)).contains(id.toString());
        }
    }

    @Nested
    @DisplayName("the hash check on download")
    class TheHashCheck {

        @Test
        @DisplayName("a document whose hash does not match is refused")
        void aSubstitutedDocumentIsRefused() {
            byte[] bytes = "the bytes of an ID document".getBytes(StandardCharsets.UTF_8);
            UUID id = service.upload(clientId, UUID.randomUUID(), "FRONT", "image/jpeg", bytes);

            // Substitute the row's hash for a DIFFERENT document's hash. The
            // ciphertext still authenticates — it is a perfectly valid ciphertext of
            // a different image — so only the hash catches this.
            DocumentStorageService.StoredDocument stored = storage.stored.get(id);
            storage.stored.put(id, new DocumentStorageService.StoredDocument(
                    stored.id(),
                    new DocumentStorageService.DocumentMetadata(
                            stored.metadata().clientId(),
                            stored.metadata().sessionId(),
                            stored.metadata().documentType(),
                            stored.metadata().mimeType(),
                            stored.metadata().byteSize(),
                            encryption.sha256Hex("a different document".getBytes(StandardCharsets.UTF_8))),
                    stored.ciphertext(),
                    stored.tag(),
                    stored.iv(),
                    stored.wrappedKey(),
                    stored.keyVersion()));

            assertThatThrownBy(() -> service.download(clientId, id))
                    .isInstanceOf(DocumentAuthenticationException.class)
                    .hasMessageContaining("hash");
        }
    }

    /**
     * A key management provider that keeps its keys in memory.
     *
     * <p><strong>WHY IT DELEGATES TO {@link LocalKeyManagement} RATHER THAN BEING A
     * STUB.</strong> Because a stub that returns the wrapped blob unchanged as the
     * "plaintext key" would make {@code decrypt()} hand the service the wrong bytes,
     * and the resulting failure would look like an encryption bug rather than a broken
     * test double. Delegating means the double behaves exactly like the provider the
     * sandbox profile actually uses — so a bug in the wrapping shows up here.
     */
    private static final class InMemoryKeyManagement implements KeyManagementProvider {

        private final LocalKeyManagement delegate = new LocalKeyManagement(
                LocalKeyManagement.deriveMasterKey("a-test-passphrase"), 1);

        @Override
        public byte[] encrypt(byte[] plaintextKey) {
            return delegate.encrypt(plaintextKey);
        }

        @Override
        public byte[] decrypt(byte[] wrappedKey) {
            return delegate.decrypt(wrappedKey);
        }

        @Override
        public GeneratedKey generateDataKey() {
            return delegate.generateDataKey();
        }

        @Override
        public int currentKeyVersion() {
            return delegate.currentKeyVersion();
        }

        @Override
        public boolean productionReady() {
            return delegate.productionReady();
        }

        @Override
        public String name() {
            return "in-memory";
        }
    }

    /**
     * A storage backend that keeps documents in a map.
     */
    private static final class InMemoryStorage implements DocumentStorageService {

        private final Map<UUID, StoredDocument> stored = new java.util.HashMap<>();

        @Override
        public UUID store(
                byte[] ciphertext,
                byte[] tag,
                byte[] iv,
                byte[] wrappedKey,
                int keyVersion,
                DocumentMetadata metadata) {
            UUID id = UUID.randomUUID();
            stored.put(id, new StoredDocument(
                    id, metadata, ciphertext, tag, iv, wrappedKey, keyVersion));
            return id;
        }

        @Override
        public StoredDocument retrieve(UUID clientId, UUID id) {
            StoredDocument document = stored.get(id);
            if (document == null) {
                throw new DocumentNotFoundException(id);
            }
            return document;
        }

        @Override
        public String signedDownloadUrl(UUID clientId, UUID id, Duration lifetime) {
            return "https://documents.example.test/" + id + "?expires=" + lifetime.toSeconds();
        }

        @Override
        public boolean productionReady() {
            return false;
        }

        @Override
        public String name() {
            return "in-memory";
        }
    }

    /**
     * An audit writer that records what it was given.
     */
    private static final class RecordingAuditWriter implements AuditEventWriter {

        private final List<AuditEvent> events = new ArrayList<>();

        @Override
        public void append(AuditEvent event) {
            events.add(event);
        }
    }
}
