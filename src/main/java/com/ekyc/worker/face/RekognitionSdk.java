package com.ekyc.worker.face;

import java.time.Duration;
import software.amazon.awssdk.http.SdkHttpClient;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.rekognition.RekognitionClient;
import software.amazon.awssdk.services.rekognition.RekognitionClientBuilder;

/**
 * The ONE Rekognition client, shared by the liveness and face-match providers.
 *
 * <p><strong>WHY THIS CLASS IS NOT NAMED {@code RekognitionClient}.</strong> Because
 * that is the name of the SDK's own client, and a class in this package with the same
 * name as the SDK's class is a collision waiting to happen: inside this file
 * {@code RekognitionClient} means the SDK's, and everywhere else in the package it
 * means ours. The name says what it is — the shared holder of one SDK client.
 *
 * <p><strong>WHY ONE CLIENT AND NOT TWO.</strong> Because MASTER.md task 10.3's headline
 * constraint is "One SDK, two capabilities" — liveness and face match share the SDK and
 * the credentials. Two clients would mean two credential chains resolving separately,
 * two connection pools, and two places to change a region or a timeout. More
 * importantly, the sharing has to be VISIBLE: a caller that holds a
 * {@code FaceMatchProvider} cannot tell whether the thing behind it shares a client with
 * the liveness provider, and does not need to.
 *
 * <p><strong>AND WHY THERE ARE, NEVERTHELESS, TWO CLIENTS IN HERE.</strong> Because AWS
 * does not offer Rekognition Face Liveness in {@code ap-southeast-1}. The liveness calls
 * have to go to an endpoint in a region where the service exists, and a client is bound
 * to one region. So there is one client per REGION and one credential chain for both.
 *
 * <p><strong>WHAT "ONE SDK, TWO CAPABILITIES" IS ACTUALLY ABOUT.</strong> It is about
 * the credentials and the configuration, not about the socket. Both clients resolve
 * their credentials through the same chain — the environment or the instance role — so
 * there is exactly one place a credential could come from, and both are bounded by the
 * same timeout and the same max-faces bound. A deployment that could authenticate the
 * face-match capability but not the liveness capability would be a deployment with two
 * credential problems, and that is the failure the constraint exists to prevent.
 *
 * <p><strong>WHY THE CREDENTIALS COME FROM THE SDK'S OWN CHAIN RATHER THAN BEING
 * READ BY HAND.</strong> The spec says "the credentials come from the environment or the
 * instance role" and "never a file in the repo, never hardcoded".
 * {@link software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider} resolves
 * the environment first, then the system properties, then the web-identity token file
 * (EKS and ECS), then the EC2 instance profile, then the container credentials endpoint,
 * and only last the {@code ~/.aws/credentials} file — which is OUTSIDE the repository.
 * Hand-rolling this means implementing IMDSv2, which is security-sensitive code with a
 * subtle failure mode, in exchange for nothing.
 *
 * <p><strong>WHY THE HTTP TRANSPORT IS CHOSEN EXPLICITLY.</strong> Because the AWS SDK
 * picks its transport by service loader at RUNTIME, and the classpath here carries
 * several. Exactly one transport is on the classpath ({@code url-connection-client}),
 * because a service-loader choice that depends on classpath ORDER is a choice nobody
 * can reason about from the source. The transport is also built with a bounded
 * connection timeout, because an unbounded connect to an unreachable endpoint is how a
 * worker thread pool empties itself.
 *
 * <p><strong>WHY THE CLIENT IS BUILT ONCE AND MEMOISED.</strong> Because an SDK client
 * holds a connection pool, and building one per verification would open and close a
 * socket pool per request. The client is thread-safe and is designed to be a
 * long-lived singleton.
 */
public final class RekognitionSdk {

    /**
     * The provider name recorded on every result produced by this SDK.
     */
    public static final String PROVIDER_NAME = "aws-rekognition";

    /**
     * The model version recorded on every result produced by this SDK.
     *
     * <p>The AWS Rekognition service does not publish a single model version for
     * DetectFaces and CompareFaces — it publishes a service API version, and the models
     * behind it change without a version bump that a caller can observe. What can be
     * recorded honestly is the SDK version, because that IS the thing that determines
     * which wire format and which defaults the worker used. The value is the AWS SDK
     * version the worker was built against.
     */
    public static final String MODEL_VERSION = "aws-sdk-2.60.0";

