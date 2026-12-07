package com.ekyc.worker.screening;

import static org.assertj.core.api.Assertions.assertThat;

import com.ekyc.contracts.domain.KycStatus;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Proves the product rule: <strong>a screening hit NEVER auto-rejects.</strong>
 *
 * <p>MASTER.md task 9.5: "a HIT NEVER auto-rejects. It routes to a human review with the
 * match attached. NEVER auto-reject on a screening hit — this is a core product rule."
 * And: "Write a test: a screening hit routes to PENDING_MAKER, not to REJECTED."
 *
 * <p><strong>WHY THIS IS ITS OWN SUITE AND NOT A LINE IN THE SERVICE TEST.</strong>
 * Because the rule is about a DECISION, and a decision buried inside a method that also
 * does database work is a decision nobody will look at again. The router is a separate
 * class precisely so that this test can be about the rule and nothing else — and so
 * that the rule is exhaustively checkable across every outcome.
 *
 * <p><strong>AND WHY "NEVER REJECTED" IS ASSERTED DIRECTLY RATHER THAN ONLY AS
 * "EQUALS PENDING_MAKER".</strong> Because a test that asserts a hit equals
 * {@code PENDING_MAKER} passes if the router is later changed to return
 * {@code REJECTED} <em>and</em> the expectation is updated in the same breath. The
 * explicit assertion — that the recommendation is not {@code REJECTED} — is the one
 * that cannot be updated away without someone noticing they had changed the product
 * rule.
 *
 * <p><strong>AND WHY THE EXHAUSTIVE LOOP CARVES OUT THE ALREADY-REJECTED CASE.</strong>
 * Because the rule is that a screening never PRODUCES a rejection, not that a case
 * which was already rejected must become something else. A case rejected for another
 * reason stays rejected — the screening module has no business resurrecting it — and a
 * test that asserted otherwise would be asserting something the specification does not
 * say. The loop therefore asserts two different things for two different situations:
 * a status that is not {@code REJECTED} must never become {@code REJECTED}, and a status
 * that already is {@code REJECTED} must be left exactly as it was found.
 */
class ScreeningRouterTest {

    @DisplayName("a HIT routes to PENDING_MAKER, and never to REJECTED")
    @Test
    void hitRoutesToPendingMaker() {
        KycStatus recommended =
                ScreeningRouter.recommend(KycStatus.PENDING_MAKER, ScreeningOutcome.HIT);

        assertThat(recommended)
                .as("a screening hit must route to a human, never to a rejection")
                .isEqualTo(KycStatus.PENDING_MAKER);
        assertThat(recommended)
                .as("the one status a screening must never produce is REJECTED")
                .isNotEqualTo(KycStatus.REJECTED);
    }

    @DisplayName("a POTENTIAL_MATCH also routes to a human")
    @Test
    void potentialMatchRoutesToPendingMaker() {
        KycStatus recommended = ScreeningRouter.recommend(
                KycStatus.PENDING_MAKER, ScreeningOutcome.POTENTIAL_MATCH);

        assertThat(recommended).isEqualTo(KycStatus.PENDING_MAKER);
        assertThat(recommended).isNotEqualTo(KycStatus.REJECTED);
    }

    @DisplayName("a CLEAR leaves the case where it was")
    @Test
    void clearLeavesTheStatusAlone() {
        KycStatus recommended =
                ScreeningRouter.recommend(KycStatus.PENDING_MAKER, ScreeningOutcome.CLEAR);

        assertThat(recommended)
                .as("a clear screening is one input among several and decides nothing")
                .isEqualTo(KycStatus.PENDING_MAKER);
    }

    @DisplayName("a CLEAR does not force a review onto a case that has none")
    @Test
    void clearDoesNotForceReview() {
        // A case already at the end of its journey is left there. The screening module
        // does not move a case backwards because a name was not on a list.
        KycStatus recommended =
                ScreeningRouter.recommend(KycStatus.ACCEPTED, ScreeningOutcome.CLEAR);

        assertThat(recommended).isEqualTo(KycStatus.ACCEPTED);
    }

