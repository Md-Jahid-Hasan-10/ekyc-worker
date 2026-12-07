package com.ekyc.worker.notification;

import java.util.UUID;

/**
 * The default branch contact source: the branch module does not exist yet.
 *
 * <p><strong>WHY THE DEFAULT REPORTS "NO ADDRESS" INSTEAD OF A GUESS.</strong> Because a
 * branch alert that reaches the WRONG address is a KYC case detail delivered to a third
 * party — the case reference, the customer's existence, the fact that the customer is
 * being routed to a branch for identity verification. That is a disclosure, and it is
 * irreversible.
 *
 * <p>So the default reports no address. The branch alert is then RECORDED as
 * {@code SKIPPED_NO_ADDRESS}, which is the honest outcome: the branch has not been told,
 * and the log says so. A recorded skip is visible and countable; a silent delivery to the
 * wrong place is neither.
 *
 * <p><strong>AND WHY THE BRANCH ALERT IS STILL ALWAYS ATTEMPTED.</strong> Because the
 * branch alert is not toggleable. Nothing here consults the bank's preference — the
 * branch alert is attempted whether the switch is on or off, and it is recorded either
 * way. What the default changes is only whether an ADDRESS exists to send it to.
 */
public class DefaultBranchContactSource implements BranchContactSource {

    @Override
    public BranchContact contactFor(UUID clientId, String branchName) {
        return BranchContact.none(branchName);
    }
}
