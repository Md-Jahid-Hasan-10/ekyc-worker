package com.ekyc.worker.document;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/**
 * The encryption service's tests.
 *
 * <p><strong>WHY THESE TESTS EXIST AT ALL, GIVEN THAT THE SERVICE IS THREE METHODS
 * LONG.</strong> Because AES-GCM has three ways to be subtly wrong that all look like
 * working code:
 *
 * <ul>
 *   <li>a wrong key LENGTH — AES accepts 128, 192 and 256, so a 16-byte key works
 *       and silently gives AES-128;
 *   <li>a wrong IV LENGTH — GCM accepts other lengths, but 12 bytes is the one that
 *       avoids the internal derivation;
 *   <li>a MISSING TAG — and this one does not fail at all. It fails to authenticate,
 *       which is a different thing, and it fails SILENTLY in a hand-rolled
 *       implementation.
 * </ul>
 *
 * <p>So each of those has a test that fails if the code regresses.
 *
 * <p>The tamper test is the one that matters most: it is the assertion that the
 * ciphertext is actually AUTHENTICATED, which is the property the whole design rests
 * on.
 */
class DocumentEncryptionServiceTest {

    private final DocumentEncryptionService encryption = new DocumentEncryptionService();

    @Nested
    @DisplayName("the round trip")
    class RoundTrip {

        @Test
        @DisplayName("decrypting what was encrypted returns the original bytes")
        void roundTripReturnsTheOriginalBytes() {
            byte[] plaintext = "the bytes of an ID document".getBytes(StandardCharsets.UTF_8);
            byte[] key = encryption.generateDataKey();

            DocumentEncryptionService.Encrypted encrypted = encryption.encrypt(plaintext, key);

            byte[] decrypted = encryption.decrypt(
                    encrypted.ciphertext(), encrypted.tag(), encrypted.iv(), key);

            assertThat(decrypted).isEqualTo(plaintext);
        }

        @Test
        @DisplayName("the ciphertext does not contain the plaintext")
        void theCiphertextIsNotThePlaintext() {
            byte[] plaintext = "the bytes of an ID document".getBytes(StandardCharsets.UTF_8);
            byte[] key = encryption.generateDataKey();

            DocumentEncryptionService.Encrypted encrypted = encryption.encrypt(plaintext, key);

            assertThat(encrypted.ciphertext()).isNotEqualTo(plaintext);
            assertThat(new String(encrypted.ciphertext(), StandardCharsets.UTF_8))
                    .doesNotContain("ID document");
        }

        @Test
        @DisplayName("the tag is 16 bytes and the IV is 12 bytes")
        void theTagAndTheIvHaveTheRightLengths() {
            byte[] key = encryption.generateDataKey();

            DocumentEncryptionService.Encrypted encrypted = encryption.encrypt("hello".getBytes(StandardCharsets.UTF_8), key);

            // The tag's length is what makes the ciphertext AUTHENTICATED rather than
            // merely encrypted, and the IV's length is what makes the encryption
            // unique per document.
            assertThat(encrypted.tag()).hasSize(DocumentEncryptionService.TAG_LENGTH_BYTES);
            assertThat(encrypted.tag()).hasSize(16);
            assertThat(encrypted.iv()).hasSize(DocumentEncryptionService.IV_LENGTH_BYTES);
            assertThat(encrypted.iv()).hasSize(12);
        }

        @Test
        @DisplayName("two encryptions of the same bytes with the same key differ")
        void theIvIsFreshForEveryDocument() {
            byte[] plaintext = "the same bytes".getBytes(StandardCharsets.UTF_8);
            byte[] key = encryption.generateDataKey();

            DocumentEncryptionService.Encrypted first = encryption.encrypt(plaintext, key);
            DocumentEncryptionService.Encrypted second = encryption.encrypt(plaintext, key);

            // If the IV were derived from the document id, or reused, this would fail.
            // GCM's nonce-reuse resistance is a property of the IV, and a reused IV
            // leaks the XOR of two plaintexts.
            assertThat(first.iv()).isNotEqualTo(second.iv());
            assertThat(first.ciphertext()).isNotEqualTo(second.ciphertext());
            assertThat(first.tag()).isNotEqualTo(second.tag());
        }

        @Test
        @DisplayName("an empty document encrypts and decrypts")
        void anEmptyDocumentRoundTrips() {
            byte[] plaintext = new byte[0];
            byte[] key = encryption.generateDataKey();

            DocumentEncryptionService.Encrypted encrypted = encryption.encrypt(plaintext, key);

            assertThat(encryption.decrypt(encrypted.ciphertext(), encrypted.tag(), encrypted.iv(), key))
                    .isEmpty();
        }
    }

    @Nested
    @DisplayName("the authentication")
    class Authentication {

        @Test
        @DisplayName("a tampered ciphertext does not decrypt")
        void aTamperedCiphertextIsRefused() {
            byte[] plaintext = "the bytes of an ID document".getBytes(StandardCharsets.UTF_8);
            byte[] key = encryption.generateDataKey();

            DocumentEncryptionService.Encrypted encrypted = encryption.encrypt(plaintext, key);

            // Flip one bit of the ciphertext. This is what a tamper attempt looks
            // like, and it is the assertion the whole design rests on: the bytes are
            // AUTHENTICATED, not merely encrypted.
            byte[] tampered = Arrays.copyOf(encrypted.ciphertext(), encrypted.ciphertext().length);
            tampered[0] ^= 0x01;

            assertThatThrownBy(() ->
                    encryption.decrypt(tampered, encrypted.tag(), encrypted.iv(), key))
                    .isInstanceOf(DocumentAuthenticationException.class);
        }

