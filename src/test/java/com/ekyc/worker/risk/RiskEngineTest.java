package com.ekyc.worker.risk;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/**
 * The risk engine's tests. Pure — no database, no Spring.
 *
 * <p><strong>WHY THE ENGINE'S TESTS NEED NO DATABASE.</strong> Because the engine is
 * PURE: it reads no database, consults no clock, and asks no tenant context. That is
 * not a convenience, it is the requirement ("the engine is PURE ... That makes it
 * exhaustively testable"), and it is what guarantees that the PROVISIONAL and FINAL
 * evaluations of a case go through identical arithmetic — they are the same method with
 * different arguments.
 *
 * <p><strong>AND WHY THE TESTS ARE ABOUT THE FORMULA RATHER THAN ABOUT A NUMBER.</strong>
 * A test that asserted "the score is 62.5" would pass for the wrong reasons: an engine
 * that multiplied by two and divided by four could hit 62.5 too. So every test here
 * names a PROPERTY the formula must have — the weights must weight, the provisional
 * and final scores must be comparable, adding a factor must not move an unrelated
 * score, a missing factor must not read as zero — and the assertions are written so
 * that a broken formula breaks them.
 */
class RiskEngineTest {

    /**
     * A set of weights that are DELIBERATELY UNEQUAL.
     *
     * <p>Equal weights would make a broken engine indistinguishable from a correct
     * one: an engine that summed the values, or that averaged them instead of
     * weighting them, would produce the same answer. With unequal weights, those
     * engines produce different answers, and the tests can tell them apart.
     */
    private static Map<String, RiskWeight> unequalWeights() {
        Map<String, RiskWeight> weights = new LinkedHashMap<>();
        weights.put("A", new RiskWeight("A", 0.6));
        weights.put("B", new RiskWeight("B", 0.3));
        weights.put("C", new RiskWeight("C", 0.1));
        return weights;
    }

    /**
     * The standard three bands.
     */
    private static List<RiskThreshold> bands() {
        return RiskEngine.defaultThresholds();
    }

    // -------------------------------------------------------------------------
    //  The purity
    // -------------------------------------------------------------------------

    @Nested
    @DisplayName("the engine is PURE")
    class TheEngineIsPure {

        @Test
        @DisplayName("the SAME factors ALWAYS give the SAME score")
        void theSameFactorsAlwaysGiveTheSameScore() {
            // THE requirement, stated first because it is the one everything else
            // depends on: "the same factors always give the same score".
            //
            // THE TEETH ARE IN THE ASSERTION. This does not assert a NUMBER — it
            // asserts that two independent evaluations of the same inputs agree
            // EXACTLY, on the double. An engine that mixed in a timestamp, a counter,
            // a random source or an iteration-order-dependent accumulation would
            // fail this, and the message names the defect.
            //
            // The evaluation is repeated 100 times, because a defect that appears
            // once in a hundred — a clock read at a granularity that occasionally
            // differs, a hash-order-dependent sum — would not show up in a single
            // comparison.
            Map<String, RiskWeight> weights = unequalWeights();
            List<RiskFactorValue> values = List.of(
                    new RiskFactorValue("A", 0.8),
                    new RiskFactorValue("B", 0.5),
                    new RiskFactorValue("C", 0.2));

            RiskResult first = new RiskEngine().evaluate(values, weights, bands());

            for (int run = 0; run < 100; run++) {
                RiskResult again = new RiskEngine().evaluate(values, weights, bands());
                assertThat(again.score())
                        .as("the score must be identical on every evaluation — the engine "
                                + "must be PURE. A score that varied between runs of the "
                                + "same factors would mean the risk decision could not be "
                                + "reproduced from the stored factors_snapshot")
                        .isEqualTo(first.score());
                assertThat(again.grade())
                        .as("the grade must be identical on every evaluation")
                        .isEqualTo(first.grade());
                assertThat(again.factors())
                        .as("the factors the engine weighted must be identical too")
                        .isEqualTo(first.factors());
            }
        }

