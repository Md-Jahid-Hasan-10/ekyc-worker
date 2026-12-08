package com.ekyc.worker.notification;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.SocketTimeoutException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.awscore.exception.AwsErrorDetails;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.services.sesv2.model.AccountSuspendedException;
import software.amazon.awssdk.services.sesv2.model.BadRequestException;
import software.amazon.awssdk.services.sesv2.model.LimitExceededException;
import software.amazon.awssdk.services.sesv2.model.MailFromDomainNotVerifiedException;
import software.amazon.awssdk.services.sesv2.model.MessageRejectedException;
import software.amazon.awssdk.services.sesv2.model.SendingPausedException;
import software.amazon.awssdk.services.sesv2.model.TooManyRequestsException;

/**
 * Proves the SES failure mapping.
 *
 * <p><strong>WHY THIS FILE EXISTS SEPARATELY.</strong> Because the mapping is where
 * MASTER.md task 10.4's requirement lives — "a number that cannot be delivered, an
 * invalid number, a provider outage. Each maps to a specific reason code" — and because
 * it is the part that cannot be reached from an integration test without a live AWS
 * account.
 *
 * <p><strong>AND WHY IT IS THE KIND, NOT THE MESSAGE, THAT IS ASSERTED.</strong> Because
 * the kind is the thing that decides what happens next: retry it, or page someone. A
 * test that asserted on the message text would pass even if the kind were wrong.
 */
class SesFailuresTest {

    @Test
    @DisplayName("a throttle is a throttle, not a rejection")
    void aThrottleIsAThrottleNotARejection() {
        assertThat(SesFailures.kindOf(
                TooManyRequestsException.builder().message("slow down").build()))
                .as("a rate limit is a platform problem, and retrying it is correct")
                .isEqualTo(NotificationProviderFailure.THROTTLED);
    }

    @Test
    @DisplayName("the daily quota is not the same failure as a throttle")
    void theDailyQuotaIsNotTheSameFailureAsAThrottle() {
        // THEY LOOK SIMILAR AND THEY ARE NOT.
        //
        // A throttle clears in seconds. A daily quota clears when the quota resets —
        // tomorrow. An operator told "throttled" retries; an operator told "quota
        // exceeded" stops, because retrying a quota is how a channel burns money
        // sending into a limit that will not move.
        assertThat(SesFailures.kindOf(
                LimitExceededException.builder().message("daily quota").build()))
                .isEqualTo(NotificationProviderFailure.QUOTA_EXCEEDED);
    }

    @Test
    @DisplayName("an unverified address is an invalid recipient")
    void anUnverifiedAddressIsAnInvalidRecipient() {
        assertThat(SesFailures.kindOf(MessageRejectedException.builder()
                .message("Email address is not verified. The following identities failed "
                        + "the check in region ap-southeast-1: no-reply@bank.bd")
                .build()))
                .as("the address cannot receive mail, and it will fail again the same "
                        + "way on every retry")
                .isEqualTo(NotificationProviderFailure.INVALID_RECIPIENT);
    }

    @Test
    @DisplayName("a rate limit reported as a rejection is still a throttle")
    void aRateLimitReportedAsARejectionIsStillAThrottle() {
        // THE CASE THAT NEEDS THE STRING MATCH.
        //
        // SES reports BOTH "Maximum sending rate exceeded" and "Email address is not
        // verified" under the SAME error code — MessageRejected — and distinguishes
        // them only in the message text. There is no typed sub-cause. So the mapping
        // has to look at the text.
        MessageRejectedException throttled = MessageRejectedException.builder()
                .message("Maximum sending rate exceeded")
                .awsErrorDetails(AwsErrorDetails.builder()
                        .errorMessage("Maximum sending rate exceeded")
                        .build())
                .build();

        assertThat(SesFailures.kindOf(throttled))
                .as("a rate limit recorded as a permanent rejection means the message is "
                        + "never retried, and the customer never gets it")
                .isEqualTo(NotificationProviderFailure.THROTTLED);
    }

    @Test
    @DisplayName("a daily quota reported as a rejection is a quota")
    void aDailyQuotaReportedAsARejectionIsAQuota() {
        MessageRejectedException quota = MessageRejectedException.builder()
                .message("Daily message quota exceeded")
                .awsErrorDetails(AwsErrorDetails.builder()
                        .errorMessage("Daily message quota exceeded")
                        .build())
                .build();

        assertThat(SesFailures.kindOf(quota))
                .isEqualTo(NotificationProviderFailure.QUOTA_EXCEEDED);
    }

