package com.ekyc.worker.notification;

import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.services.sesv2.model.AccountSuspendedException;
import software.amazon.awssdk.services.sesv2.model.BadRequestException;
import software.amazon.awssdk.services.sesv2.model.LimitExceededException;
import software.amazon.awssdk.services.sesv2.model.MailFromDomainNotVerifiedException;
import software.amazon.awssdk.services.sesv2.model.MessageRejectedException;
import software.amazon.awssdk.services.sesv2.model.SendingPausedException;
import software.amazon.awssdk.services.sesv2.model.TooManyRequestsException;

/**
 * Turns an Amazon SES failure into a {@link NotificationProviderFailure}.
 *
 * <p><strong>WHY THIS EXISTS AS A SEPARATE CLASS.</strong> Because the mapping is where
 * task 10.4's requirement lives — "a number that cannot be delivered, an invalid number,
 * a provider outage. Each maps to a specific reason code" — and because the mapping is
 * the part most worth testing in isolation, away from the SDK's network.
 *
 * <p><strong>AND WHY THE SES v2 API IS WHAT MAKES THIS MAPPING POSSIBLE AT ALL.</strong>
 * Because the SES v2 API MODELS its failures as distinct Java types, so the mapping is a
 * type test and cannot be mis-parsed. The SES v1 API has no modelled throttling
 * exception at all — it returns the raw error code {@code "Throttling"}, which surfaces
 * as a generic service exception whose only distinguishing feature is a STRING. A
 * string is a thing you can typo, and a typo in a string is a throttle recorded as a
 * rejection, which is exactly the bug this requirement exists to prevent.
 *
 * <p><strong>WHY THE ORDER OF THE TESTS MATTERS.</strong> Because every one of these is
 * a service exception, and a broader catch placed above a narrower one would swallow the
 * specific kind. The narrow types are tested first, and the broad ones last.
 */
final class SesFailures {

    /**
     * The fragment SES uses in a rejection message when the SENDER rate limit was hit.
     *
     * <p><strong>WHY A STRING MATCH IS NEEDED HERE, AND WHY IT IS THE ONLY ONE.</strong>
     * Because SES reports a THROTTLED send and a REJECTED address under the SAME error
     * code — {@code MessageRejected} — and distinguishes them only in the message text.
     * "Maximum sending rate exceeded" and "Email address is not verified" are both
     * {@code MessageRejected}. There is no typed enum for the sub-cause; the SDK's
     * {@code MessageRejectedException} carries no structured payload beyond the inherited
     * service-exception fields.
     *
     * <p>So the throttle/rejection distinction has to be made on the text. It is
     * best-effort — AWS does not guarantee the exact wording — which is why the
     * permanent-rejection fallback below it is kept. Getting this wrong in the SAFE
     * direction matters: a throttle misread as a rejection is not retried when it
     * should be, which costs a customer a message. The other direction — a rejection
     * misread as a throttle — would retry a bad address forever, so the fallback leans
     * towards rejection.
     */
    private static final String RATE_LIMIT_FRAGMENT = "Maximum sending rate exceeded";

    /**
     * The fragment SES uses in a rejection message when the DAILY quota was hit.
     */
    private static final String QUOTA_FRAGMENT = "Daily message quota exceeded";

    /**
     * Not instantiable.
     */
    private SesFailures() {
    }