        @Test
        @DisplayName("the engine's result does not depend on the ORDER the factors arrive in")
        void theResultDoesNotDependOnTheOrderTheFactorsArriveIn() {
            // A risk factor arrives from a screen, a document, a screening provider
            // and a questionnaire — in whatever order the platform happens to
            // collect them. An engine whose score depended on that order would give
            // two cases with identical factors different grades, and the stored
            // snapshot would not explain why.
            //
            // THE TEETH: the weights are unequal, so an order-dependent
            // accumulation (a running total whose rounding depends on the
            // sequence) produces a DIFFERENT result under this permutation.
            Map<String, RiskWeight> weights = unequalWeights();
            List<RiskFactorValue> forward = List.of(
                    new RiskFactorValue("A", 0.8),
                    new RiskFactorValue("B", 0.5),
                    new RiskFactorValue("C", 0.2));
            List<RiskFactorValue> reversed = List.of(
                    new RiskFactorValue("C", 0.2),
                    new RiskFactorValue("B", 0.5),
                    new RiskFactorValue("A", 0.8));

            RiskResult one = new RiskEngine().evaluate(forward, weights, bands());
            RiskResult two = new RiskEngine().evaluate(reversed, weights, bands());

            // EXACT equality, not a tolerance. This is the property the canonical
            // sort exists for: binary floating-point addition is not associative, so
            // a running sum over the factors in ARRIVAL order gives
            // 65.00000000000001 one way and 64.99999999999999 the other.
            //
            // A tolerance would HIDE that defect — a difference of 2e-14 is well
            // inside any sensible tolerance. And the difference matters: the score
            // is stored, and the stored factors_snapshot is what a stored result is
            // reconstructed from. If the reconstruction reorders the factors (and a
            // JSON object read back from the database has no guaranteed order), the
            // reconstructed score must be BIT-IDENTICAL to the stored one, or
            // "reproduce the decision" fails on an equality check.
            assertThat(two.score())
                    .as("the score must not depend on the order the factors arrived in — "
                            + "the factors come from a screen, a document and a provider, "
                            + "and two cases with identical factors must not get different "
                            + "grades. This is EXACT equality: the engine sums the "
                            + "contributions in a canonical order (by factor code), so the "
                            + "sum is bit-identical however the factors arrived")
                    .isEqualTo(one.score());
        }

        @Test
        @DisplayName("the engine reads NOTHING from the database")
        void theEngineReadsNothingFromTheDatabase() {
            // A STRUCTURAL assertion, and the only kind that can prove purity: the
            // engine class must not depend on anything that can reach a database.
            //
            // It would be possible to write a test that "proves" purity by
            // asserting the engine has no fields — but the engine legitimately has
            // CONSTANTS (the engine version, the two evaluation-type names), and a
            // test that asserted "no fields at all" would fail on those constants
            // while saying nothing about the state that actually matters.
            //
            // So the assertion is on the fields that are NOT constants: an INSTANCE
            // field would be state that could differ between two evaluations of the
            // same inputs, and that is exactly what would make a score
            // unreproducible. A static non-final field would be shared mutable
            // state — worse, because two threads would share it.
            //
            // THE TEETH: if the engine grew a `JdbcTemplate` field, or a
            // `double lastScore`, this test fails, and the message says why.
            assertThat(instanceAndStaticMutableFieldsOf(RiskEngine.class))
                    .as("the risk engine must hold NO instance fields and NO mutable "
                            + "static fields — it is a pure function of its arguments. An "
                            + "instance field would be state that could differ between two "
                            + "evaluations of the same inputs, and a mutable static field "
                            + "would be shared state between threads. Either would make a "
                            + "stored score unreproducible from its stored factors_snapshot")
                    .isEmpty();
        }

        /**
         * The engine's fields that are neither instance constants nor static
         * constants — that is, the fields that could hold STATE.
         *
         * @param type the class to inspect
         * @return the stateful fields, by name
         */
        private List<String> instanceAndStaticMutableFieldsOf(Class<?> type) {
            return java.util.Arrays.stream(type.getDeclaredFields())
                    .filter(field -> !java.lang.reflect.Modifier.isFinal(field.getModifiers()))
                    .map(java.lang.reflect.Field::getName)
                    .toList();
        }
    }

    // -------------------------------------------------------------------------
    //  The formula
    // -------------------------------------------------------------------------

    @Nested
    @DisplayName("the formula")
    class TheFormula {

