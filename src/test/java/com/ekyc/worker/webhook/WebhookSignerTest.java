package com.ekyc.worker.webhook;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Proves the module's signer, against the verifier the bank would use.
 *
 * <p><strong>WHY THE SIGNER IS TESTED AND NOT ONLY THE RECEIVER.</strong> The sample
 * receiver has its own suite, and that suite proves the FIXTURE works. It does not prove the
 * module signs anything the receiver would accept — and a module whose signature the bank
 * cannot verify is a module that delivers nothing, with the platform's logs showing a
 * successful send.
 *
 * <p><strong>THE BRIDGE BETWEEN THEM IS THE SAMPLE RECEIVER.</strong> Every test here signs
 * with {@link WebhookSigner} and verifies with {@link SampleWebhookReceiver}. If the two
 * disagreed on the algorithm, the encoding, the header names or the body, every one of these
 * tests would fail — which is the point. A test that used the signer's own
 * {@code verify(...)} on both sides would pass even if both were wrong in the same way.
 *
 * <p><strong>THE THREE THINGS THAT BREAK IT, AND WHAT EACH BREAK LOOKS LIKE.</strong>
 *
 * <ol>
 *   <li><strong>Signing a re-serialisation instead of the raw body.</strong> The body is
 *       serialised twice — once to sign and once to send — and the two differ in key order
 *       or whitespace. The signature is over bytes the bank never received, and every
 *       delivery is rejected as forged.</li>
 *   <li><strong>Not checking the timestamp.</strong> A captured delivery replays for ever:
 *       the signature is authentic, and it is hours old.</li>
 *   <li><strong>Comparing signatures by string equality.</strong> A byte-by-byte comparison
 *       that returns early leaks, through timing, how many leading bytes were correct.</li>
 * </ol>
 */
class WebhookSignerTest {

    private static final String SECRET = "whsec_the_shared_secret";

    private static final Instant NOW = Instant.parse("2026-12-07T10:00:00Z");

    private static final byte[] BODY =
            "{\"eventType\":\"case.decided\",\"status\":\"REJECTED\"}"
                    .getBytes(StandardCharsets.UTF_8);

    private final WebhookSigner signer = new WebhookSigner(SECRET);

    private final SampleWebhookReceiver receiver = new SampleWebhookReceiver(SECRET);

    @Test
    @DisplayName("the bank's receiver accepts what the module signs")
    void theReceiverAcceptsWhatTheModuleSigns() {
        WebhookSigner.Signature signature = signer.sign(BODY, NOW);

        assertThat(receiver.accepts(BODY, signature.signature(), signature.timestamp(), NOW))
                .isTrue();
    }

    @Test
    @DisplayName("the module's own verifier accepts what it signs")
    void theModuleAcceptsWhatItSigns() {
        WebhookSigner.Signature signature = signer.sign(BODY, NOW);

        assertThat(signer.verify(BODY, signature.signature(), signature.timestamp(), NOW)).isTrue();
    }

    @Test
    @DisplayName("a tampered body is rejected — the signature is over the bytes, not a field")
    void aTamperedBodyIsRejected() {
        WebhookSigner.Signature signature = signer.sign(BODY, NOW);

        byte[] tampered =
                "{\"eventType\":\"case.decided\",\"status\":\"ACCEPTED\"}"
                        .getBytes(StandardCharsets.UTF_8);

        assertThat(receiver.accepts(tampered, signature.signature(), signature.timestamp(), NOW))
                .as("the verdict changed in transit and the bank's receiver must refuse it")
                .isFalse();
        assertThat(signer.verify(tampered, signature.signature(), signature.timestamp(), NOW))
                .isFalse();
    }

    @Test
    @DisplayName("one changed byte is enough to break the signature")
    void oneChangedByteIsEnough() {
        WebhookSigner.Signature signature = signer.sign(BODY, NOW);

        byte[] tampered = BODY.clone();
        tampered[tampered.length - 2] = 'X';

        assertThat(receiver.accepts(tampered, signature.signature(), signature.timestamp(), NOW))
                .isFalse();
    }

    @Test
    @DisplayName("a signature made with another secret is rejected")
    void aForeignSignatureIsRejected() {
        String foreign = new WebhookSigner("a_completely_different_secret").sign(BODY, NOW).signature();

        assertThat(receiver.accepts(BODY, foreign, String.valueOf(NOW.toEpochMilli()), NOW))
                .isFalse();
    }

    @Test
    @DisplayName("a delivery from six minutes ago is rejected — the window is five")
    void aStaleDeliveryIsRejected() {
        WebhookSigner.Signature signature = signer.sign(BODY, NOW.minusSeconds(6 * 60));

        assertThat(receiver.accepts(BODY, signature.signature(), signature.timestamp(), NOW))
                .as("a captured delivery must not replay for hours")
                .isFalse();
    }

    @Test
    @DisplayName("a delivery from four minutes ago is accepted — the window is five")
    void aDeliveryInsideTheWindowIsAccepted() {
        WebhookSigner.Signature signature = signer.sign(BODY, NOW.minusSeconds(4 * 60));

        assertThat(receiver.accepts(BODY, signature.signature(), signature.timestamp(), NOW))
                .isTrue();
    }

