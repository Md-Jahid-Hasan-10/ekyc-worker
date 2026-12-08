package com.ekyc.worker.webhook;

import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Signs a webhook delivery with HMAC-SHA256, over the raw body bytes.
 *
 * <p><strong>WHY THE SIGNATURE IS OVER THE RAW BODY AND NOT OVER A RE-SERIALISED
 * OBJECT.</strong> The receiver computes the HMAC over the bytes it actually received. If the
 * signer serialised a map to JSON and the receiver parsed it back and re-serialised it, a
 * signer and a receiver that disagreed on key order or whitespace would reject each other's
 * valid payloads — and the failure would look like a security bug rather than a formatting
 * difference. <strong>Sign the bytes you send; verify the bytes you receive.</strong> The
 * payload is therefore serialised ONCE, and the very same byte array is both signed and sent.
 *
 * <p><strong>WHY THE TIMESTAMP IS IN THE SIGNED PAYLOAD AND IN A HEADER.</strong> A signature
 * alone does not stop a replay: an attacker who captures one valid delivery can send it again,
 * and it will verify. The timestamp travels in its own header, and the receiver rejects a
 * delivery whose timestamp is outside the tolerance window. <strong>A signature proves the
 * message is authentic; the timestamp proves it is <em>now</em>.</strong> The signed payload
 * carries the timestamp too, so the two cannot disagree — and the header is what the receiver
 * reads without parsing, which is why both exist.
 *
 * <p><strong>WHY THE COMPARISON IS CONSTANT-TIME.</strong> The signature is a secret-derived
 * value, and a byte-by-byte comparison that returns early leaks, through timing, how many
 * leading bytes were correct. {@link MessageDigest#isEqual} compares in time independent of
 * where the first difference is.
 *
 * <p><strong>WHY THERE ARE TWO WAYS TO SIGN, AND WHICH ONE IS CORRECT.</strong> The
 * bank verifies a delivery with the secret it was handed when it created the endpoint, so
 * the CORRECT signature is the one computed over THAT endpoint's secret — which is what
 * {@link #signWith(byte[], String, Instant)} does, and it is what the dispatcher uses.
 *
 * <p>The single-secret {@link #sign(byte[], Instant)} is the FALLBACK, and it exists only so
 * that a deployment with no endpoint configuration reachable still produces a
 * well-formed delivery rather than an exception. It is the shape the module had before
 * F-5, and it was wrong: signing every tenant's delivery with one platform-wide secret
 * means every bank that verifies with its own per-endpoint secret rejects every delivery,
 * while the platform's own log says "delivered".
 *
 * <p><strong>AND WHY THE FALLBACK IS NOT THE DEFAULT ANYWAY.</strong> A signer that quietly
 * falls back to a shared secret would hide the very gap the fallback exists for. So the
 * fallback is a NAMED method, the dispatcher calls the per-endpoint one, and a missing
 * endpoint secret is an error the caller must handle — never a silent downgrade.
 */
public final class WebhookSigner {

    /**
     * The header carrying the hex-encoded HMAC signature.
     *
     * <p>The same name the in-repo sample receiver reads. The header name is part of the
     * contract with the bank — a bank that looks for a different header finds no signature
     * and rejects every delivery.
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
     * The HMAC algorithm. HMAC-SHA256 is what the bank is told to implement.
     */
    private static final String ALGORITHM = "HmacSHA256";

    /**
     * The secret this signer signs with.
     */
    private final byte[] secret;

    /**
     * How far from now a delivery's timestamp may be.
     */
    private final long toleranceMillis;

    /**
     * Creates a signer with the default tolerance.
     *
     * @param secret the shared secret, as the bytes the HMAC is computed over
     */
    public WebhookSigner(String secret) {
        this(secret, DEFAULT_TOLERANCE_MILLIS);
    }

    /**
     * Creates a signer with an explicit tolerance.
     *
     * @param secret          the shared secret
     * @param toleranceMillis how far from now a delivery's timestamp may be
     */
    public WebhookSigner(String secret, long toleranceMillis) {
        this.secret = secret.getBytes(StandardCharsets.UTF_8);
        this.toleranceMillis = toleranceMillis;
    }

    /**
     * The replay tolerance this signer allows.
     *
     * @return the tolerance in milliseconds
     */
    public long toleranceMillis() {
        return toleranceMillis;
    }

    /**
     * Signs a body with an ENDPOINT'S OWN SECRET, at a given moment.
     *
     * <p><strong>THIS IS THE SIGNATURE THE BANK CAN VERIFY.</strong> The bank was handed
     * this endpoint's secret when it created the endpoint, and it verifies with exactly
     * that. So the secret used here must be the one that belongs to the endpoint being
     * called — not a platform-wide one, and not a shared one.
     *
     * <p>The secret is taken as a parameter rather than read from a field precisely so
     * that the call site has to say WHICH endpoint it is signing for. A signer that
     * carried the secret in a field could only ever sign as one identity, and the compiler
     * would not have noticed.
     *
     * @param rawBody the exact bytes that will be sent
     * @param secret  the endpoint's signing secret
     * @param now     the moment the delivery is made
     * @return the signature and the timestamp header value
     * @throws IllegalArgumentException if the secret is null or blank — signing with an
     *         empty secret would produce a delivery the bank rejects with a signature
     *         error, and the failure would look like a bank-side bug
     */
    public Signature signWith(byte[] rawBody, String secret, Instant now) {
        if (secret == null || secret.isBlank()) {
            throw new IllegalArgumentException(
                    "the endpoint's signing secret is missing. The platform signs with the "
                            + "secret the bank holds, so a delivery signed without one is "
                            + "rejected by every bank that verifies — and the rejection "
                            + "looks like a bank-side bug rather than this one.");
        }
        String timestamp = String.valueOf(now.toEpochMilli());
        return new Signature(hex(computeSignature(rawBody, secret)), timestamp);
    }

    /**
     * Signs a body, at a given moment, with this signer's platform-wide secret.
     *
     * <p><strong>THIS IS THE FALLBACK, AND IT IS NOT WHAT THE BANK CAN VERIFY.</strong> See
     * the class javadoc. The dispatcher does not call it.
     *
     * <p>The returned signature is over the raw bytes, and the returned timestamp is the one
     * that must travel in {@link #TIMESTAMP_HEADER}. They are produced together so that a
     * caller cannot sign one body with one timestamp and send another.
     *
     * @param rawBody the exact bytes that will be sent
     * @param now     the moment the delivery is made
     * @return the signature and the timestamp header value
     */
    public Signature sign(byte[] rawBody, Instant now) {
        String timestamp = String.valueOf(now.toEpochMilli());
        return new Signature(hex(computeSignature(rawBody)), timestamp);
    }

    /**
     * Verifies a delivery the way the bank's receiver would.
     *
     * <p><strong>THIS EXISTS SO THAT THE SENDER'S OWN LOGIC IS PROVED AGAINST A REAL
     * VERIFIER.</strong> A signer with no verifier is half a mechanism: you can assert that a
     * signature was produced, but not that it was <em>correct</em> — and a signature that is
     * wrong in a way nobody checks protects nothing. The method is deliberately written the
     * way the receiver is written — timestamp first, then a constant-time comparison over the
     * bytes as received — so that a test using it exercises the same checks the bank will.
     *
     * @param rawBody         the bytes exactly as received
     * @param signatureHeader the value of the signature header
     * @param timestampHeader the value of the timestamp header, in epoch milliseconds
     * @param now             the current time
     * @return {@code true} if the delivery is accepted
     */
    public boolean verify(byte[] rawBody, String signatureHeader, String timestampHeader, Instant now) {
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

    private byte[] computeSignature(byte[] rawBody) {
        return computeSignature(rawBody, new String(secret, StandardCharsets.UTF_8));
    }

    /**
     * Computes the HMAC over the body with a given secret.
     *
     * <p><strong>THE SECRET IS A PARAMETER, NOT A FIELD.</strong> The field on this signer
     * is the platform-wide FALLBACK secret, and routing both paths through one method
     * would make it possible to sign with the wrong one without noticing.
     *
     * @param rawBody the bytes
     * @param secret  the secret to compute over
     * @return the raw HMAC bytes
     */
    private byte[] computeSignature(byte[] rawBody, String secret) {
        try {
            Mac mac = Mac.getInstance(ALGORITHM);
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), ALGORITHM));
            return mac.doFinal(rawBody);
        } catch (NoSuchAlgorithmException | InvalidKeyException e) {
            throw new IllegalStateException(
                    "HMAC-SHA256 is required by the platform and could not be initialised", e);
        }
    }

    private static String hex(byte[] bytes) {
        return HexFormat.of().formatHex(bytes);
    }

    private static byte[] hexToBytes(String hex) {
        try {
            return HexFormat.of().parseHex(hex);
        } catch (IllegalArgumentException e) {
            // A malformed signature is simply not a valid signature. Returning the empty
            // array keeps the comparison safe: isEqual(empty, anything) is false unless
            // anything is also empty, and an empty signature was already rejected.
            return new byte[0];
        }
    }

    /**
     * A signature and the timestamp that goes with it.
     *
     * <p>They are produced together because they must agree: the bank verifies the timestamp
     * against its own clock, and the receiver reads the timestamp from the header. A caller
     * that signed with one timestamp and sent another would produce a delivery the bank
     * rejects, with nothing in the platform's logs to explain why.
     *
     * @param signature the hex-encoded HMAC signature
     * @param timestamp the epoch-millisecond timestamp, as a string for the header
     */
    public record Signature(String signature, String timestamp) {
    }
}
