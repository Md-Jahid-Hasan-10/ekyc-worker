package com.ekyc.worker.document;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Arrays;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Encrypts and decrypts a customer's document bytes with AES-256-GCM.
 *
 * <p><strong>Why the ciphertext, the tag and the IV are three separate things.</strong>
 * GCM produces two outputs, not one: the ciphertext, and a 16-byte authentication tag
 * that proves the ciphertext was not altered. A third value — the 12-byte IV — is what
 * makes the encryption unique for a given key.
 *
 * <p>Storing the tag is not optional. A decryption that omits the tag either fails
 * outright or — in a hand-rolled implementation — silently skips the authentication check,
 * and then the ciphertext is just an obfuscation with no tamper detection at all. The
 * tag is what turns "the bytes decrypt" into "the bytes are the bytes that were
 * encrypted, and nobody touched them in between".
 *
 * <p><strong>Why the IV is random per document and never derived from the id.</strong>
 * GCM's security rests on never reusing an (key, IV) pair. Deriving the IV from the
 * document id would reuse it exactly once the id repeats — and ids do repeat, because a
 * document's id is chosen by the caller. A fresh random IV per document costs 12 bytes
 * and removes the whole class of problem.
 *
 * <p><strong>Why the IV is 12 bytes.</strong> It is the length GCM is specified for, and
 * the length that avoids GCM's internal hash-based derivation of the IV. Using 16 bytes
 * is legal but is a rare configuration; 12 is what every implementation and every
 * reviewer expects.
 *
 * <p><strong>Why GCM and not CBC.</strong> CBC encrypts but does not authenticate: an
 * attacker who can write to the database can flip bits in the ciphertext and the
 * decryption produces altered plaintext with no error. For a document that a bank will
 * read and a customer will dispute, "the decryption succeeded" is not enough — the
 * bytes have to be provably the uploaded bytes. GCM gives both in one pass.
 *
 * <p><strong>Why the data key is per client.</strong> The blast radius of a leaked key
 * is one tenant instead of every tenant. The key hierarchy — a per-client data key,
 * wrapped by a KMS-held master key — is what makes that possible while keeping the
 * master key out of the database. See {@link KeyManagementProvider}.
 *
 * <p><strong>This class does not know about the database or the KMS.</strong> It takes a
 * plain key and returns bytes. That is deliberate: it makes the crypto testable on its
 * own, with no fixtures, and it keeps the two concerns — "how the bytes are protected"
 * and "where the key comes from" — from becoming one class.
 */
public class DocumentEncryptionService {

    /**
     * The cipher transformation. GCM, not CBC.
     */
    public static final String TRANSFORMATION = "AES/GCM/NoPadding";

    /**
     * The key size in bits. 256 — AES-256, not AES-128.
     */
    public static final int KEY_SIZE_BITS = 256;

    /**
     * The key size in bytes. 32.
     */
    public static final int KEY_SIZE_BYTES = KEY_SIZE_BITS / 8;

    /**
     * The GCM IV length in bytes. 12 — the length GCM is specified for.
     */
    public static final int IV_LENGTH_BYTES = 12;

    /**
     * The GCM authentication tag length in bits. 128 — the full-width tag.
     */
    public static final int TAG_LENGTH_BITS = 128;

    /**
     * The GCM authentication tag length in bytes. 16.
     */
    public static final int TAG_LENGTH_BYTES = TAG_LENGTH_BITS / 8;

    /**
     * The source of randomness.
     *
     * <p>{@link SecureRandom}, not {@link java.util.Random}. {@code Random} is a
     * linear congruential generator: its output is predictable from a few observed
     * values, which would make the IV guessable and the GCM nonce reuse reachable. The
     * whole nonce-reuse resistance of GCM depends on the IV being unpredictable.
     */
    private final SecureRandom random = new SecureRandom();

