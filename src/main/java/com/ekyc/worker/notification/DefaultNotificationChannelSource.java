package com.ekyc.worker.notification;

import java.util.UUID;

/**
 * The default answer to "which channels would a decision notification use?".
 *
 * <p><strong>IT ANSWERS "BOTH", AND THAT IS THE SAFE DIRECTION.</strong> The selectors live
 * in the API's {@code client.notification_preferences} table, and the worker has no grant
 * on the {@code client} schema.
 *
 * <p>The selectors only apply when the switch is on, so this default matters only in that
 * case. And in that case:
 *
 * <ul>
 *   <li>Answering "both" when the bank wanted one: the customer gets one message more than
 *       they needed, on a channel the bank had not selected. A duplicate notification is
 *       an annoyance.</li>
 *   <li>Answering "none" when the bank wanted one: the customer is told nothing. The bank
 *       expected the platform to notify its customer and it did not.</li>
 * </ul>
 *
 * <p>So the same reasoning as the switch's default applies, for the same reason: the
 * over-notification is a recoverable annoyance and the under-notification is a customer
 * left in the dark.
 *
 * <p><strong>AND WHY THE CHANNEL SOURCE AND THE SWITCH SOURCE ARE SEPARATE DEFAULTS.</strong>
 * Because they are different facts, read from different tables, answering different
 * questions — and a single default that answered both would make it impossible to replace
 * one without the other. That is the "two switches that can disagree" trap that decision
 * D24 exists to close, arriving one layer down.
 */
public class DefaultNotificationChannelSource implements NotificationChannelSource {

    @Override
    public NotificationChannels channelsFor(UUID clientId) {
        return new NotificationChannels(true, true);
    }
}
