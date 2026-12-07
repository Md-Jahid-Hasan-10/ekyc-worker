package com.ekyc.worker.notification;

/**
 * The seam every message goes out through.
 *
 * <p><strong>WHY ONE INTERFACE AND NOT TWO (email and SMS).</strong> Because the module's
 * job is to decide WHETHER to send and WHAT to say; the transport is a detail the module
 * does not own. MASTER.md task 10.4 requires the real email and SMS providers to be
 * "swapped in by configuration" behind "the existing {@code NotificationProvider}
 * interface" — singular, one interface, two implementations. A module that had two
 * interfaces would need two sets of wiring, two guard checks and two places to get the
 * prod-refusal wrong.
 *
 * <p><strong>AND WHY THE CHANNEL IS AN ARGUMENT RATHER THAN TWO METHODS.</strong> Because
 * the channel is DATA, not behaviour. The service decides which channels to send on and
 * calls the same provider for each; a provider that cannot handle a channel refuses it
 * explicitly rather than the caller having to know which methods exist.
 *
 * <p><strong>THE PROVIDER IS EXTERNAL, AND THAT SHAPES EVERYTHING AROUND THIS
 * INTERFACE.</strong> A provider is a third party's system. It can be slow, it can be down,
 * it can accept a message and never deliver it. So:
 *
 * <ul>
 *   <li>the call happens OUTSIDE any database transaction — holding a transaction open
 *       across a network call to a third party is how a connection pool runs dry;</li>
 *   <li>a provider that throws is a FAILED send, not a crashed module — the failure is
 *       recorded and the journey continues;</li>
 *   <li>the provider's message id is recorded, so a delivery can be reconciled with the
 *       provider's own records;</li>
 *   <li>the provider declares whether it is production-ready, and the {@code prod} profile
 *       refuses to start with one that is not.</li>
 * </ul>
 */
public interface NotificationProvider {

    /**
     * The provider's name, as recorded on every row it produced.
     *
     * <p><strong>WHY THE NAME IS ON EVERY ROW.</strong> MASTER.md's R15: "the provider
     * records the provider name and model version on every result — an OSS or mock result
     * must never be mistaken for a real one". A notification log that does not say which
     * provider produced a message cannot answer "was this really sent, or did a test
     * provider send it?" — and the answer matters, because a mock provider's "SENT" is a
     * lie about a customer's message.
     */
    String providerName();

    /**
     * The provider's model version, or {@code null} if it has none.
     *
     * <p>A transport has no model. The column exists because the provider interface is
     * shared with the engines that DO have one (OCR, face, screening), and a log that
     * sometimes carried a version and sometimes did not would be a column nobody could
     * rely on.
     */
    String modelVersion();

    /**
     * Whether this provider may be used in production.
     *
     * <p><strong>WHY THIS IS ON THE INTERFACE AND NOT DERIVED FROM THE NAME.</strong>
     * Because the gap between "the name configured" and "the engine that ran" is exactly
     * where R15's failure lives: the configuration could name a real provider while the
     * worker is wired with the mock, and then a name-based guard passes while the bank
     * receives mock notifications. The {@code prod} profile reads THIS.
     */
    boolean productionReady();

    /**
     * Sends one message.
     *
     * @param channel   the channel to send on
     * @param recipient the recipient's address — a phone number or an email address
     * @param body      the RENDERED body, already sanitized
     * @return the provider's message id
     * @throws NotificationDeliveryException when the provider could not accept the message
     */
    String send(NotificationChannel channel, String recipient, String body);
}
