package com.ekyc.worker.webhook;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Proves the sample receiver itself works, BEFORE the webhook module it exists to test.
 *
 * <p><strong>WHY THIS SUITE EXISTS AT ALL.</strong> The sample receiver is a fixture for
 * scenario #13, and the failure mode of a fixture is subtle: if the fixture is broken, the
 * test it supports fails for the wrong reason, and the module under test is blamed for a bug
 * in the test equipment. **A fixture must be proved before it is used to prove something else.**
 * This suite is that proof, and it is a unit test — no container, no module, no webhook.
 *
 * <p><strong>THE THREE THINGS A RECEIVER MUST GET RIGHT, AND WHAT BREAKS EACH.</strong>
 *
 * <ol>
 *   <li><strong>It verifies the bytes it received.</strong> Break it by re-serialising the
 *       parsed JSON, and a valid payload is rejected whenever key order or whitespace
 *       differs — the failure looks like a security bug and is a formatting difference.
 *   <li><strong>It rejects a tampered body.</strong> Break it by verifying a field value
 *       instead of the body, and a changed amount goes unnoticed: the delivery is
 *       "verified" while carrying something the sender never signed.
 *   <li><strong>It rejects a stale delivery.</strong> Break it by not checking the timestamp,
 *       and a captured delivery replays forever — the signature is authentic, and it is
 *       hours old.
 * </ol>
 */
class SampleWebhookReceiverTest {

    private static final String SECRET = "whsec_sample_secret_for_tests";

    private static final String BODY = "{\"eventType\":\"case.decided\",\"verdict\":\"REJECTED\"}";

    private final SampleWebhookReceiver receiver = new SampleWebhookReceiver(SECRET);

    @Test
    @DisplayName("a delivery it signed itself is accepted")
    void acceptsItsOwnSignature() {
        byte[] body = BODY.getBytes(StandardCharsets.UTF_8);
        Instant now = Instant.parse("2026-12-07T10:00:00Z");

        String signature = receiver.sign(body);
        String timestamp = String.valueOf(now.toEpochMilli());

        assertThat(receiver.accepts(body, signature, timestamp, now)).isTrue();
    }

    @Test
    @DisplayName("a tampered body is rejected, even though the signature is the original")
    void rejectsATamperedBody() {
        byte[] original = BODY.getBytes(StandardCharsets.UTF_8);
        Instant now = Instant.parse("2026-12-07T10:00:00Z");

        String signature = receiver.sign(original);
        String timestamp = String.valueOf(now.toEpochMilli());

        // The attacker changes one byte of the delivered body and replays the original
        // signature. The signature no longer matches the bytes.
        byte[] tampered = "{\"eventType\":\"case.decided\",\"verdict\":\"ACCEPTED\"}"
                .getBytes(StandardCharsets.UTF_8);

        assertThat(receiver.accepts(tampered, signature, timestamp, now)).isFalse();
    }

    @Test
    @DisplayName("a signature made with a different secret is rejected")
    void rejectsASignatureFromAnotherSecret() {
        byte[] body = BODY.getBytes(StandardCharsets.UTF_8);
        Instant now = Instant.parse("2026-12-07T10:00:00Z");

        String foreignSignature = new SampleWebhookReceiver("a_completely_different_secret")
                .sign(body);
        String timestamp = String.valueOf(now.toEpochMilli());

        assertThat(receiver.accepts(body, foreignSignature, timestamp, now)).isFalse();
    }

    @Test
    @DisplayName("a delivery from six minutes ago is rejected — the window is five")
    void rejectsAStaleDelivery() {
        byte[] body = BODY.getBytes(StandardCharsets.UTF_8);
        Instant now = Instant.parse("2026-12-07T10:00:00Z");

        String signature = receiver.sign(body);
        String staleTimestamp = String.valueOf(now.minusSeconds(6 * 60).toEpochMilli());

        assertThat(receiver.accepts(body, signature, staleTimestamp, now)).isFalse();
    }

    @Test
    @DisplayName("a delivery from four minutes ago is accepted — the window is five")
    void acceptsADeliveryInsideTheWindow() {
        byte[] body = BODY.getBytes(StandardCharsets.UTF_8);
        Instant now = Instant.parse("2026-12-07T10:00:00Z");

        String signature = receiver.sign(body);
        String recentTimestamp = String.valueOf(now.minusSeconds(4 * 60).toEpochMilli());

        assertThat(receiver.accepts(body, signature, recentTimestamp, now)).isTrue();
    }

    @Test
    @DisplayName("a missing signature header is rejected rather than throwing")
    void rejectsAMissingSignature() {
        byte[] body = BODY.getBytes(StandardCharsets.UTF_8);
        Instant now = Instant.parse("2026-12-07T10:00:00Z");

        assertThat(receiver.accepts(body, null, String.valueOf(now.toEpochMilli()), now)).isFalse();
    }

    @Test
    @DisplayName("a malformed signature header is rejected rather than throwing")
    void rejectsAMalformedSignature() {
        byte[] body = BODY.getBytes(StandardCharsets.UTF_8);
        Instant now = Instant.parse("2026-12-07T10:00:00Z");

        assertThat(receiver.accepts(body, "not-hex-at-all", String.valueOf(now.toEpochMilli()), now))
                .isFalse();
    }
}
