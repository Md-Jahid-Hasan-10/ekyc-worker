package com.ekyc.worker.notification;

import java.util.List;

/**
 * What the notification attempt did, per channel.
 *
 * <p><strong>WHY THE RESULT LISTS THE CHANNELS RATHER THAN ONE STATUS.</strong> Because a
 * decision notification goes out on up to TWO channels at once, and the two can end in
 * different states — the email skipped because there was no address while the SMS was
 * sent. A single status could not express that, and an implementation that forced one
 * would have to pick the least interesting channel to report on.
 *
 * @param results one result per channel that was attempted
 */
public record NotificationOutcome(List<ChannelResult> results) {

    /**
     * Creates an outcome.
     *
     * @param results one result per channel
     */
    public NotificationOutcome {
        results = List.copyOf(results);
    }

    /**
     * Whether every attempted channel was sent.
     *
     * @return {@code true} when no channel failed or was skipped
     */
    public boolean allSent() {
        return results.stream().allMatch(result -> result.status() == NotificationStatus.SENT);
    }

    /**
     * The result for one channel.
     *
     * @param channel the channel
     * @return the result, or {@code null} when the channel was not attempted
     */
    public ChannelResult forChannel(NotificationChannel channel) {
        return results.stream()
                .filter(result -> result.channel() == channel)
                .findFirst()
                .orElse(null);
    }

    /**
     * What happened on one channel.
     *
     * @param channel          the channel
     * @param status           what happened
     * @param providerName     the provider that ran, or {@code null} when none ran
     * @param providerMessageId the provider's message id, or {@code null}
     * @param error            why it failed, or {@code null}
     */
    public record ChannelResult(
            NotificationChannel channel,
            NotificationStatus status,
            String providerName,
            String providerMessageId,
            String error) {
    }
}
