package com.ekyc.worker.document;

import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Arrays;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * A local key management provider that keeps the master key in memory.
 *
 * <p><strong>THIS IS NOT PRODUCTION-READY AND MUST NOT BE USED IN PRODUCTION.</strong>
 *
 * <p>It exists for two reasons and no more:
 *
 * <ol>
 *   <li>development, where a KMS call per document would be slow, would cost money, and
 *       would need credentials nobody has;
 *   <li>the integration tests, which need the same behaviour without a KMS.
 * </ol>
 *
 * <p><strong>What it does instead of calling a KMS.</strong> It wraps the data key with
 * a master key that comes from a configuration property, using AES-256-GCM. The
 * mechanism is real encryption — the wrapped key on the document row genuinely cannot
 * be unwrapped without the master key. What is missing is everything A KMS provides
 * around the mechanism:
 *
 * <ul>
 *   <li><strong>the master key is a configuration value.</strong> It sits in
 *       {@code application.yml}, in an environment variable, in a container's
 *       environment — readable by anyone who can read the deployment's secrets. A real
 *       KMS keeps it inside a hardware boundary and never returns it.
 *   <li><strong>no access control on the unwrap operation.</strong> A KMS decides who
 *       may unwrap and records that it happened. This class asks no questions of
 *       anybody.
 *   <li><strong>no audit trail.</strong> Every unwrap is a KMS API call that appears in
 *       the provider's own audit log. This class's unwraps leave no trace anywhere.
 *   <li><strong>no rotation.</strong> A KMS rotates master keys and keeps old versions
 *       decryptable. Here, changing the master key makes every existing document
 *       permanently unreadable.
 * </ul>
 *
 * <p><strong>How it is kept out of production.</strong> {@link #productionReady()}
 * returns {@code false}, and the prod-profile guard (MASTER.md task 4.10) refuses to
 * start the context when it sees a provider that says {@code false}. The guard is the
 * enforcement; this method is the declaration it reads. That is why the method is on
 * the interface rather than a convention in a comment: a comment does not survive a
 * tired engineer at 3am, but a method the guard calls does.
 *
 * <p>See {@link AwsKmsKeyManagement} for the production implementation.
 */
public class LocalKeyManagement implements KeyManagementProvider {

    /**
     * The provider's name.
     */
    public static final String NAME = "local";

    /**
     * The transformation used to wrap the data key.
     */
    private static final String WRAP_TRANSFORMATION = "AES/GCM/NoPadding";

    /**
     * The wrap IV length in bytes.
     */
    private static final int WRAP_IV_LENGTH = 12;

    /**
     * The wrap tag length in bits.
     */
    private static final int WRAP_TAG_LENGTH_BITS = 128;

    /**
     * The source of randomness.
     */
    private final SecureRandom random = new SecureRandom();

    /**
     * The master key. In production this belongs inside a KMS and should never be
     * readable by the application at all.
     */
    private final byte[] masterKey;

    /**
     * The master key's version.
     */
    private final int keyVersion;

    /**
     * Creates the provider.
     *
     * @param masterKey  the master key; must be exactly
     *                   {@link DocumentEncryptionService#KEY_SIZE_BYTES} long
     * @param keyVersion the master key's version
     */
    public LocalKeyManagement(byte[] masterKey, int keyVersion) {
        if (masterKey == null || masterKey.length != DocumentEncryptionService.KEY_SIZE_BYTES) {
            throw new IllegalArgumentException(
                    "the local master key must be exactly "
                            + DocumentEncryptionService.KEY_SIZE_BYTES
                            + " bytes (AES-256), but was "
                            + (masterKey == null ? "null" : masterKey.length));
        }
        this.masterKey = Arrays.copyOf(masterKey, masterKey.length);
        this.keyVersion = keyVersion;
    }

    @Override
    public byte[] encrypt(byte[] plaintextKey) {
        requireDataKey(plaintextKey);

        byte[] iv = new byte[WRAP_IV_LENGTH];
        random.nextBytes(iv);

        try {
            Cipher cipher = Cipher.getInstance(WRAP_TRANSFORMATION);
            cipher.init(
                    Cipher.ENCRYPT_MODE,
                    new SecretKeySpec(masterKey, "AES"),
                    new GCMParameterSpec(WRAP_TAG_LENGTH_BITS, iv));
            // The wrapped form is: IV || ciphertext || tag.
            //
            // The IV is passed to GCM as a PARAMETER, not as part of the plaintext.
            // Encrypting the IV as plaintext too would mean the unwrapper had to strip
            // it off twice — once from the plaintext and once from the ciphertext — and
            // the second strip would cut the tag in the wrong place. The tag is what
            // makes the wrapping authenticated, so it has to land in the right bytes.
            byte[] ciphertextAndTag = cipher.doFinal(plaintextKey);

            byte[] wrapped = new byte[iv.length + ciphertextAndTag.length];
            System.arraycopy(iv, 0, wrapped, 0, iv.length);
            System.arraycopy(ciphertextAndTag, 0, wrapped, iv.length, ciphertextAndTag.length);
            return wrapped;
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(
                    "wrapping the data key failed. This is not a recoverable condition: "
                            + "the JVM must provide an AES/GCM/NoPadding implementation.",
                    e);
        }
    }

    @Override
    public byte[] decrypt(byte[] wrappedKey) {
        if (wrappedKey == null || wrappedKey.length <= WRAP_IV_LENGTH) {
            throw new IllegalArgumentException(
                    "the wrapped key must be longer than the " + WRAP_IV_LENGTH
                            + "-byte IV, but was " + (wrappedKey == null ? "null" : wrappedKey.length));
        }

        byte[] iv = Arrays.copyOfRange(wrappedKey, 0, WRAP_IV_LENGTH);
        byte[] body = Arrays.copyOfRange(wrappedKey, WRAP_IV_LENGTH, wrappedKey.length);

        try {
            Cipher cipher = Cipher.getInstance(WRAP_TRANSFORMATION);
            cipher.init(
                    Cipher.DECRYPT_MODE,
                    new SecretKeySpec(masterKey, "AES"),
                    new GCMParameterSpec(WRAP_TAG_LENGTH_BITS, iv));
            byte[] plaintext = cipher.doFinal(body);
            return plaintext;
        } catch (GeneralSecurityException e) {
            throw new DocumentAuthenticationException(
                    "the wrapped data key did not unwrap: the master key is wrong, or the "
                            + "stored bytes were altered.",
                    e);
        }
    }

    @Override
    public GeneratedKey generateDataKey() {
        byte[] key = new byte[DocumentEncryptionService.KEY_SIZE_BYTES];
        random.nextBytes(key);
        return new GeneratedKey(key, encrypt(key));
    }

    @Override
    public int currentKeyVersion() {
        return keyVersion;
    }

    /**
     * Always {@code false}.
     *
     * <p>This is what the prod-profile guard reads. See the class javadoc for why this
     * implementation cannot be used in production.
     */
    @Override
    public boolean productionReady() {
        return false;
    }

    @Override
    public String name() {
        return NAME;
    }

    /**
     * Derives a master key from a passphrase.
     *
     * <p><strong>This is for development and tests only.</strong> It is SHA-256 of the
     * passphrase, which is not a key derivation function: it is fast, so it is
     * brute-forceable, and it has no salt or work factor. A production master key comes
     * from the KMS and is never derived from anything.
     *
     * <p>It exists so the tests and the local profile can have a deterministic key
     * without a 32-byte literal in the configuration.
     *
     * @param passphrase the passphrase
     * @return 32 bytes
     */
    public static byte[] deriveMasterKey(String passphrase) {
        if (passphrase == null || passphrase.isBlank()) {
            throw new IllegalArgumentException("the passphrase must not be blank.");
        }
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return digest.digest(passphrase.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available on this JVM.", e);
        }
    }

    private void requireDataKey(byte[] key) {
        if (key == null || key.length != DocumentEncryptionService.KEY_SIZE_BYTES) {
            throw new IllegalArgumentException(
                    "the data key must be exactly " + DocumentEncryptionService.KEY_SIZE_BYTES
                            + " bytes (AES-256), but was "
                            + (key == null ? "null" : key.length));
        }
    }
}
