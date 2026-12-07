package com.ekyc.worker.screening;

/**
 * A tenant's screening policy: is screening mandatory, and is it only applied to risky
 * cases?
 *
 * <p><strong>WHY BOTH FLAGS EXIST, AND WHY THEY ARE NOT CONTRADICTORY.</strong> They look
 * contradictory and they are not, and the API's own migration says why:
 * {@code screening_mandatory} means every case is screened; {@code screening_on_risk_only}
 * means screening is applied ONLY when the risk assessment says the case is risky. The
 * API's CHECK constraint refuses the combination {@code screening_on_risk_only AND NOT
 * screening_mandatory} — because "screen only the risky ones" while "screening is not
 * mandatory" would mean screening happens by no rule at all.
 *
 * @param screeningMandatory   whether every case is screened
 * @param screeningOnRiskOnly  whether screening is applied only to risky cases
 */
public record ScreeningPolicy(boolean screeningMandatory, boolean screeningOnRiskOnly) {

    /**
     * The policy that screens every case.
     *
     * <p>The API's default: {@code screening_mandatory} defaults to {@code true} and
     * {@code screening_on_risk_only} to {@code false}.
     */
    public static final ScreeningPolicy MANDATORY_FOR_ALL =
            new ScreeningPolicy(true, false);

    /**
     * Whether a case at this risk level should be screened.
     *
     * @param risky whether the risk assessment graded the case as risky
     * @return {@code true} if screening should run
     */
    public boolean shouldScreen(boolean risky) {
        if (!screeningMandatory) {
            return false;
        }
        // A POLICY OF "SCREEN ONLY THE RISKY ONES" IS A NARROWING, NEVER A WIDENING.
        //
        // So the risky case is always screened, and the non-risky case is screened only
        // when the tenant has not narrowed the policy. There is no branch in which a
        // risky case escapes screening.
        return screeningOnRiskOnly ? risky : true;
    }
}
