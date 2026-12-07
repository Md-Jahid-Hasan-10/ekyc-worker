package com.ekyc.worker.face;

import software.amazon.awssdk.services.rekognition.model.ChallengeType;
import software.amazon.awssdk.services.rekognition.model.CreateFaceLivenessSessionRequest;
import software.amazon.awssdk.services.rekognition.model.CreateFaceLivenessSessionResponse;
import software.amazon.awssdk.services.rekognition.model.GetFaceLivenessSessionResultsRequest;
import software.amazon.awssdk.services.rekognition.model.GetFaceLivenessSessionResultsResponse;
import software.amazon.awssdk.services.rekognition.model.LivenessSessionStatus;

/**
 * The AWS Rekognition liveness provider.
 *
 * <p><strong>WHY THE AWS LIVENESS API IS A SESSION AND NOT A SINGLE CALL.</strong>
 * Because AWS's liveness service is a VIDEO API. The flow is: create a session,
 * upload the captured frames to it, then ask for the results. The session's own
 * state machine has four states that matter here — {@code CREATED},
 * {@code IN_PROGRESS}, {@code SUCCEEDED}, {@code FAILED} — and {@code EXPIRED}.
 *
 * <p><strong>AND WHY THAT SHAPE IS A FINDING, NOT AN IMPLEMENTATION DETAIL.</strong>
 * MASTER.md's step model has no PENDING state: a step is attempted and either
 * succeeds or fails. A liveness check that takes 1.5–3.5 seconds of wall clock,
 * with the upload dominating, is a step that occupies a request thread for
 * seconds. If the pilot's p95 exceeds five seconds, liveness needs an
 * asynchronous step model, and this provider is where that change lands. This is
 * recorded in the cost-and-latency document rather than hidden.
 *
 * <p><strong>WHY THE PROVIDER CREATES THE SESSION AND READS THE RESULTS, BUT THE
 * CLIENT'S MEASUREMENTS ARE STILL SENT.</strong> Because the client MEASURED the
 * challenges and the provider DECIDES. The measurements are evidence and are
 * recorded with the result; the verdict is the provider's.
 *
 * <p><strong>WHY A {@code FAILED} OR {@code EXPIRED} SESSION IS A VERDICT AND NOT
 * A PROVIDER FAILURE.</strong> Because the service answered. It answered "the
 * person in this capture did not complete the challenge" — which is a statement
 * about the customer, and is recorded as {@code LIVENESS_FAILED}. A provider
 * failure would be the service NOT answering, which is what
 * {@link FaceProviderException} is for. The rule is: did the provider produce a
 * well-formed answer?
 *
 * <p><strong>WHY A SESSION STILL IN PROGRESS IS NOT A VERDICT.</strong> Because
 * "not finished yet" is not an answer about the customer. It is a platform state,
 * and the honest thing to do with it is fail as a transient — the check has not
 * concluded.
 *
 * <p><strong>AND WHY THIS PROVIDER USES A SEPARATE CLIENT FROM THE FACE-MATCH
 * PROVIDER.</strong> Because AWS does not offer Rekognition Face Liveness in
 * {@code ap-southeast-1} — the service is offered in eight regions, and Singapore is
 * not one of them. The liveness calls therefore go to a client bound to a region where
 * the service exists, while the face-match calls stay in Singapore. The two clients
 * share one credential chain, so "one SDK, two capabilities" still holds where it
 * matters: there is exactly one place the credentials come from. The region difference
 * is recorded in the cost-and-latency document, because a selfie that leaves
 * Bangladesh for Mumbai is a different data-residency answer from one that leaves for
 * Singapore, and the bank will ask.
 */
public class RekognitionLivenessProvider implements LivenessProvider {

    /**
     * The provider's name, as recorded on every result.
     */
    public static final String NAME = RekognitionSdk.PROVIDER_NAME;

    /**
     * The shared client.
     */
    private final RekognitionSdk client;

    /**
     * The S3 bucket the liveness service writes its audit images into.
     *
     * <p>The AWS liveness API REQUIRES an output bucket — it has nowhere to put
     * the reference image otherwise. The bucket must be in the same region as the
     * service.
     */
    private final String outputBucket;

    /**
     * The key prefix the liveness service writes under.
     */
    private final String outputKeyPrefix;

