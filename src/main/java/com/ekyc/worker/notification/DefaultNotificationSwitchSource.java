package com.ekyc.worker.notification;

import java.util.UUID;

/**
 * The default answer to "does the platform notify this tenant's customer?".
 *
 * <p><strong>IT ANSWERS "YES", AND THAT IS THE SAFE DIRECTION.</strong> The switch lives
 * in the API's {@code client.client_compliance_policies} table, and the worker has no grant
 * on the {@code client} schema. So the worker cannot find out for itself, and it must
 * answer with something.
 *
 * <p>The two answers have different failure modes:
 *
 * <ul>
 *   <li>Answering "no" when the bank wanted a notification: the customer is not told what
 *       happened to their application. The bank's WEBHOOK still fires — that is the
 *       independence rule (D25), and it holds regardless of this answer — so the bank
 *       knows, and the bank can send the customer its own message. The failure is a
 *       customer who waits for a notification that never comes.</li>
 *   <li>Answering "yes" when the bank wanted to take over: the customer is told something
 *       the bank did not want them told, by us. The message is sanitized (scenario #12),
 *       so it leaks no internal detail — but it is still a message the bank asked us not to
 *       send, sent to a customer who may receive two notifications.</li>
 * </ul>
 *
 * <p>Neither is free. But the first is recoverable — the bank's webhook is the mechanism
 * the whole design gives it for exactly this, and the bank can always notify its own
 * customer — while the second is an unwanted disclosure that already happened.
 *
 * <p><strong>AND WHY THIS IS THE OPPOSITE DIRECTION FROM TASK 9.5's SKIP RULE.</strong>
 * That rule's default answers "no prior failure" so the screening RUNS, because the
 * failure of getting it wrong is a name reaching a third party's system — an irreversible
 * disclosure. Here the failure of getting it wrong is an unwanted but SANITIZED message,
 * and the bank's webhook still fires. Irreversible disclosure beats unwanted-but-harmless
 * disclosure, and that is why the two defaults point in opposite directions.
 *
 * <p><strong>WHEN IT IS REPLACED.</strong> When the worker is given rights on the
 * {@code client} schema, or when the API publishes the switch on an event, the wiring
 * supplies a real implementation and this one stops being used.
 */
public class DefaultNotificationSwitchSource implements NotificationSwitchSource {

    @Override
    public boolean customerNotificationEnabled(UUID clientId) {
        return true;
    }
}
