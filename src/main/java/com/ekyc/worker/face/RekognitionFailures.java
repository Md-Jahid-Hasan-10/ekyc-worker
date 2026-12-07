package com.ekyc.worker.face;

import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.services.rekognition.model.AccessDeniedException;
import software.amazon.awssdk.services.rekognition.model.ImageTooLargeException;
import software.amazon.awssdk.services.rekognition.model.InvalidImageFormatException;
import software.amazon.awssdk.services.rekognition.model.InvalidParameterException;
import software.amazon.awssdk.services.rekognition.model.LimitExceededException;
import software.amazon.awssdk.services.rekognition.model.RekognitionException;
import software.amazon.awssdk.services.rekognition.model.ThrottlingException;

/**
 * Turns an AWS SDK failure into a {@link FaceProviderException} with the right
 * {@link FaceProviderException.FailureKind}.
 *
 * <p><strong>WHY THIS EXISTS AS A SEPARATE CLASS.</strong> Because the mapping is
 * where the requirement lives — "throttling, transient errors and malformed
 * responses must each map to a specific reason code, not a generic failure" — and
 * because it is the mapping most worth testing in isolation. The subtle case the
 * requirement targets is THROTTLING: hand-rolled SigV4 code that parsed
 * {@code __type} out of an error body would mis-parse a throttling response into a
 * "malformed response", and the bank would be told a customer failed a liveness
 * check that AWS simply never ran. The SDK gives us distinct TYPES, so the
 * mapping is a type test and cannot be mis-parsed.
 *
 * <p><strong>WHY THE ORDER OF THE TESTS MATTERS.</strong> Because
 * {@code ThrottlingException} and {@code LimitExceededException} are both service
 * exceptions, and a broader catch placed above a narrower one would swallow the
 * specific kind. The narrow types are tested first, and the broad ones last.
 *
 * <p><strong>WHY A {@code CONFIGURATION} FAILURE IS NEVER A FALLBACK TRIGGER.</strong>
 * Because a configuration failure means this deployment cannot do the job at all —
 * the preview API is not enabled, the region is wrong, the credentials are absent.
 * Falling back to the mock in that situation is exactly the R15 failure the whole
 * guard architecture exists to prevent: a bank receiving liveness results that no
 * liveness provider produced.
 */
final class RekognitionFailures {

    /**
     * The AWS service error code meaning "the service is not enabled for this
     * account".
     */
    private static final String NOT_ENABLED_CODE = "AccessDeniedException";

    /**
     * Not instantiable.
     */
    private RekognitionFailures() {
    }

    /**
     * Maps an SDK failure to a provider failure.
     *
     * @param e the failure
     * @return the provider failure to throw
     */
    static FaceProviderException map(Exception e) {
        return new FaceProviderException(kindOf(e), messageOf(e), e);
    }

