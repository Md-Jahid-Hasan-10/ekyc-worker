package com.ekyc.worker.document.mrz;

/**
 * Why an MRZ failed to parse, or failed a check digit.
 *
 * <p><strong>Why these are codes and not messages.</strong> MASTER.md task 8.9 says
 * a field whose check digit does not match "must be reported as a validation FAILURE
 * with a specific reason code — not silently ignored". The reason code is the point:
 * a caller decides what to DO about the failure from the code, and the codes are
 * part of the platform's contract with whoever consumes them.
 *
 * <p>Two things follow from that, and both are load-bearing:
 *
 * <ul>
 *   <li>The code distinguishes <em>which</em> check digit failed. "The MRZ is invalid"
 *       is not actionable; "the date of expiry's check digit does not match" is. A
 *       scanner that garbles a line of type produces a different code from a
 *       forger who edits a date, and the operator needs to be able to tell them
 *       apart.</li>
 *   <li>The code distinguishes a structural problem — the MRZ is not shaped like an
 *       MRZ — from a cryptographic one. A structural failure means the OCR or the
 *       cropping is wrong, which is an operator's problem. A check-digit failure
 *       means the document is suspect, which is a risk decision. Collapsing the two
 *       would make the first look like the second.</li>
 * </ul>
 *
 * <p>Every code carries a {@link #isRetryable()} flag, because "the OCR misread
 * this line" and "somebody forged this passport" call for opposite responses: the
 * first wants a rescan, the second wants an alert.
 */
public enum MrzValidationCode {

    /**
     * The MRZ text is not a recognised shape: wrong number of lines, or a line of the
     * wrong length.
     *
     * <p>Retryable — this is an OCR or cropping problem, not a document problem.
     */
    MALFORMED_MRZ(true),

    /**
     * The MRZ contains a character that ICAO 9303 does not permit.
     *
     * <p>Retryable — the permitted set is A-Z, 0-9, the space and the {@code <}
     * filler.
     */
    ILLEGAL_CHARACTER(true),

    /**
     * The document's composite check digit does not match.
     *
     * <p>On a TD3 the composite covers positions 1-10, 14-20 and 22-43 of
     * line 2; on a TD1 it covers the document number, the optional data and the
     * dates. A TD1's optional data has no check digit of its own, so this code
     * is the only signal that a TD1's optional data was altered.
     */
    DOCUMENT_CHECK_DIGIT_MISMATCH(false),

    /**
     * The passport or document number's check digit does not match.
     */
    DOCUMENT_NUMBER_CHECK_DIGIT_MISMATCH(false),

    /**
     * The date of birth's check digit does not match.
     */
    DATE_OF_BIRTH_CHECK_DIGIT_MISMATCH(false),

    /**
     * The date of expiry's check digit does not match.
     */
    DATE_OF_EXPIRY_CHECK_DIGIT_MISMATCH(false),

    /**
     * The optional personal number's check digit does not match.
     *
     * <p>Only present on a TD3, which has a personal number field with a check
     * digit of its own. A TD1 has no such field: its personal number travels in
     * the optional data, which is covered by the composite instead.
     */
    PERSONAL_NUMBER_CHECK_DIGIT_MISMATCH(false),

    /**
     * The document type in the header is not one this parser understands.
     *
     * <p>Retryable — the right characters may have been read from the wrong part
     * of the document.
     */
    UNSUPPORTED_DOCUMENT_TYPE(true),

    /**
     * A date in the MRZ is not a real calendar date.
     *
     * <p>Retryable — this is what a misread digit looks like. The 31st of
     * February is not evidence of forgery; it is evidence of a bad read.
     */
    INVALID_DATE(true);

    private final boolean retryable;

    MrzValidationCode(boolean retryable) {
        this.retryable = retryable;
    }

    /**
     * Whether a failure with this code suggests reading the document again.
     *
     * <p>A retryable code means the parser is probably looking at the wrong
     * pixels; a non-retryable one means the document itself is inconsistent. The
     * distinction matters because the platform's response is different: a rescan
     * request versus a risk flag.
     *
     * @return {@code true} if the failure is likely a reading error
     */
    public boolean isRetryable() {
        return retryable;
    }
}
