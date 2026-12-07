package com.ekyc.worker.screening;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Proves the mock screening provider reads its YAML map and says what it is.
 *
 * <p><strong>WHY THE PROVIDER GETS ITS OWN SUITE.</strong> Because the provider is the
 * boundary between the platform and an external engine, and the two things that can go
 * wrong there are (a) the engine answers something other than what it was asked, and
 * (b) the platform cannot tell afterwards which engine answered. (b) is MASTER.md's R15:
 * "an OSS or mock result must never be mistaken for a real one". A provider that did not
 * record itself would be invisible in exactly the way R15 warns about — the row would
 * look like any other screening row.
 *
 * <p><strong>WHY THE YAML MAP IS READ HERE AND NOT ONLY IN AN INTEGRATION TEST.</strong>
 * Because a map that fails to parse fails at the STARTUP of every test that uses it, and
 * the failure would look like "the screening found nothing" rather than "the test map is
 * malformed". A provider that silently screened nothing because it read an empty map
 * would report every customer as CLEAR — which is the most dangerous failure this
 * component could have, and the one the YAML comment in the resource warns about.
 */
class MockScreeningProviderTest {

    /**
     * The test map on the classpath.
     */
    private static final String RESOURCE = "screening/mock-screening.yml";

    @DisplayName("the provider reads its YAML map")
    @Test
    void theProviderReadsItsYamlMap() {
        MockScreeningProvider provider = MockScreeningProvider.fromClasspath(RESOURCE);

        ScreeningResult result = provider.screen(request("Hasina Akter"));

        assertThat(result.outcome())
                .as("the name MASTER.md task 9.5 names — 'Hasina Akter' — must be the "
                        + "map's PEP hit, because the specification's own example has to "
                        + "work")
                .isEqualTo(ScreeningOutcome.HIT);
        assertThat(result.matches())
                .as("and the match must be there, not just the outcome — a HIT with no "
                        + "match attached is the opposite of 'routes to a human review "
                        + "with the match attached'")
                .hasSize(1);
        assertThat(result.matches().get(0).category())
                .isEqualTo(ScreeningCategory.PEP);
        assertThat(result.matches().get(0).matchedName())
                .isEqualTo("Hasina Akter");
        assertThat(result.matches().get(0).details())
                .as("the provider's own detail must survive into the match — it is what a "
                        + "reviewer reads to judge the lead")
                .isNotBlank();
        assertThat(result.matches().get(0).strength())
                .as("and the provider's confidence must survive too")
                .isEqualTo(0.97);
    }

    @DisplayName("a name that is not in the map is CLEAR")
    @Test
    void aNameThatIsNotInTheMapIsClear() {
        MockScreeningProvider provider = MockScreeningProvider.fromClasspath(RESOURCE);

        ScreeningResult result = provider.screen(request("A Customer Nobody Has Heard Of"));

        assertThat(result.outcome())
                .as("the list IS the map, so a name that is not in it is not on the list")
                .isEqualTo(ScreeningOutcome.CLEAR);
        assertThat(result.matches())
                .as("and a CLEAR has no match to look at")
                .isEmpty();
    }

    @DisplayName("a CLEAR still carries the provider's name")
    @Test
    void aClearStillCarriesTheProvidersName() {
        MockScreeningProvider provider = MockScreeningProvider.fromClasspath(RESOURCE);

        ScreeningResult result = provider.screen(request("A Customer Nobody Has Heard Of"));

        assertThat(result.providerName())
                .as("a CLEAR is exactly the result most likely to be mistaken for a real "
                        + "one — a bank reading 'no match' does not think to ask which "
                        + "engine said so — so the provenance must be on it")
                .isEqualTo(MockScreeningProvider.NAME);
        assertThat(result.modelVersion())
                .as("and the model version with it, because two versions of the same "
                        + "provider are two different engines")
                .isEqualTo(MockScreeningProvider.MODEL_VERSION);
    }

    @DisplayName("the provider names itself, and the name says what it is")
    @Test
    void theProviderNamesItself() {
        MockScreeningProvider provider = MockScreeningProvider.fromClasspath(RESOURCE);

        assertThat(provider.providerName())
                .as("the name is recorded on every stored screening result, so a reader "
                        + "months later must be able to see at a glance that the answer "
                        + "came from a test provider — hence 'mock' in the name")
                .contains("mock");
        assertThat(provider.productionReady())
                .as("the provider says it is not production-ready — MASTER.md task 9.5: "
                        + "the mock 'MUST be clearly marked as not production-ready, "
                        + "because the prod profile provider guard must refuse it'")
                .isFalse();
    }

