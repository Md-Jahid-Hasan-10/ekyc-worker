package com.ekyc.worker.risk;

import java.time.Instant;
import java.util.UUID;

/**
 * A Maker's override of a computed grade, and everything that must be remembered about it.
 *
 * <p><strong>WHY A SILENT OVERRIDE IS NOT ACCEPTABLE.</strong> Task 9.4 says so plainly:
 * "a MAKER can override the grade, but the override MUST be recorded: the original
 * computed score AND grade, the override value, the reason, and who did it. A silent
 * override is unacceptable in a regulated product."
 *
 * <p>So the override record carries FOUR things beyond the override itself:
 *
 * <ol>
 *   <li>the <strong>original computed score</strong> — so the number the engine produced
 *       is still on the record, and nobody can later claim the engine said something it
 *       did not;</li>
 *   <li>the <strong>original computed grade</strong> — the same, for the grade;</li>
 *   <li>the <strong>override value</strong> — what the Maker decided instead;</li>
 *   <li>the <strong>reason</strong> and <strong>who did it</strong> — so the decision is
 *       attributable and explainable months later.</li>
 * </ol>
 *
 * <p>Without the original, an override is indistinguishable from a computation. Without
 * the reason and the actor, it is indistinguishable from an accident.
 *
 * <p><strong>WHY THE OVERRIDE IS A GRADE AND NOT A SCORE.</strong> PRD §11.4: "Manual
 * score override is forbidden. The engine always computes." So a Maker overrides the
 * GRADE — LOW, MEDIUM or HIGH — and never the number. The number stays the engine's.
 * That is why this record carries an override GRADE and not an override score, and why
 * there is deliberately no way to construct one with a different score in it.
 *
 * @param originalScore  the score the engine computed, in {@code [0.0, 100.0]}
 * @param originalGrade  the grade the engine computed
 * @param overrideGrade  the grade the Maker decided instead
 * @param reason         why — not blank
 * @param overriddenBy   who — not null
 * @param overriddenAt   when
 */
public record RiskOverride(double originalScore,
                            RiskGrade originalGrade,
                            RiskGrade overrideGrade,
                            String reason,
                            UUID overriddenBy,
                            Instant overriddenAt) {

    public RiskOverride {
        if (originalGrade == null || overrideGrade == null) {
            throw new IllegalArgumentException(
                    "an override must carry both the original grade and the override grade — "
                            + "an override without the original is indistinguishable from a "
                            + "computation");
        }
        if (reason == null || reason.isBlank()) {
            throw new IllegalArgumentException(
                    "an override must carry a reason. A grade a Maker changed with no "
                            + "recorded reason is a decision nobody can explain, and an "
                            + "unexplainable decision is the thing this record exists to "
                            + "prevent.");
        }
        if (overriddenBy == null) {
            throw new IllegalArgumentException(
                    "an override must record WHO made it. An unattributable override cannot "
                            + "be held to account, and cannot be audited.");
        }
        if (overriddenAt == null) {
            throw new IllegalArgumentException("an override must record WHEN it was made");
        }
    }
}
