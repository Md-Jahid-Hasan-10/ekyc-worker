package com.ekyc.worker.document.mrz;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/**
 * The MRZ parser's contract.
 *
 * <p>MASTER.md task 8.9: "the parser validates check digits against synthetic
 * fixtures" and "the valid ones parse and the corrupted ones fail with the
 * correct reason code".
 *
 * <p>The corrupted fixtures are the important half. A parser that accepted
 * everything would pass a suite that only checked the valid fixtures, and it
 * would do so while being useless — because the check digit is the platform's
 * only cryptographic forgery signal.
 */
class MrzParserTest {

    private final MrzParser parser = new MrzParser();

    // =====================================================================
    // The check digit algorithm itself.
    // =====================================================================

    @Nested
    @DisplayName("The check digit algorithm")
    class TheCheckDigitAlgorithm {

        @Test
        @DisplayName("matches the ICAO published specimen")
        void matchesTheIcaoSpecimen() {
            // The ICAO 9303 Part 4 TD3 specimen, with its published check
            // digits. If the algorithm is wrong, these are wrong.
            String line2 = MrzFixtures.ICAO_TD3_LINE_2;

            assertThat(CheckDigit.compute(line2.substring(0, 9))).as("document number")
                    .isEqualTo(6);
            assertThat(CheckDigit.compute(line2.substring(13, 19))).as("date of birth")
                    .isEqualTo(2);
            assertThat(CheckDigit.compute(line2.substring(21, 27))).as("date of expiry")
                    .isEqualTo(9);
            assertThat(CheckDigit.compute(line2.substring(28, 42))).as("personal number")
                    .isEqualTo(1);
        }

        @Test
        @DisplayName("computes the composite over the positions ICAO covers")
        void computesTheCompositeOverTheIcaoPositions() {
            // The composite covers positions 1-10, 14-20 and 22-43 of line 2.
            // Positions 11-13 (the nationality) and 21 (the sex) are EXCLUDED,
            // and the weights restart over the concatenated selection.
            //
            // The published specimen's composite is 0, and this is the test
            // that pins the scope. A parser that computed the composite over
            // the WHOLE of line 2 would get 6 -- because the two excluded
            // fields contribute exactly 6 to the sum -- and would REJECT the
            // specimen ICAO published.
            String line2 = MrzFixtures.ICAO_TD3_LINE_2;

            String compositeInput =
                    line2.substring(0, 10) + line2.substring(13, 20) + line2.substring(21, 43);

            assertThat(CheckDigit.compute(compositeInput)).as("the composite, over ICAO's positions")
                    .isEqualTo(0);
            assertThat(CheckDigit.compute(compositeInput)).as("the composite written on the specimen")
                    .isEqualTo(line2.charAt(43) - '0');
        }

        @Test
        @DisplayName("gives a different answer over the whole line than over ICAO's positions")
        void distinguishesTheCompositeScopes() {
            // The two scopes disagree, and the disagreement is why the scope
            // has to be right rather than approximately right. If they agreed,
            // this test would be asserting nothing.
            String line2 = MrzFixtures.ICAO_TD3_LINE_2;

            String compositeInput =
                    line2.substring(0, 10) + line2.substring(13, 20) + line2.substring(21, 43);

            assertThat(CheckDigit.compute(line2.substring(0, 43)))
                    .as("the whole line, which is NOT what ICAO specifies")
                    .isNotEqualTo(CheckDigit.compute(compositeInput));
        }

        @Test
        @DisplayName("uses the ICAO character values")
        void usesTheIcaoCharacterValues() {
            assertThat(CheckDigit.valueOf('0')).isEqualTo(0);
            assertThat(CheckDigit.valueOf('9')).isEqualTo(9);
            assertThat(CheckDigit.valueOf('A')).isEqualTo(10);
            assertThat(CheckDigit.valueOf('Z')).isEqualTo(35);
            assertThat(CheckDigit.valueOf('<')).as("the filler is zero").isEqualTo(0);
        }

