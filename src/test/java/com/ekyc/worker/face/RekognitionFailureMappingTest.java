package com.ekyc.worker.face;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.awscore.AwsResponse;
import software.amazon.awssdk.awscore.exception.AwsErrorDetails;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.services.rekognition.model.AccessDeniedException;
import software.amazon.awssdk.services.rekognition.model.ImageTooLargeException;
import software.amazon.awssdk.services.rekognition.model.InvalidImageFormatException;
import software.amazon.awssdk.services.rekognition.model.InvalidParameterException;
import software.amazon.awssdk.services.rekognition.model.LimitExceededException;
import software.amazon.awssdk.services.rekognition.model.ThrottlingException;

/**
 * Proves that each AWS failure maps to the failure kind it should.
 *
 * <p><strong>WHY THIS MAPPING IS WORTH TESTING ON ITS OWN.</strong> Because
 * MASTER.md task 10.3 requires that "throttling, transient errors and malformed
 * responses must each map to a specific reason code, not a generic failure", and
 * because the subtle case is THROTTLING.
 *
 * <p>The worker could have hand-rolled the AWS wire protocol — the KMS and S3 clients
 * already do — and a hand-rolled client parses the error type out of the {@code __type}
 * field of the response body. If that parse goes wrong, a THROTTLING response is
 * recorded as a MALFORMED response. And a malformed response is not retryable, so the
 * check would be lost — and the bank would be told a customer failed a liveness test
 * that AWS never ran.
 *
 * <p>The AWS SDK gives distinct TYPES for these errors, so the mapping is a type test
 * and cannot be mis-parsed. These tests are what keeps that true.
 */
class RekognitionFailureMappingTest {

    @DisplayName("a throttling response is THROTTLED and is retryable")
    @Test
    void aThrottlingResponseIsThrottledAndIsRetryable() {
        FaceProviderException failure = RekognitionFailures.map(
                ThrottlingException.builder().message("Rate exceeded").build());

        assertThat(failure.kind())
                .as("a throttled request was never served, so it is retryable — and it "
                        + "must NOT be a malformed response, or the check is lost")
                .isEqualTo(FaceProviderException.FailureKind.THROTTLED);

        assertThat(failure.retryable())
                .as("a throttled request is worth retrying")
                .isTrue();
    }

    @DisplayName("a quota exceeded response is THROTTLED and is retryable")
    @Test
    void aQuotaExceededResponseIsThrottledAndIsRetryable() {
        FaceProviderException failure = RekognitionFailures.map(
                LimitExceededException.builder().message("Too many requests").build());

        assertThat(failure.kind())
                .as("a quota that is exhausted is the same situation as a throttle: the "
                        + "request was not served and the check was not performed")
                .isEqualTo(FaceProviderException.FailureKind.THROTTLED);

        assertThat(failure.retryable()).isTrue();
    }

    @DisplayName("a server error is TRANSIENT and is retryable")
    @Test
    void aServerErrorIsTransientAndIsRetryable() {
        FaceProviderException failure = RekognitionFailures.map(
                serviceException(500, "Internal server error"));

        assertThat(failure.kind())
                .as("a 5xx is AWS's bad day, not the customer's")
                .isEqualTo(FaceProviderException.FailureKind.TRANSIENT);

        assertThat(failure.retryable()).isTrue();
    }

    @DisplayName("a client-side failure is TRANSIENT and is retryable")
    @Test
    void aClientSideFailureIsTransientAndIsRetryable() {
        FaceProviderException failure = RekognitionFailures.map(
                SdkClientException.builder().message("Connection reset").build());

        assertThat(failure.kind())
                .as("the request never reached AWS, which is a transport problem and not "
                        + "a statement about the customer")
                .isEqualTo(FaceProviderException.FailureKind.TRANSIENT);

        assertThat(failure.retryable()).isTrue();
    }

    @DisplayName("an image that is too large is REJECTED_INPUT and is not retryable")
    @Test
    void anImageThatIsTooLargeIsRejectedInputAndIsNotRetryable() {
        FaceProviderException failure = RekognitionFailures.map(
                ImageTooLargeException.builder().message("Image too large").build());

        assertThat(failure.kind())
                .as("the customer must re-capture; retrying the same bytes will fail "
                        + "the same way")
                .isEqualTo(FaceProviderException.FailureKind.REJECTED_INPUT);

        assertThat(failure.retryable()).isFalse();
    }