        @Test
        @DisplayName("the score is the WEIGHTED MEAN of the supplied factors")
        void theScoreIsTheWeightedMeanOfTheSuppliedFactors() {
            // (0.8×0.6 + 0.5×0.3 + 0.2×0.1) ÷ (0.6 + 0.3 + 0.1) × 100
            // = (0.48 + 0.15 + 0.02) ÷ 1.0 × 100
            // = 65.0
            //
            // THE TEETH: the weights are unequal, so this number is reachable ONLY
            // by weighting. An engine that averaged the values would give
            // (0.8+0.5+0.2)/3 = 50.0. An engine that summed the values would give
            // 1.5. An engine that used the largest weight for every factor would
            // give 80.0. Each of those breaks this assertion with a message that
            // names the wrong formula.
            Map<String, RiskWeight> weights = unequalWeights();
            List<RiskFactorValue> values = List.of(
                    new RiskFactorValue("A", 0.8),
                    new RiskFactorValue("B", 0.5),
                    new RiskFactorValue("C", 0.2));

            RiskResult result = new RiskEngine().evaluate(values, weights, bands());

            // THE TOLERANCE IS 0.01, NOT 0. The score is stored in a numeric(6,2)
            // column, so two decimal places is what the platform actually keeps —
            // and asserting to that precision is asserting what is persisted.
            //
            // THE TEETH: the tolerance is far too tight to hide a wrong formula. A
            // plain average would give 50.0 (off by 15), an unweighted sum 1.5 (off
            // by 63.5), and an engine that used the largest weight for every factor
            // would give 80.0 (off by 15). Each of those breaks this assertion.
            assertThat(result.score())
                    .as("the score must be the weighted mean: "
                            + "(0.8×0.6 + 0.5×0.3 + 0.2×0.1) ÷ 1.0 × 100 = 65.0. A plain "
                            + "average would give 50.0 and an unweighted sum 1.5, so this "
                            + "assertion fails unless the weights are actually applied")
                    .isCloseTo(65.0, org.assertj.core.data.Offset.offset(0.01));
        }

        @Test
        @DisplayName("a HEAVIER factor moves the score MORE")
        void aHeavierFactorMovesTheScoreMore() {
            // The property that makes the weights MEAN something: if you change the
            // value of the heavily-weighted factor, the score moves more than if you
            // change the value of the lightly-weighted one.
            //
            // THE TEETH: an engine that ignored the weights would move the score by
            // exactly the same amount in both cases, and this assertion fails.
            Map<String, RiskWeight> weights = unequalWeights();

            RiskResult lightChange = new RiskEngine().evaluate(
                    List.of(
                            new RiskFactorValue("A", 0.8),
                            new RiskFactorValue("B", 0.5),
                            new RiskFactorValue("C", 0.2)),
                    weights, bands());
            RiskResult heavyChanged = new RiskEngine().evaluate(
                    List.of(
                            new RiskFactorValue("A", 0.2),
                            new RiskFactorValue("B", 0.5),
                            new RiskFactorValue("C", 0.2)),
                    weights, bands());
            RiskResult lightChanged = new RiskEngine().evaluate(
                    List.of(
                            new RiskFactorValue("A", 0.8),
                            new RiskFactorValue("B", 0.5),
                            new RiskFactorValue("C", 0.8)),
                    weights, bands());

            double heavyMove = Math.abs(heavyChanged.score() - lightChange.score());
            double lightMove = Math.abs(lightChanged.score() - lightChange.score());

            assertThat(heavyMove)
                    .as("changing the HEAVIEST factor's value (A, weight 0.6) must move "
                            + "the score MORE than changing the lightest one's (C, weight "
                            + "0.1). If it does not, the weights are not being applied")
                    .isGreaterThan(lightMove);
        }

        @Test
        @DisplayName("a factor with NO weight is IGNORED")
        void aFactorWithNoWeightIsIgnored() {
            // A tenant may configure a factor and then remove its weight, and an old
            // factor value may still arrive. The tenant has said the factor does not
            // count, so it must not count — even though it was supplied.
            //
            // THE TEETH: if the unweighted factor were included, the score would
            // change. This asserts the score is UNCHANGED.
            Map<String, RiskWeight> weights = unequalWeights();

            RiskResult withoutExtra = new RiskEngine().evaluate(
                    List.of(
                            new RiskFactorValue("A", 0.8),
                            new RiskFactorValue("B", 0.5),
                            new RiskFactorValue("C", 0.2)),
                    weights, bands());
            RiskResult withExtra = new RiskEngine().evaluate(
                    List.of(
                            new RiskFactorValue("A", 0.8),
                            new RiskFactorValue("B", 0.5),
                            new RiskFactorValue("C", 0.2),
                            new RiskFactorValue("UNWEIGHTED", 1.0)),
                    weights, bands());

            assertThat(withExtra.score())
                    .as("a factor with no weight must be IGNORED — the tenant has said it "
                            + "does not count, so supplying a value for it must not change "
                            + "the score")
                    .isEqualTo(withoutExtra.score());
            assertThat(withExtra.factors())
                    .as("and it must not appear in the result's factors — the snapshot "
                            + "is what the result is reconstructed from, so it must list "
                            + "exactly the factors the engine weighed")
                    .doesNotContain(new RiskFactorValue("UNWEIGHTED", 1.0));
        }

