package com.ekyc.worker.face;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The face module's properties.
 *
 * <p><strong>WHY THE PROVIDER NAMES ARE THE SAME ENV VARS THE API READS.</strong>
 * The API's {@code ProdProfileProviderGuard} already reads
 * {@code ekyc.providers.liveness.name} and {@code ekyc.providers.face-match.name},
 * and both are bound to {@code ${EKYC_LIVENESS_PROVIDER}} and
 * {@code ${EKYC_FACE_PROVIDER}}. These properties read the SAME variables, so the
 * API's guard and the worker's guard cannot drift — a deployment cannot be
 * configured so that the API believes it is talking to a real provider while the
 * worker is actually running the mock.
 *
 * <p><strong>WHY THERE ARE TWO PROVIDER PROPERTIES RATHER THAN ONE.</strong>
 * Because liveness and face match are separate capabilities with separate
 * vendors, and a deployment that has a real face-match provider but not a real
 * liveness provider is a plausible mid-migration state. One property would force
 * both to swap at once, and would make "half migrated" inexpressible — which is
 * exactly the state a migration goes through.
 */
@ConfigurationProperties(prefix = "ekyc.face")
public class FaceProperties {

    /**
     * The liveness provider to use.
     *
     * <p>One of {@link MockLivenessProvider#NAME} or
     * {@link RekognitionLivenessProvider#NAME}. The default is the mock, because
     * the default has to be the one that works with no AWS account.
     */
    private String livenessProvider = MockLivenessProvider.NAME;

    /**
     * The face-match provider to use.
     *
     * <p>One of {@link MockFaceMatchProvider#NAME} or
     * {@link RekognitionFaceMatchProvider#NAME}.
     */
    private String faceMatchProvider = MockFaceMatchProvider.NAME;

    /**
     * The AWS region the Rekognition client talks to.
     *
     * <p>{@code ap-southeast-1} is Singapore, the closest AWS region to
     * Bangladesh. It is a property because a deployment may need to move, and
     * because the latency measurement in the cost document is taken against
     * THIS value.
     */
    private String region = RekognitionSdk.DEFAULT_REGION;

    /**
     * The AWS region the LIVENESS calls go to.
     *
     * <p><strong>IT IS A SEPARATE PROPERTY BECAUSE AWS FORCES IT TO BE.</strong>
     * Rekognition Face Liveness is offered in eight regions — us-east-1, us-west-2,
     * eu-west-1, ap-south-1, ap-northeast-1, ap-southeast-5, ap-southeast-7 and
     * sa-east-1 — and {@code ap-southeast-1} is NOT one of them. The face-match calls
     * can stay in Singapore; the liveness calls cannot.
     *
     * <p>The default is {@code ap-south-1} (Mumbai), the closest of the eight to
     * Bangladesh. The liveness output bucket must be in THIS region, not in the
     * face-match region — see {@link #livenessOutputBucket}.
     */
    private String livenessRegion = RekognitionSdk.DEFAULT_LIVENESS_REGION;

    /**
     * The maximum number of faces Rekognition will look for per request.
     *
     * <p>A cost control: the bound is sent to AWS on every request, so the
     * ceiling is enforced by the service rather than by our hopes.
     */
    private int maxFaces = RekognitionSdk.DEFAULT_MAX_FACES;

    /**
     * The request timeout for the Rekognition calls.
     */
    private Duration requestTimeout = RekognitionSdk.DEFAULT_REQUEST_TIMEOUT;

    /**
     * The face-match similarity threshold.
     *
     * <p>AWS recommends 0.85. Below that, false accepts rise; above it, genuine
     * customers are rejected. The value is recorded with every result, so the
     * threshold that applied can be read back later.
     */
    private double matchThreshold = RekognitionSdk.DEFAULT_MATCH_THRESHOLD;

    /**
     * The S3 bucket the AWS liveness service writes its audit images into.
     *
     * <p>The AWS liveness API requires an output bucket — it has nowhere to put
     * the reference image otherwise. It must be in the same region as the
     * LIVENESS service, which is {@link #livenessRegion} and NOT the
     * face-match region.
     */
    private String livenessOutputBucket;

    /**
     * The S3 key prefix the AWS liveness service writes under.
     */
    private String livenessOutputKeyPrefix = "face-liveness/";

    public String getLivenessProvider() {
        return livenessProvider;
    }

    public void setLivenessProvider(String livenessProvider) {
        this.livenessProvider = livenessProvider;
    }

    public String getFaceMatchProvider() {
        return faceMatchProvider;
    }

    public void setFaceMatchProvider(String faceMatchProvider) {
        this.faceMatchProvider = faceMatchProvider;
    }

    public String getRegion() {
        return region;
    }

    public void setRegion(String region) {
        this.region = region;
    }

    public String getLivenessRegion() {
        return livenessRegion;
    }

    public void setLivenessRegion(String livenessRegion) {
        this.livenessRegion = livenessRegion;
    }

    public int getMaxFaces() {
        return maxFaces;
    }

    public void setMaxFaces(int maxFaces) {
        this.maxFaces = maxFaces;
    }

    public Duration getRequestTimeout() {
        return requestTimeout;
    }

    public void setRequestTimeout(Duration requestTimeout) {
        this.requestTimeout = requestTimeout;
    }

    public double getMatchThreshold() {
        return matchThreshold;
    }

    public void setMatchThreshold(double matchThreshold) {
        this.matchThreshold = matchThreshold;
    }

    public String getLivenessOutputBucket() {
        return livenessOutputBucket;
    }

    public void setLivenessOutputBucket(String livenessOutputBucket) {
        this.livenessOutputBucket = livenessOutputBucket;
    }

    public String getLivenessOutputKeyPrefix() {
        return livenessOutputKeyPrefix;
    }

    public void setLivenessOutputKeyPrefix(String livenessOutputKeyPrefix) {
        this.livenessOutputKeyPrefix = livenessOutputKeyPrefix;
    }
}
