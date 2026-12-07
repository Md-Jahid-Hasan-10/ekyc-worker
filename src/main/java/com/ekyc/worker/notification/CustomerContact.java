package com.ekyc.worker.notification;

/**
 * The customer's contact details for a session, and which of them are DELIVERABLE.
 *
 * <p><strong>THE RULE THIS RECORD ENCODES: ONLY A VERIFIED CONTACT IS DELIVERABLE.</strong>
 * The phone is verified by the {@code PHONE_OTP} step and the email by the
 * {@code EMAIL_OTP} step. An email the bank passed at session creation, with
 * {@code EMAIL_OTP} not enabled, was never OTP-verified — so it is stored but NOT
 * deliverable, and the decision notification goes by phone. MASTER.md decision D27: "We
 * would be sending a sensitive decision to an address we never proved the customer owns."
 *
 * <p><strong>AND WHY THE MASKED FORM IS CARRIED ALONGSIDE THE REAL ONE.</strong> Because
 * the notification log must store the RECIPIENT, and what it may store is the masked form.
 * The real address is needed to deliver; the masked form is needed to record. Carrying
 * both here means the masking happens ONCE, at the edge, where the real value enters the
 * module — and the log never sees the real one.
 *
 * @param phone            the customer's phone number, or {@code null}
 * @param phoneMasked      the masked phone — last four digits only, or {@code null}
 * @param phoneVerified    whether the {@code PHONE_OTP} step proved the customer owns it
 * @param email            the customer's email address, or {@code null}
 * @param emailMasked      the masked email — {@code a***@example.com}, or {@code null}
 * @param emailVerified    whether the {@code EMAIL_OTP} step proved the customer owns it
 */
public record CustomerContact(
        String phone,
        String phoneMasked,
        boolean phoneVerified,
        String email,
        String emailMasked,
        boolean emailVerified) {

    /**
     * The contact for a session that captured nothing.
     *
     * <p>Every field absent and nothing verified — which is the shape that produces
     * {@code SKIPPED_NO_ADDRESS} on both channels.
     */
    public static CustomerContact none() {
        return new CustomerContact(null, null, false, null, null, false);
    }

    /**
     * Whether the phone is a DELIVERABLE address.
     *
     * @return {@code true} when there is a phone AND it was OTP-verified
     */
    public boolean hasDeliverablePhone() {
        return phone != null && !phone.isBlank() && phoneVerified;
    }

    /**
     * Whether the email is a DELIVERABLE address.
     *
     * @return {@code true} when there is an email AND it was OTP-verified
     */
    public boolean hasDeliverableEmail() {
        return email != null && !email.isBlank() && emailVerified;
    }

    /**
     * The masked phone — last four digits only.
     *
     * @return the masked phone, or {@code null} when there is none
     */
    public String deliverablePhoneMasked() {
        return hasDeliverablePhone() ? phoneMasked : null;
    }

    /**
     * The masked email.
     *
     * @return the masked email, or {@code null} when there is none
     */
    public String deliverableEmailMasked() {
        return hasDeliverableEmail() ? emailMasked : null;
    }
}