    @DisplayName("NO outcome can ever PRODUCE a rejection")
    @Test
    void noOutcomeProducesRejected() {
        for (ScreeningOutcome outcome : ScreeningOutcome.values()) {
            for (KycStatus current : KycStatus.values()) {
                KycStatus recommended = ScreeningRouter.recommend(current, outcome);

                // THE RULE, STATED PRECISELY.
                //
                // The rule is that a screening never PRODUCES a rejection — it never
                // turns a case into REJECTED. It is NOT the rule that a case which was
                // already REJECTED must become something else: a case rejected for
                // another reason (a failed document check, say) stays rejected, because
                // the screening module has no business resurrecting it. A CLEAR on an
                // already-rejected case leaves it rejected, and that is correct.
                //
                // So the assertion is conditional: a status that is not REJECTED must
                // never BECOME REJECTED. A status that already is REJECTED must stay
                // REJECTED — the screening changed nothing about it.
                if (current != KycStatus.REJECTED) {
                    assertThat(recommended)
                            .as("screening outcome %s with the case at %s — a screening "
                                    + "must never turn a case into a rejection", outcome,
                                    current)
                            .isNotEqualTo(KycStatus.REJECTED);
                } else {
                    assertThat(recommended)
                            .as("screening outcome %s with the case already at %s — the "
                                    + "screening leaves an already-rejected case exactly "
                                    + "as it found it, because the screening module has "
                                    + "no business resurrecting a case", outcome, current)
                            .isEqualTo(KycStatus.REJECTED);
                }
            }
        }
    }

    @DisplayName("a screening never turns a live case into a rejection")
    @Test
    void aScreeningNeverTurnsALiveCaseIntoARejection() {
        for (ScreeningOutcome outcome : ScreeningOutcome.values()) {
            for (KycStatus current : KycStatus.values()) {
                if (current == KycStatus.REJECTED) {
                    continue;
                }
                assertThat(ScreeningRouter.recommend(current, outcome))
                        .as("screening outcome %s with the case at %s", outcome, current)
                        .isNotEqualTo(KycStatus.REJECTED);
            }
        }
    }

    @DisplayName("a HIT turns a case into a human review, whatever the case's status")
    @Test
    void aHitTurnsACaseIntoAHumanReviewWhateverTheCasesStatus() {
        for (KycStatus current : KycStatus.values()) {
            if (current == KycStatus.REJECTED) {
                // A CLOSED CASE IS NOT RESURRECTED. A screening result is not a power to
                // reopen a case — that is the mirror image of the auto-rejection the
                // rule forbids, and it is just as wrong.
                continue;
            }
            assertThat(ScreeningRouter.recommend(current, ScreeningOutcome.HIT))
                    .as("the case at %s — a hit always routes to a human, because a "
                            + "screening list is a list of NAMES and a match is evidence "
                            + "to be examined, not a decision about the customer", current)
                    .isEqualTo(KycStatus.PENDING_MAKER);
        }
    }

    @DisplayName("a HIT does not resurrect a closed case")
    @Test
    void aHitDoesNotResurrectAClosedCase() {
        KycStatus recommended =
                ScreeningRouter.recommend(KycStatus.REJECTED, ScreeningOutcome.HIT);

        assertThat(recommended)
                .as("a case that was already rejected was rejected for some OTHER reason "
                        + "— a failed document check, a case the bank closed — and the "
                        + "screening module has no business reopening it. The mirror "
                        + "image of 'never auto-reject' is 'never auto-resurrect'")
                .isEqualTo(KycStatus.REJECTED);
    }

    @DisplayName("an outcome that requires human review says so")
    @Test
    void requiresHumanReviewMatchesTheOutcomes() {
        assertThat(ScreeningOutcome.CLEAR.requiresHumanReview()).isFalse();
        assertThat(ScreeningOutcome.HIT.requiresHumanReview()).isTrue();
        assertThat(ScreeningOutcome.POTENTIAL_MATCH.requiresHumanReview()).isTrue();
    }
}
