package com.ekyc.worker.notification;

import java.util.UUID;

/**
 * The customer's contact details for a session, and whether each is DELIVERABLE.
 *
 * <p><strong>WHY THIS IS A PORT AND NOT A DATABASE READ.</strong> Because the session and
 * its steps live in the API's {@code session} schema, and the worker has NO GRANT on it.
 *
 * <p><strong>WHY THE VERIFICATION IS PART OF THIS AND NOT A SEPARATE FLAG ON THE
 * SESSION.</strong> Decision D27: "The record of verification is the {@code EMAIL_OTP}
 * step's own {@code session_steps}/{@code step_results} row, not a flag on
 * {@code kyc_sessions}, so the two cannot disagree." A {@code customer_email_verified}
 * column would be a SECOND place recording the same fact, and a second place is a second
 * opportunity to be wrong — a session whose flag said verified and whose step had failed
 * would deliver a KYC decision to an address nobody proved the customer owns.
 *
 * <p>So the port returns the contact together with its verification state, and the
 * verification state comes from the step row.
 */
public interface CustomerContactSource {

    /**
     * The session's contacts.
     *
     * @param clientId  the tenant
     * @param sessionId the session
     * @return the contacts — never {@code null}, but every field may be absent
     */
    CustomerContact contactFor(UUID clientId, UUID sessionId);
}