    /**
     * Maps an SDK failure to a provider failure kind.
     *
     * @param e the failure
     * @return the kind
     */
    static NotificationProviderFailure kindOf(Exception e) {
        // A THROTTLE. The request was refused because the platform was busy, not
        // because the message was bad.
        if (e instanceof TooManyRequestsException) {
            return NotificationProviderFailure.THROTTLED;
        }

        // THE DAILY QUOTA, which is not a throttle — it clears tomorrow, not in
        // seconds, so it is a different operational problem.
        if (e instanceof LimitExceededException) {
            return NotificationProviderFailure.QUOTA_EXCEEDED;
        }

        // A REJECTED MESSAGE. The message or the address was refused.
        //
        // The rate limit is checked inside here because SES reports it under this
        // error code too.
        if (e instanceof MessageRejectedException) {
            String message = errorMessageOf(e);
            if (message.contains(RATE_LIMIT_FRAGMENT)) {
                return NotificationProviderFailure.THROTTLED;
            }
            if (message.contains(QUOTA_FRAGMENT)) {
                return NotificationProviderFailure.QUOTA_EXCEEDED;
            }
            return NotificationProviderFailure.INVALID_RECIPIENT;
        }

        // A MALFORMED REQUEST — our fault, not the recipient's.
        if (e instanceof BadRequestException) {
            return NotificationProviderFailure.MALFORMED_RESPONSE;
        }

        // THE SENDER IDENTITY IS NOT VERIFIED, THE ACCOUNT IS SUSPENDED, OR SENDING
        // IS PAUSED. Every one of these is a deployment problem, and no retry fixes
        // any of them.
        if (e instanceof MailFromDomainNotVerifiedException) {
            return NotificationProviderFailure.CONFIGURATION;
        }
        if (e instanceof AccountSuspendedException) {
            return NotificationProviderFailure.CONFIGURATION;
        }
        if (e instanceof SendingPausedException) {
            return NotificationProviderFailure.CONFIGURATION;
        }

        // A CLIENT-SIDE FAILURE: the request never reached SES, or the response never
        // came back. That is a transient condition — a dropped connection, a DNS
        // failure, a timeout — and it is worth retrying.
        //
        // It is ALSO where missing credentials and a missing region land, because the
        // SDK raises those as client exceptions. Both are configuration problems
        // rather than transient ones, and both are worth distinguishing: a deployment
        // with no credentials will fail the same way on every retry, forever.
        if (e instanceof SdkClientException) {
            String message = e.getMessage() == null ? "" : e.getMessage();
            if (message.contains("credentials") || message.contains("region")) {
                return NotificationProviderFailure.CONFIGURATION;
            }
            return NotificationProviderFailure.TRANSIENT;
        }

        // A SERVER-SIDE SERVICE FAILURE.
        if (e instanceof AwsServiceException service) {
            int status = service.statusCode();
            if (status == 429) {
                return NotificationProviderFailure.THROTTLED;
            }
            if (status >= 500) {
                return NotificationProviderFailure.TRANSIENT;
            }
            if (status == 401 || status == 403) {
                return NotificationProviderFailure.CONFIGURATION;
            }
            if (status == 400) {
                return NotificationProviderFailure.INVALID_RECIPIENT;
            }
            if (status == 404) {
                return NotificationProviderFailure.CONFIGURATION;
            }
            if (service.isThrottlingException()) {
                return NotificationProviderFailure.THROTTLED;
            }
            return NotificationProviderFailure.TRANSIENT;
        }

        // ANYTHING ELSE IS A RESPONSE WE CANNOT UNDERSTAND.
        //
        // This is the last resort, and it is deliberately not "TRANSIENT": a shape we
        // cannot parse will not parse on a retry either, and calling it transient would
        // put it in a retry loop that never succeeds.
        return NotificationProviderFailure.MALFORMED_RESPONSE;
    }

    /**
     * The provider's own wording for the failure.
     *
     * @param e the failure
     * @return the message
     */
    static String messageOf(Exception e) {
        return errorMessageOf(e);
    }

    /**
     * The provider's error message, which is where SES puts the reason.
     *
     * <p>The null guard is required: {@code awsErrorDetails()} is null on an exception
     * that was constructed locally rather than parsed from a response.
     *
     * @param e the failure
     * @return the message, possibly empty
     */
    private static String errorMessageOf(Exception e) {
        if (e instanceof AwsServiceException service
                && service.awsErrorDetails() != null
                && service.awsErrorDetails().errorMessage() != null) {
            return service.awsErrorDetails().errorMessage();
        }
        return e.getMessage() == null ? "" : e.getMessage();
    }
}
