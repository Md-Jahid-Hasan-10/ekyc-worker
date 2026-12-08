package com.ekyc.worker.notification;

/**
 * The provider could not accept a message.
 *
 * <p><strong>WHY THIS IS AN EXCEPTION AND NOT A RETURNED STATUS.</strong> Because a
 * provider that cannot reach its network is a FAILURE, and a failure is an exceptional
 * condition of the transport — not a normal outcome the caller is expected to handle on
 * every call. The service catches it and turns it into a {@code FAILED} log row, which is
 * what the caller actually cares about.
 *
 * <p><strong>WHY THE MESSAGE IS SAFE TO LOG.</strong> It carries the provider's reason
 * (a timeout, a rejected number, an outage) and NEVER the body. The body is a customer's
 * message about their KYC decision, and a provider's error message sometimes quotes what
 * it was trying to send — which would put a customer notification into the worker's log
 * lines.
 *
 * <p><strong>AND WHY IT CARRIES A FAILURE KIND.</strong> Because MASTER.md task 10.4
 * requires that "a number that cannot be delivered, an invalid number, a provider
 * outage" each map to "a specific reason code", and because an operator reading a log
 * line that says only "the provider refused the message" cannot tell whether to retry
 * the send or to phone the bank. The kind is the specific reason code; the message is
 * the provider's own wording, which goes into the log next to it.
 */
public class NotificationDeliveryException extends RuntimeException {

    /**
     * The kind of failure.
     */
    private final NotificationProviderFailure failure;

    /**
     * Creates the exception.
     *
     * @param message the provider's reason, safe to log
     */
    public NotificationDeliveryException(String message) {
        this(message, NotificationProviderFailure.TRANSIENT, null);
    }

    /**
     * Creates the exception.
     *
     * @param message the provider's reason, safe to log
     * @param cause   the underlying failure
     */
    public NotificationDeliveryException(String message, Throwable cause) {
        this(message, NotificationProviderFailure.TRANSIENT, cause);
    }

    /**
     * Creates the exception.
     *
     * @param message the provider's reason, safe to log
     * @param failure the kind of failure
     */
    public NotificationDeliveryException(String message,
                                         NotificationProviderFailure failure) {
        this(message, failure, null);
    }

    /**
     * Creates the exception.
     *
     * @param message the provider's reason, safe to log
     * @param failure the kind of failure
     * @param cause   the underlying failure
     */
    public NotificationDeliveryException(String message,
                                         NotificationProviderFailure failure,
                                         Throwable cause) {
        super(message, cause);
        this.failure = failure == null
                ? NotificationProviderFailure.TRANSIENT
                : failure;
    }

    /**
     * The kind of failure.
     *
     * @return the kind
     */
    public NotificationProviderFailure failure() {
        return failure;
    }
}
