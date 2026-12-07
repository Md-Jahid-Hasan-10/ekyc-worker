package com.ekyc.worker.notification;

/**
 * What happened to a notification.
 *
 * <p><strong>WHY THERE ARE TWO SKIPPED VALUES AND WHY THEY MUST NOT BE COLLAPSED.</strong>
 * MASTER.md task 9.6: "The two SKIPPED values matter: SKIPPED_DISABLED means the bank's
 * toggle turned this channel off (we deliberately did not notify); SKIPPED_NO_ADDRESS means
 * the channel was enabled but the session had no address for it. They are different
 * operational facts and must not be collapsed into FAILED."
 *
 * <p>They are different facts because they are different FAILURES OF DIFFERENT OWNERS:
 *
 * <ul>
 *   <li>{@code SKIPPED_DISABLED} — a DECISION was taken. Somebody chose this. The bank asked
 *       us not to notify, and we did not. There is nothing to fix.</li>
 *   <li>{@code SKIPPED_NO_ADDRESS} — a MISTAKE or a GAP. The channel was enabled, so somebody
 *       expected a message, and there was nowhere to send it. This is an operational fault:
 *       either the customer never gave an address, or the address was never verified.</li>
 * </ul>
 *
 * <p>Collapsing them into one status — or into {@code FAILED} — would make a bank asking
 * "why did my customer not get told?" unable to tell "we were told not to" from "we could
 * not". One of those is the bank being obeyed and the other is the bank being let down, and
 * they call for completely different responses.
 *
 * <p><strong>AND NEITHER MAY BE COLLAPSED INTO FAILED.</strong> A FAILED row says a provider
 * was called and the send did not succeed. A SKIPPED row says no provider was called at
 * all. The two differ in whether a third party's system holds a copy of the message, which is
 * the question a data-protection review actually asks.
 */
public enum NotificationStatus {

    /** The provider accepted the message. */
    SENT,

    /** The provider was called and the send did not succeed. */
    FAILED,

    /**
     * The channel was enabled, but there was no deliverable address.
     *
     * <p>Either the session never captured an address for this channel, or it captured one
     * that was never OTP-verified. Both are treated identically, and both are a
     * {@code SKIPPED} rather than a {@code FAILED} — nothing was sent, so nothing failed.
     */
    SKIPPED_NO_ADDRESS,

    /**
     * The bank's toggle turned this channel off.
     *
     * <p>We deliberately did not notify. This is the switch doing its job.
     */
    SKIPPED_DISABLED;

    /**
     * Whether a provider was actually called for a row with this status.
     *
     * <p><strong>WHY THIS IS ON THE ENUM AND NOT ONLY IN THE SERVICE.</strong> Because the
     * rule it expresses — "a row claiming a provider produced a send that never happened is
     * a false provenance claim" — has to hold at the STORAGE layer. The service uses this to
     * decide whether to name a provider, and the database's CHECK constraint
     * ({@code notification_log_provider_provenance}) uses the same rule to refuse a row that
     * contradicts it. One rule, two enforcement points, and the enum is where it is written
     * down once.
     *
     * @return {@code true} when a provider was called
     */
    public boolean providerWasCalled() {
        return this == SENT || this == FAILED;
    }

    /**
     * The stored form.
     *
     * @return the status's stored name
     */
    public String storedValue() {
        return name();
    }
}
