package com.ekyc.worker.screening;

import com.ekyc.contracts.domain.KycStatus;

/**
 * The router: it turns a screening outcome into the status the case should go to.
 *
 * <p><strong>THIS CLASS IS THE PRODUCT RULE, AND IT IS ONE CLASS BECAUSE THE RULE MUST
 * BE IN ONE PLACE.</strong> MASTER.md task 9.5: "<strong>a HIT NEVER auto-rejects.</strong>
 * It routes to a human review with the match attached. NEVER auto-reject on a screening
 * hit — this is a core product rule."
 *
 * <p>A rule that lives at the call sites is a rule that will eventually be missed at one
 * of them. There is exactly one place in this module that can produce a status from an
 * outcome, and it cannot produce {@link KycStatus#REJECTED} — there is no code path from
 * an outcome to a rejection anywhere in the screening module. A caller cannot route a
 * hit somewhere else by accident, because a caller does not choose the status; it asks
 * the router.
 *
 * <p><strong>WHY THE ROUTER RECOMMENDS A STATUS AND DOES NOT SET THE CASE'S STATUS.</strong>
 * Because the case's status belongs to the workflow module, which does not exist yet
 * (task 9.1 and 9.2). If screening wrote the case's status directly it would be
 * reaching into a module that is not there, over a schema it has no grant on, and it
 * would be doing the workflow module's job without the workflow module's transition
 * rules. What screening can honestly do is say "this case needs a human", and the
 * workflow module — when it exists — reads that and acts.
 *
 * <p>So the recommendation is RECORDED on the screening request, and it is a real value
 * from the contracts jar, not a string invented here.
 */
public final class ScreeningRouter {

    /**
     * The status a screened case is recommended for when the screening found nothing.
     *
     * <p><strong>WHY A CLEAR SCREENING DOES NOT DECIDE THE CASE.</strong> Because a
     * clear screening is one INPUT among several — the document, the face match, the
     * risk grade — and none of them decides the case on its own. The router's answer to
     * "what should this case do?" for a clear screening is "the ordinary path", and the
     * ordinary path is whatever the workflow module does with a case that has nothing
     * special against it.
     */
    public static final KycStatus CLEAR_RECOMMENDATION = KycStatus.PENDING_MAKER;

    private ScreeningRouter() {
        throw new AssertionError("ScreeningRouter is a rule, not a thing to be constructed");
    }

    /**
     * The status a case is recommended for, given a screening outcome.
     *
     * <p><strong>WHY A HIT AND A POTENTIAL MATCH GET THE SAME ANSWER.</strong> Because
     * both are reasons for a HUMAN to look, and the human is the same human either way.
     * They are stored distinctly — the outcome says which kind of lead it is — but the
     * routing is the same, because a reviewer who would look at a potential match would
     * also look at a hit, and the reviewer is the scarce resource.
     *
     * <p><strong>AND WHY NEITHER OF THEM IS {@link KycStatus#REJECTED}.</strong> This is
     * the whole point of the class. A screening list matches NAMES, and names are shared:
     * two people can be called the same thing, a list entry can be decades out of date,
     * and a sanctions list is published by someone else who may have had a different
     * person in mind. A match is EVIDENCE to be examined, and the examination is a
     * person's job. Auto-rejecting on a name match rejects real customers on the
     * strength of a coincidence.
     *
     * <p><strong>AND WHY A CLOSED CASE IS NEVER RESURRECTED.</strong> Because the rule
     * is that a screening never PRODUCES a rejection — and the corollary is that the
     * screening module does not get to UNDO one either. A case that was already rejected
     * was rejected for some other reason (a failed document check, a case the bank
     * closed), and moving it back to {@code PENDING_MAKER} would silently reopen a closed
     * case. That is the mirror image of the auto-rejection the rule forbids, and it is
     * just as wrong: the screening module has no business resurrecting a case.
     *
     * @param outcome the screening outcome
     * @return the recommended status — never {@link KycStatus#REJECTED}, and never a
     *         resurrection of one
     */
    public static KycStatus recommend(KycStatus currentStatus, ScreeningOutcome outcome) {
        // A CLOSED CASE STAYS CLOSED.
        //
        // Checked FIRST, before the outcome is even consulted, because it does not
        // matter what the screening found: the case is closed, and a screening result
        // is not a power to reopen it. (And the screening module's own table has a
        // CHECK constraint refusing a REJECTED recommendation, so a recommendation of
        // REJECTED could not be stored at all — which means the ONLY way for this
        // method to return REJECTED for a closed case is to pass it through, and
        // passing it through is exactly right.)
        if (currentStatus == KycStatus.REJECTED) {
            return KycStatus.REJECTED;
        }

        // THE ONE BRANCH THAT MATTERS.
        //
        // A hit, and a potential match, both route to a human. The human decides.
        //
        // There is deliberately no branch that returns REJECTED. If someone later wants
        // auto-rejection on a screening hit — and someone will, because it is cheaper —
        // they will have to write it here, in the one place that is reviewed as the
        // product rule, rather than at a call site where it would be invisible.
        if (outcome.requiresHumanReview()) {
            return KycStatus.PENDING_MAKER;
        }
        return currentStatus;
    }
}
