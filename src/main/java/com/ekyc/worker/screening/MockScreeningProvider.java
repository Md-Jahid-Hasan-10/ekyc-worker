package com.ekyc.worker.screening;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.yaml.snakeyaml.Yaml;

/**
 * A YAML-driven screening provider for tests.
 *
 * <p><strong>THIS PROVIDER IS NOT PRODUCTION-READY, AND IT SAYS SO IN THREE PLACES.</strong>
 * MASTER.md task 9.5: the mock "MUST be clearly marked as not production-ready, because
 * the prod profile provider guard (task 4.10) must refuse it. A screening result from a
 * mock provider must never reach a production bank."
 *
 * <p>The three places are: {@link #productionReady()} returns {@code false};
 * {@link #providerName()} returns a name that says what it is; and the guard in
 * {@code ScreeningConfig} refuses to start the {@code prod} profile with it. The first is
 * the MECHANISM, the second is the WARNING on every stored row, and the third is the
 * ENFORCEMENT. One of them alone would not be enough: a flag that nothing reads is a
 * comment, and a name alone is a blocklist entry someone has to remember to add.
 *
 * <p><strong>WHY THE YAML IS A TEST MAP AND NOT A FAKE LIST.</strong> Because the spec
 * asks for exactly this: "a YAML-driven test provider … driven by a YAML test map:
 * { name: 'Hasina Akter' → PEP_MATCH }". The point is to let a test say "this customer
 * is a PEP" without a network call, and to let a test say "this customer is nobody
 * special" without one either.
 *
 * <p><strong>WHY A NAME THAT IS NOT IN THE MAP IS CLEAR, AND NOT AN ERROR.</strong>
 * Because the provider's job is to answer "is this name on the list", and the list is
 * the map. A name that is not in the map is not on the list. Throwing would mean the
 * provider could only ever be used with names the test author had already thought of,
 * and the common case — "this customer screens clean" — would have to be enumerated.
 *
 * <p><strong>WHY THE MATCHING IS CASE-INSENSITIVE AND TRIMMED.</strong> Because names
 * arrive with inconsistent spacing and capitalisation from a document OCR, and a
 * provider that matched those exactly would miss a real match and report CLEAR. The
 * lookup normalises both sides. This is a test provider, but it should not be a
 * conveniently inaccurate one — a test that passes because the provider missed a
 * capitalisation difference is a test that proves nothing.
 */
public class MockScreeningProvider implements ScreeningProvider {

    /**
     * The provider's name.
     *
     * <p><strong>IT SAYS WHAT IT IS.</strong> "mock" appears in the name because the
     * name is recorded on every stored screening result, and a reviewer reading a row
     * months later must be able to see at a glance that the answer came from a test
     * provider. A name like "screening-service" would have defeated that.
     */
    public static final String NAME = "mock-screening";

    /**
     * The provider's model version.
     */
    public static final String MODEL_VERSION = "mock-1";

    /**
     * The YAML key holding the list of test entries.
     */
    private static final String ENTRIES_KEY = "entries";

    /**
     * The YAML key holding an entry's name.
     */
    private static final String NAME_KEY = "name";

    /**
     * The YAML key holding an entry's outcome.
     */
    private static final String OUTCOME_KEY = "outcome";

    /**
     * The YAML key holding an entry's category.
     */
    private static final String CATEGORY_KEY = "category";

    /**
     * The YAML key holding an entry's details.
     */
    private static final String DETAILS_KEY = "details";

    /**
     * The YAML key holding an entry's match strength.
     */
    private static final String STRENGTH_KEY = "strength";

    /**
     * The test map, keyed by the NORMALISED name.
     */
    private final Map<String, ScreeningMatch> matchesByName;

    /**
     * The outcome each map entry produces, keyed by the NORMALISED name.
     *
     * <p><strong>WHY THE OUTCOME IS KEPT SEPARATE FROM THE MATCH.</strong> Because the
     * outcome and the match are DIFFERENT FACTS: the outcome is what to DO about the
     * name, and the match is what to LOOK AT. A name that is merely similar to a list
     * entry is a {@code POTENTIAL_MATCH}, and a name that is on no list at all but is
     * explicitly written into the map as a clean result is a {@code CLEAR} that carries a
     * note. Folding the outcome into the match would mean the match record had to carry
     * a field that describes the whole screening rather than the match.
     *
     * <p>It is kept in a second map rather than in a wrapper record so that the
     * constructor's signature stays the simple {@code Map<String, ScreeningMatch>} that
     * the tests use.
     */
    private final Map<String, ScreeningOutcome> outcomesByName;

    /**
     * Creates a provider from an explicit map.
     *
     * <p>The constructor the tests use, so a test does not have to write a YAML file to
     * check a behaviour.
     *
     * @param matchesByName the test map, keyed by name
     */
    public MockScreeningProvider(Map<String, ScreeningMatch> matchesByName) {
        this(matchesByName, Map.of());
    }

    /**
     * Creates a provider from an explicit map and an explicit set of outcomes.
     *
     * @param matchesByName  the test map, keyed by name
     * @param outcomesByName the outcome each name produces, keyed by name
     */
    public MockScreeningProvider(Map<String, ScreeningMatch> matchesByName,
                                  Map<String, ScreeningOutcome> outcomesByName) {
        Map<String, ScreeningMatch> normalisedMatches = new LinkedHashMap<>();
        matchesByName.forEach((name, match) -> normalisedMatches.put(normalise(name), match));
        this.matchesByName = Map.copyOf(normalisedMatches);

        Map<String, ScreeningOutcome> normalisedOutcomes = new LinkedHashMap<>();
        outcomesByName.forEach(
                (name, outcome) -> normalisedOutcomes.put(normalise(name), outcome));
        this.outcomesByName = Map.copyOf(normalisedOutcomes);
    }

