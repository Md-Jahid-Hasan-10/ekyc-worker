package com.ekyc.worker.document;

/**
 * Thrown when a storage backend operation fails.
 *
 * <p>That covers: the store rejecting the write, the store being unreachable, and a
 * response that did not have the shape the backend expected.
 *
 * <p><strong>Why this is separate from {@link DocumentNotFoundException}.</strong> One
 * is "the document is not there" — a definite answer, and the caller decides whether
 * to 404. The other is "the store did not do its job" — an availability problem, and
 * the caller retries or reports an outage. Collapsing them would make a missing
 * document look like an outage.
 */
public class DocumentStorageException extends RuntimeException {

    /**
     * Creates the exception with a message and a cause.
     *
     * @param message what went wrong
     * @param cause   the underlying failure
     */
    public DocumentStorageException(String message, Throwable cause) {
        super(message, cause);
    }

    /**
     * Creates the exception with a message.
     *
     * @param message what went wrong
     */
    public DocumentStorageException(String message) {
        super(message);
    }
}
