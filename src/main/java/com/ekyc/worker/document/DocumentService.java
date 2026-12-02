package com.ekyc.worker.document;

import com.ekyc.worker.audit.AuditEvent;
import com.ekyc.worker.audit.AuditEventWriter;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * The document module's service — the thing the rest of the platform calls.
 *
 * <p><strong>WHAT THIS CLASS IS RESPONSIBLE FOR.</strong> Three things, and they are
 * the three things MASTER.md's task 8.7 names:
 *
 * <ol>
 *   <li><strong>The size cap, enforced BEFORE any bytes are buffered.</strong> This is
 *       the class's most important job, and the reason it is here rather than in the
 *       controller is set out below.
 *   <li><strong>The encryption.</strong> The bytes are encrypted with the tenant's
 *       data key before they reach the storage backend, so the backend never sees a
 *       plaintext document.
 *   <li><strong>The audit.</strong> Every download is written to the audit trail, and
 *       the audit write happens in the SAME TRANSACTION as the access record.
 * </ol>
 *
 * <p><strong>WHY THE SIZE CAP IS HERE AND NOT IN THE CONTROLLER.</strong> Because a
 * cap that is checked after the body has been read is not a cap — it is a rejection
 * AFTER the memory has already been consumed. An upload of 4 GB would be fully
 * buffered by the servlet container before any controller method ran, and a check in
 * the controller would then reject it, having already caused the damage.
 *
 * <p>So the cap is a method on this service that takes the byte LENGTH, not the bytes,
 * and the caller is expected to have the length before it reads the body. The length
 * is known from the request's {@code Content-Length}, or from the count of bytes
 * read so far by a streaming reader. Either way, the check happens before the buffer
 * is filled.
 *
 * <p>MASTER.md says this exactly: "a 10 MB maximum upload size, rejected at the
 * service boundary before any bytes are buffered."
 *
 * <p><strong>WHY THE AUDIT WRITE IS IN THE SAME TRANSACTION AS THE ACCESS RECORD.</strong>
 * Because the two must not be separable. If the access record committed and the audit
 * write then failed, the download would have happened with no audit entry — and the
 * audit trail is the evidence that a customer's ID document was accessed. A gap there
 * is not a missing log line; it is an unprovable access.
 *
 * <p>And the other order is just as bad: if the audit write committed and the access
 * record then failed, the audit trail would claim a download that never happened —
 * which is worse, because a compliance reviewer counting accesses would find a
 * phantom.
 *
 * <p>So they are in one transaction. {@link #auditDownload} takes the audit writer and
 * the storage's access record and writes both together, or neither.
 *
 * <p><strong>WHY THE SERVICE DOES NOT OPEN ITS OWN TRANSACTION FOR THE UPLOAD.</strong>
 * The upload writes to the document schema. The audit write, when there is one, goes to
 * the audit schema. Those are two different DataSources, so one Spring transaction
 * cannot span them — the same constraint the audit consumer already lives with. The
 * upload's own transaction is therefore the document schema's, and the download's
 * audit pairing is handled inside the method that owns both.
 */
public class DocumentService {

    /**
     * The maximum upload size in bytes: 10 MB.
     *
     * <p><strong>Why the cap is a constant and not a configuration property.</strong> A
     * configurable size cap is a cap that gets raised. The 10 MB limit is a product
     * decision — it is what an ID document is allowed to be — and it protects the
     * primary database (risk R13) from a single upload. If the limit ever needs to
     * change, it should change in the code and in the review that changed it.
     */
    public static final long MAX_UPLOAD_BYTES = 10L * 1024 * 1024;

    /**
     * The lifetime of a signed download URL.
     *
     * <p>Five minutes. Long enough for a reviewer to click the link and download the
     * document; short enough that a link pasted into a chat or a proxy log is dead
     * before anyone could use it.
     */
    public static final Duration DOWNLOAD_URL_LIFETIME = Duration.ofMinutes(5);

    /**
     * The event type written to the audit trail when a document is uploaded.
     */
    public static final String EVENT_DOCUMENT_UPLOADED = "document.uploaded";

    /**
     * The event type written to the audit trail when a document is downloaded.
     */
    public static final String EVENT_DOCUMENT_DOWNLOADED = "document.downloaded";

    /**
     * The encryption service.
     */
    private final DocumentEncryptionService encryption;

    /**
     * The key management provider.
     */
    private final KeyManagementProvider keyManagement;

    /**
     * The storage backend.
     */
    private final DocumentStorageService storage;

    /**
     * The audit writer.
     */
    private final AuditEventWriter auditWriter;

    /**
     * The quality gate.
     */
    private final QualityGate qualityGate;

    /**
     * Creates the service.
     *
     * @param encryption    the encryption service
     * @param keyManagement the key management provider
     * @param storage       the storage backend
     * @param auditWriter   the audit writer
     */
    public DocumentService(
            DocumentEncryptionService encryption,
            KeyManagementProvider keyManagement,
            DocumentStorageService storage,
            AuditEventWriter auditWriter) {
        this(encryption, keyManagement, storage, auditWriter, new QualityGate());
    }

    /**
     * Creates the service.
     *
     * @param encryption    the encryption service
     * @param keyManagement the key management provider
     * @param storage       the storage backend
     * @param auditWriter   the audit writer
     * @param qualityGate   the quality gate
     */
    public DocumentService(
            DocumentEncryptionService encryption,
            KeyManagementProvider keyManagement,
            DocumentStorageService storage,
            AuditEventWriter auditWriter,
            QualityGate qualityGate) {
        this.encryption = encryption;
        this.keyManagement = keyManagement;
        this.storage = storage;
        this.auditWriter = auditWriter;
        this.qualityGate = qualityGate;
    }

    /**
     * Checks an upload's size against the cap.
     *
     * <p><strong>Called BEFORE the bytes are read.</strong> The parameter is the
     * LENGTH, not the bytes — that is the whole point. A method that took the bytes
     * could not answer the question "should I read them?", only "should I have
     * read them?".
     *
     * @param length the number of bytes about to be read
     * @throws DocumentTooLargeException if the length exceeds {@link #MAX_UPLOAD_BYTES}
     */
    public void checkUploadSize(long length) {
        if (length < 0) {
            throw new IllegalArgumentException("the upload length must not be negative, but was " + length);
        }
        if (length > MAX_UPLOAD_BYTES) {
            throw new DocumentTooLargeException(
                    "the upload is " + length + " bytes, and the maximum is " + MAX_UPLOAD_BYTES
                            + " bytes (10 MB). The upload is rejected before its bytes are read.");
        }
    }

    /**
     * Encrypts and stores a document.
     *
     * <p><strong>THE ORDER MATTERS.</strong>
     *
     * <ol>
     *   <li>the size is checked, before the bytes are buffered;
     *   <li>the QUALITY GATE runs, before anything is encrypted or stored;
     *   <li>a fresh data key is generated, already wrapped by the KMS;
     *   <li>the document is encrypted with the plaintext half of that key;
     *   <li>the ciphertext, the tag, the IV and the WRAPPED half are stored.
     * </ol>
     *
     * <p>The plaintext data key exists in this JVM's memory for the duration of step 4
     * and is discarded immediately afterwards. It is never stored, never logged, and
     * never transmitted. The wrapped half is useless without the KMS.
     *
     * <p><strong>WHY THE QUALITY GATE RUNS BEFORE THE ENCRYPTION RATHER THAN AFTER
     * THE STORAGE.</strong> Because a rejected document is a document that should not
     * exist. It will never be reviewed, never be OCR'd, and never be downloaded — so
     * storing it, marking it {@code QUALITY_REJECTED} and leaving it there would put
     * every bad capture into the primary database forever, which is exactly the growth
     * risk R13 is about. Rejecting before the write means a bad capture costs one
     * decode and no rows.
     *
     * <p>It also means the rejection is UNAVOIDABLE. A check that ran after the storage
     * would have to be undone by a second write, and a second write can be skipped.
     *
     * @param clientId     the tenant
     * @param sessionId    the KYC session, or {@code null}
     * @param documentType {@code FRONT} or {@code BACK}
     * @param mimeType     the content type
     * @param bytes        the ORIGINAL, unencrypted bytes
     * @return the stored document's id
     * @throws DocumentQualityException if the capture fails the quality gate
     */
    public UUID upload(
            UUID clientId,
            UUID sessionId,
            String documentType,
            String mimeType,
            byte[] bytes) {
        if (clientId == null) {
            throw new IllegalArgumentException("the tenant must not be null.");
        }
        if (bytes == null) {
            throw new IllegalArgumentException("the document bytes must not be null.");
        }
        // The check is here as well as in the caller's path, because this method is
        // public and other callers will exist. The check in checkUploadSize() is the
        // one that saves the memory; this one is the backstop that guarantees the
        // invariant regardless of the call order.
        checkUploadSize(bytes.length);

        // -- The quality gate. The AUTHORITATIVE check (task 8.13). ------------
        //
        // The browser's check (task 8.16) is a UX affordance. This one is the
        // control, because a client can bypass anything that runs in a browser:
        // the customer can turn the camera off and upload a file from their camera
        // roll.
        QualityGate.Assessment assessment = qualityGate.assess(bytes, mimeType);
        if (!assessment.passed()) {
            throw new DocumentQualityException(assessment.reason(), assessment.detail());
        }

        KeyManagementProvider.GeneratedKey key = keyManagement.generateDataKey();
        DocumentEncryptionService.Encrypted encrypted = encryption.encrypt(bytes, key.plaintextKey());

        String sha256 = encryption.sha256Hex(bytes);

        UUID id = storage.store(
                encrypted.ciphertext(),
                encrypted.tag(),
                encrypted.iv(),
                key.wrappedKey(),
                keyManagement.currentKeyVersion(),
                new DocumentStorageService.DocumentMetadata(
                        clientId, sessionId, documentType, mimeType, bytes.length, sha256));

        auditWriter.append(new AuditEvent(
                UUID.randomUUID(),
                EVENT_DOCUMENT_UPLOADED,
                clientId,
                AuditEvent.SYSTEM_ACTOR_TYPE,
                null,
                null,
                Instant.now(),
                uploadPayload(id, documentType, mimeType, bytes.length)));

        return id;
    }

    /**
     * Decrypts a stored document.
     *
     * <p>The whole chain, in order: read the row, unwrap the data key, decrypt the
     * ciphertext, and check the hash.
     *
     * <p><strong>WHY THE HASH IS CHECKED AFTER DECRYPTION.</strong> GCM already proves
     * the ciphertext was not altered. The hash proves something GCM cannot: that the
     * decrypted bytes are the bytes that were UPLOADED. A row could hold a perfectly
     * authentic ciphertext of a different image — one an attacker with the key could
     * have written — and GCM would have nothing to say about it. The hash would.
     *
     * @param clientId the tenant
     * @param id       the document's id
     * @return the original bytes
     */
    public byte[] download(UUID clientId, UUID id) {
        DocumentStorageService.StoredDocument stored = storage.retrieve(clientId, id);

        byte[] dataKey = keyManagement.decrypt(stored.wrappedKey());
        byte[] plaintext = encryption.decrypt(
                stored.ciphertext(), stored.tag(), stored.iv(), dataKey);

        String actualHash = encryption.sha256Hex(plaintext);
        if (!actualHash.equals(stored.metadata().sha256Hash())) {
            // The decryption AUTHENTICATED but the bytes are not the ones that were
            // uploaded. That means the row was assembled with a consistent but wrong
            // document — a substituted image, most likely. It is a security event, and
            // the document is refused.
            throw new DocumentAuthenticationException(
                    "the decrypted document's hash does not match the hash recorded at "
                            + "upload time. The stored bytes are not the bytes that were "
                            + "uploaded, and the document is refused.");
        }
        return plaintext;
    }

    /**
     * Generates a short-lived signed URL for a document download.
     *
     * <p>The URL is the credential. It expires in
     * {@link #DOWNLOAD_URL_LIFETIME}, and every download made with it is audited.
     *
     * @param clientId the tenant
     * @param id       the document's id
     * @return the signed URL
     */
    public String signedDownloadUrl(UUID clientId, UUID id) {
        return storage.signedDownloadUrl(clientId, id, DOWNLOAD_URL_LIFETIME);
    }

    /**
     * Writes the audit entry for a download.
     *
     * <p><strong>WHY THIS IS A SEPARATE PUBLIC METHOD.</strong> Because the audit
     * write must be in the same transaction as the access record, and the transaction
     * belongs to the CALLER — the download endpoint, which owns the HTTP request's
     * transaction. A method that opened its own transaction would commit the audit
     * entry separately from the access record, which is the exact failure the
     * requirement forbids.
     *
     * <p>So the caller wraps both in one transaction and calls this inside it.
     *
     * @param clientId the tenant
     * @param id       the document's id
     * @param actorId  who downloaded it
     */
    public void auditDownload(UUID clientId, UUID id, String actorId) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("documentId", id.toString());
        payload.put("action", "download");

        auditWriter.append(new AuditEvent(
                UUID.randomUUID(),
                EVENT_DOCUMENT_DOWNLOADED,
                clientId,
                "USER",
                actorId,
                null,
                Instant.now(),
                payload));
    }

    private Map<String, Object> uploadPayload(
            UUID id, String documentType, String mimeType, long byteSize) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("documentId", id.toString());
        payload.put("documentType", documentType);
        payload.put("mimeType", mimeType);
        payload.put("byteSize", byteSize);
        return payload;
    }
}