    /**
     * Creates a provider from a YAML resource on the classpath.
     *
     * @param resource the classpath resource, such as {@code screening/mock-screening.yml}
     * @return the provider
     */
    public static MockScreeningProvider fromClasspath(String resource) {
        try (InputStream stream = MockScreeningProvider.class
                .getClassLoader()
                .getResourceAsStream(resource)) {
            if (stream == null) {
                throw new IllegalStateException(
                        "the screening test map '" + resource + "' is not on the classpath. "
                                + "A provider that silently screened nothing would report "
                                + "every customer as CLEAR.");
            }
            return fromYaml(new String(stream.readAllBytes(), StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new IllegalStateException(
                    "the screening test map '" + resource + "' could not be read: "
                            + e.getMessage(), e);
        }
    }

    /**
     * Creates a provider from a YAML document.
     *
     * @param yaml the YAML document
     * @return the provider
     */
    @SuppressWarnings("unchecked")
    public static MockScreeningProvider fromYaml(String yaml) {
        Object parsed = new Yaml().load(yaml);
        if (!(parsed instanceof Map)) {
            throw new IllegalStateException(
                    "the screening test map must be a YAML mapping with an '"
                            + ENTRIES_KEY + "' list");
        }
        Object entries = ((Map<String, Object>) parsed).get(ENTRIES_KEY);
        if (!(entries instanceof List)) {
            throw new IllegalStateException(
                    "the screening test map must have an '" + ENTRIES_KEY + "' list");
        }

        Map<String, ScreeningMatch> matches = new LinkedHashMap<>();
        Map<String, ScreeningOutcome> outcomes = new LinkedHashMap<>();
        for (Object entry : (List<Object>) entries) {
            if (!(entry instanceof Map)) {
                throw new IllegalStateException(
                        "every entry in the screening test map must be a mapping");
            }
            Map<String, Object> fields = (Map<String, Object>) entry;
            String name = (String) fields.get(NAME_KEY);
            if (name == null || name.isBlank()) {
                throw new IllegalStateException(
                        "every entry in the screening test map needs a '" + NAME_KEY + "'");
            }
            ScreeningOutcome outcome = ScreeningOutcome.parse(
                    (String) fields.get(OUTCOME_KEY));
            ScreeningCategory category = fields.containsKey(CATEGORY_KEY)
                    ? ScreeningCategory.parse((String) fields.get(CATEGORY_KEY))
                    : ScreeningCategory.PEP;
            Double strength = fields.get(STRENGTH_KEY) == null
                    ? null
                    : Double.valueOf(String.valueOf(fields.get(STRENGTH_KEY)));
            matches.put(name, new ScreeningMatch(
                    category,
                    name,
                    (String) fields.get(DETAILS_KEY),
                    strength));
            outcomes.put(name, outcome);
        }
        return new MockScreeningProvider(matches, outcomes);
    }

    @Override
    public String providerName() {
        return NAME;
    }

    @Override
    public String modelVersion() {
        return MODEL_VERSION;
    }

    @Override
    public boolean productionReady() {
        return false;
    }

    @Override
    public ScreeningResult screen(ScreeningRequest request) {
        String key = normalise(request.fullName());
        ScreeningMatch match = matchesByName.get(key);

        if (match == null) {
            // NOT IN THE MAP IS NOT ON THE LIST.
            //
            // The result still carries the provider's name and version, because EVERY
            // result must — a CLEAR from a mock is exactly the result that is most
            // likely to be mistaken for a real one later.
            return ScreeningResult.clear(providerName(), modelVersion());
        }

        // THE ENTRY'S OWN OUTCOME IS HONOURED, NOT A BLANKET "HIT".
        //
        // The map can say POTENTIAL_MATCH — "similar to a list entry, but not the same
        // person" — and it can say CLEAR — "we checked this name against the list and
        // it is not on it, and here is the note saying so". A provider that turned
        // every entry into a HIT would make the POTENTIAL_MATCH entry unreachable and
        // would turn the CLEAR entry into the opposite of what it says, and a test that
        // relied on either would be asserting against the provider rather than against
        // the module.
        ScreeningOutcome outcome = outcomesByName.getOrDefault(key, ScreeningOutcome.HIT);

        if (outcome == ScreeningOutcome.CLEAR) {
            // A CLEAR THAT IS IN THE MAP STILL CARRIES THE PROVIDER'S PROVENANCE.
            //
            // The note is worth keeping — it is the difference between "we checked and
            // it was clean" and "we never looked" — but the outcome is CLEAR, so there
            // is nothing for a reviewer to look at and no match is stored.
            return ScreeningResult.clear(providerName(), modelVersion());
        }

        List<ScreeningMatch> matches = new ArrayList<>();
        matches.add(match);
        return new ScreeningResult(
                outcome,
                matches,
                providerName(),
                modelVersion());
    }

    /**
     * Normalises a name for the lookup.
     *
     * <p>Trimmed and lower-cased, so that "Hasina Akter", "hasina akter" and
     * "  Hasina Akter  " are the same name.
     *
     * @param name the name; may be {@code null}
     * @return the normalised name
     */
    private static String normalise(String name) {
        return name == null ? "" : name.trim().toLowerCase(Locale.ROOT);
    }
}
