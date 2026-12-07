package com.ekyc.worker.notification;

import java.util.UUID;

/**
 * Where the platform gets a branch's own contact details.
 *
 * <p><strong>WHY THIS IS A PORT AND NOT A DATABASE READ.</strong> Because the branch's
 * contact details live in the {@code branch} schema, and the branch module (task 9.9)
 * owns that schema. The notification module has no grant on it — and it should not have
 * one. A module that reads another module's tables is a module whose correctness depends
 * on another module's layout, and the moment the branch module moves a column, the
 * notification module breaks for a reason that has nothing to do with notifications.
 *
 * <p>The port is the seam. Task 9.9 implements it against the branch schema; until then,
 * the default implementation reports that no branch can be reached, and the branch alert
 * is RECORDED as {@code SKIPPED_NO_ADDRESS} rather than silently vanishing.
 */
@FunctionalInterface
public interface BranchContactSource {

    /**
     * The contact details for a branch.
     *
     * @param clientId   the tenant
     * @param branchName the branch's name
     * @return the contact, never {@code null}
     */
    BranchContact contactFor(UUID clientId, String branchName);
}