    @DisplayName("an unreadable image is REJECTED_INPUT and is not retryable")
    @Test
    void anUnreadableImageIsRejectedInputAndIsNotRetryable() {
        FaceProviderException failure = RekognitionFailures.map(
                InvalidImageFormatException.builder().message("Bad format").build());

        assertThat(failure.kind())
                .isEqualTo(FaceProviderException.FailureKind.REJECTED_INPUT);

        assertThat(failure.retryable()).isFalse();
    }

    @DisplayName("a rejected parameter is REJECTED_INPUT and is not retryable")
    @Test
    void aRejectedParameterIsRejectedInputAndIsNotRetryable() {
        FaceProviderException failure = RekognitionFailures.map(
                InvalidParameterException.builder().message("Bad threshold").build());

        assertThat(failure.kind())
                .isEqualTo(FaceProviderException.FailureKind.REJECTED_INPUT);

        assertThat(failure.retryable()).isFalse();
    }

    @DisplayName("a refused request is CONFIGURATION and is not retryable")
    @Test
    void aRefusedRequestIsConfigurationAndIsNotRetryable() {
        FaceProviderException failure = RekognitionFailures.map(
                AccessDeniedException.builder().message("Access denied").build());

        assertThat(failure.kind())
                .as("this means the credentials or the region are wrong — a "
                        + "configuration problem, and retrying it will fail identically")
                .isEqualTo(FaceProviderException.FailureKind.CONFIGURATION);

        assertThat(failure.retryable()).isFalse();
    }

    @DisplayName("a 401 is CONFIGURATION and is not retryable")
    @Test
    void a401IsConfigurationAndIsNotRetryable() {
        FaceProviderException failure = RekognitionFailures.map(
                serviceException(401, "Unauthorized"));

        assertThat(failure.kind())
                .isEqualTo(FaceProviderException.FailureKind.CONFIGURATION);

        assertThat(failure.retryable()).isFalse();
    }

    @DisplayName("an unrecognised failure is MALFORMED_RESPONSE and is not retryable")
    @Test
    void anUnrecognisedFailureIsMalformedResponseAndIsNotRetryable() {
        FaceProviderException failure = RekognitionFailures.map(
                new IllegalStateException("something nobody modelled"));

        assertThat(failure.kind())
                .as("a shape we cannot parse will not parse on a retry either, so "
                        + "calling it transient would put it in a retry loop that never "
                        + "succeeds")
                .isEqualTo(FaceProviderException.FailureKind.MALFORMED_RESPONSE);

        assertThat(failure.retryable()).isFalse();
    }

    @DisplayName("a provider failure carries no reason code")
    @Test
    void aProviderFailureCarriesNoReasonCode() {
        FaceProviderException failure = RekognitionFailures.map(
                ThrottlingException.builder().message("Rate exceeded").build());

        assertThat(failure.reasonCode())
                .as("a reason code is a statement about a CUSTOMER. Writing "
                        + "LIVENESS_FAILED because AWS throttled us would say 'this "
                        + "customer failed a liveness test they never performed' — a "
                        + "false statement about a real person, produced by our vendor's "
                        + "bad day, in the bank's regulatory report")
                .isNull();
    }

    @DisplayName("the configuration failure says what to do and never suggests the mock")
    @Test
    void theConfigurationFailureSaysWhatToDoAndNeverSuggestsTheMock() {
        FaceProviderException failure = RekognitionFailures.map(
                AccessDeniedException.builder().message("Access denied").build());

        assertThat(failure.getMessage())
                .as("the on-call engineer needs to be told WHAT to check — the "
                        + "credentials, the region, or the fact that the Face Liveness "
                        + "capability is offered in only eight regions — rather than "
                        + "left to guess. And the message must never suggest the mock")
                .contains("Liveness")
                .contains("region")
                .contains("mock");
    }

    /**
     * Builds an {@link AwsServiceException} with the given status.
     *
     * <p><strong>THE STATUS GOES ON THE BUILDER, NOT ON THE ERROR DETAILS.</strong> The
     * {@code AwsErrorDetails} carries the error code and the message; the HTTP status
     * that {@code statusCode()} reports is a field of the exception itself. Putting the
     * status only on the error details would leave {@code statusCode()} reporting zero,
     * and the mapping would read every service failure as "no status" and fall through
     * to the wrong branch — which is exactly the kind of mis-mapping this test exists
     * to catch.
     *
     * @param status  the HTTP status
     * @param message the message
     * @return the exception
     */
    private static AwsServiceException serviceException(int status, String message) {
        return AwsServiceException.builder()
                .message(message)
                .statusCode(status)
                .awsErrorDetails(AwsErrorDetails.builder()
                        .errorCode("TestException")
                        .errorMessage(message)
                        .build())
                .build();
    }
}