    /**
     * The failure kind for an SDK failure.
     *
     * @param e the failure
     * @return the kind
     */
    static FaceProviderException.FailureKind kindOf(Exception e) {
        // THE NARROW, SPECIFIC SERVICE EXCEPTIONS FIRST.
        //
        // A throttling response must never be reported as a malformed response:
        // that would tell the bank a customer's liveness check failed when in fact
        // the request was never served.
        if (e instanceof ThrottlingException) {
            return FaceProviderException.FailureKind.THROTTLED;
        }
        if (e instanceof LimitExceededException) {
            return FaceProviderException.FailureKind.THROTTLED;
        }
        if (e instanceof ImageTooLargeException) {
            return FaceProviderException.FailureKind.REJECTED_INPUT;
        }
        if (e instanceof InvalidImageFormatException) {
            return FaceProviderException.FailureKind.REJECTED_INPUT;
        }
        if (e instanceof InvalidParameterException) {
            return FaceProviderException.FailureKind.REJECTED_INPUT;
        }
        if (e instanceof AccessDeniedException) {
            return FaceProviderException.FailureKind.CONFIGURATION;
        }

        // A CLIENT-SIDE FAILURE: the request never reached AWS, or the response
        // never came back. That is a transient condition — a dropped connection, a
        // DNS failure, a timeout — and it is worth retrying.
        if (e instanceof SdkClientException) {
            return FaceProviderException.FailureKind.TRANSIENT;
        }

        // A SERVER-SIDE SERVICE FAILURE. The 5xx family.
        if (e instanceof AwsServiceException service) {
            int status = service.statusCode();
            if (status == 429) {
                return FaceProviderException.FailureKind.THROTTLED;
            }
            if (status >= 500) {
                return FaceProviderException.FailureKind.TRANSIENT;
            }
            if (status == 401 || status == 403) {
                return FaceProviderException.FailureKind.CONFIGURATION;
            }
            if (status == 400) {
                return FaceProviderException.FailureKind.REJECTED_INPUT;
            }
            if (status == 404) {
                return FaceProviderException.FailureKind.CONFIGURATION;
            }
            return FaceProviderException.FailureKind.TRANSIENT;
        }

        if (e instanceof RekognitionException) {
            // A RECOGNISED SERVICE EXCEPTION WITH NO MORE SPECIFIC MATCH: the
            // service refused the request for a reason we do not model, and it is
            // not our fault, so it is worth one retry.
            return FaceProviderException.FailureKind.TRANSIENT;
        }

        // ANYTHING ELSE IS A MALFORMED RESPONSE.
        //
        // This is the last resort, and it is deliberately not "TRANSIENT": a shape
        // we cannot parse will not parse on a retry either, and calling it
        // transient would put it in a retry loop that never succeeds.
        return FaceProviderException.FailureKind.MALFORMED_RESPONSE;
    }

    /**
     * A message that says what to do about the failure.
     *
     * @param e the failure
     * @return the message
     */
    private static String messageOf(Exception e) {
        if (e instanceof ThrottlingException || e instanceof LimitExceededException) {
            return "AWS Rekognition throttled the request ("
                    + e.getMessage() + "). This is a platform failure, not a statement "
                    + "about the customer: the check was not performed and must be "
                    + "retried. It must not be recorded as a liveness or face-match "
                    + "failure against the customer.";
        }
        if (e instanceof ImageTooLargeException) {
            return "AWS Rekognition rejected the image as too large ("
                    + e.getMessage() + "). The customer must re-capture; this is not a "
                    + "provider failure and must not be retried as one.";
        }
        if (e instanceof InvalidImageFormatException) {
            return "AWS Rekognition could not read the image ("
                    + e.getMessage() + "). The customer must re-capture; this is not a "
                    + "provider failure and must not be retried as one.";
        }
        if (e instanceof InvalidParameterException) {
            return "AWS Rekognition rejected a parameter ("
                    + e.getMessage() + "). This is a request this deployment built "
                    + "wrongly, not a customer problem.";
        }
        if (e instanceof AccessDeniedException) {
            return "AWS Rekognition refused the request ("
                    + e.getMessage() + "). Check that the credentials are correct, that "
                    + "the region is the configured one, and that this AWS account is "
                    + "allowed to call the operation — the Face Liveness capability is "
                    + "offered in only eight regions, and a call to it from any other "
                    + "region is refused. This deployment must NOT fall back to the "
                    + "mock provider: a mock liveness result reported to a bank as real "
                    + "is the failure this guard exists to prevent.";
        }
        if (e instanceof AwsServiceException service) {
            int status = service.statusCode();
            if (status == 401 || status == 403 || status == 404) {
                return "AWS Rekognition refused the request with status " + status
                        + " (" + e.getMessage() + "). Check the credentials and the "
                        + "region — and note that AWS offers the Face Liveness "
                        + "capability in only eight regions, so a liveness call "
                        + "configured for a region without it fails exactly like this. "
                        + "This deployment must NOT fall back to the mock provider.";
            }
            return "AWS Rekognition returned status " + status + " ("
                    + e.getMessage() + "). This is a platform failure and is worth "
                    + "retrying; it is not a statement about the customer.";
        }
        if (e instanceof SdkClientException) {
            return "the AWS Rekognition client could not complete the request ("
                    + e.getMessage() + "). This is a platform failure and is worth "
                    + "retrying; it is not a statement about the customer.";
        }
        return "AWS Rekognition returned a response the worker could not read ("
                + e.getMessage() + "). This is a platform failure; it will not "
                + "succeed on a retry and must be investigated.";
    }
}