    /**
     * Encrypts bytes with the given key.
     *
     * @param plaintext the bytes to encrypt — the document as uploaded
     * @param key       the per-client data key, exactly {@link #KEY_SIZE_BYTES} long
     * @return the encrypted form: the ciphertext, the tag and the IV, kept apart
     * @throws IllegalArgumentException if the key is the wrong length
     */
    public Encrypted encrypt(byte[] plaintext, byte[] key) {
        requireKey(key);

        byte[] iv = new byte[IV_LENGTH_BYTES];
        random.nextBytes(iv);

        try {
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(TAG_LENGTH_BITS, iv));
            byte[] ciphertext = cipher.doFinal(plaintext);
            // GCM's doFinal returns the ciphertext FOLLOWED BY the tag. The tag is
            // split off here so the two are stored in their own columns — a caller
            // cannot accidentally treat the tag as part of the ciphertext.
            int tagLength = TAG_LENGTH_BYTES;
            byte[] tag = Arrays.copyOfRange(ciphertext, ciphertext.length - tagLength, ciphertext.length);
            byte[] body = Arrays.copyOfRange(ciphertext, 0, ciphertext.length - tagLength);
            return new Encrypted(body, tag, iv);
        } catch (GeneralSecurityException e) {
            // AES-GCM cannot fail here for a well-formed key and a 12-byte IV, so an
            // exception means the platform is missing the cipher or the provider is
            // broken. Either way there is nothing to fall back to — returning
            // unencrypted bytes would be the worst possible answer.
            throw new IllegalStateException(
                    "AES-256-GCM encryption failed. This is not a recoverable condition: "
                            + "the JVM must provide an AES/GCM/NoPadding implementation.",
                    e);
        }
    }

    /**
     * Decrypts bytes that {@link #encrypt} produced.
     *
     * @param ciphertext the stored ciphertext
     * @param tag        the stored GCM authentication tag — MUST be supplied, and MUST be
     *                   the tag that was produced with this ciphertext
     * @param iv         the stored IV
     * @param key        the per-client data key, exactly {@link #KEY_SIZE_BYTES} long
     * @return the original bytes
     * @throws DocumentAuthenticationException if the tag does not match — which means the
     *                                          ciphertext was altered, or the wrong key
     *                                          was used, or both
     */
    public byte[] decrypt(byte[] ciphertext, byte[] tag, byte[] iv, byte[] key) {
        requireKey(key);

        if (iv == null || iv.length != IV_LENGTH_BYTES) {
            throw new IllegalArgumentException(
                    "the IV must be exactly " + IV_LENGTH_BYTES + " bytes, but was "
                            + (iv == null ? "null" : iv.length));
        }
        if (tag == null || tag.length != TAG_LENGTH_BYTES) {
            // This is the check that makes "the tag must be stored" enforceable rather
            // than a comment. A missing or wrong-length tag is refused HERE, at the
            // boundary, rather than being passed to the cipher — where a permissive
            // implementation might accept a shorter tag and quietly weaken the
            // authentication.
            throw new IllegalArgumentException(
                    "the GCM authentication tag must be exactly " + TAG_LENGTH_BYTES
                            + " bytes, but was " + (tag == null ? "null" : tag.length)
                            + ". A missing or short tag means the ciphertext is not "
                            + "actually authenticated.");
        }

        byte[] combined = new byte[ciphertext.length + tag.length];
        System.arraycopy(ciphertext, 0, combined, 0, ciphertext.length);
        System.arraycopy(tag, 0, combined, ciphertext.length, tag.length);

        try {
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(TAG_LENGTH_BITS, iv));
            return cipher.doFinal(combined);
        } catch (GeneralSecurityException e) {
            // AEADBadTagException lands here, and it is the important case: the
            // ciphertext does not authenticate. That is a tamper attempt or the wrong
            // key, and both must be reported the same way — a caller that could
            // distinguish "wrong key" from "tampered" would leak information.
            throw new DocumentAuthenticationException(
                    "the document did not authenticate: the ciphertext, the tag, the IV and "
                            + "the key do not belong together. Either the stored bytes were "
                            + "altered or the wrong data key was used.",
                    e);
        }
    }

    /**
     * Generates a fresh data key.
     *
     * <p>The bytes are random, not derived. A derived key would repeat for the same
     * client, and GCM's nonce-reuse resistance is a property of the key as much as of
     * the IV.
     *
     * @return 32 random bytes
     */
    public byte[] generateDataKey() {
        byte[] key = new byte[KEY_SIZE_BYTES];
        random.nextBytes(key);
        return key;
    }

    /**
     * Computes the SHA-256 of the given bytes, as lowercase hex.
     *
     * <p>The hash of the PLAINTEXT, not of the ciphertext. It is what proves the bytes
     * that came out of decryption are the bytes that went in. GCM already proves nobody
     * altered the ciphertext; the hash also catches a document that was substituted
     * wholesale — a valid ciphertext of a different image — which GCM alone would not
     * notice, because it is a perfectly authentic ciphertext of the wrong thing.
     *
     * @param bytes the plaintext
     * @return the lowercase hex SHA-256
     */
    public String sha256Hex(byte[] bytes) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(bytes);
            StringBuilder hex = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                hex.append(Character.forDigit((b >> 4) & 0xF, 16));
                hex.append(Character.forDigit(b & 0xF, 16));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            // SHA-256 is required of every Java platform. Its absence means the JRE is
            // not a Java platform, and there is no substitute to fall back to.
            throw new IllegalStateException("SHA-256 is not available on this JVM.", e);
        }
    }

    private void requireKey(byte[] key) {
        if (key == null) {
            throw new IllegalArgumentException("the data key must not be null.");
        }
        if (key.length != KEY_SIZE_BYTES) {
            throw new IllegalArgumentException(
                    "the data key must be exactly " + KEY_SIZE_BYTES + " bytes (AES-"
                            + KEY_SIZE_BITS + "), but was " + key.length);
        }
    }

    /**
     * The three things AES-256-GCM produces, kept apart.
     *
     * @param ciphertext the encrypted bytes
     * @param tag        the GCM authentication tag — 16 bytes
     * @param iv         the initialisation vector — 12 bytes
     */
    public record Encrypted(byte[] ciphertext, byte[] tag, byte[] iv) {
    }
}