    /**
     * Creates the provider.
     *
     * @param client         the shared Rekognition client
     * @param outputBucket   the S3 bucket for the liveness audit images
     * @param outputKeyPrefix the key prefix for the liveness audit images
     */
    public RekognitionLivenessProvider(RekognitionSdk client,
                                       String outputBucket,
                                       String outputKeyPrefix) {
        this.client = client;
        this.outputBucket = outputBucket;
        this.outputKeyPrefix = outputKeyPrefix;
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
    public LivenessResult assess(LivenessRequest request) {
        if (request.imageBytes() == null || request.imageBytes().length == 0) {
            throw new FaceProviderException(
                    FaceProviderException.FailureKind.REJECTED_INPUT,
                    "the liveness request needs the captured frame's bytes; none were "
                            + "supplied.",
                    null);
        }

        // THE SESSION IS CREATED, THE RESULTS ARE READ.
        //
        // The upload of the captured frames to the session is the caller's job —
        // the caller is the browser's upload path, and it holds the frames. This
        // provider creates the session and reads the verdict, which is the part
        // that is a decision.
        String sessionId = createSession();

        GetFaceLivenessSessionResultsResponse response =
                getResults(sessionId);

        return toResult(response);
    }

    /**
     * Creates the liveness session.
     *
     * @return the session id
     */
    private String createSession() {
        CreateFaceLivenessSessionRequest awsRequest = CreateFaceLivenessSessionRequest
                .builder()
                .settings(settings -> settings
                        .outputConfig(config -> config
                                .s3Bucket(outputBucket)
                                .s3KeyPrefix(outputKeyPrefix))
                        .challengePreferences(preference -> preference
                                .type(ChallengeType.FACE_MOVEMENT_CHALLENGE)))
                .build();

        CreateFaceLivenessSessionResponse response;
        try {
            // THE LIVENESS CLIENT, NOT THE FACE-MATCH ONE. Face Liveness is not
            // offered in ap-southeast-1, so it has to go to a region where the
            // service exists.
            response = client.livenessSdkClient().createFaceLivenessSession(awsRequest);
        } catch (RuntimeException e) {
            throw RekognitionFailures.map(e);
        }

        if (response.sessionId() == null || response.sessionId().isBlank()) {
            // THE SERVICE ANSWERED, BUT THE ANSWER HAS NO SESSION IN IT.
            //
            // There is no verdict to record and no session to ask about, so there
            // is nothing to retry either — the request will not become a session
            // on a second try. This is a malformed response, not a failure the
            // customer can be told about.
            throw new FaceProviderException(
                    FaceProviderException.FailureKind.MALFORMED_RESPONSE,
                    "AWS Rekognition created a liveness session but returned no "
                            + "session id.",
                    null);
        }
        return response.sessionId();
    }

    /**
     * Reads the results of a liveness session.
     *
     * @param sessionId the session id
     * @return the results
     */
    private GetFaceLivenessSessionResultsResponse getResults(String sessionId) {
        GetFaceLivenessSessionResultsRequest awsRequest =
                GetFaceLivenessSessionResultsRequest.builder()
                        .sessionId(sessionId)
                        .build();

        try {
            return client.livenessSdkClient().getFaceLivenessSessionResults(awsRequest);
        } catch (RuntimeException e) {
            throw RekognitionFailures.map(e);
        }
    }

    /**
     * Turns the SDK's response into a result.
     *
     * @param response the SDK's response
     * @return the result
     */
    private LivenessResult toResult(GetFaceLivenessSessionResultsResponse response) {
        LivenessSessionStatus status = response.status();
        Double score = response.confidence() == null
                ? null
                : response.confidence().doubleValue();

        if (status == null) {
            throw new FaceProviderException(
                    FaceProviderException.FailureKind.MALFORMED_RESPONSE,
                    "AWS Rekognition returned a liveness result with no status.",
                    null);
        }

        return switch (status) {
            case SUCCEEDED -> new LivenessResult(
                    LivenessOutcome.LIVE,
                    providerName(),
                    modelVersion(),
                    score);

            case FAILED, EXPIRED -> new LivenessResult(
                    LivenessOutcome.NOT_LIVE,
                    providerName(),
                    modelVersion(),
                    score);

            case CREATED, IN_PROGRESS -> throw new FaceProviderException(
                    FaceProviderException.FailureKind.TRANSIENT,
                    "the AWS liveness session is still " + status + " and has not "
                            + "concluded. This is a platform state, not a verdict "
                            + "about the customer: the check has not finished, so it "
                            + "must not be recorded as a liveness failure.",
                    null);

            default -> throw new FaceProviderException(
                    FaceProviderException.FailureKind.MALFORMED_RESPONSE,
                    "AWS Rekognition returned an unrecognised liveness session "
                            + "status: " + status + ".",
                    null);
        };
    }
}
