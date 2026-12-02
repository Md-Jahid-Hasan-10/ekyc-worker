package com.ekyc.worker.document;

/**
 * Wraps and unwraps the per-client data key that encrypts a document.
 *
 * <p><strong>The key hierarchy this interface exists for.</strong>
 *
 * <pre>
 *   master key  (held by the KMS, never in the database)
 *      │
 *      │ wraps / unwraps
 *      ▼
 *   data key    (per client, stored on the document row — WRAPPED)
 *      │
 *      │ encrypts / decrypts
 *      ▼
 *   document bytes
 * </pre>
 *
 * <p>The master key never leaves the KMS. The data key is what actually encrypts the
 * document, and it is stored on the document row only in its WRAPPED form. So a dump of
 * the documents table contains no key that can decrypt anything — the attacker would
 * also need the KMS, and the KMS is behind an API call with its own authorisation.
 *
 * <p><strong>Why a per-client data key rather than one platform key.</strong> The blast
 * radius. If the platform has one key and it leaks, every tenant's documents are
 * exposed. With a per-client key, a leak exposes one tenant. The extra cost is that
 * the KMS is called once per document rather than once per platform, which is a real
 * cost but a bounded one — and it is paid on upload, not on download.
 *
 * <p><strong>Why the swap between implementations must be a configuration change.</strong>
 * A local implementation is needed for development and for the tests, and AWS KMS is
 * needed in production. If the choice were a compile-time one, then the code path
 * that runs in production is not the code path the tests exercise, and the difference
 * between them is exactly the kind of difference that only shows up under load, with
 * real credentials, at 3am.
 *
 * <p>So the choice is a profile property. The same class of code runs in both, and only
 * the collaborator changes. See {@code DocumentConfig} for the property and
 * {@link LocalKeyManagement} for the implementation that must be refused in production.
 */
public interface KeyManagementProvider {

    /**
     * Wraps a per-client data key with the master key.
     *
     * <p>The returned bytes are what go on the document row. They are NOT the data key,
     * and they cannot decrypt anything on their own — unwrapping them needs the KMS.
     *
     * @param plaintextKey the data key, exactly {@link DocumentEncryptionService#KEY_SIZE_BYTES}
     *                     long
     * @return the wrapped key
     */
    byte[] encrypt(byte[] plaintextKey);

    /**
     * Unwraps a per-client data key.
     *
     * @param wrappedKey the wrapped key, as stored on the document row
     * @return the data key, exactly {@link DocumentEncryptionService#KEY_SIZE_BYTES} long
     */
    byte[] decrypt(byte[] wrappedKey);

    /**
     * Generates a fresh per-client data key, already wrapped.
     *
     * <p><strong>WHY THE METHOD RETURNS BOTH FORMS.</strong> The wrapped key has to
     * reach the document row, and the plaintext key has to reach the encryption. A
     * method that returned only the plaintext would leave the wrapped half with
     * nowhere to go — and an implementation that kept it in a field would make the
     * provider STATEFUL, which a shared singleton bean cannot be.
     *
     * <p>So the method returns a record with both. The caller encrypts with the
     * plaintext half and stores the wrapped half.
     *
     * <p>Separate from {@link #encrypt(byte[])} because a KMS can generate the key
     * INSIDE its boundary and return it already wrapped — which means the plaintext key
     * never crosses the network to be encrypted. See
     * {@link AwsKmsKeyManagement#generateDataKey()}.
     *
     * @return the data key, in both forms
     */
    GeneratedKey generateDataKey();

    /**
     * A data key, in both forms.
     *
     * @param plaintextKey the data key, unwrapped — used to encrypt the document and
     *                     then discarded
     * @param wrappedKey   the data key, wrapped by the master key — this is what goes
     *                     on the document row
     */
    record GeneratedKey(byte[] plaintextKey, byte[] wrappedKey) {
    }

    /**
     * The version of the master key currently in use.
     *
     * <p>Stored alongside the wrapped key on the document row, because a key rotation
     * has to be possible: when the master key is rotated, the data key is re-wrapped
     * under the new master key and the version increments. A row that does not say
     * which version it was wrapped under cannot be re-wrapped, and cannot be decrypted
     * once the old master key is retired.
     *
     * @return the current master key version, starting at 1
     */
    int currentKeyVersion();

    /**
     * Whether this provider is safe to use in production.
     *
     * <p><strong>This is the hook the prod-profile guard uses.</strong> MASTER.md's
     * task 4.10 requires that the {@code prod} profile refuses to start with any mock or
     * OSS provider, and it names the provider implementations specifically:
 * "asserts that no provider bean is a mock or an OSS implementation".
     *
     * <p>The local key management implementation is exactly that — an OSS stand-in for
     * the KMS — so it returns {@code false} here, and the guard refuses the context when
     * it sees a provider that says {@code false}. A pilot bank trusting a non-production
     * result is the single most damaging mistake this product can make, and this
     * method is where that mistake is prevented.
     *
     * @return {@code true} if this provider may be used in production
     */
    boolean productionReady();

    /**
     * The provider's name, for logs and for the guard's error message.
     *
     * @return a short, stable name
     */
    String name();
}
