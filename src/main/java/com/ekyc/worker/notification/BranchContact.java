package com.ekyc.worker.notification;

/**
 * How the platform reaches a BRANCH.
 *
 * <p><strong>WHY A BRANCH HAS A CONTACT AND IS NOT A CUSTOMER.</strong> Because a branch
 * is not the person being verified. The customer's verified contact says nothing about
 * where the branch is or how to reach it — a branch's address is the bank's own
 * configuration, and the branch module (task 9.9) owns it.
 *
 * <p><strong>AND WHY THE BRANCH CONTACT IS A SEPARATE PORT FROM THE CUSTOMER'S.</strong>
 * Because the two obey DIFFERENT rules and conflating them would break one of them. The
 * customer's contact is deliverable only if the CUSTOMER proved they own it (D27 — the
 * {@code PHONE_OTP} / {@code EMAIL_OTP} step's own row is the proof). The branch's contact
 * needs no such proof: it is the bank's own record, not an assertion by a stranger about
 * a third party. So the branch contact carries no verification flag, and a caller that
 * reused the customer contact for a branch would be applying a proof requirement that
 * makes no sense — or, worse, relaxing one that does.
 *
 * @param branchName  the branch's name
 * @param email       the branch's email address, or {@code null}
 * @param phone       the branch's phone number, or {@code null}
 */
public record BranchContact(
        String branchName,
        String email,
        String phone) {

    /**
     * A contact with no address at all.
     *
     * @param branchName the branch's name
     * @return the contact
     */
    public static BranchContact none(String branchName) {
        return new BranchContact(branchName, null, null);
    }

    /**
     * Whether this branch can be reached by email.
     *
     * @return whether there is an email address
     */
    public boolean hasEmail() {
        return email != null && !email.isBlank();
    }

    /**
     * Whether this branch can be reached by SMS.
     *
     * @return whether there is a phone number
     */
    public boolean hasPhone() {
        return phone != null && !phone.isBlank();
    }
}
