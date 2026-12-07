package com.ekyc.worker.notification;

/**
 * The tenant's CHANNEL SELECTORS — which channels a decision notification uses.
 *
 * <p><strong>AND WHY THE BRANCH ALERT IS NOT HERE.</strong> Because it is not a channel
 * selector. It is not toggleable, it is not configurable, and it is always sent. A record
 * that carried a {@code branchAlertsEnabled} field would be a field whose value could never
 * vary — and a field that can never vary is a convention, not a fact. The database
 * expresses it as a constraint instead ({@code CHECK (branch_alerts_enabled)}), which
 * cannot drift.
 *
 * @param decisionEmailEnabled whether a decision notification uses EMAIL
 * @param decisionSmsEnabled   whether a decision notification uses SMS
 */
public record NotificationChannels(
        boolean decisionEmailEnabled,
        boolean decisionSmsEnabled) {

    /**
     * Whether ANY channel would carry a decision notification.
     *
     * <p><strong>WHY THIS IS NOT THE WHOLE ANSWER.</strong> Because it is half of the
     * effective-delivery rule. The other half is the switch, and the two are combined by
     * the service — never here, because a method named "any channel enabled" that a
     * caller could mistake for "we will notify" is exactly the confusion D24 exists to
     * prevent.
     *
     * @return {@code true} when at least one channel is selected
     */
    public boolean anyDecisionChannelEnabled() {
        return decisionEmailEnabled || decisionSmsEnabled;
    }
}
