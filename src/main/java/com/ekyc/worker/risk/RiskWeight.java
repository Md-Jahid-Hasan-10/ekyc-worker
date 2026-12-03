package com.ekyc.worker.risk;

/**
 * One factor's WEIGHT, at one version.
 *
 * <p><strong>WHY THE WEIGHT IS A SEPARATE TABLE AND NOT A COLUMN ON THE FACTOR.</strong>
 * Because the weight CHANGES and the factor does not. "Document number" is always a
 * factor; how much it counts is a per-tenant, versioned decision. Putting the weight on
 * the factor row would mean that changing a weight rewrites the factor, and a result
 * computed six months ago could no longer be reproduced — because the factor row now
 * says something different from what it said when the score was computed.
 *
 * <p>So the factor says WHAT it is, the weight says HOW MUCH it counts, and the weight
 * is versioned. A risk result stores the version it was computed with, and that version
 * still resolves to the same weights it resolved to on the day.
 *
 * @param factorCode the factor this weight is for
 * @param weight     the factor's weight, in {@code [0.0, 1.0]}
 * @throws IllegalArgumentException if the code is blank or the weight is out of range
 */
public record RiskWeight(String factorCode, double weight) {

    public RiskWeight {
        if (factorCode == null || factorCode.isBlank()) {
            throw new IllegalArgumentException("a weight must name its factor");
        }
        if (Double.isNaN(weight) || weight < 0.0 || weight > 1.0) {
            throw new IllegalArgumentException(
                    "the weight of factor '" + factorCode + "' must be between 0.0 and 1.0, "
                            + "was: " + weight);
        }
    }
}