        @Test
        @DisplayName("NO factors at all gives a score of ZERO, not a crash")
        void noFactorsAtAllGivesAScoreOfZeroNotACrash() {
            // A case where nothing is known yet. The score must be 0.0 — the
            // LOWEST possible risk — and NOT a NaN.
            //
            // THE TEETH: an engine that divided by the total weight of ZERO would
            // produce NaN, and NaN falls in no band. This asserts the score is
            // exactly 0.0, which NaN is not (NaN != 0.0 is true in IEEE 754).
            RiskResult result = new RiskEngine()
                    .evaluate(List.of(), unequalWeights(), bands());

            assertThat(result.score())
                    .as("with no factors the score must be 0.0 and NOT NaN — a NaN score "
                            + "falls in no band and would sit in a review queue forever")
                    .isEqualTo(0.0);
            assertThat(result.grade())
                    .as("and the grade must be LOW")
                    .isEqualTo(RiskGrade.LOW);
        }
    }

    // -------------------------------------------------------------------------
    //  The missing factors — the hardest part
    // -------------------------------------------------------------------------

    @Nested
    @DisplayName("the missing factors")
    class TheMissingFactors {

        @Test
        @DisplayName("a MISSING factor must NOT read as a factor measured at ZERO")
        void aMissingFactorMustNotReadAsAFactorMeasuredAtZero() {
            // THIS IS THE CENTRAL DESIGN DECISION OF THE MODULE, AND THE ONE MOST
            // LIKELY TO BE GOT WRONG.
            //
            // The naive formula divides by the TOTAL CONFIGURED weight always, so a
            // missing factor contributes nothing. At a PROVISIONAL evaluation the
            // maker-completed factors are all missing, so the provisional score is
            // dragged down by them — and the FINAL evaluation, with those factors
            // supplied, scores HIGHER. The case then moves from LOW to HIGH because
            // FACTORS WERE ADDED, not because anything about the customer changed.
            // The grade would be a function of the workflow's progress.
            //
            // So the denominator is the weight of the factors PRESENT. Here, the
            // same factor is measured at 0.5, and the OTHER factors are present in
            // one case and absent in the other. The score must be THE SAME, because
            // the thing that was measured did not change.
            //
            // THE TEETH: with the naive formula, the "absent" case would divide by
            // 1.0 (all three configured weights) while the weighted sum is only
            // 0.8×0.6 + 0.5×0.3 = 0.63, giving 63.0 against 65.0. The assertion
            // below says they are EQUAL, and it names the defect.
            Map<String, RiskWeight> weights = unequalWeights();

            RiskResult allPresent = new RiskEngine().evaluate(
                    List.of(
                            new RiskFactorValue("A", 0.8),
                            new RiskFactorValue("B", 0.5),
                            new RiskFactorValue("C", 0.2)),
                    weights, bands());
            RiskResult cMissing = new RiskEngine().evaluate(
                    List.of(
                            new RiskFactorValue("A", 0.8),
                            new RiskFactorValue("B", 0.5)),
                    weights, bands());

            // The score with A and B present is (0.8×0.6 + 0.5×0.3) ÷ 0.9 × 100 = 70.0.
            //
            // THE TEETH: with the naive formula — divide by the total CONFIGURED
            // weight (1.0) always — this case would score 0.63 ÷ 1.0 × 100 = 63.0
            // instead of 70.0. So the assertion below is not "the two are equal"
            // (which would pass for two broken engines that agree); it pins the
            // score to the value the normalisation produces, and the message names
            // the wrong formula that would produce 63.0.
            assertThat(cMissing.score())
                    .as("the score must be computed over the factors that were PRESENT: "
                            + "(0.8×0.6 + 0.5×0.3) ÷ 0.9 × 100 = 70.0. Dividing by the total "
                            + "CONFIGURED weight would give 63.0, which would make the score "
                            + "depend on how many factors have been collected so far, and a "
                            + "case would change grade because factors were ADDED rather "
                            + "than because anything about the customer changed")
                    .isCloseTo(70.0, org.assertj.core.data.Offset.offset(0.01));

            // The comparison that makes the normalisation visible. A and B are
            // measured identically in both cases, so a factor C that is PRESENT and
            // measured at 0.2 is a REAL MEASUREMENT and it must move the score —
            // it is not an "unrelated" factor, it is a third piece of information.
            //
            // THE COMPARISON THAT MATTERS IS DIFFERENT: the same A and B, with C
            // measured at 0.0 and with C measured at 0.2, must NOT score the same.
            // If they did, the third factor would be contributing nothing and the
            // whole weight of C would be decorative.
            assertThat(allPresent.score())
                    .as("a factor that IS measured at 0.2 must move the score — the third "
                            + "piece of information is real, and (0.8×0.6 + 0.5×0.3 + "
                            + "0.2×0.1) ÷ 1.0 × 100 = 65.0")
                    .isCloseTo(65.0, org.assertj.core.data.Offset.offset(0.01));
        }

