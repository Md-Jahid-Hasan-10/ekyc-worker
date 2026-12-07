package com.ekyc.worker.notification;

import java.util.UUID;

/**
 * The CHANNEL SELECTORS: if we are notifying, which channels do we use?
 *
 * <p><strong>WHY THESE ARE SEPARATE FROM THE SWITCH.</strong> Decision D24. The switch says
 * whether there is a notification at all; these say what it goes out on. The two live in
 * different tables because they answer different questions, and putting them together
 * would let them disagree — and a disagreement means we notify a customer the bank asked us
 * not to notify.
 *
 * <p><strong>AND WHY THE CHANNEL SELECTORS ARE NOT THE "DO WE NOTIFY" ANSWER.</strong>
 * Because {@code decision_email_enabled = true} with
 * {@code notify_customer_on_decision = false} means: <em>if</em> we notify, email would be
 * the channel. It does not mean we notify. The service applies the switch first and only
 * consults the channels when the switch is on.
 *
 * <p><strong>WHY BRANCH ALERTS ARE NOT HERE.</strong> They are not a preference and not a
 * selector. They are always sent, and there is nothing to configure — which is why the
 * schema's {@code branch_alerts_enabled} column is constrained to always be true.
 */
public interface NotificationChannelSource {

    /**
     * The tenant's channel selectors.
     *
     * @param clientId the tenant
     * @return the selectors
     */
    NotificationChannels channelsFor(UUID clientId);
}