    @Test
    @DisplayName("a malformed request is our fault, not the recipient's")
    void aMalformedRequestIsOurFaultNotTheRecipients() {
        assertThat(SesFailures.kindOf(
                BadRequestException.builder().message("bad request").build()))
                .as("the request we built was wrong, so the recipient is not at fault "
                        + "and no retry will fix it")
                .isEqualTo(NotificationProviderFailure.MALFORMED_RESPONSE);
    }

    @Test
    @DisplayName("an unverified sender is a configuration failure")
    void anUnverifiedSenderIsAConfigurationFailure() {
        assertThat(SesFailures.kindOf(MailFromDomainNotVerifiedException.builder()
                .message("domain not verified").build()))
                .as("the deployment's sender is not verified in this region, and no "
                        + "retry will fix it — an operator has to")
                .isEqualTo(NotificationProviderFailure.CONFIGURATION);
    }

    @Test
    @DisplayName("a suspended account is a configuration failure")
    void aSuspendedAccountIsAConfigurationFailure() {
        assertThat(SesFailures.kindOf(AccountSuspendedException.builder()
                .message("suspended").build()))
                .isEqualTo(NotificationProviderFailure.CONFIGURATION);
    }

    @Test
    @DisplayName("paused sending is a configuration failure")
    void pausedSendingIsAConfigurationFailure() {
        assertThat(SesFailures.kindOf(SendingPausedException.builder()
                .message("paused").build()))
                .isEqualTo(NotificationProviderFailure.CONFIGURATION);
    }

    @Test
    @DisplayName("a network failure is transient")
    void aNetworkFailureIsTransient() {
        assertThat(SesFailures.kindOf(SdkClientException.builder()
                .message("connection reset").build()))
                .as("the request never reached AWS, so the message was never refused "
                        + "on its merits")
                .isEqualTo(NotificationProviderFailure.TRANSIENT);
    }

    @Test
    @DisplayName("missing credentials are a configuration failure, not a transient one")
    void missingCredentialsAreAConfigurationFailureNotATransientOne() {
        // THE DISTINCTION THAT MATTERS MOST.
        //
        // A deployment with no credentials fails the SAME way on every retry, forever.
        // Calling that transient puts it in a retry loop that never succeeds, and
        // buries the actual problem — a missing instance role — under a stream of
        // retries.
        SdkClientException noCredentials = SdkClientException.builder()
                .message("Unable to load credentials from any of the providers in the "
                        + "chain")
                .cause(new IllegalStateException("no credentials"))
                .build();

        assertThat(SesFailures.kindOf(noCredentials))
                .isEqualTo(NotificationProviderFailure.CONFIGURATION);
    }

    @Test
    @DisplayName("a missing region is a configuration failure")
    void aMissingRegionIsAConfigurationFailure() {
        SdkClientException noRegion = SdkClientException.builder()
                .message("Unable to load region from any of the providers in the chain")
                .build();

        assertThat(SesFailures.kindOf(noRegion))
                .isEqualTo(NotificationProviderFailure.CONFIGURATION);
    }

    @Test
    @DisplayName("an unknown failure is not transient")
    void anUnknownFailureIsNotTransient() {
        assertThat(SesFailures.kindOf(new SocketTimeoutException("timed out")))
                .as("anything else is a response shape we do not understand, and it will "
                        + "not parse on a retry either — calling it transient puts it in "
                        + "a retry loop that never succeeds")
                .isEqualTo(NotificationProviderFailure.MALFORMED_RESPONSE);
    }

    @Test
    @DisplayName("a rejection with NO error details is still a rejection")
    void aRejectionWithNoErrorDetailsIsStillARejection() {
        // THE NULL GUARD.
        //
        // `awsErrorDetails()` is null on an exception that was constructed locally
        // rather than parsed from a response, so the message extraction has to survive
        // it. Without the guard this would throw a NullPointerException while handling
        // a failure — which turns a recorded FAILED send into a crashed worker.
        MessageRejectedException noDetails = MessageRejectedException.builder()
                .message("something went wrong")
                .build();

        assertThat(SesFailures.kindOf(noDetails))
                .isEqualTo(NotificationProviderFailure.INVALID_RECIPIENT);
        assertThat(SesFailures.messageOf(noDetails))
                .as("the message extraction must not throw when there are no error details")
                .isEqualTo("something went wrong");
    }
}
