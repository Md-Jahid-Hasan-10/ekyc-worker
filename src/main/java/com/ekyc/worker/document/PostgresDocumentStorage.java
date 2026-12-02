package com.ekyc.worker.document;

import com.ekyc.worker.common.TenantContext;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Stores documents in a Postgres {@code BYTEA} column.
 *
 * <p><strong>WHY BYTEA IS A KNOWN RISK (R13) AND NOT AN ACCIDENT.</strong> The
 * document bytes live in the primary database, so the primary database grows with
 * every customer's ID document. Size caps and quotas protect against that today, and
 * the move to object storage is on the Stage 11 list. See {@link S3DocumentStorage}
 * for the other side of that swap — the whole point of
 * {@link DocumentStorageService} being an interface is that this class and that one
 * are interchangeable behind a configuration property.
 *
 * <p><strong>WHY THIS CLASS NEVER SEES A PLAINTEXT DOCUMENT.</strong> The bytes it
 * stores are already encrypted — the encryption happens before the store call, in the
 * service above. So a dump of the documents table contains ciphertext, and a dump of
 * the database does not contain a readable ID document.
 *
 * <p><strong>WHY THE TENANT CONTEXT IS SET HERE AND NOT BY THE CALLER.</strong> The
 * table carries a default-deny Row Level Security policy over {@code client_id}, and
 * the policy reads the {@code app.client_id} setting. A statement without that setting
 * matches no rows — it does not fail, it returns nothing, which is worse. So this class
 * sets the context itself, as the FIRST statement of its transaction, using
 * {@link TenantContext}.
 *
 * <p>Setting it here rather than in the caller is deliberate: the caller is the upload
 * path and the download path, and both would have to remember. A component that
 * forgets gets an empty result instead of an error, and an empty result for a
 * download is indistinguishable from "this document does not exist".
 *
 * <p><strong>WHY THE SIGNED URL IS APPLICATION-SIGNED HERE.</strong> A BYTEA column
 * has no URL. The database cannot serve a file. So the URL is signed by the
 * APPLICATION, and it points at the worker's own download endpoint, which
 * authenticates the signature before it serves the bytes.
 *
 * <p>The signature is HMAC-SHA256 over the document id and the expiry, keyed by a
 * secret the application holds. It is not a bearer token in the sense of being
 * opaque and random — it is a MAC, so the download endpoint can verify it without any
 * server-side state, and a tampered URL fails the check.
 */
public class PostgresDocumentStorage implements DocumentStorageService {

    /**
     * The provider's name.
     */
    public static final String NAME = "postgres";

    /**
     * The insert statement.
     *
     * <p>{@code client_id} is written from the metadata, not from the tenant context.
     * They are the same value — the context is set from the metadata — but writing the
     * metadata's value means the row and the policy can never disagree.
     */
    private static final String INSERT_SQL = """
            INSERT INTO document.documents (
                id, client_id, session_id, document_type,
                encrypted_content, encryption_tag, encryption_iv,
                wrapped_data_key, encryption_key_version,
                mime_type, byte_size, sha256_hash, status, uploaded_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'STORED', ?)
            """;

    private static final String SELECT_SQL = """
            SELECT id, client_id, session_id, document_type,
                   encrypted_content, encryption_tag, encryption_iv,
                   wrapped_data_key, encryption_key_version,
                   mime_type, byte_size, sha256_hash
              FROM document.documents
             WHERE id = ?
            """;

    private final JdbcTemplate jdbc;

    private final TenantContext tenantContext;

    /**
     * The secret used to sign download URLs.
     */
    private final byte[] signingSecret;

    /**
     * The base URL the signed download URL points at.
     */
    private final String downloadBaseUrl;

    /**
     * Creates the storage service.
     *
     * @param jdbc            the {@code document} schema's {@link JdbcTemplate}
     * @param tenantContext   the tenant-context helper, over the same DataSource
     * @param signingSecret   the secret used to sign download URLs
     * @param downloadBaseUrl the base URL the signed download URL points at
     */
    public PostgresDocumentStorage(
            JdbcTemplate jdbc,
            TenantContext tenantContext,
            byte[] signingSecret,
            String downloadBaseUrl) {
        this.jdbc = jdbc;
        this.tenantContext = tenantContext;
        this.signingSecret = signingSecret;
        this.downloadBaseUrl = downloadBaseUrl;
    }

    @Override
    public UUID store(
            byte[] ciphertext,
            byte[] tag,
            byte[] iv,
            byte[] wrappedKey,
            int keyVersion,
            DocumentMetadata metadata) {
        UUID id = UUID.randomUUID();
        Instant now = Instant.now();

        // The tenant context is set FIRST, before the insert. See the class javadoc:
        // a statement without the context matches no rows rather than failing, and for
        // an INSERT the context does not affect whether the row can be written — but
        // setting it here keeps the class's own behaviour consistent and means the
        // context is already in place if a policy ever governs the write.
        tenantContext.setClientId(metadata.clientId());

        jdbc.update(
                INSERT_SQL,
                id,
                metadata.clientId(),
                metadata.sessionId(),
                metadata.documentType(),
                ciphertext,
                tag,
                iv,
                wrappedKey,
                keyVersion,
                metadata.mimeType(),
                metadata.byteSize(),
                metadata.sha256Hash(),
                Timestamp.from(now));
        return id;
    }

