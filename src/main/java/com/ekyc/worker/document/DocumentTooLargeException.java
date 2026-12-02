package com.ekyc.worker.document;

/**
 * Thrown when an upload exceeds the maximum size.
 *
 * <p>The message names the actual size and the limit, because the person reading it
 * is a customer trying to upload an ID document and the useful thing to tell them is
 * how much smaller it has to be.
 *
 * <p><strong>Why it is thrown BEFORE the bytes are read.</strong> See
 * {@link DocumentService#checkUploadSize(long)}. The check takes a length, not the
 * bytes, so the answer arrives before the memory is committed.
 */
public class DocumentTooLargeException extends RuntimeException {

    /**
     * Creates the exception.
     *
     * @param message what went wrong
     */
    public DocumentTooLargeException(String message) {
        super(message);
    }
}
