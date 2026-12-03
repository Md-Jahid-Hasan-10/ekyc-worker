package com.ekyc.worker.risk;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The risk engine. ONE formula, called twice.
 *
 * <p><strong>THE CENTRAL DESIGN OF TASK 9.4.</strong> The engine is called at SUBMISSION
 * (a PROVISIONAL evaluation, on what is known so far) and at MAKER COMPLETION (a FINAL
 * evaluation, on what the Maker added). Both calls go through
 * {@link #evaluate(List, List, List)}. There is exactly one formula in this class, and
 * there is no second calculation anywhere in the risk module.
 *
 * <p>Why that matters: two formulas drift. The provisional one is written on Monday, the
 * final one on Tuesday, and by the time they disagree nobody remembers which was
 * intended. A case that was graded LOW provisionally and HIGH finally because the two
 * paths use different arithmetic is unexplainable to the bank that has to defend it.
 *
 * <p><strong>THE ENGINE IS PURE.</strong> It takes its inputs as arguments and returns
 * a result. It does not read the database, it does not consult a clock, and it does not
 * consult the tenant context. The caller assembles the factors. That is what makes the
 * engine exhaustively testable without a database — and it is what guarantees that the
 * PROVISIONAL and FINAL evaluations of a case go through identical arithmetic, because
 * they are the same method with different arguments.
 *
 * <p><strong>THE FORMULA.</strong>
 *
 * <pre>
 *   score = 100 × (Σ over PRESENT factors of (value × weight))
 *                 ÷ (Σ over PRESENT factors of weight)
 * </pre>
 *
 * <p>That is a WEIGHTED MEAN over the factors that were actually supplied, scaled to
 * 0..100. Each factor's contribution is its value times its weight; the contributions are
 * summed; and the sum is divided by the total weight of the factors present, so the
 * result is a weighted average that does not depend on how many factors there are.
 *
 * <p><strong>AND HERE IS THE PART THAT NEEDS THE MOST EXPLANATION: WHY THE DENOMINATOR
 * IS THE WEIGHT OF THE FACTORS PRESENT, AND NOT THE WEIGHT OF ALL CONFIGURED
 * FACTORS.</strong>
 *
 * <p>Consider the naive alternative — divide by the total configured weight always, so
 * that a missing factor contributes zero. Then a PROVISIONAL evaluation, where the
 * Maker has not yet supplied the maker-completed factors, would score LOW almost by
 * construction: most of the denominator is missing factors contributing nothing. The
 * FINAL evaluation, with those factors supplied, would score HIGHER. And the case would
 * have moved from LOW to HIGH <em>because factors were added</em> — not because anything
 * about the customer changed. The grade would be a function of the WORKFLOW'S PROGRESS
 * rather than of the customer.
 *
 * <p>That is exactly the failure this design avoids. With the denominator being the
 * weight of the factors PRESENT:
 *
 * <ul>
 *   <li>the provisional score says "of the things we know so far, how risky is this?"; and</li>
 *   <li>the final score says "of the things we know now, how risky is this?";</li>
 * </ul>
 *
 * <p>Both are on the same scale, so the two grades are COMPARABLE, and a change in grade
 * between them means something about the new information rather than about the passage
 * of time.
 *
 * <p><strong>AND THE MISSING FACTORS ARE NOT SILENT.</strong> They are reported in
 * {@link RiskResult#missing()}, and the evaluation that has missing factors is a
 * PROVISIONAL one. The incompleteness is a fact about the evaluation, recorded on the
 * result, not a number quietly folded into the score.
 *
 * <p><strong>WHY A MISSING FACTOR IS NOT SIMPLY DROPPED.</strong> Dropping it and
 * renormalising means a factor nobody measured has NO effect on the score at all. That
 * is the right behaviour for a factor that does not apply to this case — but it is also
 * the right behaviour for a factor that was simply not measured yet, and those two
 * situations must not be confused. So the engine distinguishes them by reporting the
 * missing factor codes, and the caller (which knows WHY a factor is missing) decides
 * what to do. The engine itself does not guess.
 *
 * <p><strong>WHAT AN UNWEIGHTED FACTOR MEANS.</strong> A factor that was supplied but
 * has no weight at this version is IGNORED — not an error. A tenant may configure a
 * factor and then remove its weight, and an old factor value may still arrive. Ignoring
 * it is right: the tenant has said the factor does not count.
 *
 * <p><strong>THE DEFAULT WEIGHTS ARE PLACEHOLDERS.</strong> The weights in
 * {@link #defaultWeights()} are NOT compliance-approved values. MASTER.md's open item
 * #8 says so: "The final risk weights: Placeholder values with a comment; compliance
 * signs off". They are here so the engine, the tables and the tests have something to
 * run against, and they are marked as pending sign-off in every place they appear. They
 * must not be presented as a risk policy.
 */
public final class RiskEngine {

    /**
     * The engine's version, stamped on every result.
     *
     * <p><strong>WHY THE RESULT CARRIES IT.</strong> PRD §11.1: "The version used is
     * stored on every risk result, for reproducibility." The risk WEIGHT version is
     * stored too, but it is the tenant's version, and the tenant can bump it. The engine
     * version says which CODE computed the score — so when the formula itself changes,
     * a result computed before the change and a result computed after it are still
     * distinguishable, and a stored result can be explained by pointing at the code
     * that produced it.
     */
    public static final String ENGINE_VERSION = "risk-engine-1.0.0";

    /**
     * The name of the evaluation made at submission.
     */
    public static final String PROVISIONAL = "PROVISIONAL";

    /**
     * The name of the evaluation made at Maker completion.
     */
    public static final String FINAL = "FINAL";

    /**
     * Creates an engine.
     *
     * <p>PACKAGE-PRIVATE, not private. The engine holds no state — it is a namespace
     * for one pure method — so the instance carries nothing that could differ between
     * two of them. But the constructor is not {@code private}, because the tests live
     * in this package and construct the engine directly, and a private constructor
     * would force them through a static factory that adds a step without adding a
     * guarantee.
     *
     * <p>It is deliberately NOT public: the engine is not part of the module's
     * published surface. The service calls
     * {@link #evaluateAgainst(List, Map, List)}.
     */
    RiskEngine() {
        // The engine holds no state. It is a namespace for one pure method, and the
        // instance-ness is not wanted: two instances would be two chances to
        // accidentally hold different state.
    }

    /**
     * Evaluates a set of factor values against a set of weights and a set of thresholds.
     *
     * <p><strong>PURE.</strong> No database, no clock, no tenant context, no randomness.
     * The same arguments always produce the same result — and that is not a nicety, it
     * is the requirement: "the same factors always give the same score."
     *
     * <p><strong>WHY THIS EXISTS BESIDE THE INSTANCE METHOD.</strong> The instance method
     * is the one the module uses, and it is the one a reader should reach for. This
     * static form is here because the engine is a pure function of its arguments and a
     * caller that has no reason to hold an instance should not have to construct one.
     * Both forms run the SAME code — the instance method delegates to this one — so
     * there is no second formula, which is the property the whole module rests on.
     *
     * @param values     the factor values that were measured; may be empty
     * @param weights    the weights in force, by factor code; may be empty
     * @param thresholds the bands the score is graded against; may be empty
     * @return the score, the grade, and what was measured
     * @throws IllegalArgumentException if there are no thresholds to grade against, or
     *                                  if no threshold covers the score
     */
    public static RiskResult evaluateAgainst(List<RiskFactorValue> values,
                                             Map<String, RiskWeight> weights,
                                             List<RiskThreshold> thresholds) {
        return new RiskEngine().evaluate(values, weights, thresholds);
    }

    /**
     * The weights the platform ships with.
     *
     * <p><strong>PLACEHOLDER VALUES — NOT COMPLIANCE-APPROVED.</strong> MASTER.md's open
     * item #8: "The final risk weights: Placeholder values with a comment; compliance
     * signs off". These numbers exist so that the engine, the migrations, the seeding
     * path and the tests have something to run against. They are a starting point for a
     * conversation with compliance, not a risk policy, and no result graded by them
     * should reach a customer until they have been signed off.
     *
     * <p>They are also DELIBERATELY UNEQUAL, so that the tests can prove the weighting
     * actually weights — a set of equal weights would make a broken engine (one that
     * summed the values, or that averaged instead of weighting) produce the same answer
     * as a correct one.
     *
     * @return the placeholder weights, by factor code
     */
    public static Map<String, RiskWeight> defaultWeights() {
        Map<String, RiskWeight> weights = new LinkedHashMap<>();
        // PLACEHOLDER — pending compliance sign-off (open item #8).
        weights.put("CRITICAL_FIELD_CORRECTED", new RiskWeight("CRITICAL_FIELD_CORRECTED", 0.30));
        weights.put("NAME_MISMATCH", new RiskWeight("NAME_MISMATCH", 0.20));
        weights.put("FACE_MATCH_LOW", new RiskWeight("FACE_MATCH_LOW", 0.20));
        weights.put("SCREENING_HIT", new RiskWeight("SCREENING_HIT", 0.15));
        weights.put("DOCUMENT_QUALITY_FAILED", new RiskWeight("DOCUMENT_QUALITY_FAILED", 0.10));
        weights.put("KYC_CATEGORY", new RiskWeight("KYC_CATEGORY", 0.05));
        return Map.copyOf(weights);
    }

    /**
     * The thresholds the platform ships with.
     *
     * <p><strong>PLACEHOLDER VALUES — NOT COMPLIANCE-APPROVED.</strong> See
     * {@link #defaultWeights()}. The floors are round numbers so that a grade boundary
     * is easy to read and easy to test against.
     *
     * @return the placeholder thresholds, ordered from the lowest band up
     */
    public static List<RiskThreshold> defaultThresholds() {
        return List.of(
                new RiskThreshold("LOW", RiskGrade.LOW, 0.0),
                new RiskThreshold("MEDIUM", RiskGrade.MEDIUM, 35.0),
                new RiskThreshold("HIGH", RiskGrade.HIGH, 70.0));
    }

    /**
     * Evaluates a set of factor values against a set of weights and a set of thresholds.
     *
     * <p><strong>PURE.</strong> No database, no clock, no tenant context, no randomness.
     * The same arguments always produce the same result — and that is not a nicety, it
     * is the requirement: "the same factors always give the same score."
     *
     * @param values     the factor values that were measured; may be empty
     * @param weights    the weights in force, by factor code; may be empty
     * @param thresholds the bands the score is graded against; may be empty
     * @return the score, the grade, and what was measured
     * @throws IllegalArgumentException if there are no thresholds to grade against, or
     *                                  if no threshold covers the score
     */
    public RiskResult evaluate(List<RiskFactorValue> values,
                                Map<String, RiskWeight> weights,
                                List<RiskThreshold> thresholds) {
        if (thresholds == null || thresholds.isEmpty()) {
            throw new IllegalArgumentException(
                    "the risk engine cannot grade a score against no thresholds. A result "
                            + "with no grade is not a result — the thresholds are what turn a "
                            + "number into a decision, and a missing threshold must fail "
                            + "loudly rather than default to LOW.");
        }

        List<RiskFactorValue> supplied = values == null ? List.of() : values;
        Map<String, RiskWeight> effectiveWeights =
                weights == null ? Map.of() : weights;

        // The factors that were supplied AND have a weight at this version. A factor
        // with no weight is ignored: the tenant has said it does not count, and a value
        // that arrives for it must not change the score.
        //
        // SORTED BY FACTOR CODE, HERE. The canonical order has to be established
        // ONCE, at the top, because EVERYTHING downstream derives from this list —
        // the weight total, the weighted sum, and the factors in the result's
        // snapshot. Sorting only the sum would leave the total (the denominator)
        // accumulated in arrival order, and a denominator that differs in the last
        // bit is enough to make the score differ.
        //
        // Why this matters at all: binary floating-point addition is not
        // associative, so a running sum depends on the order. The factors arrive
        // from a screen, a document and a provider — in whatever order the
        // platform collects them — and the stored factors_snapshot is what a stored
        // result is reconstructed from. A JSON object read back from the database
        // has no guaranteed order. So the reconstruction would reorder the factors,
        // and a score that was not bit-stable would not be reproducible.
        List<RiskFactorValue> weighted = new ArrayList<>();
        for (RiskFactorValue value : supplied) {
            RiskWeight weight = effectiveWeights.get(value.factorCode());
            if (weight == null) {
                continue;
            }
            weighted.add(value);
        }
        weighted.sort(Comparator.comparing(RiskFactorValue::factorCode));

        // The total weight of the factors PRESENT — the denominator.
        double weightTotal = 0.0;
        for (RiskFactorValue value : weighted) {
            weightTotal += effectiveWeights.get(value.factorCode()).weight();
        }

        // The factors that were configured but NOT supplied. These are the maker-completed
        // factors at a PROVISIONAL evaluation, and they are reported rather than silently
        // folded into the score.
        List<String> missing = new ArrayList<>();
        for (String code : effectiveWeights.keySet()) {
            boolean suppliedAlready = weighted.stream()
                    .anyMatch(value -> value.factorCode().equals(code));
            if (!suppliedAlready) {
                missing.add(code);
            }
        }

        double score = computeScore(weighted, effectiveWeights, weightTotal);
        RiskGrade grade = gradeFor(score, thresholds);

        return new RiskResult(score, grade, weighted, weightTotal, missing);
    }

    /**
     * The weighted mean of the supplied factors, scaled to 0..100.
     *
     * <p><strong>WHY A FACTOR WITH A ZERO WEIGHT IS NOT A DIVISION BY ZERO.</strong> If
     * every supplied factor has weight 0.0, the weighted sum is 0.0 and the denominator
     * is 0.0. There is no average to take — the tenant has said that nothing counts, so
     * the score is 0.0, and that is the only defensible answer. Dividing would produce
     * NaN, and a NaN score graded against the bands would fall in NO band, and the
     * result would be an ungradeable case sitting in a review queue forever.
     *
     * <p><strong>WHY THE DIVISION IS BY THE WEIGHT OF THE FACTORS PRESENT.</strong> See
     * the class javadoc — this is the decision that makes a provisional score and a
     * final score comparable.
     *
     * <p><strong>AND WHY THE LIST ARRIVES SORTED.</strong> The caller — {@link
     * #evaluate} — sorts by factor code before calling this, and the accumulation
     * below relies on it. Binary floating-point addition is not associative, so a
     * running sum over the factors in ARRIVAL order would give 65.00000000000001 one
     * way and 64.99999999999999 the other. That is not a rounding curiosity here: the
     * score is stored, and the stored {@code factors_snapshot} is what a stored
     * result is reconstructed from — and a JSON object read back from the database has
     * no guaranteed order. So the reconstruction would reorder the factors, and a
     * score that was not bit-stable would not be reproducible.
     */
    private double computeScore(List<RiskFactorValue> weighted,
                                 Map<String, RiskWeight> weights,
                                 double weightTotal) {
        if (weighted.isEmpty() || weightTotal <= 0.0) {
            return 0.0;
        }

        double weightedSum = 0.0;
        for (RiskFactorValue value : weighted) {
            weightedSum += value.value() * weights.get(value.factorCode()).weight();
        }
        return 100.0 * (weightedSum / weightTotal);
    }

    /**
     * The grade the score falls into: the HIGHEST band it reaches.
     *
     * <p>The bands' floors are inclusive, so a score lands in exactly one band and
     * every score reaches at least the lowest band.
     *
     * @throws IllegalArgumentException if the score reaches no band at all
     */
    private RiskGrade gradeFor(double score, List<RiskThreshold> thresholds) {
        RiskGrade best = null;
        double bestFloor = Double.NEGATIVE_INFINITY;
        for (RiskThreshold threshold : thresholds) {
            if (score >= threshold.minimumScore()
                    && threshold.minimumScore() > bestFloor) {
                bestFloor = threshold.minimumScore();
                best = threshold.grade();
            }
        }
        if (best == null) {
            throw new IllegalArgumentException(
                    "the risk score " + score + " falls in no configured band. The lowest "
                            + "band's floor must be 0.0, or some scores are ungradeable.");
        }
        return best;
    }
}
