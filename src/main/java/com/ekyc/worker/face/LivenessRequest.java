package com.ekyc.worker.face;

import java.util.List;
import java.util.UUID;

/**
 * What is being assessed for liveness.
 *
 * <p><strong>WHY THE REQUEST CARRIES THE CLIENT'S OWN MEASUREMENTS AS EVIDENCE, NOT AS
 * A VERDICT.</strong> The browser measures the challenges — it compares consecutive
 * frames and reports whether the frame changed by the amount a blink or a head-turn
 * requires. That measurement is EVIDENCE, and the provider decides what it means.
 *
 * <p>The frontend says this itself, in {@code LivenessStep.tsx}: "The client collects the
 * challenge results … and posts them. The DECISION about whether the customer is live is
 * the server's. A liveness check is a fraud control, and a fraud control that the client
 * decides is a fraud control the attacker decides." So {@link ChallengeMeasurement} has no
 * field that says whether the challenge passed — only what was measured. A provider
 * decides.
 *
 * <p><strong>WHY THE MEASUREMENTS ARE A LIST AND NOT A SINGLE VALUE.</strong> Because a
 * liveness challenge is a SEQUENCE — typically a blink followed by a head turn — and a
 * provider that sees only the last measurement cannot tell a completed sequence from a
 * skipped one. The order is the provider's, and the order is part of what it assesses.
 *
 * <p><strong>WHY THE IMAGE BYTES ARE IN THE REQUEST AND NOT FETCHED BY THE PROVIDER.</strong>
 * Because a provider is a THIRD PARTY, and a provider that fetched its own bytes would
 * need credentials and rights over the platform's storage. The provider is handed what
 * it needs to do its job, and nothing else. The provider never learns where the bytes
 * came from, never learns the tenant, and never holds a storage credential.
 *
 * <p><strong>AND WHY THE SERVICE RECORDS THE HASH AND NOT THE BYTES.</strong> Because
 * what is auditable is WHICH image was checked, and a hash says that without keeping a
 * second copy of a customer's biometric data in a table that a reader might query.
 *
 * @param clientId    the tenant the capture belongs to
 * @param sessionId   the KYC session the capture belongs to
 * @param applicationId the case the capture belongs to; may be {@code null}
 * @param imageBytes  the captured frame's bytes, as captured
 * @param imageSha256 the SHA-256 of those bytes, recorded for the audit trail
 * @param measurements what the client MEASURED, in the order it measured it
 */
public record LivenessRequest(UUID clientId,
                               UUID sessionId,
                               UUID applicationId,
                               byte[] imageBytes,
                               String imageSha256,
                               List<ChallengeMeasurement> measurements) {

    /**
     * Creates a request, with a defensive copy of the measurements and of the bytes.
     *
     * @param clientId      the tenant
     * @param sessionId     the session
     * @param applicationId the case, or {@code null}
     * @param imageBytes    the captured bytes
     * @param imageSha256   the SHA-256 of the bytes
     * @param measurements  what the client measured
     */
    public LivenessRequest {
        imageBytes = imageBytes == null ? null : imageBytes.clone();
        measurements = measurements == null ? List.of() : List.copyOf(measurements);
    }

    /**
     * The captured bytes.
     *
     * <p>A copy, so that a caller mutating the array afterwards cannot change the bytes
     * the provider will see — a capture that changed after it was measured would be a
     * capture nobody checked.
     *
     * @return the bytes
     */
    @Override
    public byte[] imageBytes() {
        return imageBytes == null ? null : imageBytes.clone();
    }
}
