package com.ekyc.worker.risk;

import java.util.Locale;
import java.util.Optional;

/**
 * The grade a risk score falls into: LOW, MEDIUM or HIGH.
 *
 * <p><strong>WHY THE GRADE LIVES IN THE WORKER AND NOT ONLY IN THE CONTRACTS JAR.</strong>
 * The contracts jar carries {@code com.ekyc.contracts.domain.RiskGrade}, which is the
 * wire type the API speaks. This enum is the worker's own copy of the same three values,
 * and the reason is the same one that keeps the two deployables' shared helpers
 * hand-written copies rather than a shared class: the worker and the API share no code
 * except the contracts jar (decision D23), and the risk module must be able to grade a
 * score without dragging the whole contracts jar's config surface into the engine.
 *
 * <p>It is a copy, so it can drift. It is a copy anyway, because the alternative — a
 * shared mutable enum in a shared jar — would put a decision-grade rule in a library that
 * both sides load, and a change to it would silently change the meaning of every
 * already-stored grade.
 *
 * <p><strong>WHY THERE ARE EXACTLY THREE.</strong> PRD §11.2 and MASTER.md's task 9.4
 * both name three: LOW, MEDIUM, HIGH. There is no "REJECT" grade. A grade says how much
 * scrutiny a case needs, not what happens to it. The decision of what a grade means lives
 * in the workflow, and it differs per tenant's risk appetite.
 */
public enum RiskGrade {

    /**
     * The case needs no special scrutiny.
     */
    LOW,

    /**
     * The case needs the ordinary review path.
     */
    MEDIUM,

    /**
     * The case ALWAYS requires human review. It is never auto-approved and never
     * auto-rejected.
     */
    HIGH;

    /**
     * Whether this grade ALWAYS requires human review.
     *
     * <p><strong>WHY THIS IS A METHOD AND NOT A CALLER-SIDE CHECK.</strong> Because
     * "a HIGH grade always requires human review" is a rule about the grade, and a rule
     * that lives at the call sites is a rule that will eventually be missed at one of
     * them. The check is made here, once, and every caller gets it by asking the grade.
     *
     * <p>This is the guarantee task 9.4 requires: "a HIGH grade ALWAYS requires human
     * review. It is never auto-approved and never auto-rejected."
     */
    public boolean requiresHumanReview() {
        return this == HIGH;
    }

    /**
     * The grade's name, as it is stored in the database.
     *
     * @return the stored form — {@code LOW}, {@code MEDIUM} or {@code HIGH}
     */
    public String storedValue() {
        return name();
    }

    /**
     * Parses a stored grade.
     *
     * @param value the stored value; may be {@code null}
     * @return the grade
     * @throws IllegalArgumentException if the value is not one of the three
     */
    public static RiskGrade parse(String value) {
        return Optional.ofNullable(value)
                .map(candidate -> {
                    for (RiskGrade grade : values()) {
                        if (grade.name().equals(candidate.trim().toUpperCase(Locale.ROOT))) {
                            return grade;
                        }
                    }
                    throw new IllegalArgumentException("unknown risk grade '" + value + "'");
                })
                .orElseThrow(() -> new IllegalArgumentException(
                        "the risk grade must not be null"));
    }
}
