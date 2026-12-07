package com.ekyc.worker.screening;

import java.util.List;

/**
 * What a provider returned: the outcome, the matches behind it, and — critically — which
 * provider produced it.
 *
 * <p><strong>WHY THE PROVIDER NAME AND MODEL VERSION ARE ON THE RESULT AND NOT ONLY ON
 * THE STORED ROW.</strong> MASTER.md task 9.5: "the provider records the provider name and
 * model version on every result — an OSS or mock result must never be mistaken for a real
 * one (risk R15)". The risk is that a mock result is read as a real one, or that two
 * different providers' results are compared as though they came from the same engine.
 * Carrying the provenance on the result itself means it cannot be lost between the
 * provider answering and the row being written — and the service writes the result's own
 * values, so a caller cannot accidentally record a different provider's name.
 *
 * <p><strong>WHY THE MATCHES ARE A LIST AND NOT A SINGLE MATCH.</strong> Because a name
 * can appear on more than one list, and a reviewer needs to see all of it. The outcome
 * says what to do; the list says what to look at.
 *
 * @param outcome     what was found
 * @param matches     the matches behind the outcome, in the provider's order
 * @param providerName the provider that produced this result
 * @param modelVersion the provider's model version
 */
public record ScreeningResult(ScreeningOutcome outcome,
                              List<ScreeningMatch> matches,
                              String providerName,
                              String modelVersion) {

    /**
     * Creates a result, with a defensive copy of the matches.
     *
     * @param outcome       what was found
     * @param matches       the matches behind the outcome
     * @param providerName  the provider that produced this result
     * @param modelVersion  the provider's model version
     */
    public ScreeningResult {
        matches = matches == null ? List.of() : List.copyOf(matches);
    }

    /**
     * A CLEAR result from the given provider.
     *
     * @param providerName the provider
     * @param modelVersion the provider's model version
     * @return the result
     */
    public static ScreeningResult clear(String providerName, String modelVersion) {
        return new ScreeningResult(ScreeningOutcome.CLEAR, List.of(), providerName, modelVersion);
    }
}
