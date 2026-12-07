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
 */
public class NotificationDeliveryException extends RuntimeException {

    /**
     * Creates the exception.
     *
     * @param message the provider's reason, safe to log
     */
    public NotificationDeliveryException(String message) {
        super(message);
    }

    /**
     * Creates the exception.
     *
     * @param message the provider's reason, safe to log
     * @param cause   the underlying failure
     */
    public NotificationDeliveryException(String message, Throwable cause) {
        super(message, cause);
    }
}
