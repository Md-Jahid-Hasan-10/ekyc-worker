package com.ekyc.worker.document;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Arrays;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The local key management provider's tests.
 *
 * <p><strong>WHY THIS IS TESTED AT ALL, GIVEN IT IS NOT PRODUCTION-READY.</strong>
 * Because it runs in the sandbox profile and in every integration test, so a bug in it
 * is a bug in the environment the tests run in — and a test that silently passes
 * because the local provider mis-wraps a key is worse than no test.
 *
 * <p>The properties that matter:
 *
 * <ul>
 *   <li>the wrapped key is genuinely a different value from the plaintext — a
 *       provider that returned the plaintext unchanged would pass every functional
 *       test while providing no protection at all;
 *   <li>the round trip works;
 *   <li>the WRONG master key cannot unwrap — which is what makes the wrapping
 *       meaningful;
 *   <li>and the declaration that it is not production ready.
 * </ul>
 */
class LocalKeyManagementTest {

    private final DocumentEncryptionService encryption = new DocumentEncryptionService();

    private final LocalKeyManagement provider = new LocalKeyManagement(
            LocalKeyManagement.deriveMasterKey("a-test-passphrase"), 1);

    @Test
    @DisplayName("a generated key comes back in both forms")
    void aGeneratedKeyComesBackInBothForms() {
        KeyManagementProvider.GeneratedKey key = provider.generateDataKey();

        assertThat(key.plaintextKey()).hasSize(DocumentEncryptionService.KEY_SIZE_BYTES);
        assertThat(key.wrappedKey()).isNotEmpty();
    }

    @Test
    @DisplayName("the wrapped key is NOT the plaintext key")
    void theWrappedKeyIsNotThePlaintextKey() {
        KeyManagementProvider.GeneratedKey key = provider.generateDataKey();

        // If this failed, the whole mechanism would be decorative: the "wrapped" key
        // on the document row would BE the key.
        assertThat(key.wrappedKey()).isNotEqualTo(key.plaintextKey());
        assertThat(Arrays.equals(key.wrappedKey(), key.plaintextKey())).isFalse();
    }

    @Test
    @DisplayName("the round trip works")
    void theRoundTripWorks() {
        KeyManagementProvider.GeneratedKey key = provider.generateDataKey();

        byte[] unwrapped = provider.decrypt(key.wrappedKey());

        assertThat(unwrapped).isEqualTo(key.plaintextKey());
    }

    @Test
    @DisplayName("the WRONG master key cannot unwrap")
    void theWrongMasterKeyCannotUnwrap() {
        KeyManagementProvider.GeneratedKey key = provider.generateDataKey();

        LocalKeyManagement otherProvider = new LocalKeyManagement(
                LocalKeyManagement.deriveMasterKey("a-different-passphrase"), 1);

        // This is the assertion that makes the wrapping meaningful. Without it, the
        // provider would be a no-op with extra steps.
        assertThatThrownBy(() -> otherProvider.decrypt(key.wrappedKey()))
                .isInstanceOf(DocumentAuthenticationException.class);
    }

    @Test
    @DisplayName("the master key version is reported")
    void theMasterKeyVersionIsReported() {
        assertThat(provider.currentKeyVersion()).isEqualTo(1);

        LocalKeyManagement versionTwo = new LocalKeyManagement(
                LocalKeyManagement.deriveMasterKey("a-test-passphrase"), 2);
        assertThat(versionTwo.currentKeyVersion()).isEqualTo(2);
    }

    @Test
    @DisplayName("the provider declares itself NOT production ready")
    void theProviderIsNotProductionReady() {
        // The prod-profile guard reads this. It has to be false, or the guard is
        // decorative.
        assertThat(provider.productionReady()).isFalse();
    }

    @Test
    @DisplayName("a master key of the wrong length is refused")
    void aMasterKeyOfTheWrongLengthIsRefused() {
        assertThatThrownBy(() -> new LocalKeyManagement(new byte[16], 1))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("32 bytes");
    }

    @Test
    @DisplayName("the derived master key is deterministic and 32 bytes")
    void theDerivedMasterKeyIsDeterministic() {
        byte[] first = LocalKeyManagement.deriveMasterKey("a-test-passphrase");
        byte[] second = LocalKeyManagement.deriveMasterKey("a-test-passphrase");
        byte[] other = LocalKeyManagement.deriveMasterKey("another-passphrase");

        // Deterministic, so the local profile and the tests agree on the key without
        // a 32-byte literal in the configuration.
        assertThat(first).isEqualTo(second);
        assertThat(first).hasSize(32);
        assertThat(first).isNotEqualTo(other);
    }
}
