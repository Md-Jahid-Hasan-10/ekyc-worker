package com.ekyc.worker.risk;

import java.util.List;

/**
 * What the engine produced: a score, a grade, and what it was computed from.
 *
 * <p><strong>WHY THE FACTOR SNAPSHOT IS CARRIED IN THE RESULT AND NOT ONLY IN THE
 * DATABASE.</strong> Because the result is written to {@code risk_results} as a
 * {@code factors_snapshot} JSONB column, and the snapshot must say exactly what the
 * engine saw — the factor codes and their values — not what the caller happened to log.
 * If the engine computes over a set and the snapshot is built separately, the two can
 * disagree, and then the stored result cannot be reproduced from the stored snapshot.
 *
 * <p>So the engine produces the snapshot as part of its output. The snapshot it returns
 * IS the one that is persisted.
 *
 * <p><strong>WHY THE SCORE IS ON 0..100.</strong> Because the thresholds are on 0..100
 * and because a score a person reads off a screen — the reviewer queue shows the score —
 * must be readable. A score of 0.62 means nothing to a reviewer; a score of 62 does.
 *
 * @param score       the computed score, in {@code [0.0, 100.0]}
 * @param grade       the grade the score falls into
 * @param factors     the factors the engine weighted, in the order it weighted them
 * @param weightTotal the total weight of the factors that were PRESENT
 * @param missing     the factor codes that were configured but NOT supplied
 */
public record RiskResult(double score,
                          RiskGrade grade,
                          List<RiskFactorValue> factors,
                          double weightTotal,
                          List<String> missing) {

    public RiskResult {
        factors = List.copyOf(factors);
        missing = List.copyOf(missing);
    }

    /**
     * Whether this result ALWAYS requires a human to look at it.
     *
     * <p>The rule is the grade's, not the caller's — see
     * {@link RiskGrade#requiresHumanReview()}. A HIGH grade is never auto-approved and
     * never auto-rejected.
     */
    public boolean requiresHumanReview() {
        return grade.requiresHumanReview();
    }

    /**
     * Whether every configured factor was supplied.
     *
     * <p>False for a PROVISIONAL evaluation, where the Maker has not yet completed the
     * maker-completed factors. That is expected, and it is why the provisional score is
     * marked as provisional.
     */
    public boolean isComplete() {
        return missing.isEmpty();
    }
}