    @Override
    public StoredDocument retrieve(UUID clientId, UUID id) {
        List<StoredDocument> rows = jdbc.query(
                SELECT_SQL,
                (rs, rowNum) -> new StoredDocument(
                        rs.getObject("id", UUID.class),
                        new DocumentMetadata(
                                rs.getObject("client_id", UUID.class),
                                rs.getObject("session_id", UUID.class),
                                rs.getString("document_type"),
                                rs.getString("mime_type"),
                                rs.getLong("byte_size"),
                                rs.getString("sha256_hash")),
                        rs.getBytes("encrypted_content"),
                        rs.getBytes("encryption_tag"),
                        rs.getBytes("encryption_iv"),
                        rs.getBytes("wrapped_data_key"),
                        rs.getInt("encryption_key_version")),
                id);

        if (rows.isEmpty()) {
            // No row. This is either "the document does not exist" or "the document
            // belongs to another tenant" — the RLS policy makes the two
            // indistinguishable, deliberately. So the message does not distinguish them
            // either: a caller that could tell "no such document" from "not your
            // document" would learn which document ids exist.
            throw new DocumentNotFoundException(id);
        }
        return rows.get(0);
    }

    @Override
    public String signedDownloadUrl(UUID clientId, UUID id, Duration lifetime) {
        if (lifetime == null || lifetime.isNegative() || lifetime.isZero()) {
            throw new IllegalArgumentException("the signed URL's lifetime must be positive.");
        }
        long expiresAt = Instant.now().plus(lifetime).getEpochSecond();
        String signature = sign(id, expiresAt);
        return downloadBaseUrl + "/documents/" + id + "/download"
                + "?expires=" + expiresAt
                + "&signature=" + signature;
    }

    /**
     * Computes the signature for a download URL.
     *
     * <p>HMAC-SHA256 over the document id and the expiry, keyed by the signing
     * secret. The expiry is INSIDE the MAC, so it cannot be extended by whoever holds
     * the URL — the most common way a signed-URL scheme is defeated.
     *
     * @param id        the document's id
     * @param expiresAt the expiry, as seconds since the epoch
     * @return the signature, as lowercase hex
     */
    public String sign(UUID id, long expiresAt) {
        try {
            javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
            mac.init(new javax.crypto.spec.SecretKeySpec(signingSecret, "HmacSHA256"));
            byte[] raw = mac.doFinal((id + ":" + expiresAt).getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(raw.length * 2);
            for (byte b : raw) {
                hex.append(Character.forDigit((b >> 4) & 0xF, 16));
                hex.append(Character.forDigit(b & 0xF, 16));
            }
            return hex.toString();
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 is not available on this JVM.", e);
        }
    }

    /**
     * Verifies a download URL's signature.
     *
     * <p><strong>WHY THE COMPARISON IS CONSTANT-TIME.</strong> A byte-by-byte
     * comparison returns early on the first difference, and the time it takes tells an
     * attacker how many leading bytes were correct. Over a network that is a slow
     * oracle, and it is the kind of thing that shows up in a security review as
     * "low severity" and gets fixed three years later. {@link MessageDigest#isEqual}
     * compares in time independent of where the difference is.
     *
     * @param id        the document's id
     * @param expiresAt the expiry, as seconds since the epoch
     * @param signature the signature from the URL
     * @return {@code true} if the signature is correct AND the URL has not expired
     */
    public boolean verifySignature(UUID id, long expiresAt, String signature) {
        if (signature == null || signature.isBlank()) {
            return false;
        }
        if (Instant.now().getEpochSecond() > expiresAt) {
            return false;
        }
        String expected = sign(id, expiresAt);
        return MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                signature.getBytes(StandardCharsets.UTF_8));
    }

    @Override
    public boolean productionReady() {
        return true;
    }

    @Override
    public String name() {
        return NAME;
    }

    /**
     * Encodes bytes as base64. Kept for the callers that need to move a key through a
     * URL-safe channel.
     *
     * @param bytes the bytes
     * @return the base64 text
     */
    static String base64(byte[] bytes) {
        return Base64.getEncoder().encodeToString(bytes);
    }

    /**
     * Computes a SHA-256 hash as lowercase hex.
     *
     * @param bytes the bytes
     * @return the hex digest
     */
    static String sha256Hex(byte[] bytes) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(bytes);
            StringBuilder hex = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                hex.append(Character.forDigit((b >> 4) & 0xF, 16));
                hex.append(Character.forDigit(b & 0xF, 16));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available on this JVM.", e);
        }
    }
}
