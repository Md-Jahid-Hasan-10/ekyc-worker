package com.ekyc.worker.notification;

import java.util.UUID;

/**
 * The default answer to "what are this session's deliverable contacts?".
 *
 * <p><strong>IT ANSWERS "NONE", AND THAT IS THE SAFE DIRECTION — BUT FOR A DIFFERENT
 * REASON THAN THE OTHER TWO DEFAULTS.</strong> The session lives in the API's
 * {@code session} schema, and the worker has no grant on it, so the worker cannot look.
 *
 * <p>Here the safe direction is "no contact", because the two failure modes are:
 *
 * <ul>
 *   <li>Answering "none" when the session HAD a verified phone: the decision notification
 *       is skipped as {@code SKIPPED_NO_ADDRESS}. The customer is not told. But the skip is
 *       RECORDED, so it is visible and countable, and the bank's webhook still carries the
 *       decision.</li>
 *   <li>Answering "a phone" when the session had NO verified phone: the platform sends a
 *       KYC decision to a number it never proved the customer owns — the D27 failure, and
 *       the one this whole rule exists to prevent.</li>
 * </ul>
 *
 * <p>The second is a disclosure to an unproven address. The first is a recorded skip. So
 * the direction is the same as 9.5's skip rule — and for the same underlying reason: an
 * irreversible disclosure is worse than a recorded absence.
 *
 * <p><strong>AND WHY THE DEFAULT IS NOT A PHONE NUMBER FROM SOMEWHERE ELSE.</strong> Because
 * there is no "somewhere else" that is safe. The phone is bound at the {@code PHONE_OTP}
 * step, and that step's row is the record of verification. Anything else — a phone from the
 * session creation payload, a phone from a bank-supplied customer record — is a number
 * nobody proved the customer owns.
 */
public class DefaultCustomerContactSource implements CustomerContactSource {

    @Override
    public CustomerContact contactFor(UUID clientId, UUID sessionId) {
        return CustomerContact.none();
    }
}
