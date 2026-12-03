package com.ekyc.worker.risk;

/**
 * One BAND on the risk scale, and the score that crosses into it.
 *
 * <p><strong>WHY A THRESHOLD IS A BAND AND NOT A SINGLE CUT-OFF.</strong> PRD §11.2 is
 * explicit that factors are banded rather than compared against a raw number: "face-match
 * score band: score → band, not raw score". So the scale carries named bands, and each
 * band has a floor.
 *
 * <p><strong>WHY THE FLOORS ARE INCLUSIVE.</strong> A score of exactly the floor is IN
 * the band, not in the one below it. The alternative — exclusive floors — makes a score
 * of exactly 0.5 fall in no band at all, and a score of exactly 0 fall in no band at all,
 * and the engine would have to invent a fallback grade for the boundary cases. The
 * inclusive rule means every score lands in exactly one band, and the bands tile the
 * scale without gaps.
 *
 * <p><strong>WHY THE HIGHEST REACHED BAND WINS.</strong> A score of 0.9 reaches the LOW
 * band's floor and the MEDIUM band's floor and the HIGH band's floor. It is HIGH, because
 * it crossed the HIGH floor. Taking the highest reached band means a score can only ever
 * get MORE severe by rising, never less — which is the property a risk scale must have.
 *
 * @param band         the band's name, as configured by the tenant
 * @param grade        the grade a score in this band gets
 * @param minimumScore the band's floor, in {@code [0.0, 100.0]}
 * @throws IllegalArgumentException if the band is blank, the grade is null, or the floor
 *                                  is out of range
 */
public record RiskThreshold(String band, RiskGrade grade, double minimumScore) {

    public RiskThreshold {
        if (band == null || band.isBlank()) {
            throw new IllegalArgumentException("a threshold must name its band");
        }
        if (grade == null) {
            throw new IllegalArgumentException(
                    "a threshold must say what grade its band gets");
        }
        if (Double.isNaN(minimumScore) || minimumScore < 0.0 || minimumScore > 100.0) {
            throw new IllegalArgumentException(
                    "the floor of band '" + band + "' must be between 0.0 and 100.0, was: "
                            + minimumScore);
        }
    }
}
