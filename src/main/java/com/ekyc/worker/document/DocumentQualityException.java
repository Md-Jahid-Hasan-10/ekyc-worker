package com.ekyc.worker.document;

import com.ekyc.contracts.domain.ReasonCode;

/**
 * Thrown when an uploaded document fails the quality gate.
 *
 * <p><strong>WHY THIS IS AN EXCEPTION AND NOT A RETURNED ASSESSMENT.</strong> Because the
 * upload either happens or it does not. A method that returned an assessment and let the
 * caller decide would put the decision in the caller's hands, and the caller is the API
 * layer — a place where a missing check is easy. Throwing makes the gate the last thing
 * that can happen before the bytes are stored, and the rejection is not something a
 * caller can forget to handle.
 *
 * <p><strong>WHY THE REASON CODE IS DOCUMENT_QUALITY_FAILED AND NOT THE SUB-REASON.</strong>
 * Because the umbrella code is the bank's stable identifier: it is what a bank's
 * dashboards, rules and reports are written against, and it must not change when the
 * gate's diagnosis becomes more specific. The SPECIFIC reason — {@code TOO_DARK},
 * {@code GLARE} and so on — travels beside it as {@link #reason()}, for the reviewer
 * reading the finding and for the customer-facing message that says what to fix.
 *
 * <p><strong>WHY THE DETAIL IS CUSTOMER-SAFE.</strong> Because this message is shown to
 * the customer. It says what is wrong with the photograph and what to do about it, and it
 * says nothing about the platform: no internal identifiers, no thresholds, no metric
 * values. The thresholds are the platform's business, and a customer told "your mean
 * luminance was 26" learns nothing useful and learns something they could use to probe
 * the gate.
 */
public class DocumentQualityException extends RuntimeException {

    /**
     * The specific reason the capture failed.
     */
    private final QualityGate.QualityFailureReason reason;

    /**
     * Creates the exception.
     *
     * @param reason the specific reason the capture failed
     * @param detail the customer-facing message, saying what to fix
     */
    public DocumentQualityException(QualityGate.QualityFailureReason reason, String detail) {
        super(detail);
        this.reason = reason;
    }

    /**
     * The specific reason the capture failed.
     *
     * @return the reason
     */
    public QualityGate.QualityFailureReason reason() {
        return reason;
    }

    /**
     * The umbrella reason code.
     *
     * <p>Always {@link ReasonCode#DOCUMENT_QUALITY_FAILED}. The specific reason is
     * {@link #reason()}.
     *
     * @return the reason code
     */
    public ReasonCode reasonCode() {
        return ReasonCode.DOCUMENT_QUALITY_FAILED;
    }
}