    /**
     * The default AWS region for FACE MATCH.
     *
     * <p>{@code ap-southeast-1} is Singapore, which is the closest AWS region to
     * Bangladesh and the one the pilot uses.
     */
    public static final String DEFAULT_REGION = "ap-southeast-1";

    /**
     * The default AWS region for LIVENESS.
     *
     * <p><strong>THIS IS NOT SINGAPURAGE, AND THE REASON IS A HARD AWS CONSTRAINT.</strong>
     * AWS Rekognition Face Liveness is NOT offered in {@code ap-southeast-1}. AWS's own
     * endpoints-and-quotas page lists the Face Liveness operations
     * ({@code CreateFaceLivenessSession}, {@code GetFaceLivenessSessionResults},
     * {@code StartFaceLivenessSession}) with a TPS quota in exactly eight regions:
     * us-east-1, us-west-2, eu-west-1, ap-south-1, ap-northeast-1, ap-southeast-5,
     * ap-southeast-7 and sa-east-1. Singapore is not among them.
     *
     * <p>So the liveness capability has to run somewhere else. {@code ap-south-1} is
     * Mumbai — the geographically closest of the eight to Bangladesh — and it is the
     * default here for that reason.
     *
     * <p><strong>AND THIS IS A FINDING, NOT A DETAIL.</strong> Two consequences the
     * pilot bank will ask about:
     *
     * <ul>
     *   <li><strong>LIVE BIOMETRIC IMAGES LEAVE BANGLADESH.</strong> A selfie is
     *       uploaded to Mumbai, not to Singapore. The data-residency position the bank
     *       has to take is about India, not Singapore, and the answer is different.
     *       </li>
     *   <li><strong>THE LATENCY IS WORSE.</strong> Dhaka → Mumbai is a longer and less
     *       well-peered path than Dhaka → Singapore, on top of a session API that
     *       already takes seconds.</li>
     * </ul>
     *
     * <p>Both are recorded in the cost-and-latency document. Neither is a reason to
     * refuse the switch — the alternative is a provider that cannot do liveness at all
     * — but both are things the bank must be told before it is asked to trust the
     * result.
     */
    public static final String DEFAULT_LIVENESS_REGION = "ap-south-1";

    /**
     * The default connection timeout.
     */
    public static final Duration DEFAULT_CONNECT_TIMEOUT = Duration.ofSeconds(5);

    /**
     * The default request timeout.
     *
     * <p>The liveness API takes 1.5–3.5 seconds with the upload included, so the
     * default is comfortably above that and comfortably below the point where a
     * customer watching a progress spinner would give up.
     */
    public static final Duration DEFAULT_REQUEST_TIMEOUT = Duration.ofSeconds(30);

    /**
     * The default maximum number of faces Rekognition will look for.
     *
     * <p>One face is what a selfie has and what a document photo has. The bound is a
     * COST CONTROL: DetectFaces is billed per image, but a request that searches for
     * many faces costs more compute, and the ceiling is also a guard against a
     * pathological image. The default of 1 is the correct value for this use case.
     */
    public static final int DEFAULT_MAX_FACES = 1;

    /**
     * The default face-match similarity threshold.
     *
     * <p>AWS's own documentation recommends a threshold of 0.85 for CompareFaces. Below
     * that, false accepts rise; above it, genuine customers are rejected.
     */
    public static final double DEFAULT_MATCH_THRESHOLD = 0.85d;

    /**
     * The FACE-MATCH client. Never {@code null}.
     */
    private final RekognitionClient client;