        @Test
        @DisplayName("weights by 7, 3, 1 from the left")
        void weightsBySevenThreeOne() {
            // "A" is 10. 10*7 = 70 -> 0 mod 10. "B" is 11, 11*3 = 33 -> 3.
            // "C" is 12, 12*1 = 12 -> 2. So "ABC" is 0+3+2 = 5.
            assertThat(CheckDigit.compute("ABC")).isEqualTo(5);
        }

        @Test
        @DisplayName("rejects a character outside the ICAO set")
        void rejectsAnIllegalCharacter() {
            assertThatThrownBy(() -> CheckDigit.valueOf('#'))
                    .isInstanceOf(MrzValidationException.class)
                    .satisfies(e -> assertThat(((MrzValidationException) e).code())
                            .isEqualTo(MrzValidationCode.ILLEGAL_CHARACTER));
        }

        @Test
        @DisplayName("detects an adjacent transposition")
        void detectsAnAdjacentTransposition() {
            // The whole reason the weights are 7, 3, 1 and not 2, 1: swapping
            // two adjacent characters has to change the check digit, or the
            // check digit catches nothing.
            String original = "L898902C3";
            String transposed = "L899802C3";

            assertThat(CheckDigit.compute(original)).isNotEqualTo(CheckDigit.compute(transposed));
        }
    }

    // =====================================================================
    // Parsing a valid TD3.
    // =====================================================================

    @Nested
    @DisplayName("A valid TD3")
    class AValidTd3 {

        @Test
        @DisplayName("parses the ICAO specimen")
        void parsesTheIcaoSpecimen() {
            MrzDocument document = parser.read(MrzFixtures.icaoTd3());

            assertThat(document.format()).isEqualTo(MrzFormat.TD3);
            assertThat(document.documentCode()).isEqualTo("P");
            assertThat(document.issuingState()).isEqualTo("UTO");
            assertThat(document.surname()).isEqualTo("ERIKSSON");
            assertThat(document.givenNames()).isEqualTo("ANNA MARIA");
            assertThat(document.documentNumber()).isEqualTo("L898902C3");
            assertThat(document.nationality()).isEqualTo("UTO");
            assertThat(document.sex()).isEqualTo("F");
            assertThat(document.personalNumber()).contains("ZE184226B");
        }

        @Test
        @DisplayName("reads the dates")
        void readsTheDates() {
            MrzDocument document = parser.read(MrzFixtures.icaoTd3());

            // 740812 is 12 August 1974. The century is resolved by the window
            // rule: the nearest year that makes it a plausible birth date.
            assertThat(document.dateOfBirth()).isEqualTo(LocalDate.of(1974, 8, 12));
            // 120415 is 15 April 2012.
            assertThat(document.dateOfExpiry()).isEqualTo(LocalDate.of(2012, 4, 15));
        }

        @Test
        @DisplayName("puts the surname first in the full name")
        void putsTheSurnameFirst() {
            assertThat(parser.read(MrzFixtures.icaoTd3()).fullName())
                    .isEqualTo("ERIKSSON ANNA MARIA");
        }

        @Test
        @DisplayName("splits the given names on the double filler")
        void splitsTheGivenNames() {
            assertThat(parser.read(MrzFixtures.icaoTd3()).givenNameComponents())
                    .containsExactly("ANNA", "MARIA");
        }
    }

    // =====================================================================
    // Parsing a valid TD1.
    // =====================================================================

    @Nested
    @DisplayName("A valid TD1")
    class AValidTd1 {

        @Test
        @DisplayName("parses every field")
        void parsesEveryField() {
            MrzDocument document = parser.read(MrzFixtures.td1());

            assertThat(document.format()).isEqualTo(MrzFormat.TD1);
            assertThat(document.documentCode()).isEqualTo("I");
            assertThat(document.issuingState()).isEqualTo("UTO");
            assertThat(document.surname()).isEqualTo("ERIKSSON");
            assertThat(document.givenNames()).isEqualTo("ANNA MARIA");
            assertThat(document.documentNumber()).isEqualTo("L898902C3");
            assertThat(document.nationality()).isEqualTo("UTO");
            assertThat(document.sex()).isEqualTo("F");
            assertThat(document.dateOfBirth()).isEqualTo(LocalDate.of(1974, 8, 12));
            assertThat(document.dateOfExpiry()).isEqualTo(LocalDate.of(2012, 4, 15));
        }

