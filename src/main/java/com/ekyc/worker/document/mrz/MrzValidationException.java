package com.ekyc.worker.document.mrz;

/**
 * Thrown when an MRZ cannot be parsed, or when a check digit does not match.
 *
 * <p>The {@link MrzValidationCode} on the exception is the machine-readable answer;
 * the message is for the log and for the person reading it.
 */
public class MrzValidationException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final MrzValidationCode code;

    /**
     * Creates a failure with a code and a human-readable message.
     *
     * @param code    why the MRZ failed
     * @param message what failed, in words
     */
    public MrzValidationException(MrzValidationCode code, String message) {
        super(message);
        this.code = code;
    }

    /**
     * Creates a failure with a code and a human-readable message and a cause.
     *
     * @param code    why the MRZ failed
     * @param message what failed, in words
     * @param cause   the underlying failure
     */
    public MrzValidationException(MrzValidationCode code, String message, Throwable cause) {
        super(message, cause);
        this.code = code;
    }

    /**
     * The reason the MRZ failed.
     *
     * @return the validation code
     */
    public MrzValidationCode code() {
        return code;
    }
}
