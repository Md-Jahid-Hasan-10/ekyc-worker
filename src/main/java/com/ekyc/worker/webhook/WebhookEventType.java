package com.ekyc.worker.webhook;

/**
 * The events the platform publishes to the bank.
 *
 * <p><strong>THREE NAMES, AND THE THIRD IS THE ONE THE BANK CARES ABOUT MOST.</strong>
 * MASTER.md task 9.7: "the events published include: case.submitted, case.decided,
 * case.corrected (verdict.corrected is the one the bank cares about most — the bank's first
 * verdict was wrong)".
 *
 * <p>The correction is the one the bank acts on, and it is the one that has to survive the
 * hardest path: it arrives after the bank has already acted on the original verdict, so a
 * corrected delivery that is lost is a customer who was wrongly rejected and nobody told the
 * bank.
 */
public enum WebhookEventType {

    /**
     * The case was submitted and is being assessed.
     */
    CASE_SUBMITTED("case.submitted"),

    /**
     * The case reached a verdict.
     */
    CASE_DECIDED("case.decided"),

    /**
     * The verdict was CORRECTED — the bank's first verdict was wrong.
     *
     * <p>This is the event the bank cares about most, and it is the one the platform must
     * never drop silently.
     */
    CASE_CORRECTED("case.corrected");

    /**
     * The name on the wire.
     *
     * <p>It is the stored value and the header value, so the bank's subscription — which
     * lists event names — and the platform's dispatch always agree on the spelling.
     */
    private final String eventName;

    WebhookEventType(String eventName) {
        this.eventName = eventName;
    }

    /**
     * The event's name on the wire.
     *
     * @return the name
     */
    public String eventName() {
        return eventName;
    }

    /**
     * The event type with a given wire name.
     *
     * @param eventName the wire name
     * @return the type
     * @throws IllegalArgumentException if the name is not one of the three
     */
    public static WebhookEventType fromEventName(String eventName) {
        for (WebhookEventType type : values()) {
            if (type.eventName.equals(eventName)) {
                return type;
            }
        }
        throw new IllegalArgumentException(
                "'" + eventName + "' is not a webhook event type. The platform publishes "
                        + "case.submitted, case.decided and case.corrected, and nothing else — "
                        + "an unrecognised event name is a contract change, not a new event.");
    }
}