    /**
     * The LIVENESS client. Never {@code null}.
     *
     * <p><strong>IT IS A SEPARATE CLIENT BECAUSE THE REGION HAS TO BE DIFFERENT.</strong>
     * Face Liveness is not offered in {@code ap-southeast-1}, so the liveness calls
     * cannot go to the same endpoint as the face-match calls. Two clients means two
     * connection pools — and that is the cost of a constraint AWS imposed, not a
     * choice.
     *
     * <p><strong>BUT THE CREDENTIALS ARE STILL SHARED, AND THAT IS WHAT "ONE SDK, TWO
     * CAPABILITIES" ACTUALLY MEANS.</strong> Both clients resolve their credentials
     * through the SDK's own {@code DefaultCredentialsProvider}, which is a
     * configuration object rather than a credential — so both clients read the same
     * environment variables, or the same instance role, and there is exactly ONE place
     * where a credential could come from. Two clients, one credential chain, one
     * timeout policy, one max-faces bound.
     */
    private final RekognitionClient livenessClient;

    /**
     * The region the face-match client talks to.
     */
    private final Region region;

    /**
     * The region the liveness client talks to.
     */
    private final Region livenessRegion;

    /**
     * The maximum number of faces per request.
     */
    private final int maxFaces;

    /**
     * The request timeout.
     */
    private final Duration requestTimeout;

    /**
     * The face-match similarity threshold.
     */
    private final double matchThreshold;

    /**
     * Creates the shared client.
     *
     * @param region         the AWS region for face match
     * @param livenessRegion the AWS region for liveness
     * @param maxFaces       the maximum number of faces per request
     * @param requestTimeout the request timeout
     * @param matchThreshold the face-match similarity threshold
     */
    public RekognitionSdk(Region region,
                           Region livenessRegion,
                           int maxFaces,
                           Duration requestTimeout,
                           double matchThreshold) {
        this.region = region;
        this.livenessRegion = livenessRegion;
        this.maxFaces = maxFaces;
        this.requestTimeout = requestTimeout;
        this.matchThreshold = matchThreshold;

        this.client = buildClient(region, requestTimeout);
        this.livenessClient = buildClient(livenessRegion, requestTimeout);
    }

    /**
     * Builds one SDK client for one region.
     *
     * <p><strong>THE CREDENTIALS ARE NOT SET HERE.</strong> A client with no explicit
     * credentials provider uses the SDK's own chain — environment, then system
     * properties, then the web-identity token file, then the EC2 instance profile, then
     * the container credentials endpoint, and only last {@code ~/.aws/credentials},
     * which is outside the repository. Setting a provider by hand would bypass that
     * chain, and the chain is what satisfies "the credentials come from the
     * environment or the instance role" and "never a file in the repo".
     *
     * @param region         the region
     * @param requestTimeout the request timeout
     * @return the client
     */
    private static RekognitionClient buildClient(Region region,
                                                  Duration requestTimeout) {
        SdkHttpClient httpClient = UrlConnectionHttpClient.builder()
                .connectionTimeout(DEFAULT_CONNECT_TIMEOUT)
                .socketTimeout(requestTimeout)
                .build();

        RekognitionClientBuilder builder = RekognitionClient.builder()
                .region(region)
                .httpClient(httpClient)
                .overrideConfiguration(config -> config
                        .apiCallTimeout(requestTimeout)
                        .apiCallAttemptTimeout(requestTimeout));

        return builder.build();
    }

    /**
     * The face-match SDK client.
     *
     * @return the SDK client
     */
    public RekognitionClient sdkClient() {
        return client;
    }

    /**
     * The liveness SDK client.
     *
     * <p>A SEPARATE client, because Face Liveness is not offered in the face-match
     * region. See {@link #livenessClient}.
     *
     * @return the liveness SDK client
     */
    public RekognitionClient livenessSdkClient() {
        return livenessClient;
    }

    /**
     * The region the face-match client talks to.
     *
     * @return the region
     */
    public Region region() {
        return region;
    }

    /**
     * The region the liveness client talks to.
     *
     * @return the region
     */
    public Region livenessRegion() {
        return livenessRegion;
    }

    /**
     * The maximum number of faces per request.
     *
     * @return the maximum
     */
    public int maxFaces() {
        return maxFaces;
    }

    /**
     * The request timeout.
     *
     * @return the timeout
     */
    public Duration requestTimeout() {
        return requestTimeout;
    }

    /**
     * The face-match similarity threshold.
     *
     * @return the threshold
     */
    public double matchThreshold() {
        return matchThreshold;
    }
}