    @Test
    @DisplayName("the timestamp in the header is the one the signature was made with")
    void theTimestampTravelsWithTheSignature() {
        WebhookSigner.Signature signature = signer.sign(BODY, NOW);

        assertThat(signature.timestamp()).isEqualTo(String.valueOf(NOW.toEpochMilli()));
    }

    @Test
    @DisplayName("the tolerance is five minutes")
    void theToleranceIsFiveMinutes() {
        assertThat(signer.toleranceMillis()).isEqualTo(5 * 60 * 1000L);
        assertThat(WebhookSigner.DEFAULT_TOLERANCE_MILLIS).isEqualTo(5 * 60 * 1000L);
    }

    @Test
    @DisplayName("the module's OWN verifier rejects a delivery from six minutes ago")
    void theModuleRejectsAStaleDelivery() {
        // The signer carries its own verifier, and that verifier carries its own
        // tolerance check. The two tests above only exercise the RECEIVER's tolerance —
        // which would leave the signer's copy of the check untested, and an untested
        // tolerance check is one that may be missing.
        WebhookSigner.Signature signature = signer.sign(BODY, NOW.minusSeconds(6 * 60));

        assertThat(signer.verify(BODY, signature.signature(), signature.timestamp(), NOW))
                .as("the module's own verifier must refuse a captured delivery — a signature "
                        + "proves the message is authentic, and only the timestamp proves it "
                        + "is now")
                .isFalse();
        assertThat(signer.isTimestampFresh(signature.timestamp(), NOW))
                .as("and the timestamp itself must be judged stale")
                .isFalse();
    }

    @Test
    @DisplayName("the module's OWN verifier accepts a delivery from four minutes ago")
    void theModuleAcceptsADeliveryInsideTheWindow() {
        WebhookSigner.Signature signature = signer.sign(BODY, NOW.minusSeconds(4 * 60));

        assertThat(signer.verify(BODY, signature.signature(), signature.timestamp(), NOW))
                .as("a real delivery is never rejected for being slow")
                .isTrue();
        assertThat(signer.isTimestampFresh(signature.timestamp(), NOW)).isTrue();
    }

    @Test
    @DisplayName("the module's OWN verifier rejects a delivery from the FUTURE")
    void theModuleRejectsAFutureDelivery() {
        // The tolerance is a WINDOW, not a one-sided check: a timestamp six minutes in the
        // future is as impossible as one six minutes in the past, and a check that only
        // looked backwards would accept it.
        WebhookSigner.Signature signature = signer.sign(BODY, NOW.plusSeconds(6 * 60));

        assertThat(signer.verify(BODY, signature.signature(), signature.timestamp(), NOW))
                .as("a timestamp in the future is outside the window too")
                .isFalse();
    }

    @Test
    @DisplayName("the signature is hex-encoded HMAC-SHA256 — the bank is told to implement that")
    void theSignatureIsHexEncodedHmacSha256() throws Exception {
        WebhookSigner.Signature signature = signer.sign(BODY, NOW);

        javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
        mac.init(new javax.crypto.spec.SecretKeySpec(
                SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String expected = java.util.HexFormat.of().formatHex(mac.doFinal(BODY));

        assertThat(signature.signature()).isEqualTo(expected);
        assertThat(signature.signature()).hasSize(64);
    }

    @Test
    @DisplayName("the header names are the contract with the bank")
    void theHeaderNamesAreTheContract() {
        assertThat(WebhookSigner.SIGNATURE_HEADER).isEqualTo("X-Ekyc-Signature");
        assertThat(WebhookSigner.TIMESTAMP_HEADER).isEqualTo("X-Ekyc-Timestamp");

        // The sample receiver reads the SAME names. A bank reading a different header finds
        // no signature and rejects every delivery.
        assertThat(SampleWebhookReceiver.SIGNATURE_HEADER)
                .isEqualTo(WebhookSigner.SIGNATURE_HEADER);
        assertThat(SampleWebhookReceiver.TIMESTAMP_HEADER)
                .isEqualTo(WebhookSigner.TIMESTAMP_HEADER);
    }

    @Test
    @DisplayName("a malformed signature header is rejected rather than throwing")
    void aMalformedSignatureIsRejected() {
        assertThat(signer.verify(BODY, "not-hex-at-all", String.valueOf(NOW.toEpochMilli()), NOW))
                .isFalse();
        assertThat(signer.verify(BODY, null, String.valueOf(NOW.toEpochMilli()), NOW)).isFalse();
        assertThat(signer.verify(BODY, "  ", String.valueOf(NOW.toEpochMilli()), NOW)).isFalse();
    }

    @Test
    @DisplayName("a malformed timestamp header is rejected rather than throwing")
    void aMalformedTimestampIsRejected() {
        WebhookSigner.Signature signature = signer.sign(BODY, NOW);

        assertThat(signer.verify(BODY, signature.signature(), "not-a-number", NOW)).isFalse();
        assertThat(signer.verify(BODY, signature.signature(), null, NOW)).isFalse();
    }

    @Test
    @DisplayName("the same body signed twice at the same moment gives the same signature")
    void theSignatureIsDeterministic() {
        assertThat(signer.sign(BODY, NOW).signature())
                .isEqualTo(signer.sign(BODY, NOW).signature());
    }
}