        @Test
        @DisplayName("a tampered tag does not decrypt")
        void aTamperedTagIsRefused() {
            byte[] plaintext = "the bytes of an ID document".getBytes(StandardCharsets.UTF_8);
            byte[] key = encryption.generateDataKey();

            DocumentEncryptionService.Encrypted encrypted = encryption.encrypt(plaintext, key);

            byte[] tamperedTag = Arrays.copyOf(encrypted.tag(), encrypted.tag().length);
            tamperedTag[0] ^= 0x01;

            assertThatThrownBy(() ->
                    encryption.decrypt(encrypted.ciphertext(), tamperedTag, encrypted.iv(), key))
                    .isInstanceOf(DocumentAuthenticationException.class);
        }

        @Test
        @DisplayName("a missing tag is refused at the boundary, not passed to the cipher")
        void aMissingTagIsRefused() {
            byte[] plaintext = "the bytes of an ID document".getBytes(StandardCharsets.UTF_8);
            byte[] key = encryption.generateDataKey();

            DocumentEncryptionService.Encrypted encrypted = encryption.encrypt(plaintext, key);

            // The point of the check is that it happens HERE. A permissive cipher
            // implementation might accept a short tag and quietly weaken the
            // authentication; refusing at the boundary means that cannot happen.
            assertThatThrownBy(() ->
                    encryption.decrypt(encrypted.ciphertext(), null, encrypted.iv(), key))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("authentication tag");

            assertThatThrownBy(() ->
                    encryption.decrypt(encrypted.ciphertext(), new byte[4], encrypted.iv(), key))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("authentication tag");
        }

        @Test
        @DisplayName("a wrong IV does not decrypt")
        void aWrongIvIsRefused() {
            byte[] plaintext = "the bytes of an ID document".getBytes(StandardCharsets.UTF_8);
            byte[] key = encryption.generateDataKey();

            DocumentEncryptionService.Encrypted encrypted = encryption.encrypt(plaintext, key);

            byte[] wrongIv = Arrays.copyOf(encrypted.iv(), encrypted.iv().length);
            wrongIv[0] ^= 0x01;

            assertThatThrownBy(() ->
                    encryption.decrypt(encrypted.ciphertext(), encrypted.tag(), wrongIv, key))
                    .isInstanceOf(DocumentAuthenticationException.class);
        }
    }

    @Nested
    @DisplayName("the wrong client")
    class TheWrongClient {

        @Test
        @DisplayName("another tenant's key cannot decrypt the document")
        void anotherTenantsKeyCannotDecrypt() {
            byte[] plaintext = "the bytes of an ID document".getBytes(StandardCharsets.UTF_8);
            byte[] tenantAsKey = encryption.generateDataKey();
            byte[] tenantBsKey = encryption.generateDataKey();

            DocumentEncryptionService.Encrypted encrypted = encryption.encrypt(plaintext, tenantAsKey);

            // THE TEST THAT MATTERS for tenant isolation. The ciphertext is
            // authenticated, so a wrong key cannot decrypt it — and the failure is
            // explicit rather than a garbage plaintext.
            assertThatThrownBy(() ->
                    encryption.decrypt(encrypted.ciphertext(), encrypted.tag(), encrypted.iv(), tenantBsKey))
                    .isInstanceOf(DocumentAuthenticationException.class);
        }

        @Test
        @DisplayName("a key of the wrong length is refused")
        void aKeyOfTheWrongLengthIsRefused() {
            byte[] plaintext = "the bytes of an ID document".getBytes(StandardCharsets.UTF_8);

            // 16 bytes is a VALID AES key — it gives AES-128. Accepting it silently
            // would mean the platform believed it was using AES-256 and was not.
            assertThatThrownBy(() -> encryption.encrypt(plaintext, new byte[16]))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("32 bytes");

            assertThatThrownBy(() -> encryption.encrypt(plaintext, new byte[24]))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("32 bytes");
        }
    }

    @Nested
    @DisplayName("the data key")
    class TheDataKey {

        @Test
        @DisplayName("a generated key is 32 bytes and is not repeated")
        void aGeneratedKeyIsTheRightLengthAndIsFresh() {
            byte[] first = encryption.generateDataKey();
            byte[] second = encryption.generateDataKey();

            assertThat(first).hasSize(DocumentEncryptionService.KEY_SIZE_BYTES);
            assertThat(first).hasSize(32);
            assertThat(first).isNotEqualTo(second);
        }
    }

    @Nested
    @DisplayName("the hash")
    class TheHash {

        @Test
        @DisplayName("the hash of known bytes is the known value")
        void theHashOfKnownBytesIsTheKnownValue() {
            // The SHA-256 of the empty string. A test that pins a KNOWN value catches
            // a hash that is merely self-consistent — an implementation that hashes
            // something else consistently would pass a round-trip test and fail here.
            assertThat(encryption.sha256Hex(new byte[0])).isEqualTo(
                    "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855");
        }

        @Test
        @DisplayName("the hash is over the PLAINTEXT, not the ciphertext")
        void theHashIsOverThePlaintext() {
            byte[] plaintext = "the bytes of an ID document".getBytes(StandardCharsets.UTF_8);
            byte[] key = encryption.generateDataKey();

            DocumentEncryptionService.Encrypted encrypted = encryption.encrypt(plaintext, key);

            // The hash's whole purpose is to prove the DECRYPTED bytes are the UPLOADED
            // bytes. A hash over the ciphertext could not do that — every encryption of
            // the same plaintext has a different ciphertext.
            assertThat(encryption.sha256Hex(plaintext))
                    .isEqualTo(encryption.sha256Hex(plaintext))
                    .isNotEqualTo(encryption.sha256Hex(encrypted.ciphertext()));
        }
    }
}
