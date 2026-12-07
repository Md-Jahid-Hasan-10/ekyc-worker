package com.ekyc.worker.face;

import java.util.UUID;

/**
 * What is being compared for a face match.
 *
 * <p><strong>WHY THE REQUEST CARRIES TWO IMAGES AND NOT A DOCUMENT ID.</strong> Because a
 * provider is a THIRD PARTY, and a provider that could fetch the document image itself
 * would need rights over the platform's document storage — the `face` schema's role holds
 * no grant on `document`, and should not hold one. The comparison is handed what it needs
 * to do its job: the captured selfie, and the image of the face on the document.
 *
 * <p><strong>WHY BOTH HASHES ARE CARRIED.</strong> Because what is auditable is WHICH
 * two images were compared. A similarity score with no reference to the images it came
 * from cannot be reconstructed later, and a biometric comparison that cannot be
 * reconstructed is not evidence.
 *
 * <p><strong>WHY THE SESSION AND CASE IDS ARE CARRIED EVEN THOUGH THE PROVIDER IGNORES
 * THEM.</strong> Because the PROVIDER ignores them and the SERVICE does not. The provider
 * is given no tenant context at all — it does not know which bank this customer belongs
 * to, which is the point of handing it bytes rather than an identifier it could look up.
 *
 * @param clientId         the tenant the capture belongs to
 * @param sessionId        the KYC session the capture belongs to
 * @param applicationId    the case the capture belongs to; may be {@code null}
 * @param selfieBytes      the captured selfie's bytes
 * @param selfieSha256     the SHA-256 of the selfie bytes
 * @param documentBytes    the document image's bytes, as stored
 * @param documentSha256   the SHA-256 of the document bytes
 */
public record FaceMatchRequest(UUID clientId,
                                UUID sessionId,
                                UUID applicationId,
                                byte[] selfieBytes,
                                String selfieSha256,
                                byte[] documentBytes,
                                String documentSha256) {

    /**
     * Creates a request, with defensive copies of both byte arrays.
     *
     * @param clientId       the tenant
     * @param sessionId      the session
     * @param applicationId  the case, or {@code null}
     * @param selfieBytes    the selfie bytes
     * @param selfieSha256   the SHA-256 of the selfie bytes
     * @param documentBytes  the document bytes
     * @param documentSha256 the SHA-256 of the document bytes
     */
    public FaceMatchRequest {
        selfieBytes = selfieBytes == null ? null : selfieBytes.clone();
        documentBytes = documentBytes == null ? null : documentBytes.clone();
    }

    /**
     * The captured selfie's bytes.
     *
     * @return a copy of the bytes
     */
    @Override
    public byte[] selfieBytes() {
        return selfieBytes == null ? null : selfieBytes.clone();
    }

    /**
     * The document image's bytes.
     *
     * @return a copy of the bytes
     */
    @Override
    public byte[] documentBytes() {
        return documentBytes == null ? null : documentBytes.clone();
    }
}
