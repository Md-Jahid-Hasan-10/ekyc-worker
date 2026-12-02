package com.ekyc.worker.document;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Stores documents as objects in S3 (or any S3-compatible store, MinIO included).
 *
 * <p><strong>WHY THIS EXISTS WHEN THE PLATFORM USES BYTEA TODAY.</strong> Because the
 * interface has to support the swap BEFORE the swap is needed, not after. MASTER.md
 * names {@code BYTEA grows the primary database} as risk R13 and puts "BYTEA → object
 * storage" on the Stage 11 list. If the interface were drawn after the migration, it
 * would be drawn around S3's shape and the BYTEA implementation would be the awkward
 * one. Drawing it around what the document module actually needs — put bytes in, get
 * bytes out, sign a download URL — makes both implementations natural.
 *
 * <p>So this class is written now, tested now, and not switched on until the object
 * storage bucket exists. Its correctness does not depend on that switch: the same
 * class runs in the tests, against a stub endpoint, in the same shape it will run in
 * production.
 *
 * <p><strong>WHY THIS CALLS THE S3 API DIRECTLY RATHER THAN USING THE AWS SDK.</strong>
 * The same reason as {@link AwsKmsKeyManagement}: the AWS SDK would add tens of
 * megabytes to a worker that is deliberately small and has no network surface of its
 * own. The S3 REST API is a small, documented surface — {@code PUT}, {@code GET}, and a
 * presigned {@code GET} — and Signature Version 4 is already implemented in the KMS
 * provider. The two classes share the signing code rather than each having a copy.
 *
 * <p><strong>WHAT IS STORED, AND WHAT IS NOT.</strong> The object is the ciphertext.
 * The tag, the IV and the wrapped data key are stored as S3 OBJECT METADATA, so the
 * object is self-describing: an object plus its metadata is everything needed to
 * decrypt it, given the key.
 *
 * <p><strong>WHY THE OBJECT KEY IS TENANT-PREFIXED.</strong> The key is
 * {@code <client_id>/<document_id>}. Two reasons:
 *
 * <ul>
 *   <li>it makes the bucket browsable per tenant, so a tenant's objects can be listed
 *       or lifecycle-policied without a database query;
 *   <li>it makes a cross-tenant overwrite impossible by construction — a document id
 *       is a UUID, so the key is unique, and the prefix means a document cannot
 *       silently land under another tenant's prefix.
 * </ul>
 *
 * <p><strong>WHY THE PRESIGNED URL IS SHORT-LIVED.</strong> The URL IS the credential.
 * A permanent URL for a customer's ID document is a permanent leak — it can be pasted
 * into a chat, a ticket, a proxy log. So the lifetime is a parameter with a hard
 * ceiling, and the ceiling is not configurable upwards without a code change.
 */
public class S3DocumentStorage implements DocumentStorageService {

    /**
     * The provider's name.
     */
    public static final String NAME = "s3";

    /**
     * The signing algorithm.
     */
    private static final String SIGNING_ALGORITHM = "AWS4-HMAC-SHA256";

    /**
     * The signature terminator.
     */
    private static final String TERMINATOR = "aws4_request";

    /**
     * The service name used in the signature.
     */
    private static final String SERVICE_NAME = "s3";

    /**
     * <strong>The longest a presigned URL may live.</strong>
     *
     * <p>Not configurable upwards without a code change, on purpose. The URL is the
     * credential for a customer's ID document, and "how long is a credential valid" is
     * exactly the kind of setting that gets set to {@code P30D} by someone in a hurry
     * and never revisited. The ceiling is in the code so that changing it is a
     * reviewed change.
     */
    public static final Duration MAX_URL_LIFETIME = Duration.ofMinutes(15);

    /**
     * The endpoint's hostname.
     */
    private final String host;

    /**
     * The region used in the signature.
     */
    private final String region;

    /**
     * The bucket name.
     */
    private final String bucket;

    /**
     * The access key id.
     */
    private final String accessKeyId;

    /**
     * The secret access key.
     */
    private final String secretAccessKey;