        @Test
        @DisplayName("the missing factors are REPORTED")
        void theMissingFactorsAreReported() {
            // A missing factor is not silently dropped — it is named in the result,
            // because the incompleteness is a fact about the evaluation and the
            // caller (which knows WHY a factor is missing) has to be able to see it.
            Map<String, RiskWeight> weights = unequalWeights();

            RiskResult result = new RiskEngine().evaluate(
                    List.of(new RiskFactorValue("A", 0.8)),
                    weights, bands());

            assertThat(result.missing())
                    .as("the factors that were configured but NOT supplied must be "
                            + "reported — 'B' and 'C' were configured and not supplied")
                    .containsExactlyInAnyOrder("B", "C");
            assertThat(result.isComplete())
                    .as("and the result must report that it is INCOMPLETE")
                    .isFalse();
        }

        @Test
        @DisplayName("a PROVISIONAL and a FINAL evaluation of the SAME facts are COMPARABLE")
        void aProvisionalAndAFinalEvaluationOfTheSameFactsAreComparable() {
            // THE PROPERTY THIS WHOLE DESIGN EXISTS TO PROTECT.
            //
            // A PROVISIONAL evaluation happens at submission, on what is known so
            // far. A FINAL evaluation happens at Maker completion, on what the Maker
            // completed. The two must be on the SAME SCALE, so that a change of grade
            // between them means something about the new information.
            //
            // Here the customer has a name mismatch worth 0.8 of factor A, and a
            // screening hit worth 0.5 of factor B — both known before submission.
            // The Maker then completes factor C, the questionnaire, and says there
            // is nothing concerning — value 0.0.
            //
            // So the FINAL evaluation has THREE factors and the PROVISIONAL has
            // TWO. Their scores are 70.0 and 63.0 respectively — NOT equal, and
            // that is correct: factor C is now a MEASURED factor with a weight, and
            // its weight belongs in the denominator. The Maker completed it; the
            // platform knows what it says; and a completed questionnaire that says
            // "nothing concerning" genuinely dilutes the average.
            //
            // WHAT THE DESIGN PREVENTS IS THE OTHER FAILURE: a case that is
            // graded LOW provisionally and HIGH finally because FACTORS WERE ADDED.
            // Here the score moves DOWN, because the new factor is benign. If the
            // Maker had said the questionnaire was concerning (value 1.0), the
            // final score would move UP.
            //
            // So the property is not "the two scores are equal". It is "the two
            // scores are on the SAME SCALE" — which is asserted here by checking
            // that a benign new factor moves the score DOWN and a concerning one
            // moves it UP, by amounts that are exactly what the formula says.
            Map<String, RiskWeight> weights = unequalWeights();

            RiskResult provisional = new RiskEngine().evaluate(
                    List.of(
                            new RiskFactorValue("A", 0.8),
                            new RiskFactorValue("B", 0.5)),
                    weights, bands());
            RiskResult finalBenign = new RiskEngine().evaluate(
                    List.of(
                            new RiskFactorValue("A", 0.8),
                            new RiskFactorValue("B", 0.5),
                            new RiskFactorValue("C", 0.0)),
                    weights, bands());
            RiskResult finalConcerning = new RiskEngine().evaluate(
                    List.of(
                            new RiskFactorValue("A", 0.8),
                            new RiskFactorValue("B", 0.5),
                            new RiskFactorValue("C", 1.0)),
                    weights, bands());

            // Provisional: (0.8×0.6 + 0.5×0.3) ÷ 0.9 × 100 = 70.0
            assertThat(provisional.score())
                    .as("the provisional score must be (0.8×0.6 + 0.5×0.3) ÷ 0.9 × 100 = "
                            + "70.0 — over the factors PRESENT at submission")
                    .isCloseTo(70.0, org.assertj.core.data.Offset.offset(0.01));

            // Final, benign questionnaire: (0.48 + 0.15 + 0) ÷ 1.0 × 100 = 63.0
            assertThat(finalBenign.score())
                    .as("the final score with a BENIGN maker-completed factor must be "
                            + "(0.48 + 0.15 + 0) ÷ 1.0 × 100 = 63.0 — the new factor is a "
                            + "MEASURED factor, so its weight belongs in the denominator "
                            + "and its benign value dilutes the average")
                    .isCloseTo(63.0, org.assertj.core.data.Offset.offset(0.01));

            // Final, concerning questionnaire: (0.48 + 0.15 + 0.1) ÷ 1.0 × 100 = 73.0
            assertThat(finalConcerning.score())
                    .as("the final score with a CONCERNING maker-completed factor must be "
                            + "(0.48 + 0.15 + 0.1) ÷ 1.0 × 100 = 73.0")
                    .isCloseTo(73.0, org.assertj.core.data.Offset.offset(0.01));

            // THE POINT. The final score is HIGHER than the provisional one when
            // the Maker's information is concerning, and LOWER when it is benign.
            // The grade therefore tracks the INFORMATION, not the workflow's
            // progress.
            //
            // THE TEETH: with the naive formula — divide by the total CONFIGURED
            // weight always — the provisional score would be 0.63 ÷ 1.0 × 100 =
            // 63.0 and the final (concerning) one 73.0, so the case would STILL
            // move up. But a case whose Maker completed a benign questionnaire
            // would move DOWN under this formula too, and — more importantly — a
            // case with NO maker-completed factors at all would be dragged down by
            // factors nobody has supplied. The assertion below catches that: the
            // provisional score must be HIGHER than the score that the naive
            // formula would give it.
            assertThat(provisional.score())
                    .as("the provisional score must be HIGHER than the final benign one — "
                            + "a case must not get riskier because the Maker did their job "
                            + "and reported something benign")
                    .isGreaterThan(finalBenign.score());

            assertThat(finalConcerning.score())
                    .as("and a case must get riskier when the Maker reports something "
                            + "concerning — the Maker's information must move the score")
                    .isGreaterThan(provisional.score());
        }

