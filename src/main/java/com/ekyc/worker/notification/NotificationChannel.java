package com.ekyc.worker.notification;

/**
 * The channel a notification goes out on.
 *
 * <p><strong>WHY BRANCH IS A CHANNEL AND NOT A RECIPIENT TYPE.</strong> Because the branch
 * alert and the customer decision are the same KIND of thing operationally — a message that
 * must be delivered and must be logged — and they differ only in who receives it and in
 * whether it can be switched off. Making BRANCH a channel means the same log table records
 * both, and the same audit event covers both, so an operator asking "was this branch told?"
 * reads one table.
 *
 * <p><strong>AND WHY THE BRANCH ALERT IS NOT TOGGLEABLE IS NOT ENFORCED HERE.</strong> It is
 * enforced by the DATABASE — {@code CONSTRAINT branch_alerts_are_operational CHECK
 * (branch_alerts_enabled)} in the API's {@code client.notification_preferences} table — and by
 * the service, which never consults that column for a branch alert at all. The enum simply
 * records that a BRANCH notification exists and that it is always sent.
 */
public enum NotificationChannel {

    /** Email. Delivered to the customer's verified email address. */
    EMAIL,

    /** SMS. Delivered to the customer's OTP-verified phone number. */
    SMS,

    /**
     * The branch alert.
     *
     * <p>ALWAYS SENT, AND NEVER TOGGLEABLE. A customer has been redirected to a branch and
     * the branch needs to know. The bank does not get to decide that its branches should not
     * hear about a customer who has been sent to them — that is an operational alert, not a
     * preference, and MASTER.md says so in as many words.
     */
    BRANCH;

    /**
     * The stored form.
     *
     * @return the channel's stored name
     */
    public String storedValue() {
        return name();
    }
}
