package com.ekyc.worker.webhook;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * A tiny in-repo receiver that verifies the webhook's HMAC signature.
 *
 * <p><strong>WHY THIS EXISTS.</strong> MASTER.md task 9.7 says: *"ALSO BUILD: a tiny in-repo
 * sample receiver (e.g. {@code ekyc-worker/src/test/.../SampleReceiver} or a standalone script)
 * that verifies the HMAC signature. It is the fixture scenario #13 needs — without it there is
 * nothing to test against."* Scenario #13's done-when is *"a bad signature is rejected"*, and
 * a signature can only be rejected by something that verifies it. **A signer with no verifier
 * is half a mechanism**: you can assert that a signature was produced, but you cannot assert
 * that it was <em>correct</em>, and a signature that is wrong in a way nobody checks is a
 * signature that protects nothing.
 *
 * <p><strong>WHY IT LIVES IN THE TEST SOURCES.</strong> It is a fixture — the stand-in for the
 * bank's receiving endpoint. It is not production code: the platform never runs a receiver.
 * Putting it in {@code src/test} means it cannot accidentally be deployed, and it means the
 * module under test has to treat it as an external system, over HTTP, with a secret it does
 * not own.
 *
 * <p><strong>WHY THE SIGNATURE IS COMPUTED OVER THE RAW BODY AND NOT OVER A RE-SERIALISED
 * OBJECT.</strong> The receiver computes the HMAC over the bytes it actually received. If it
 * parsed the JSON and re-serialised it before verifying, a receiver and a signer that
 * disagreed on key order or whitespace would reject each other's valid payloads — and the
 * failure would look like a security bug rather than a formatting difference. **Verify the
 * bytes you received; that is what the signature is over.**
 *
 * <p><strong>WHY THE COMPARISON IS CONSTANT-TIME.</strong> The signature is a secret-derived
 * value, and a byte-by-byte comparison that returns early leaks, through timing, how many
 * leading bytes were correct. {@link MessageDigest#isEqual} compares in time independent of
 * where the first difference is.
 *
 * <p><strong>WHY THE TIMESTAMP IS CHECKED HERE AND NOT ONLY IN THE SIGNED PAYLOAD.</strong> A
 * signature alone does not stop a replay: an attacker who captures one valid delivery can
 * send it again, and it will verify. The timestamp travels in its own header, and the receiver
 * rejects a delivery whose timestamp is outside the tolerance window. **A signature proves the
 * message is authentic; the timestamp proves it is <em>now</em>.** The signed payload carries
 * the timestamp too, so the two cannot disagree — but the header is what the receiver reads
 * without parsing, which is why both exist.
 */
public final class SampleWebhookReceiver {

    /**
     * The header carrying the hex-encoded HMAC signature.
     */
    public static final String SIGNATURE_HEADER = "X-Ekyc-Signature";

    /**
     * The header carrying the delivery's timestamp, in epoch milliseconds.
     */
    public static final String TIMESTAMP_HEADER = "X-Ekyc-Timestamp";

    /**
     * The default replay tolerance: five minutes.
     *
     * <p>Long enough that a real delivery is never rejected for being slow, short enough that
     * a captured delivery cannot be replayed for hours.
     */
    public static final long DEFAULT_TOLERANCE_MILLIS = 5 * 60 * 1000L;

    /**
     * The secret this receiver verifies against.
     */
    private final byte[] secret;

    /**
     * How far from now a delivery's timestamp may be.
     */
    private final long toleranceMillis;

    /**
     * Creates a receiver.
     *
     * @param secret the shared secret, as the bytes the HMAC is computed over
     */
    public SampleWebhookReceiver(String secret) {
        this(secret, DEFAULT_TOLERANCE_MILLIS);
    }

    /**
     * Creates a receiver with an explicit tolerance.
     *
     * @param secret         the shared secret
     * @param toleranceMillis how far from now a delivery's timestamp may be
     */
    public SampleWebhookReceiver(String secret, long toleranceMillis) {
        this.secret = secret.getBytes(StandardCharsets.UTF_8);
        this.toleranceMillis = toleranceMillis;
    }

    /**
     * Whether this receiver would accept a delivery.
     *
     * <p>The three checks, in the order a real receiver would make them:
     *
     * <ol>
     *   <li>the timestamp is inside the tolerance window — a replay is rejected before any
     *       signature work is done, because a stale delivery is not worth the CPU;
     *   <li> the signature matches the one computed over the raw body — the delivery is
     *       authentic;
     *   <li> (implicitly) the body was received intact — the body is the input to the HMAC,
     *       so a tampered body cannot produce the same signature.
     * </ol>
     *
     * @param rawBody         the bytes exactly as received
     * @param signatureHeader the value of the signature header
     * @param timestampHeader the value of the timestamp header, in epoch milliseconds
     * @param now             the current time
     * @return {@code true} if the delivery is accepted
     */
    public boolean accepts(byte[] rawBody, String signatureHeader, String timestampHeader, Instant now) {
        if (!isTimestampFresh(timestampHeader, now)) {
            return false;
        }
        if (signatureHeader == null || signatureHeader.isBlank()) {
            return false;
        }
        return MessageDigest.isEqual(
                computeSignature(rawBody),
                hexToBytes(signatureHeader.trim()));
    }

    /**
     * Whether the delivery's timestamp is inside the tolerance window.
     *
     * @param timestampHeader the timestamp header value, in epoch milliseconds
     * @param now             the current time
     * @return {@code true} if the timestamp is fresh
     */
    public boolean isTimestampFresh(String timestampHeader, Instant now) {
        if (timestampHeader == null || timestampHeader.isBlank()) {
            return false;
        }
        long millis;
        try {
            millis = Long.parseLong(timestampHeader.trim());
        } catch (NumberFormatException e) {
            return false;
        }
        long drift = Math.abs(now.toEpochMilli() - millis);
        return drift <= toleranceMillis;
    }

    /**
     * Computes the signature this receiver expects for a body.
     *
     * <p>Exposed so the sender-side test can build a valid delivery, and so the receiver's
     * own test can prove that a body it accepts is one it signed — the two must not be
     * computed by different code paths, or the test would pass for the wrong reason.
     *
     * @param rawBody the bytes as received
     * @return the hex-encoded HMAC-SHA256 signature
     */
    public String sign(byte[] rawBody) {
        return HexFormat.of().formatHex(computeSignature(rawBody));
    }

    private byte[] computeSignature(byte[] rawBody) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            return mac.doFinal(rawBody);
        } catch (NoSuchAlgorithmException | java.security.InvalidKeyException e) {
            throw new IllegalStateException("HMAC-SHA256 is required by the platform", e);
        }
    }

    private static byte[] hexToBytes(String hex) {
        try {
            return HexFormat.of().parseHex(hex);
        } catch (IllegalArgumentException e) {
            // A malformed signature is simply not a valid signature. Returning the empty
            // array keeps the comparison below safe: isEqual(empty, anything) is false
            // unless anything is also empty, and an empty signature was already rejected.
            return new byte[0];
        }
    }
}
