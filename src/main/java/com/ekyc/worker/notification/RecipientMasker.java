package com.ekyc.worker.notification;

/**
 * Masks a recipient so the notification log can record WHERE a message went without
 * recording the address itself.
 *
 * <p><strong>WHY THE MASK IS A RULE AND NOT A CONVENTION.</strong> Because the log is the
 * module's record of a message that may contain a customer's KYC outcome. A log that
 * carries raw phone numbers and email addresses is a customer-contact database wearing a
 * different hat, with a different retention rule than the audit trail — and the pilot's
 * data-minimisation commitments are made about the log too, not only about the messages.
 *
 * <p><strong>AND WHY THE DATABASE ENFORCES IT AS WELL.</strong> The
 * {@code notification_log_no_recipient_secret} CHECK constraint refuses a row whose
 * recipient looks like an unmasked email. "The service masks it" is a convention that
 * drifts; only a constraint distinguishes "the mask was removed" from "the mask was
 * never there".
 */
public final class RecipientMasker {

    private RecipientMasker() {
    }

    /**
     * Masks an email address.
     *
     * <p>The local part's FIRST character is kept, because an operator reading the log
     * needs to tell one of the bank's own addresses from another, and everything after it
     * is replaced. The domain is kept — it is the bank's own domain, it is not the
     * customer's secret, and without it the masked value is not actionable at all.
     *
     * @param email the address
     * @return the masked address, or {@code null} when there is none
     */
    public static String email(String email) {
        if (email == null || email.isBlank()) {
            return null;
        }

        int at = email.indexOf('@');
        if (at <= 0) {
            // NOT AN ADDRESS. Mask the whole thing — a value we cannot parse is a value
            // we cannot reason about, and guessing at its shape would put an unmasked
            // string into a column that is meant to hold no secrets.
            return "***";
        }

        String local = email.substring(0, at);
        String domain = email.substring(at);
        return local.charAt(0) + "***" + domain;
    }

    /**
     * Masks a phone number.
     *
     * <p>The last FOUR digits are kept. That is enough for an operator to recognise which
     * of the bank's own numbers a message went to, and four digits is not enough to
     * reconstruct the rest.
     *
     * @param phone the number
     * @return the masked number, or {@code null} when there is none
     */
    public static String phone(String phone) {
        if (phone == null || phone.isBlank()) {
            return null;
        }

        String digits = phone.replaceAll("\\D", "");
        if (digits.length() < 4) {
            return "******";
        }
        return "******" + digits.substring(digits.length() - 4);
    }

    /**
     * Masks a recipient, choosing by what it looks like.
     *
     * @param recipient the address
     * @return the masked address, or {@code null} when there is none
     */
    public static String mask(String recipient) {
        if (recipient == null || recipient.isBlank()) {
            return null;
        }
        if (recipient.contains("@")) {
            return email(recipient);
        }
        return phone(recipient);
    }
}
