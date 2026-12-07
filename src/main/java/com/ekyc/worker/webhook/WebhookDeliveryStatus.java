package com.ekyc.worker.webhook;

/**
 * A delivery's status.
 *
 * <p><strong>THREE VALUES, AND THE MIDDLE ONE IS NOT "SENT".</strong>
 *
 * <ul>
 *   <li>{@link #PENDING} — the delivery is queued and has not yet been accepted by the bank.
 *       A delivery waiting for its next attempt is PENDING.</li>
 *   <li>{@link #DELIVERED} — the bank ACCEPTED it. A 2xx.</li>
 *   <li>{@link #FAILED} — the delivery exhausted the retry schedule and its payload is in the
 *       DLT.</li>
 * </ul>
 *
 * <p>The distinction that matters is between DELIVERED and everything else. A status
 * vocabulary that could not tell "the bank accepted this" from "we tried and the bank refused"
 * would let a bank read "we told you" on a delivery that never landed — and a bank that acts on
 * that tells its customer a decision was communicated when it was not.
 */
public enum WebhookDeliveryStatus {

    /**
     * Queued, or awaiting the next attempt.
     */
    PENDING("PENDING"),

    /**
     * The bank accepted the delivery.
     */
    DELIVERED("DELIVERED"),

    /**
     * The delivery exhausted the retry schedule. Its payload is in the DLT.
     */
    FAILED("FAILED");

    /**
     * The stored value.
     */
    private final String storedValue;

    WebhookDeliveryStatus(String storedValue) {
        this.storedValue = storedValue;
    }

    /**
     * The value stored in the database.
     *
     * @return the stored value
     */
    public String storedValue() {
        return storedValue;
    }

    /**
     * Whether this status is terminal — the delivery will not be attempted again.
     *
     * @return {@code true} for DELIVERED and FAILED
     */
    public boolean isTerminal() {
        return this != PENDING;
    }
}