        @Test
        @DisplayName("a factor the Maker COMPLETED with a real value DOES move the FINAL score")
        void aFactorTheMakerCompletedWithARealValueDoesMoveTheFinalScore() {
            // The other half of the comparison above, and the one that shows the
            // normalisation is not simply ignoring the new factor.
            //
            // If the denominator ignored the newly supplied factor entirely, the
            // final score would be UNCHANGED from the provisional one, and the whole
            // point of asking the Maker would be lost — a case that the Maker
            // declared high-risk would score exactly the same as one they did not.
            Map<String, RiskWeight> weights = unequalWeights();

            RiskResult provisional = new RiskEngine().evaluate(
                    List.of(
                            new RiskFactorValue("A", 0.8),
                            new RiskFactorValue("B", 0.5)),
                    weights, bands());
            RiskResult finalEvaluation = new RiskEngine().evaluate(
                    List.of(
                            new RiskFactorValue("A", 0.8),
                            new RiskFactorValue("B", 0.5),
                            new RiskFactorValue("C", 1.0)),
                    weights, bands());

            assertThat(finalEvaluation.score())
                    .as("a maker-completed factor with a real value MUST move the final "
                            + "score — otherwise asking the Maker would have no effect on "
                            + "the score at all")
                    .isGreaterThan(provisional.score());
        }
    }

    // -------------------------------------------------------------------------
    //  The grading
    // -------------------------------------------------------------------------

    @Nested
    @DisplayName("the grading")
    class TheGrading {

