package com.ekyc.worker.notification;

import java.util.UUID;

/**
 * The SWITCH: does the platform notify the customer at all?
 *
 * <p><strong>WHY THIS IS A PORT AND NOT A DATABASE READ.</strong> Because the switch lives
 * in the API's {@code client.client_compliance_policies} table, and the worker has NO
 * GRANT on the {@code client} schema. Reading it directly would mean rights on another
 * deployable's tables, a pool spanning three schemas, and a coupling invisible from the
 * notification module's own files. Exactly the argument that produced
 * {@code PriorStepFailureSource} in task 9.5 and
 * {@code CriticalFieldCorrectionSource} in task 9.4.
 *
 * <p><strong>AND WHY THE SWITCH IS A SEPARATE PORT FROM THE CHANNEL SELECTORS.</strong>
 * This is decision D24, and it is the whole reason the two are not one object. The switch
 * answers <em>"do WE notify the customer at all?"</em> and lives in the COMPLIANCE table,
 * because a bank that has taken over its own customer messaging turns it off from its
 * compliance function. The channel selectors answer <em>"if we are notifying, which
 * channels?"</em> and live in the preferences table. One switch, one place — and if the two
 * were read through one port, a caller could not tell which was which, and the temptation
 * to read the switch out of the preferences table would be right there in the interface.
 *
 * <p><strong>THE EFFECTIVE DELIVERY RULE, WHICH IS THE WHOLE POINT:</strong>
 *
 * <pre>
 *   notify_customer_on_decision AND (decision_email_enabled OR decision_sms_enabled)
 * </pre>
 */
@FunctionalInterface
public interface NotificationSwitchSource {

    /**
     * Whether the platform notifies this tenant's customer about a decision.
     *
     * @param clientId the tenant
     * @return {@code true} when the platform notifies the customer itself
     */
    boolean customerNotificationEnabled(UUID clientId);
}