        @Test
        @DisplayName("reads the name from the third line")
        void readsTheNameFromTheThirdLine() {
            // The TD1 puts the name on line 3, not line 1. A parser that read
            // the name from the wrong line would produce confident nonsense.
            MrzDocument document = parser.read(MrzFixtures.td1());
            assertThat(document.fullName()).isEqualTo("ERIKSSON ANNA MARIA");
        }

        @Test
        @DisplayName("parses a TD1 built by an independent implementation")
        void parsesAnIndependentlyBuiltTd1() {
            // This fixture's check digits were computed by a DIFFERENT
            // implementation, which shares no code with this one. Agreement
            // between them is evidence that this parser's layout and check
            // digits agree with the implementation used to validate
            // real-world documents -- not a restatement of this parser's own
            // arithmetic.
            MrzDocument document = parser.read(MrzFixtures.REFERENCE_TD1);

            assertThat(document.format()).isEqualTo(MrzFormat.TD1);
            assertThat(document.documentCode()).isEqualTo("I");
            assertThat(document.issuingState()).isEqualTo("UTO");
            assertThat(document.surname()).isEqualTo("ERIKSSON");
            assertThat(document.givenNames()).isEqualTo("ANNA MARIA");
            assertThat(document.documentNumber()).isEqualTo("L898902C3");
            assertThat(document.nationality()).isEqualTo("UTO");
            assertThat(document.sex()).isEqualTo("F");
            assertThat(document.dateOfBirth()).isEqualTo(LocalDate.of(1974, 8, 12));
            assertThat(document.dateOfExpiry()).isEqualTo(LocalDate.of(2012, 4, 15));
        }
    }

    // =====================================================================
    // The corrupted fixtures -- the half that matters.
    // =====================================================================

    @Nested
    @DisplayName("A corrupted check digit")
    class ACorruptedCheckDigit {

        @Test
        @DisplayName("fails with the document-number code")
        void failsWithTheDocumentNumberCode() {
            // Position 0 of line 2 is the first character of the document
            // number. Changing it breaks the document number's own check digit.
            List<String> corrupted = MrzFixtures.icaoTd3WithLine2CharChanged(0, 'X');

            assertThatThrownBy(() -> parser.read(corrupted))
                    .isInstanceOf(MrzValidationException.class)
                    .satisfies(e -> assertThat(((MrzValidationException) e).code())
                            .isEqualTo(MrzValidationCode.DOCUMENT_NUMBER_CHECK_DIGIT_MISMATCH));
        }

        @Test
        @DisplayName("fails with the date-of-birth code")
        void failsWithTheDateOfBirthCode() {
            // Position 13 is the first character of the date of birth.
            List<String> corrupted = MrzFixtures.icaoTd3WithLine2CharChanged(13, 'X');

            assertThatThrownBy(() -> parser.read(corrupted))
                    .isInstanceOf(MrzValidationException.class)
                    .satisfies(e -> assertThat(((MrzValidationException) e).code())
                            .isEqualTo(MrzValidationCode.DATE_OF_BIRTH_CHECK_DIGIT_MISMATCH));
        }

        @Test
        @DisplayName("fails with the date-of-expiry code")
        void failsWithTheDateOfExpiryCode() {
            // Position 21 is the first character of the date of expiry.
            List<String> corrupted = MrzFixtures.icaoTd3WithLine2CharChanged(21, 'X');

            assertThatThrownBy(() -> parser.read(corrupted))
                    .isInstanceOf(MrzValidationException.class)
                    .satisfies(e -> assertThat(((MrzValidationException) e).code())
                            .isEqualTo(MrzValidationCode.DATE_OF_EXPIRY_CHECK_DIGIT_MISMATCH));
        }

