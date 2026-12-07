package com.ekyc.worker.screening;

import java.util.Optional;

/**
 * One match: what was found, against which list entry, and how strongly.
 *
 * <p><strong>WHY THE MATCHED DETAILS ARE CARRIED HERE AND NOT LEFT TO THE PROVIDER.</strong>
 * Because the provider is an external thing whose response format we do not control, and
 * the details have to survive into the database, into the reviewer page and into the
 * audit trail. If the details were left in the provider's own response object, then
 * every provider would need its own parsing, and the stored record would be
 * provider-shaped — so the record of a screening in six months could only be read by
 * whoever understood that provider's format. The match is the platform's shape, and the
 * provider is translated into it.
 *
 * <p><strong>WHY THE STRENGTH IS A NUMBER AND NOT AN ENUM.</strong> Because it comes
 * from the provider and the provider's scale is its own — 0.0 to 1.0, or 0 to 100, or a
 * band. The platform records what it was given and does not pretend to a common scale it
 * does not have. A reviewer sees the number the provider produced.
 *
 * @param category     which list the match came from
 * @param matchedName  the name on the list entry, which may differ from the screened name
 * @param details      the provider's own detail, which may be {@code null}
 * @param strength     the provider's confidence in the match; may be {@code null}
 */
public record ScreeningMatch(ScreeningCategory category,
                              String matchedName,
                              String details,
                              Double strength) {

    /**
     * The match's details, if the provider gave any.
     *
     * @return the details, or empty
     */
    public Optional<String> detailsIfPresent() {
        return Optional.ofNullable(details);
    }

    /**
     * The match's strength, if the provider gave a score.
     *
     * @return the strength, or empty
     */
    public Optional<Double> strengthIfPresent() {
        return Optional.ofNullable(strength);
    }
}
