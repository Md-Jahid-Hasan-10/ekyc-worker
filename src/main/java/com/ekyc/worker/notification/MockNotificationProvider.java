package com.ekyc.worker.notification;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The mock notification provider — a test double that records what it was asked to send.
 *
 * <p><strong>WHY THE MOCK IS A SINGLE CLASS TAKING A CHANNEL RATHER THAN TWO SEPARATE
 * CLASSES.</strong> Because the module's provider interface takes the channel as an
 * argument, and because the two channels differ only in which one the mock pretends to be.
 * Two classes would be two copies of the same recording logic, and the difference between
 * them — which channel they accept — is exactly what a single field states.
 *
 * <p><strong>AND WHY IT RECORDS THE MESSAGE.</strong> Because scenario #12 says to assert
 * on the RENDERED MESSAGE BODY, and a mock that only counted calls would leave nothing to
 * assert on. The recorded body is the artifact the test reads.
 *
 * <p><strong>AND WHY IT IS NOT PRODUCTION-READY.</strong> Because it delivers nothing. A
 * provider whose {@code productionReady()} returned true would let the {@code prod} profile
 * start with a mock — and every customer's KYC decision would be silently swallowed by a
 * test double while the log said {@code SENT}.
 */
public class MockNotificationProvider implements NotificationProvider {

    /**
     * The provider name, as recorded on every row.
     */
    public static final String NAME = "mock-notification";

    /**
     * The model version — {@code null}, because a transport has no model.
     */
    public static final String MODEL_VERSION = "mock-1";

    /**
     * The channel this provider accepts.
     */
    private final NotificationChannel channel;

    /**
     * Whether this provider refuses every send.
     *
     * <p>For the failure path: a provider that is down must produce a {@code FAILED} row,
     * not a {@code SENT} one.
     */
    private final boolean failing;

    /**
     * The messages this provider was asked to send.
     */
    private final List<SentMessage> sent = Collections.synchronizedList(new ArrayList<>());

    /**
     * How many times the provider was called.
     *
     * <p><strong>THIS COUNT IS THE LOAD-BEARING HALF OF SEVERAL TESTS.</strong> "No
     * provider call was made" cannot be asserted by looking at the log — an implementation
     * that called the provider and then recorded that it did not would pass such a test.
     * The count is the only observation that distinguishes the two.
     */
    private final AtomicInteger calls = new AtomicInteger();

    /**
     * Creates a mock for a channel.
     *
     * @param channel the channel it accepts
     */
    public MockNotificationProvider(NotificationChannel channel) {
        this(channel, false);
    }

    /**
     * Creates a mock for a channel.
     *
     * @param channel the channel it accepts
     * @param failing whether it refuses every send
     */
    public MockNotificationProvider(NotificationChannel channel, boolean failing) {
        this.channel = channel;
        this.failing = failing;
    }

    @Override
    public String providerName() {
        return NAME;
    }

    @Override
    public String modelVersion() {
        return MODEL_VERSION;
    }

    @Override
    public boolean productionReady() {
        return false;
    }

    @Override
    public String send(NotificationChannel requestedChannel, String recipient, String body) {
        calls.incrementAndGet();

        if (requestedChannel != channel) {
            throw new NotificationDeliveryException(
                    "the mock provider is configured for the " + channel + " channel and "
                            + "cannot send on " + requestedChannel);
        }
        if (failing) {
            throw new NotificationDeliveryException(
                    "the mock provider is configured to fail");
        }

        sent.add(new SentMessage(requestedChannel, recipient, body));
        return "mock-" + UUID.randomUUID();
    }

    /**
     * How many times this provider was called.
     *
     * @return the count
     */
    public int callCount() {
        return calls.get();
    }

    /**
     * How many times this provider was called on a channel.
     *
     * @param requestedChannel the channel
     * @return the count
     */
    public int callCount(NotificationChannel requestedChannel) {
        synchronized (sent) {
            return (int) sent.stream()
                    .filter(message -> message.channel() == requestedChannel)
                    .count();
        }
    }

    /**
     * The messages this provider was asked to send.
     *
     * @return the messages
     */
    public List<SentMessage> sentMessages() {
        synchronized (sent) {
            return List.copyOf(sent);
        }
    }

    /**
     * The most recent message sent on a channel.
     *
     * @param requestedChannel the channel
     * @return the message, or {@code null} when there is none
     */
    public SentMessage lastMessage(NotificationChannel requestedChannel) {
        synchronized (sent) {
            for (int i = sent.size() - 1; i >= 0; i--) {
                if (sent.get(i).channel() == requestedChannel) {
                    return sent.get(i);
                }
            }
        }
        return null;
    }

    /**
     * Forgets every recorded call and message.
     */
    public void reset() {
        calls.set(0);
        sent.clear();
    }

    /**
     * One message the provider was asked to send.
     *
     * @param channel   the channel
     * @param recipient the recipient
     * @param body      the rendered body
     */
    public record SentMessage(
            NotificationChannel channel,
            String recipient,
            String body) {
    }
}
