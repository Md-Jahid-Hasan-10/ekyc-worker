package com.ekyc.worker.face;

import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.services.rekognition.model.CompareFacesMatch;
import software.amazon.awssdk.services.rekognition.model.CompareFacesRequest;
import software.amazon.awssdk.services.rekognition.model.CompareFacesResponse;
import software.amazon.awssdk.services.rekognition.model.Image;
import software.amazon.awssdk.services.rekognition.model.QualityFilter;

/**
 * The AWS Rekognition face-match provider.
 *
 * <p><strong>WHY IT USES {@code CompareFaces} AND NOT TWO {@code DetectFaces} CALLS
 * PLUS A LOCAL COMPARISON.</strong> Because the comparison must happen where the
 * biometric templates are. DetectFaces returns a face DETAIL, not a comparable
 * template, so a local comparison is not possible with this API. CompareFaces is
 * the operation that answers the question the product asks.
 *
 * <p><strong>WHY THE THRESHOLD IS SENT TO AWS AND ALSO RECORDED LOCALLY.</strong>
 * Because AWS returns only the matches that clear the threshold it was given, so
 * the score of the BEST match is the score of the best match that passed. If the
 * threshold were left to AWS's default, the recorded threshold would be a guess.
 * The worker sends its own configured threshold and records it with the score, so
 * a result can be re-read later against the threshold that actually applied.
 *
 * <p><strong>WHY "NO MATCHES" IS A VERDICT AND NOT A FAILURE.</strong> Because
 * "these two faces are not the same person" is an ANSWER — it is the answer the
 * customer must be told, in the words MASTER.md's copy rule allows. A provider
 * that threw for it would make a failed check indistinguishable from a broken
 * provider, and the two need opposite handling: one is recorded against the
 * customer, the other is retried without telling the customer anything.
 *
 * <p><strong>WHY THE QUALITY FILTER IS SET.</strong> Because the alternative is
 * paying to compare a blurred image of a face against a clear one, and then
 * recording a low similarity that means "this photo is bad" rather than "this is
 * a different person". The quality filter is what lets the provider say "the
 * images are too poor to compare", which is a re-capture, rather than "they do
 * not match".
 */
public class RekognitionFaceMatchProvider implements FaceMatchProvider {

    /**
     * The provider's name, as recorded on every result.
     */
    public static final String NAME = RekognitionSdk.PROVIDER_NAME;

    /**
     * The shared client.
     */
    private final RekognitionSdk client;

    /**
     * Creates the provider.
     *
     * @param client the shared Rekognition client
     */
    public RekognitionFaceMatchProvider(RekognitionSdk client) {
        this.client = client;
    }

    @Override
    public String providerName() {
        return NAME;
    }

    /**
     * The shared client this provider was given.
     *
     * <p>Exposed so that the sharing can be PROVED rather than asserted — the test
     * checks that the liveness provider and the face-match provider hold the SAME
     * instance, which is what "one SDK, two capabilities" means.
     *
     * @return the shared client
     */
    public RekognitionSdk rekognitionSdk() {
        return client;
    }

    @Override
    public String modelVersion() {
        return RekognitionSdk.MODEL_VERSION;
    }

    @Override
    public boolean productionReady() {
        return true;
    }

    @Override
    public FaceMatchResult compare(FaceMatchRequest request) {
        if (request.selfieBytes() == null || request.selfieBytes().length == 0
                || request.documentBytes() == null || request.documentBytes().length == 0) {
            // THE REQUEST IS MISSING AN IMAGE.
            //
            // This is not a provider failure and not a verdict: the caller handed
            // over a request that cannot be compared. Throwing a REJECTED_INPUT
            // failure says "this is a request that cannot be made", which is a fact
            // about the platform's own plumbing rather than about the customer.
            throw new FaceProviderException(
                    FaceProviderException.FailureKind.REJECTED_INPUT,
                    "the face-match request needs both the selfie bytes and the "
                            + "document bytes; the selfie was "
                            + (request.selfieBytes() == null
                                    ? "absent" : request.selfieBytes().length + " bytes")
                            + " and the document was "
                            + (request.documentBytes() == null
                                    ? "absent" : request.documentBytes().length + " bytes"),
                    null);
        }

        double threshold = client.matchThreshold();

        CompareFacesRequest awsRequest = CompareFacesRequest.builder()
                .sourceImage(Image.builder()
                        .bytes(SdkBytes.fromByteArray(request.selfieBytes()))
                        .build())
                .targetImage(Image.builder()
                        .bytes(SdkBytes.fromByteArray(request.documentBytes()))
                        .build())
                .similarityThreshold((float) threshold)
                .qualityFilter(QualityFilter.AUTO)
                .build();

        CompareFacesResponse response;
        try {
            response = client.sdkClient().compareFaces(awsRequest);
        } catch (RuntimeException e) {
            throw RekognitionFailures.map(e);
        }

        return toResult(response, threshold);
    }

    /**
     * Turns the SDK's response into a result.
     *
     * @param response  the SDK's response
     * @param threshold the threshold that was sent
     * @return the result
     */
    private FaceMatchResult toResult(CompareFacesResponse response, double threshold) {
        if (!response.hasFaceMatches() || response.faceMatches().isEmpty()) {
            // NO MATCH CLEARED THE THRESHOLD.
            //
            // This is a VERDICT: the two faces are not the same person. The score
            // recorded is zero, because AWS returned no score at all — there was no
            // match to score, and inventing a small number would be a number
            // nobody measured.
            return new FaceMatchResult(
                    false,
                    0.0d,
                    threshold,
                    providerName(),
                    modelVersion());
        }

        // THE BEST MATCH IS THE ONE THAT COUNTS.
        //
        // AWS returns every match that cleared the threshold, and the highest
        // similarity is the one that says "these are the same person". Taking the
        // first would be taking whichever order AWS happened to return.
        CompareFacesMatch best = response.faceMatches().stream()
                .max((left, right) -> Float.compare(
                        left.similarity(), right.similarity()))
                .orElseThrow();

        double similarity = best.similarity();

        // THE SCORE IS RE-COMPARED LOCALLY, NOT TAKEN ON TRUST.
        //
        // AWS filtered by the threshold it was given, but the score it returns is
        // the score it measured. Re-comparing the two means the recorded verdict
        // and the recorded score can never disagree, which is what the database's
        // CHECK constraint is there to guarantee.
        boolean matched = similarity >= threshold;

        return new FaceMatchResult(
                matched,
                similarity,
                threshold,
                providerName(),
                modelVersion());
    }
}
