package com.ekyc.worker.document;

/**
 * Thrown when a document's ciphertext does not authenticate.
 *
 * <p><strong>What it means.</strong> The GCM tag did not match. That is one of three
 * things, and the caller cannot tell which from the exception:
 *
 * <ul>
 *   <li>the stored bytes were altered — a tamper attempt;
 *   <li>the wrong data key was used — a bug, or the wrong tenant's key;
 *   <li>the ciphertext, tag and IV do not belong together — a row assembled wrongly.
 * </ul>
 *
 * <p><strong>Why the three are not distinguished.</strong> A caller that could tell
 * "the key was wrong" from "the bytes were altered" would learn something about the
 * platform's internals from an error message. The distinction has no operational use
 * — every case is "this document cannot be served" — and it has a security cost, so
 * the exception carries one message for all three.
 *
 * <p>This is a checked exception rather than an unchecked one on purpose. A decryption
 * that fails to authenticate is not a programming error that should be swallowed by a
 * {@code catch (RuntimeException)} further up; it is a security event that must be
 * handled, counted and reported.
 */
public class DocumentAuthenticationException extends RuntimeException {

    /**
     * Creates the exception with a message and a cause.
     *
     * @param message what went wrong, in terms that do not distinguish the causes
     * @param cause   the underlying JCE failure
     */
    public DocumentAuthenticationException(String message, Throwable cause) {
        super(message, cause);
    }

    /**
     * Creates the exception with a message.
     *
     * @param message what went wrong, in terms that do not distinguish the causes
     */
    public DocumentAuthenticationException(String message) {
        super(message);
    }
}
