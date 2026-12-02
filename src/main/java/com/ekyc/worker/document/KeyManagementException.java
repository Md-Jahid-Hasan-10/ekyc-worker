package com.ekyc.worker.document;

/**
 * Thrown when a key management operation fails.
 *
 * <p>That covers: the KMS rejecting a call (an authorisation failure, an invalid key
 * id, a throttling response), the KMS being unreachable, and a response that did not
 * have the shape the provider expected.
 *
 * <p><strong>Why this is separate from
 * {@link DocumentAuthenticationException}.</strong> The two mean different things and
 * are handled differently:
 *
 * <ul>
 *   <li>a {@code DocumentAuthenticationException} means the bytes did not authenticate —
 *       a tamper attempt or the wrong key. That is a security event.
 *   <li>a {@code KeyManagementException} means the key service did not do its job. That
 *       is an availability problem: the KMS is down, the call was throttled, the
 *       credentials are wrong.
 * </ul>
 *
 * <p>A caller that caught one and treated it as the other would either retry a tamper
 * attempt or fail to report an outage.
 */
public class KeyManagementException extends RuntimeException {

    /**
     * Creates the exception with a message and a cause.
     *
     * @param message what went wrong
     * @param cause   the underlying failure
     */
    public KeyManagementException(String message, Throwable cause) {
        super(message, cause);
    }

    /**
     * Creates the exception with a message.
     *
     * @param message what went wrong
     */
    public KeyManagementException(String message) {
        super(message);
    }
}
