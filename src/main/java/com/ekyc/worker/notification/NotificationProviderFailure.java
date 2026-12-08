package com.ekyc.worker.notification;

/**
 * Why a notification provider refused a message.
 *
 * <p><strong>WHY THESE KINDS ARE SPECIFIC RATHER THAN "FAILED".</strong> MASTER.md task
 * 10.4: "Also handle the delivery failure modes: a number that cannot be delivered, an
 * invalid number, a provider outage. Each maps to a specific reason code."
 *
 * <p>And it matters operationally, not just on paper. Three failures that all collapse
 * into "FAILED" need three different responses:
 *
 * <ul>
 *   <li>an <strong>INVALID_RECIPIENT</strong> is a DATA problem — the customer's phone
 *       number or email address is wrong, and it will be wrong again on the next
 *       attempt. Retrying it forever is how a notification channel ends up in a retry
 *       loop that never succeeds.</li>
 *   <li>a <strong>THROTTLED</strong> or <strong>TRANSIENT</strong> failure is a PLATFORM
 *       problem — the message was fine and the provider was busy or briefly down. This
 *       is worth retrying.</li>
 *   <li>a <strong>CONFIGURATION</strong> failure is a DEPLOYMENT problem — the sender
 *       identity is not verified, the credentials are wrong, the account is suspended.
 *       Retrying it never succeeds, and it is the failure an operator has to be paged
 *       about.</li>
 * </ul>
 *
 * <p>So the kinds are the difference between "retry this" and "page someone", and the
 * whole reason the requirement asks for specific reason codes.
 */
public enum NotificationProviderFailure {

    /**
     * The provider throttled the request.
     *
     * <p>A rate limit or a burst limit was hit. The message was not refused on its
     * merits; it was asked to wait. Worth retrying.
     */
    THROTTLED,

    /**
     * The provider's daily or monthly quota is exhausted.
     *
     * <p>Distinct from {@link #THROTTLED} because the recovery is different: a throttle
     * clears in seconds, a quota clears when the quota resets — and a quota that resets
     * tomorrow is not a reason to keep retrying tonight.
     */
    QUOTA_EXCEEDED,

    /**
     * The recipient's address is not deliverable.
     *
     * <p>The number is invalid, the email address does not exist, or the provider
     * refused the destination. It will fail again the same way, so it must not be
     * retried indefinitely.
     */
    INVALID_RECIPIENT,

    /**
     * The provider is temporarily unable to deliver.
     *
     * <p>A 5xx, a dropped connection, a timeout. The message may be perfectly good.
     * Worth retrying.
     */
    TRANSIENT,

    /**
     * The deployment itself is wrong.
     *
     * <p>Unverified sender, suspended account, wrong region, missing credentials. No
     * retry will fix it; an operator has to.
     */
    CONFIGURATION,

    /**
     * The provider's response could not be understood.
     *
     * <p>A shape this code does not recognise. Deliberately NOT transient: a response
     * we cannot parse will not parse on a retry either, and calling it transient would
     * put it in a retry loop that never succeeds.
     */
    MALFORMED_RESPONSE
}