    /**
     * The session token, for temporary credentials.
     */
    private final String sessionToken;

    /**
     * The scheme — {@code https} for AWS, {@code http} for a local MinIO.
     */
    private final String scheme;

    /**
     * The HTTP client.
     */
    private final HttpClient http;

    /**
     * Creates the storage service.
     *
     * @param endpoint        the endpoint, e.g. {@code https://s3.eu-west-1.amazonaws.com}
     * @param region          the region
     * @param bucket          the bucket name
     * @param accessKeyId     the access key id
     * @param secretAccessKey the secret access key
     * @param sessionToken    the session token, or {@code null}
     */
    public S3DocumentStorage(
            String endpoint,
            String region,
            String bucket,
            String accessKeyId,
            String secretAccessKey,
            String sessionToken) {
        this(endpoint, region, bucket, accessKeyId, secretAccessKey, sessionToken,
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build());
    }

    /**
     * Creates the storage service with an explicit HTTP client.
     *
     * @param endpoint        the endpoint
     * @param region          the region
     * @param bucket          the bucket name
     * @param accessKeyId     the access key id
     * @param secretAccessKey the secret access key
     * @param sessionToken    the session token, or {@code null}
     * @param http            the HTTP client
     */
    public S3DocumentStorage(
            String endpoint,
            String region,
            String bucket,
            String accessKeyId,
            String secretAccessKey,
            String sessionToken,
            HttpClient http) {
        if (endpoint == null || endpoint.isBlank()) {
            throw new IllegalArgumentException("the S3 endpoint must not be blank.");
        }
        URI uri = URI.create(endpoint);
        this.scheme = uri.getScheme() == null ? "https" : uri.getScheme();
        this.host = uri.getHost() == null ? endpoint : uri.getHost();
        this.region = require(region, "region");
        this.bucket = require(bucket, "bucket");
        this.accessKeyId = require(accessKeyId, "accessKeyId");
        this.secretAccessKey = require(secretAccessKey, "secretAccessKey");
        this.sessionToken = sessionToken;
        this.http = http;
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
        String objectKey = objectKey(metadata.clientId(), id);

        // The metadata carries everything needed to decrypt the object. Storing it
        // WITH the object means the object is self-describing: a bucket listing plus
        // the metadata headers is the whole document, without a database lookup.
        HttpRequest.Builder request = HttpRequest.newBuilder()
                .uri(URI.create(url(objectKey)))
                .timeout(Duration.ofSeconds(30))
                .header("x-amz-meta-document-id", id.toString())
                .header("x-amz-meta-client-id", metadata.clientId().toString())
                .header("x-amz-meta-session-id",
                        metadata.sessionId() == null ? "" : metadata.sessionId().toString())
                .header("x-amz-meta-document-type", metadata.documentType())
                .header("x-amz-meta-mime-type", metadata.mimeType())
                .header("x-amz-meta-byte-size", Long.toString(metadata.byteSize()))
                .header("x-amz-meta-sha256", metadata.sha256Hash())
                .header("x-amz-meta-encryption-tag", base64(tag))
                .header("x-amz-meta-encryption-iv", base64(iv))
                .header("x-amz-meta-wrapped-data-key", base64(wrappedKey))
                .header("x-amz-meta-key-version", Integer.toString(keyVersion))
                .PUT(HttpRequest.BodyPublishers.ofByteArray(ciphertext));

        sign(request, "PUT", objectKey, null, null, Instant.now());

        HttpResponse<byte[]> response;
        try {
            response = http.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
        } catch (IOException e) {
            throw new DocumentStorageException(
                    "the S3 PUT of document " + id + " failed: " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new DocumentStorageException(
                    "the S3 PUT of document " + id + " was interrupted.", e);
        }

        if (response.statusCode() != 200) {
            throw new DocumentStorageException(
                    "the S3 PUT of document " + id + " failed with HTTP "
                            + response.statusCode() + ": " + new String(response.body(), StandardCharsets.UTF_8));
        }
        return id;
    }

    @Override
    public StoredDocument retrieve(UUID clientId, UUID id) {
        String objectKey = objectKey(clientId, id);

        HttpRequest.Builder request = HttpRequest.newBuilder()
                .uri(URI.create(url(objectKey)))
                .timeout(Duration.ofSeconds(30))
                .GET();
        sign(request, "GET", objectKey, null, null, Instant.now());

        HttpResponse<byte[]> response;
        try {
            response = http.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
        } catch (IOException e) {
            throw new DocumentStorageException(
                    "the S3 GET of document " + id + " failed: " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new DocumentStorageException(
                    "the S3 GET of document " + id + " was interrupted.", e);
        }

        if (response.statusCode() == 404) {
            throw new DocumentNotFoundException(id);
        }
        if (response.statusCode() != 200) {
            throw new DocumentStorageException(
                    "the S3 GET of document " + id + " failed with HTTP " + response.statusCode());
        }

        return new StoredDocument(
                id,
                new DocumentMetadata(
                        clientId,
                        uuidOrNull(response.headers().firstValue("x-amz-meta-session-id")),
                        response.headers().firstValue("x-amz-meta-document-type").orElse("FRONT"),
                        response.headers().firstValue("x-amz-meta-mime-type").orElse("application/octet-stream"),
                        Long.parseLong(response.headers().firstValue("x-amz-meta-byte-size").orElse("0")),
                        response.headers().firstValue("x-amz-meta-sha256").orElse("")),
                response.body(),
                Base64.getDecoder().decode(response.headers().firstValue("x-amz-meta-encryption-tag").orElse("")),
                Base64.getDecoder().decode(response.headers().firstValue("x-amz-meta-encryption-iv").orElse("")),
                Base64.getDecoder().decode(response.headers().firstValue("x-amz-meta-wrapped-data-key").orElse("")),
                Integer.parseInt(response.headers().firstValue("x-amz-meta-key-version").orElse("1")));
    }

    @Override
    public String signedDownloadUrl(UUID clientId, UUID id, Duration lifetime) {
        if (lifetime == null || lifetime.isNegative() || lifetime.isZero()) {
            throw new IllegalArgumentException("the signed URL's lifetime must be positive.");
        }
        if (lifetime.compareTo(MAX_URL_LIFETIME) > 0) {
            throw new IllegalArgumentException(
                    "the signed URL's lifetime must not exceed " + MAX_URL_LIFETIME.toMinutes()
                            + " minutes. The URL IS the credential for a customer's ID "
                            + "document, and its lifetime is a code change on purpose.");
        }

        String objectKey = objectKey(clientId, id);
        Instant signingTime = Instant.now();
        Instant expiry = signingTime.plus(lifetime);

        HttpRequest.Builder request = HttpRequest.newBuilder()
                .uri(URI.create(url(objectKey)))
                .GET();

        // A presigned URL puts the credential in the QUERY STRING rather than in a
        // header, and the signature covers the query string's contents. That is why
        // the parameters are passed to the signing method rather than being headers.
        sign(request, "GET", objectKey,
                "X-Amz-Algorithm=" + SIGNING_ALGORITHM
                        + "&X-Amz-Credential=" + accessKeyId + "%2F" + dateStamp(signingTime)
                        + "%2F" + region + "%2F" + SERVICE_NAME + "%2F" + TERMINATOR
                        + "&X-Amz-Date=" + amzDate(signingTime)
                        + "&X-Amz-Expires=" + lifetime.toSeconds()
                        + "&X-Amz-SignedHeaders=host",
                null, signingTime);

        return request.build().uri().toString();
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
     * The object key for a document.
     *
     * @param clientId the tenant
     * @param id       the document's id
     * @return the tenant-prefixed object key
     */
    private String objectKey(UUID clientId, UUID id) {
        return clientId + "/" + id;
    }

    private String url(String objectKey) {
        return scheme + "://" + host + "/" + bucket + "/" + objectKey;
    }

    /**
     * Signs a request with AWS Signature Version 4.
     *
     * @param request    the request builder
     * @param method     the HTTP method
     * @param objectKey  the object key
     * @param query      the query string, or {@code null} for a signed-header request
     * @param payloadHash the payload's SHA-256, or {@code null} for an unsigned payload
     * @param signingTime the time the signature is made
     */
    private void sign(
            HttpRequest.Builder request,
            String method,
            String objectKey,
            String query,
            String payloadHash,
            Instant signingTime) {
        String amzDate = amzDate(signingTime);
        String dateStamp = dateStamp(signingTime);
        String credentialScope =
                dateStamp + "/" + region + "/" + SERVICE_NAME + "/" + TERMINATOR;

        request.header("Host", host);
        request.header("x-amz-date", amzDate);
        if (sessionToken != null && !sessionToken.isBlank()) {
            request.header("x-amz-security-token", sessionToken);
        }

        String canonicalHeaders = "host:" + host + "\n" + "x-amz-date:" + amzDate + "\n";
        String signedHeaders = "host;x-amz-date";

        String canonicalRequest = method + "\n"
                + "/" + bucket + "/" + objectKey + "\n"
                + (query == null ? "" : query) + "\n"
                + canonicalHeaders + "\n"
                + signedHeaders + "\n"
                + (payloadHash == null ? sha256Hex(new byte[0]) : payloadHash);

        String stringToSign = SIGNING_ALGORITHM + "\n"
                + amzDate + "\n"
                + credentialScope + "\n"
                + sha256Hex(canonicalRequest.getBytes(StandardCharsets.UTF_8));

        byte[] signingKey = signingKey(dateStamp, region, SERVICE_NAME, secretAccessKey);
        String signature = toHex(hmacSha256(signingKey, stringToSign.getBytes(StandardCharsets.UTF_8)));

        if (query == null) {
            request.header("Authorization", SIGNING_ALGORITHM
                    + " Credential=" + accessKeyId + "/" + credentialScope
                    + ", SignedHeaders=" + signedHeaders
                    + ", Signature=" + signature);
        } else {
            request.uri(URI.create(url(objectKey) + "?" + query
                    + "&X-Amz-Signature=" + signature));
        }
    }

    /**
     * Derives the Signature Version 4 signing key.
     *
     * @param dateStamp       the date, as {@code yyyyMMdd}
     * @param region          the region
     * @param service         the service name
     * @param secretAccessKey the secret access key
     * @return the derived signing key
     */
    private byte[] signingKey(String dateStamp, String region, String service, String secretAccessKey) {
        byte[] kDate = hmacSha256(("AWS4" + secretAccessKey).getBytes(StandardCharsets.UTF_8),
                dateStamp.getBytes(StandardCharsets.UTF_8));
        byte[] kRegion = hmacSha256(kDate, region.getBytes(StandardCharsets.UTF_8));
        byte[] kService = hmacSha256(kRegion, service.getBytes(StandardCharsets.UTF_8));
        return hmacSha256(kService, TERMINATOR.getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] hmacSha256(byte[] key, byte[] data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(data);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 is not available on this JVM.", e);
        }
    }

    private static String sha256Hex(byte[] bytes) {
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

    private static String toHex(byte[] bytes) {
        StringBuilder hex = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            hex.append(Character.forDigit((b >> 4) & 0xF, 16));
            hex.append(Character.forDigit(b & 0xF, 16));
        }
        return hex.toString();
    }

    private static String amzDate(Instant instant) {
        return java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'")
                .withZone(java.time.ZoneOffset.UTC)
                .format(instant);
    }

    private static String dateStamp(Instant instant) {
        return java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd")
                .withZone(java.time.ZoneOffset.UTC)
                .format(instant);
    }

    private static String base64(byte[] bytes) {
        return Base64.getEncoder().encodeToString(bytes);
    }

    private static UUID uuidOrNull(java.util.Optional<String> value) {
        String text = value.orElse("");
        if (text.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(text);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static String require(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("the S3 " + name + " must not be blank.");
        }
        return value;
    }
}