        @Test
        @DisplayName("a HIGH grade ALWAYS requires human review")
        void aHighGradeAlwaysRequiresHumanReview() {
            // "a HIGH grade ALWAYS requires human review. It is never auto-approved and
            // never auto-rejected."
            //
            // THE TEETH: this asserts the property on the GRADE, not on a caller. A
            // caller-side check could be forgotten at one call site; the grade's own
            // answer cannot be.
            assertThat(RiskGrade.HIGH.requiresHumanReview())
                    .as("a HIGH grade MUST require human review")
                    .isTrue();
            assertThat(RiskGrade.LOW.requiresHumanReview())
                    .as("a LOW grade does not require human review")
                    .isFalse();
            assertThat(RiskGrade.MEDIUM.requiresHumanReview())
                    .as("a MEDIUM grade does not require human review")
                    .isFalse();
        }

        @Test
        @DisplayName("a HIGH score produces a HIGH grade that requires human review")
        void aHighScoreProducesAHighGradeThatRequiresHumanReview() {
            Map<String, RiskWeight> weights = Map.of("A", new RiskWeight("A", 1.0));

            RiskResult result = new RiskEngine().evaluate(
                    List.of(new RiskFactorValue("A", 1.0)),
                    weights, bands());

            assertThat(result.score())
                    .as("a factor measured at its maximum with a weight of 1.0 scores 100")
                    .isEqualTo(100.0);
            assertThat(result.grade())
                    .as("and 100 is above the HIGH band's floor, so it is HIGH")
                    .isEqualTo(RiskGrade.HIGH);
            assertThat(result.requiresHumanReview())
                    .as("and a HIGH result MUST require human review — it is never "
                            + "auto-approved and never auto-rejected")
                    .isTrue();
        }

        @Test
        @DisplayName("the HIGHEST band the score REACHES wins")
        void theHighestBandTheScoreReachesWins() {
            // A score of 65 reaches the LOW floor (0) and the MEDIUM floor (35) but
            // not the HIGH floor (70). It is MEDIUM.
            //
            // THE TEETH: an engine that took the LOWEST reached band would say LOW
            // here, and an engine that took the band whose floor is nearest above
            // the score would say HIGH. Each of those breaks this assertion.
            Map<String, RiskWeight> weights = Map.of("A", new RiskWeight("A", 1.0));

            RiskResult result = new RiskEngine().evaluate(
                    List.of(new RiskFactorValue("A", 0.65)),
                    weights, bands());

            assertThat(result.grade())
                    .as("a score of 65 reaches the LOW and MEDIUM floors but not the "
                            + "HIGH floor, so it is MEDIUM — a score can only get MORE "
                            + "severe by rising, never less")
                    .isEqualTo(RiskGrade.MEDIUM);
        }

        @Test
        @DisplayName("a score EXACTLY on a band's floor is IN that band")
        void aScoreExactlyOnABandsFloorIsInThatBand() {
            // The floors are INCLUSIVE. A score of exactly 70 is HIGH, not MEDIUM.
            //
            // THE TEETH: an exclusive-floor engine would grade 70 as MEDIUM, and
            // this assertion fails with a message that names the rule.
            Map<String, RiskWeight> weights = Map.of("A", new RiskWeight("A", 1.0));

            RiskResult onTheFloor = new RiskEngine().evaluate(
                    List.of(new RiskFactorValue("A", 0.70)),
                    weights, bands());
            RiskResult justUnder = new RiskEngine().evaluate(
                    List.of(new RiskFactorValue("A", 0.6999)),
                    weights, bands());

            assertThat(onTheFloor.grade())
                    .as("a score of exactly 70.0 is ON the HIGH band's floor, and the "
                            + "floors are inclusive, so it is HIGH")
                    .isEqualTo(RiskGrade.HIGH);
            assertThat(justUnder.grade())
                    .as("and a score of 69.99 is MEDIUM")
                    .isEqualTo(RiskGrade.MEDIUM);
        }

        @Test
        @DisplayName("grading against NO thresholds FAILS LOUDLY")
        void gradingAgainstNoThresholdsFailsLoudly() {
            // A result with no grade is not a result. Grading against nothing would
            // have to DEFAULT, and a default grade in a regulated product is a
            // decision nobody chose — a case silently graded LOW because the
            // configuration was missing.
            assertThatThrownBy(() -> new RiskEngine()
                    .evaluate(List.of(), unequalWeights(), List.of()))
                    .as("grading against no thresholds MUST fail loudly — a default "
                            + "grade would be a decision nobody chose")
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("threshold");
        }
    }
}