        @Test
        @DisplayName("fails with the personal-number code")
        void failsWithThePersonalNumberCode() {
            // Position 28 is the first character of the personal number.
            List<String> corrupted = MrzFixtures.icaoTd3WithLine2CharChanged(28, 'X');

            assertThatThrownBy(() -> parser.read(corrupted))
                    .isInstanceOf(MrzValidationException.class)
                    .satisfies(e -> assertThat(((MrzValidationException) e).code())
                            .isEqualTo(MrzValidationCode.PERSONAL_NUMBER_CHECK_DIGIT_MISMATCH));
        }

        @Test
        @DisplayName("fails with the composite code when the composite digit itself is wrong")
        void failsWithTheCompositeCode() {
            // The composite check digit is the last character of line 2. The
            // field it attests to is intact, and the digit that attests to it
            // is wrong -- so the ONLY thing that can catch this is a parser
            // that actually verifies the composite.
            char[] line2 = MrzFixtures.ICAO_TD3_LINE_2.toCharArray();
            line2[43] = 'X';

            List<String> corrupted =
                    List.of(MrzFixtures.ICAO_TD3_LINE_1, new String(line2));

            assertThatThrownBy(() -> parser.read(corrupted))
                    .isInstanceOf(MrzValidationException.class)
                    .satisfies(e -> assertThat(((MrzValidationException) e).code())
                            .isEqualTo(MrzValidationCode.DOCUMENT_CHECK_DIGIT_MISMATCH));
        }

        @Test
        @DisplayName("catches a TD1 optional-data corruption with the composite")
        void catchesATd1OptionalDataCorruptionWithTheComposite() {
            // On a TD1 the optional data has NO check digit of its own -- the
            // check digit at position 30 of line 2 is the COMPOSITE, not the
            // optional data's. So a corrupted optional data field is caught by
            // the composite and by nothing else.
            //
            // This is where the composite earns its place. It is the test that
            // proves the TD1's composite is verified over the right scope.
            List<String> valid = MrzFixtures.td1();
            char[] line1 = valid.get(0).toCharArray();
            line1[20] = 'X';
            List<String> corrupted =
                    List.of(new String(line1), valid.get(1), valid.get(2));

            assertThatThrownBy(() -> parser.read(corrupted))
                    .isInstanceOf(MrzValidationException.class)
                    .satisfies(e -> assertThat(((MrzValidationException) e).code())
                            .isEqualTo(MrzValidationCode.DOCUMENT_CHECK_DIGIT_MISMATCH));
        }

        @Test
        @DisplayName("does not mistake the last character of a TD1's name for a check digit")
        void doesNotMistakeATd1NameCharacterForACheckDigit() {
            // The TD1's composite is the 30th character of LINE 2. Line 3 is
            // the name field and carries NO check digit.
            //
            // A parser that looked for the composite on line 3 would read the
            // last character of the NAME as the composite digit -- on the
            // fixture below that is the filler '<' -- and would then reject
            // every card it is shown, because '<' is not a digit at all.
            //
            // So this test asserts the card parses, and that the name comes
            // back intact. It is the test that would fail if the TD1's layout
            // were read the way the TD3's is.
            MrzDocument document = parser.read(MrzFixtures.td1());

            assertThat(document.format()).isEqualTo(MrzFormat.TD1);
            assertThat(document.surname()).isEqualTo("ERIKSSON");
            assertThat(document.givenNames()).isEqualTo("ANNA MARIA");
        }
    }

    // =====================================================================
    // The structural failures.
    // =====================================================================

    @Nested
    @DisplayName("A malformed MRZ")
    class AMalformedMrz {

        @Test
        @DisplayName("rejects a line of the wrong length")
        void rejectsALineOfTheWrongLength() {
            List<String> corrupted = List.of("P<UTOERIKSSON<<ANNA<MARIA", MrzFixtures.ICAO_TD3_LINE_2);

            assertThatThrownBy(() -> parser.read(corrupted))
                    .isInstanceOf(MrzValidationException.class)
                    .satisfies(e -> assertThat(((MrzValidationException) e).code())
                            .isEqualTo(MrzValidationCode.MALFORMED_MRZ));
        }

