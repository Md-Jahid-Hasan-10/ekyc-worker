package com.ekyc.worker.document;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The document module's configuration.
 *
 * <p><strong>WHY THE SWAPS ARE PROPERTIES AND NOT CODE.</strong> MASTER.md's task 8.8
 * is explicit: "The swap between local and KMS must be a CONFIGURATION change — a
 * profile property, not a code change and not a rebuild."
 *
 * <p>The reason is that a compile-time choice means the code path that runs in
 * production is not the code path the tests exercise, and the difference between them
 * is exactly the kind of difference that only shows up under load, with real
 * credentials, at 3am. With a property, the same class runs in both, and only the
 * collaborator changes.
 *
 * <p>So there are two properties, each naming an implementation:
 *
 * <ul>
 *   <li>{@code ekyc.document.key-management} — {@code local} or {@code aws-kms};
 *   <li>{@code ekyc.document.storage} — {@code postgres} or {@code s3}.
 * </ul>
 *
 * <p>Changing either is a configuration change. Neither is a rebuild.
 */
@ConfigurationProperties(prefix = "ekyc.document")
public class DocumentProperties {

    /**
     * Which key management implementation to use.
     *
     * <p>{@code local} or {@code aws-kms}. The default is {@code local}, and the prod
     * profile must override it — see {@link DocumentConfig}, which refuses to start if
     * the {@code prod} profile is running a provider that says it is not production
     * ready.
     */
    private String keyManagement = "local";

    /**
     * Which storage backend to use.
     *
     * <p>{@code postgres} or {@code s3}. The default is {@code postgres}, which is what
     * the platform uses today.
     */
    private String storage = "postgres";

    /**
     * The local master key's passphrase.
     *
     * <p><strong>ONLY USED BY THE LOCAL PROVIDER, AND ONLY OUTSIDE PRODUCTION.</strong>
     * The local provider derives its master key from this with SHA-256, which is not a
     * key derivation function — it is fast, unsalted and has no work factor. It is
     * here so the local profile and the tests have a deterministic key without a
     * 32-byte literal in the configuration.
     *
     * <p>It has a default so the local profile works out of the box. The default is a
     * development convenience and nothing else: the {@code prod} profile does not set
     * it, and the prod profile's provider guard refuses to start if the local provider
     * is the one in use.
     */
    private String localMasterKeyPassphrase = "ekyc-local-development-master-key";

    /**
     * The master key version to record on documents.
     *
     * <p>Starting at 1. A rotation increments it.
     */
    private int keyVersion = 1;

    /**
     * The secret used to sign download URLs.
     *
     * <p><strong>ONLY USED BY THE POSTGRES BACKEND.</strong> A BYTEA column has no URL
     * of its own, so the application signs the URL and its own download endpoint
     * verifies the signature. The S3 backend uses S3's own presigned URLs and does not
     * need this.
     *
     * <p>It has a default so the local profile works out of the box. The default is a
     * development convenience and nothing else — the prod profile does not set it.
     */
    private String downloadSigningSecret = "ekyc-local-development-download-signing-secret";

    /**
     * The base URL that signed download URLs point at.
     *
     * <p>The worker's own download endpoint. It is a property because the deployment
     * knows its own public URL, and a hardcoded one would be wrong in every
     * environment except the one it was written in.
     */
    private String downloadBaseUrl = "http://localhost:8080";

    /**
     * The AWS KMS settings. Used only when {@code key-management} is {@code aws-kms}.
     */
    private final Aws aws = new Aws();

    /**
     * The S3 settings. Used only when {@code storage} is {@code s3}.
     */
    private final S3 s3 = new S3();

    /**
     * The AWS KMS configuration.
     */
    public static class Aws {

        /**
         * The AWS region.
         */
        private String region = "eu-west-1";

        /**
         * The KMS key id, alias or ARN.
         */
        private String keyId;

        /**
         * The AWS access key id.
         */
        private String accessKeyId;

        /**
         * The AWS secret access key.
         */
        private String secretAccessKey;

        /**
         * The AWS session token, for temporary credentials.
         */
        private String sessionToken;

        public String getRegion() {
            return region;
        }

        public void setRegion(String region) {
            this.region = region;
        }

        public String getKeyId() {
            return keyId;
        }

        public void setKeyId(String keyId) {
            this.keyId = keyId;
        }

        public String getAccessKeyId() {
            return accessKeyId;
        }

        public void setAccessKeyId(String accessKeyId) {
            this.accessKeyId = accessKeyId;
        }

        public String getSecretAccessKey() {
            return secretAccessKey;
        }

        public void setSecretAccessKey(String secretAccessKey) {
            this.secretAccessKey = secretAccessKey;
        }

        public String getSessionToken() {
            return sessionToken;
        }

        public void setSessionToken(String sessionToken) {
            this.sessionToken = sessionToken;
        }
    }

    /**
     * The S3 configuration.
     */
    public static class S3 {

        /**
         * The endpoint, e.g. {@code https://s3.eu-west-1.amazonaws.com}.
         */
        private String endpoint;

        /**
         * The region used in the signature.
         */
        private String region = "eu-west-1";

        /**
         * The bucket name.
         */
        private String bucket;

        /**
         * The access key id.
         */
        private String accessKeyId;

        /**
         * The secret access key.
         */
        private String secretAccessKey;

        /**
         * The session token, for temporary credentials.
         */
        private String sessionToken;

        public String getEndpoint() {
            return endpoint;
        }

        public void setEndpoint(String endpoint) {
            this.endpoint = endpoint;
        }

        public String getRegion() {
            return region;
        }

        public void setRegion(String region) {
            this.region = region;
        }

        public String getBucket() {
            return bucket;
        }

        public void setBucket(String bucket) {
            this.bucket = bucket;
        }

        public String getAccessKeyId() {
            return accessKeyId;
        }

        public void setAccessKeyId(String accessKeyId) {
            this.accessKeyId = accessKeyId;
        }

        public String getSecretAccessKey() {
            return secretAccessKey;
        }

        public void setSecretAccessKey(String secretAccessKey) {
            this.secretAccessKey = secretAccessKey;
        }

        public String getSessionToken() {
            return sessionToken;
        }

        public void setSessionToken(String sessionToken) {
            this.sessionToken = sessionToken;
        }
    }

    public String getKeyManagement() {
        return keyManagement;
    }

    public void setKeyManagement(String keyManagement) {
        this.keyManagement = keyManagement;
    }

    public String getStorage() {
        return storage;
    }

    public void setStorage(String storage) {
        this.storage = storage;
    }

    public String getLocalMasterKeyPassphrase() {
        return localMasterKeyPassphrase;
    }

    public void setLocalMasterKeyPassphrase(String localMasterKeyPassphrase) {
        this.localMasterKeyPassphrase = localMasterKeyPassphrase;
    }

    public int getKeyVersion() {
        return keyVersion;
    }
    public void setKeyVersion(int keyVersion) {
        this.keyVersion = keyVersion;
    }

    public String getDownloadSigningSecret() {
        return downloadSigningSecret;
    }

    public void setDownloadSigningSecret(String downloadSigningSecret) {
        this.downloadSigningSecret = downloadSigningSecret;
    }

    public String getDownloadBaseUrl() {
        return downloadBaseUrl;
    }

    public void setDownloadBaseUrl(String downloadBaseUrl) {
        this.downloadBaseUrl = downloadBaseUrl;
    }

    public Aws getAws() {
        return aws;
    }

    public S3 getS3() {
        return s3;
    }
}
