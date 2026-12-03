package com.ekyc.worker.ocr;

/**
 * Thrown when the OCR engine could not read the image at all.
 *
 * <p><strong>WHY THIS IS AN EXCEPTION AND NOT AN EMPTY RESULT.</strong> Because "the image
 * is not an image" and "the image is a document with nothing on it" are different
 * failures and the pipeline has to tell them apart.
 *
 * <ul>
 *   <li>An <strong>empty result</strong> means the engine read the image and found no
 *       fields. That is a legitimate outcome — the customer photographed the wrong side,
 *       or a document we do not support yet. The right response is to show the customer
 *       an empty review screen and let them type the values in.</li>
 *   <li>An <strong>exception</strong> means the bytes could not be decoded as an image
 *       at all: the upload was truncated, or it was a PDF, or it was a video. There is
 *       nothing to review. The right response is to refuse the upload.</li>
 * </ul>
 *
 * <p>Collapsing the second into the first would mean a corrupt upload produces a
 * customer staring at a blank form, and the real error — "this file is not an image" —
 * is never surfaced.
 */
public class OcrException extends RuntimeException {

    /**
     * Creates an exception.
     *
     * @param message what went wrong
     */
    public OcrException(String message) {
        super(message);
    }

    /**
     * Creates an exception.
     *
     * @param message what went wrong
     * @param cause the underlying cause
     */
    public OcrException(String message, Throwable cause) {
        super(message, cause);
    }
}