        @Test
        @DisplayName("rejects the wrong number of lines")
        void rejectsTheWrongNumberOfLines() {
            assertThatThrownBy(() -> parser.read(List.of("only one line")))
                    .isInstanceOf(MrzValidationException.class)
                    .satisfies(e -> assertThat(((MrzValidationException) e).code())
                            .isEqualTo(MrzValidationCode.MALFORMED_MRZ));
        }

        @Test
        @DisplayName("rejects an empty MRZ")
        void rejectsAnEmptyMrz() {
            assertThatThrownBy(() -> parser.read(""))
                    .isInstanceOf(MrzValidationException.class)
                    .satisfies(e -> assertThat(((MrzValidationException) e).code())
                            .isEqualTo(MrzValidationCode.MALFORMED_MRZ));
        }

        @Test
        @DisplayName("rejects a character outside the ICAO set")
        void rejectsAnIllegalCharacter() {
            char[] line2 = MrzFixtures.ICAO_TD3_LINE_2.toCharArray();
            line2[0] = '#';

            assertThatThrownBy(() -> parser.read(List.of(MrzFixtures.ICAO_TD3_LINE_1, new String(line2))))
                    .isInstanceOf(MrzValidationException.class)
                    .satisfies(e -> assertThat(((MrzValidationException) e).code())
                            .isEqualTo(MrzValidationCode.ILLEGAL_CHARACTER));
        }

        @Test
        @DisplayName("rejects a document code it does not read")
        void rejectsAnUnsupportedDocumentCode() {
            // "V" is a visa, whose MRZ is a different layout entirely.
            char[] line1 = MrzFixtures.ICAO_TD3_LINE_1.toCharArray();
            line1[0] = 'V';

            assertThatThrownBy(() -> parser.read(List.of(new String(line1), MrzFixtures.ICAO_TD3_LINE_2)))
                    .isInstanceOf(MrzValidationException.class)
                    .satisfies(e -> assertThat(((MrzValidationException) e).code())
                            .isEqualTo(MrzValidationCode.UNSUPPORTED_DOCUMENT_TYPE));
        }
    }

    // =====================================================================
    // The reader's behaviour around the edges.
    // =====================================================================

    @Nested
    @DisplayName("The reader")
    class TheReader {

        @Test
        @DisplayName("tolerates a trailing newline")
        void toleratesATrailingNewline() {
            // An OCR result very often ends with a newline, and splitting on
            // newlines turns that into an empty final element.
            String text = MrzFixtures.ICAO_TD3_LINE_1 + "\n" + MrzFixtures.ICAO_TD3_LINE_2 + "\n";

            assertThatCode(() -> parser.read(text)).doesNotThrowAnyException();
        }

        @Test
        @DisplayName("tolerates trailing whitespace on a line")
        void toleratesTrailingWhitespace() {
            String text =
                    MrzFixtures.ICAO_TD3_LINE_1 + "  \n" + MrzFixtures.ICAO_TD3_LINE_2 + " \r\n";

            assertThatCode(() -> parser.read(text)).doesNotThrowAnyException();
        }

        @Test
        @DisplayName("reports the formats it supports")
        void reportsTheFormatsItSupports() {
            assertThat(parser.supportedFormats()).containsExactlyInAnyOrder(MrzFormat.TD3, MrzFormat.TD1);
        }

        @Test
        @DisplayName("treats the expiry date as inclusive")
        void treatsTheExpiryDateAsInclusive() {
            MrzDocument document = parser.read(MrzFixtures.icaoTd3());

            // A passport whose expiry is today is valid today.
            assertThat(document.isExpiredOn(document.dateOfExpiry())).isFalse();
            assertThat(document.isExpiredOn(document.dateOfExpiry().plusDays(1))).isTrue();
        }

        @Test
        @DisplayName("marks a check-digit failure as not retryable")
        void marksACheckDigitFailureAsNotRetryable() {
            // A check-digit mismatch is evidence about the DOCUMENT, not about
            // the scan. The two call for opposite responses, so the code has
            // to say which one it is.
            assertThat(MrzValidationCode.DATE_OF_BIRTH_CHECK_DIGIT_MISMATCH.isRetryable())
                    .isFalse();
            assertThat(MrzValidationCode.MALFORMED_MRZ.isRetryable()).isTrue();
        }
    }