    @DisplayName("the lookup ignores case and surrounding spaces")
    @Test
    void theLookupIgnoresCaseAndSpaces() {
        MockScreeningProvider provider = MockScreeningProvider.fromClasspath(RESOURCE);

        assertThat(provider.screen(request("hasina akter")).outcome())
                .as("names arrive from an OCR with inconsistent capitalisation, and a "
                        + "provider that missed on a capitalisation difference would "
                        + "report CLEAR on a real PEP — so the lookup normalises")
                .isEqualTo(ScreeningOutcome.HIT);
        assertThat(provider.screen(request("  HASINA AKTER  ")).outcome())
                .as("and the same for surrounding whitespace")
                .isEqualTo(ScreeningOutcome.HIT);
    }

    @DisplayName("a POTENTIAL_MATCH entry produces a POTENTIAL_MATCH")
    @Test
    void aPotentialMatchEntryProducesAPotentialMatch() {
        MockScreeningProvider provider = MockScreeningProvider.fromClasspath(RESOURCE);

        ScreeningResult result = provider.screen(request("Rahim Chowdhury"));

        assertThat(result.outcome())
                .as("a potential match is a LEAD and a different fact from a hit — a "
                        + "provider that turned every entry into a HIT would make the "
                        + "POTENTIAL_MATCH case unreachable")
                .isEqualTo(ScreeningOutcome.POTENTIAL_MATCH);
        assertThat(result.outcome().requiresHumanReview())
                .as("and it still requires a human, because a lead is still a lead")
                .isTrue();
    }

    @DisplayName("an entry written as CLEAR produces a CLEAR, not a hit")
    @Test
    void anEntryWrittenAsClearProducesAClear() {
        MockScreeningProvider provider = MockScreeningProvider.fromClasspath(RESOURCE);

        ScreeningResult result = provider.screen(request("Sultana Begum"));

        assertThat(result.outcome())
                .as("the map can say 'we checked this name and it is not on the list, and "
                        + "here is the note saying so' — which is a different record from "
                        + "'not in the map at all', and a provider that turned every entry "
                        + "into a HIT would say the opposite of what the map says")
                .isEqualTo(ScreeningOutcome.CLEAR);
        assertThat(result.matches())
                .as("and a CLEAR has nothing for a reviewer to look at")
                .isEmpty();
    }

    @DisplayName("a map that is not a mapping is refused")
    @Test
    void aMapThatIsNotAMappingIsRefused() {
        assertThatThrownBy(() -> MockScreeningProvider.fromYaml("- just\n- a\n- list\n"))
                .as("a malformed map must fail loudly — a provider that silently read "
                        + "nothing would report every customer as CLEAR")
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("entries");
    }

    @DisplayName("a map with no entries list is refused")
    @Test
    void aMapWithNoEntriesListIsRefused() {
        assertThatThrownBy(() -> MockScreeningProvider.fromYaml("something: else\n"))
                .as("a map with no 'entries' is a map that would screen nobody")
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("entries");
    }

    @DisplayName("a missing map on the classpath is refused")
    @Test
    void aMissingMapOnTheClasspathIsRefused() {
        assertThatThrownBy(() -> MockScreeningProvider.fromClasspath(
                "screening/there-is-no-such-file.yml"))
                .as("a provider whose map is missing must not start — it would report "
                        + "every customer as CLEAR, which is the most dangerous failure "
                        + "this component could have")
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("classpath");
    }

    @DisplayName("an entry with an unknown outcome is refused")
    @Test
    void anEntryWithAnUnknownOutcomeIsRefused() {
        assertThatThrownBy(() -> MockScreeningProvider.fromYaml(
                "entries:\n  - name: Someone\n    outcome: MAYBE\n"))
                .as("an outcome the platform does not know must not be silently treated "
                        + "as something else")
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("MAYBE");
    }

    @DisplayName("an entry with no name is refused")
    @Test
    void anEntryWithNoNameIsRefused() {
        assertThatThrownBy(() -> MockScreeningProvider.fromYaml(
                "entries:\n  - outcome: HIT\n"))
                .as("an entry with no name cannot be matched against anything")
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("name");
    }

    @DisplayName("the provider can be built from an explicit map")
    @Test
    void theProviderCanBeBuiltFromAnExplicitMap() {
        MockScreeningProvider provider = new MockScreeningProvider(
                Map.of("A Pep",
                        new ScreeningMatch(ScreeningCategory.PEP, "A Pep", "on the list",
                                0.5)));

        ScreeningResult result = provider.screen(request("A Pep"));

        assertThat(result.outcome()).isEqualTo(ScreeningOutcome.HIT);
        assertThat(result.matches()).hasSize(1);
        assertThat(result.providerName()).isEqualTo(MockScreeningProvider.NAME);
    }

    /**
     * A screening request for the given name.
     *
     * @param fullName the name to screen
     * @return the request
     */
    private static ScreeningRequest request(String fullName) {
        return new ScreeningRequest(
                UUID.randomUUID(),
                UUID.randomUUID(),
                UUID.randomUUID(),
                fullName,
                "1990-01-01",
                "Bangladeshi");
    }
}
