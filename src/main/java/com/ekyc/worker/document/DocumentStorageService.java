package com.ekyc.worker.document;

import java.time.Duration;
import java.util.UUID;

/**
 * Stores and retrieves encrypted document bytes.
 *
 * <p><strong>Why this is an interface and not a class.</strong> The document bytes
 * currently live in a Postgres {@code BYTEA} column, and MASTER.md names the move to
 * object storage as a known risk (R13): "BYTEA grows the primary database".
 *
 * <p>That move must not be a rewrite. So the interface is drawn around the operations
 * the module needs — store, retrieve, sign a download URL — and both backends implement
 * it. The migration from BYTEA to S3 is then a configuration change: the same service
 * code runs, and only the collaborator changes.
 *
 * <p><strong>What the interface deliberately does NOT have.</strong> There is no
 * "list", no "delete", no "update" — because those are the operations whose
 * implementation differs most between a database and an object store, and putting them
 * on the interface would make the two implementations diverge in shape. What the
 * document module needs is: put a document in, get a document out, and hand out a
 * short-lived URL for getting it out.
 *
 * <p><strong>Why the signed URL is on the interface at all.</strong> Because it is the
 * one operation that is genuinely backend-specific. A Postgres BYTEA has no URLs; it
 * gets an application-signed URL that the worker's own download endpoint honours. S3
 * has pre-signed URLs that S3 itself honours. The caller does not care which — it
 * wants a URL that stops working in five minutes.
 *
 * <p><strong>Why the bytes handed to this interface are already encrypted.</strong> The
 * storage layer is not trusted with a plaintext document. It never sees one. If the
 * database were dumped, or the bucket were misconfigured, what leaks is ciphertext.
 * That is why there is no "decrypt" method on this interface — decryption belongs to
 * the service that holds the key, not to the thing that holds the bytes.
 */
public interface DocumentStorageService {

    /**
     * The metadata a stored document carries.
     *
     * @param clientId      the tenant that owns it
     * @param sessionId     the KYC session it belongs to; may be {@code null}
     * @param documentType  {@code FRONT} or {@code BACK}
     * @param mimeType      the content type
     * @param byteSize      the length of the ORIGINAL bytes
     * @param sha256Hash    the SHA-256 of the ORIGINAL bytes, as lowercase hex
     */
    record DocumentMetadata(
            UUID clientId,
            UUID sessionId,
            String documentType,
            String mimeType,
            long byteSize,
            String sha256Hash) {
    }

    /**
     * Stores encrypted document bytes.
     *
     * @param ciphertext the ENCRYPTED bytes — never plaintext
     * @param tag        the GCM authentication tag
     * @param iv         the GCM IV
     * @param wrappedKey the per-client data key, wrapped by the master key
     * @param keyVersion the master key version the data key was wrapped under
     * @param metadata   the document's metadata
     * @return the id of the stored document
     */
    UUID store(
            byte[] ciphertext,
            byte[] tag,
            byte[] iv,
            byte[] wrappedKey,
            int keyVersion,
            DocumentMetadata metadata);

    /**
     * Retrieves the stored bytes of a document.
     *
     * <p>The returned bytes are the CIPHERTEXT, the tag and the IV — not plaintext.
     * Decryption is the caller's business, because the caller is the one that holds the
     * key.
     *
     * <p><strong>WHY THE TENANT IS A PARAMETER.</strong> Because the object key is
     * tenant-prefixed — {@code <client_id>/<document_id>} — and an object store has no
     * RLS policy to filter by tenant for us. The tenant is part of the key, so it has
     * to be part of the lookup.
     *
     * @param clientId the tenant
     * @param id       the document's id
     * @return the stored ciphertext, tag and IV
     */
    StoredDocument retrieve(UUID clientId, UUID id);

    /**
     * Generates a short-lived signed URL for downloading a document.
     *
     * <p><strong>Why "short-lived" is the load-bearing word.</strong> A permanent URL
     * for a customer's ID document is a permanent leak: it can be pasted into a chat, a
     * ticket, a browser history, a proxy log. The URL is the credential, so it has to
     * expire, and it has to expire quickly.
     *
     * <p>Every URL this method produces is tied to a download, and the download is
     * audited — the audit write happens in the same transaction as the access record, so
     * a download cannot happen without an audit entry.
     *
     * @param clientId the tenant
     * @param id       the document's id
     * @param lifetime how long the URL should remain valid
     * @return the signed URL
     */
    String signedDownloadUrl(UUID clientId, UUID id, Duration lifetime);

    /**
     * The stored form of a document.
     *
     * @param id         the document's id
     * @param metadata   the document's metadata
     * @param ciphertext the encrypted bytes
     * @param tag        the GCM authentication tag
     * @param iv         the GCM IV
     * @param wrappedKey the wrapped per-client data key
     * @param keyVersion the master key version
     */
    record StoredDocument(
            UUID id,
            DocumentMetadata metadata,
            byte[] ciphertext,
            byte[] tag,
            byte[] iv,
            byte[] wrappedKey,
            int keyVersion) {
    }

    /**
     * Whether this storage backend is safe to use in production.
     *
     * <p>Same hook as {@link KeyManagementProvider#productionReady()}, for the same
     * reason: the prod-profile guard (task 4.10) refuses to start when any provider is
     * an OSS stand-in.
     *
     * @return {@code true} if this backend may be used in production
     */
    boolean productionReady();

    /**
     * The backend's name, for logs and for the guard's error message.
     *
     * @return a short, stable name
     */
    String name();
}
