package com.ekyc.worker.screening;

import java.util.Locale;
import java.util.Optional;

/**
 * What a screening provider found: CLEAR, HIT or POTENTIAL_MATCH.
 *
 * <p><strong>WHY THERE ARE EXACTLY THREE, AND WHY NONE OF THEM IS "REJECTED".</strong>
 * MASTER.md task 9.5 names the three: "a result is CLEAR | HIT | POTENTIAL_MATCH, with
 * the categories (PEP, sanctions, adverse media) and the matched details". And it says
 * the same task: "<strong>a HIT NEVER auto-rejects.</strong> It routes to a human review
 * with the match attached. NEVER auto-reject on a screening hit — this is a core product
 * rule."
 *
 * <p>So an outcome says what was FOUND, never what should happen to the customer. The
 * consequence of a finding is decided by {@link ScreeningRouter}, and it is decided there
 * once, for every caller.
 *
 * <p><strong>WHY THIS LIVES IN THE WORKER AND NOT ONLY IN THE CONTRACTS JAR.</strong> The
 * same reason {@code com.ekyc.worker.risk.RiskGrade} does: the worker and the API share
 * no code except the contracts jar (decision D23), and a hand-written copy can drift
 * from the jar without either side noticing. It is a copy anyway, because a shared
 * mutable enum in a shared library would put a decision rule in code both sides load, and
 * a change to it would silently change the meaning of every already-stored result.
 */
public enum ScreeningOutcome {

    /**
     * Nothing was found. The name is not on any of the screened lists.
     */
    CLEAR,

    /**
     * The name matched an entry on a screened list.
     *
     * <p><strong>WHY A HIT IS NOT A REJECTION.</strong> A screening list is a list of
     * NAMES, and names are shared: two people can be called the same thing, a list
     * entry can be decades out of date, and a sanctions list is published by someone
     * else who may have had a different person in mind. A match is a reason for a HUMAN
     * to look, not a decision about a customer. The name on the list is evidence to be
     * examined, and the examination is a person's job.
     */
    HIT,

    /**
     * The name is SIMILAR to an entry, but did not match it exactly.
     *
     * <p><strong>WHY THIS IS DISTINCT FROM A HIT AND NOT A WEAKER HIT.</strong> Because
     * "we found something, go and look" and "we found something that might be the same
     * person, go and look" are different facts, and a reviewer needs to know which one
     * they are looking at. A potential match is a lead, and it is still a lead worth a
     * human's time — so it also routes to review. But it is stored distinctly, because
     * a report that counts potential matches as hits overstates the risk, and one that
     * counts them as clear understates it.
     */
    POTENTIAL_MATCH;

    /**
     * Whether this outcome ALWAYS requires a human to look at it.
     *
     * <p><strong>WHY THIS IS A METHOD AND NOT A CALLER-SIDE CHECK.</strong> Because
     * "a hit requires human review" is a rule about the outcome, and a rule that lives
     * at the call sites is a rule that will eventually be missed at one of them. The
     * check is made here, once, and every caller gets it by asking the outcome.
     *
     * <p>This is the guarantee task 9.5 requires: "a HIT NEVER auto-rejects". The
     * method makes it impossible to route a hit anywhere else by accident.
     */
    public boolean requiresHumanReview() {
        return this == HIT || this == POTENTIAL_MATCH;
    }

    /**
     * The outcome's name, as it is stored in the database.
     *
     * @return the stored form — {@code CLEAR}, {@code HIT} or {@code POTENTIAL_MATCH}
     */
    public String storedValue() {
        return name();
    }

    /**
     * Parses a stored outcome.
     *
     * @param value the stored value; may be {@code null}
     * @return the outcome
     * @throws IllegalArgumentException if the value is not one of the three
     */
    public static ScreeningOutcome parse(String value) {
        return Optional.ofNullable(value)
                .map(candidate -> {
                    for (ScreeningOutcome outcome : values()) {
                        if (outcome.name().equals(candidate.trim().toUpperCase(Locale.ROOT))) {
                            return outcome;
                        }
                    }
                    throw new IllegalArgumentException("unknown screening outcome '" + value + "'");
                })
                .orElseThrow(() -> new IllegalArgumentException(
                        "the screening outcome must not be null"));
    }
}