    // =====================================================================
    // The transliteration.
    // =====================================================================

    @Nested
    @DisplayName("The transliteration")
    class TheTransliteration {

        @Test
        @DisplayName("renders the filler as a space between name components")
        void removesTheFiller() {
            // A single filler separates one name component from the next
            // (ICAO 9303 Part 6), so it renders as a space -- not as nothing.
            assertThat(Transliteration.transliterate("ANNA<MARIA")).isEqualTo("ANNA MARIA");
        }

        @Test
        @DisplayName("removes the trailing padding from a name")
        void removesTheTrailingPadding() {
            // The run of fillers at the END of the field is padding and
            // carries nothing. It must not turn into a trailing space.
            assertThat(Transliteration.transliterate("ANNA<MARIA<<<<<<<<<<<<"))
                    .isEqualTo("ANNA MARIA");
        }

        @Test
        @DisplayName("renders a hyphenated name as two components")
        void keepsAHyphen() {
            // ICAO 9303's name-field character set is A-Z, 0-9, space and the
            // filler. It has NO hyphen. An issuer that writes a hyphenated name
            // breaks it into two components and separates them with a single
            // filler -- "ANNE<MARIE" -- because the hyphen itself cannot be
            // written.
            //
            // So the filler is not simply deleted. Deleting it turns
            // "ANNE MARIE" into "ANNEMARIE", which is a different name, and a
            // name that does not match the document is a name that fails the
            // matching that follows it.
            assertThat(Transliteration.transliterate("ANNE<MARIE")).isEqualTo("ANNE MARIE");
        }

        @Test
        @DisplayName("separates the surname from the given names on a double filler")
        void separatesTwoNamesOnADoubleFiller() {
            // The other half of the rule: a double filler separates the
            // primary identifier from the secondary one.
            assertThat(Transliteration.transliterate("ANNA<<MARIA")).isEqualTo("ANNA MARIA");
        }

        @Test
        @DisplayName("rejects a literal hyphen, which ICAO does not permit")
        void rejectsALiteralHyphen() {
            // The character set has no hyphen, so a literal one is an illegal
            // character rather than something to be quietly accepted.
            assertThatThrownBy(() -> Transliteration.transliterate("ANNE-MARIE"))
                    .isInstanceOf(MrzValidationException.class)
                    .satisfies(e -> assertThat(((MrzValidationException) e).code())
                            .isEqualTo(MrzValidationCode.ILLEGAL_CHARACTER));
        }

        @Test
        @DisplayName("permits the space, which ICAO's name-field set includes")
        void permitsTheSpace() {
            // ICAO 9303's name-field character set is A-Z, 0-9, the SPACE and
            // the filler. A parser that rejects the space rejects a document
            // the format allows -- and an issuer that writes a literal space
            // where the filler belongs is within the spec.
            assertThat(Transliteration.isPermitted(' ')).isTrue();
            assertThat(Transliteration.transliterate("ANNA MARIA")).isEqualTo("ANNA MARIA");
        }

        @Test
        @DisplayName("does not split the surname at the space between given names")
        void doesNotSplitTheSurnameAtASpace() {
            // The separator must be found in the RAW field. After
            // transliteration the surname/given-names separator looks exactly
            // like the space between two given names, so a surname extracted
            // from the transliterated text would be "ANNA" instead of
            // "ERIKSSON".
            assertThat(Transliteration.transliterateSurname("ERIKSSON<<ANNA<MARIA"))
                    .isEqualTo("ERIKSSON");
        }

        @Test
        @DisplayName("rejects a character outside the ICAO set")
        void rejectsAnIllegalCharacter() {
            assertThatThrownBy(() -> Transliteration.transliterate("ANNA%MARIA"))
                    .isInstanceOf(MrzValidationException.class)
                    .satisfies(e -> assertThat(((MrzValidationException) e).code())
                            .isEqualTo(MrzValidationCode.ILLEGAL_CHARACTER));
        }
    }
}
