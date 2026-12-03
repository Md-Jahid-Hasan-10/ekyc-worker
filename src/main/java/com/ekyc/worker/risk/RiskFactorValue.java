package com.ekyc.worker.risk;

/**
 * One factor's VALUE, as the engine sees it.
 *
 * <p><strong>WHAT A FACTOR VALUE IS.</strong> A factor is something the platform measures
 * about a case. Its value is how much of that thing is present. The engine multiplies the
 * value by the factor's weight, and sums the results.
 *
 * <p><strong>WHY THE VALUE IS SCALED 0..1.</strong> Because the weights are proportions.
 * A factor with a weight of 0.3 means "this factor can contribute at most 30% of the
 * score", and that only works if the value itself is a proportion too. If the value were
 * a raw count, a factor with weight 0.3 could contribute 30 points per unit and the
 * weights would not be comparable with each other — adding a new factor would change
 * every other factor's contribution, and no one could say what the weights MEAN.
 *
 * <p>So a factor's value is a proportion of its maximum: 0.0 means "nothing found", 1.0
 * means "the maximum this factor can measure".
 *
 * <p><strong>WHY THE VALUE IS NOT NULL.</strong> A factor that has not been measured is
 * not the same as a factor measured at zero, and the difference matters enormously for a
 * PROVISIONAL evaluation. A missing factor is handled explicitly — see
 * {@link RiskEngine#evaluate} — and it is never silently read as zero.
 *
 * <p><strong>WHY THE FACTOR CODE IS CARRIED ON THE VALUE.</strong> Because the engine is
 * PURE and takes no database: the caller assembles the factors, and the value has to say
 * which factor it is the value OF. The engine looks the factor up by code in the weight
 * table it was given.
 *
 * @param factorCode the factor's code, matching {@code risk_factors.factor_code}
 * @param value      the measured value, in {@code [0.0, 1.0]}
 * @throws IllegalArgumentException if the code is blank or the value is out of range
 */
public record RiskFactorValue(String factorCode, double value) {

    public RiskFactorValue {
        if (factorCode == null || factorCode.isBlank()) {
            throw new IllegalArgumentException(
                    "a factor value must name the factor it is the value of — the engine "
                            + "reads the weight by code, so an unnamed value cannot be weighted");
        }
        if (Double.isNaN(value) || value < 0.0 || value > 1.0) {
            throw new IllegalArgumentException(
                    "the value of factor '" + factorCode + "' must be between 0.0 and 1.0, "
                            + "was: " + value + ". The weights are proportions, so a value "
                            + "outside [0, 1] would let one factor contribute more than its "
                            + "weight allows");
        }
    }
}
