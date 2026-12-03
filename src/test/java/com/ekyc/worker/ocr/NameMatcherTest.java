package com.ekyc.worker.ocr;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import org.apache.commons.text.similarity.JaroWinklerSimilarity;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/**
 * Tests the fuzzy name matcher.
 *
 * <p><strong>WHY BOTH EDGES ARE TESTED, AND WHY THAT MATTERS MORE THAN THE MIDDLE.</strong>
 * The task is explicit about it — "a matcher that has only been tested in the middle
 * is not tested" — and the reason is that the two ends fail in opposite directions
 * and neither failure is visible from the middle. A threshold that is too loose
 * passes a test like "Rahim" against "Rahiman" (the pair a reasonable engineer
 * tries first) while letting "Rahim" through against "Karim" (the pair that is
 * fraud). A threshold that is too tight fails the same first test and rejects a
 * legitimate customer. Both look fine in the middle, where every metric agrees.
 */
@DisplayName("NameMatcher")
class NameMatcherTest {

    @Nested
    @DisplayName("the edges the task names")
    class TheEdges {

        @Test
        @DisplayName("matches a name that differs only by a trailing character")
        void matchesANameThatDiffersOnlyByATrailingCharacter() {
            // "Rahim" vs "Rahiman" MUST match. The OCR picked up an extra
            // character, or the customer typed the long form. This is a
            // legitimate customer and rejecting them is a business failure.
            NameMatcher.NameMatchResult result =
                    NameMatcher.compare("Rahiman", "Rahim");

            assertThat(result.verdict()).isEqualTo(NameMatcher.Verdict.MATCH);
            assertThat(result.score())
                    .as("the score must be high, because the two names share five "
                            + "of six characters in the same places")
                    .isGreaterThanOrEqualTo(NameMatcher.MATCH_THRESHOLD);
        }

        @Test
        @DisplayName("does not match a name that differs in its second letter")
        void doesNotMatchANameThatDiffersInItsSecondLetter() {
            // "Rahim" vs "Karim" MUST NOT match. The 'R' was read as a 'K' —
            // a single-character transcription error, which is the most common
            // kind of OCR error there is, and the one this matcher exists to
            // catch.
            //
            // It must be a DEFINITIVE mismatch rather than an UNKNOWN: the
            // difference is real, and routing it to a human as "could not tell"
            // would hide a finding behind a queue.
            NameMatcher.NameMatchResult result =
                    NameMatcher.compare("Rahim", "Karim");

            assertThat(result.verdict()).isEqualTo(NameMatcher.Verdict.MISMATCH);
            assertThat(result.score())
                    .as("the score must be below the insufficient-evidence band, "
                            + "because this pair is a definitive difference and "
                            + "not merely an unreadable one")
                    .isLessThan(NameMatcher.INSUFFICIENT_EVIDENCE_THRESHOLD);
        }

        @Test
        @DisplayName("does not match an unrelated name")
        void doesNotMatchAnUnrelatedName() {
            // "Rahim" vs "Abdul" MUST NOT match. These share no characters at
            // all beyond the vowels, which is the clearest possible mismatch.
            NameMatcher.NameMatchResult result =
                    NameMatcher.compare("Rahim", "Abdul");

            assertThat(result.verdict()).isEqualTo(NameMatcher.Verdict.MISMATCH);
        }

        @Test
        @DisplayName("separates the matching edge from the mismatching ones")
        void separatesTheMatchingEdgeFromTheMismatchingOnes() {
            // The threshold is only meaningful if there is a GAP between the
            // pair that must match and the pair that must not. A threshold with
            // no gap around it is a threshold that will be flipped by the next
            // name nobody thought of, so the gap is asserted directly rather
            // than left to the individual verdicts.
            double matching = NameMatcher.compare("Rahiman", "Rahim").score();
            double mismatching = NameMatcher.compare("Rahim", "Karim").score();

            assertThat(matching - mismatching)
                    .as("the gap between the match edge and the nearest mismatch "
                            + "edge must be wide enough for a threshold to sit "
                            + "inside it")
                    .isGreaterThan(0.15);
        }
    }

    @Nested
    @DisplayName("a missing name")
    class AMissingName {

        @Test
        @DisplayName("is unknown when the document has no name")
        void isUnknownWhenTheDocumentHasNoName() {
            NameMatcher.NameMatchResult result =
                    NameMatcher.compare(null, "Rahim");

            assertThat(result.verdict())
                    .as("a null name is the ABSENCE of a check, not a passed check")
                    .isEqualTo(NameMatcher.Verdict.UNKNOWN);
            assertThat(result.isMatch()).isFalse();
        }

        @Test
        @DisplayName("is unknown when the customer has no name")
        void isUnknownWhenTheCustomerHasNoName() {
            NameMatcher.NameMatchResult result =
                    NameMatcher.compare("Rahim", null);

            assertThat(result.verdict()).isEqualTo(NameMatcher.Verdict.UNKNOWN);
        }

        @Test
        @DisplayName("is unknown when both are null")
        void isUnknownWhenBothAreNull() {
            NameMatcher.NameMatchResult result = NameMatcher.compare(null, null);

            assertThat(result.verdict()).isEqualTo(NameMatcher.Verdict.UNKNOWN);
        }

        @Test
        @DisplayName("is unknown when one is empty")
        void isUnknownWhenOneIsEmpty() {
            assertThat(NameMatcher.compare("", "Rahim").verdict())
                    .isEqualTo(NameMatcher.Verdict.UNKNOWN);
            assertThat(NameMatcher.compare("Rahim", "").verdict())
                    .isEqualTo(NameMatcher.Verdict.UNKNOWN);
        }

        @Test
        @DisplayName("is unknown when one is only whitespace and punctuation")
        void isUnknownWhenOneIsOnlyWhitespaceAndPunctuation() {
            // A name made of nothing but punctuation normalises to the empty
            // string. The empty string must not be treated as matching
            // everything, which is the failure this whole branch exists to
            // prevent.
            NameMatcher.NameMatchResult result =
                    NameMatcher.compare("Rahim", "  ... --- !!! ");

            assertThat(result.verdict()).isEqualTo(NameMatcher.Verdict.UNKNOWN);
        }

        @Test
        @DisplayName("never matches an empty name against itself")
        void neverMatchesAnEmptyNameAgainstItself() {
            // The nastiest version of the bug: two empty strings are EQUAL, and
            // an implementation that returns MATCH on equality would report a
            // match for two names that are both absent.
            NameMatcher.NameMatchResult result = NameMatcher.compare("", "");

            assertThat(result.verdict()).isEqualTo(NameMatcher.Verdict.UNKNOWN);
            assertThat(result.isMatch()).isFalse();
        }

        @Test
        @DisplayName("says why it could not tell")
        void saysWhyItCouldNotTell() {
            // The reason travels with the verdict so that a reviewer reading a
            // finding can see WHY the matcher could not decide.
            NameMatcher.NameMatchResult result = NameMatcher.compare(null, "Rahim");

            assertThat(result.reason()).isNotBlank();
        }
    }

    @Nested
    @DisplayName("missing components")
    class MissingComponents {

        @Test
        @DisplayName("matches a document name that was truncated")
        void matchesADocumentNameThatWasTruncated() {
            // The document was cut off and shows only "Rahim", while the form
            // has the full "Rahim Uddin". That is a truncation, not a
            // mismatch, and the customer is legitimate.
            NameMatcher.NameMatchResult result =
                    NameMatcher.compare("Rahim", "Rahim Uddin");

            assertThat(result.verdict()).isEqualTo(NameMatcher.Verdict.MATCH);
        }

        @Test
        @DisplayName("matches a form that omits the middle name")
        void matchesAFormThatOmitsTheMiddleName() {
            // The customer typed "Karim" and the document says "Karim Uddin".
            // Same thing, the other way round.
            NameMatcher.NameMatchResult result =
                    NameMatcher.compare("Karim Uddin", "Karim");

            assertThat(result.verdict()).isEqualTo(NameMatcher.Verdict.MATCH);
        }

        @Test
        @DisplayName("matches when the only difference is an extra middle name")
        void matchesWhenTheOnlyDifferenceIsAnExtraMiddleName() {
            NameMatcher.NameMatchResult result =
                    NameMatcher.compare("Mohammed Karim", "Karim Mohammed");

            assertThat(result.verdict()).isEqualTo(NameMatcher.Verdict.MATCH);
        }
    }

    @Nested
    @DisplayName("normalisation")
    class Normalisation {

        @Test
        @DisplayName("ignores case")
        void ignoresCase() {
            assertThat(NameMatcher.compare("RAHIM UDDIN", "Rahim Uddin").verdict())
                    .isEqualTo(NameMatcher.Verdict.MATCH);
        }

        @Test
        @DisplayName("ignores punctuation")
        void ignoresPunctuation() {
            // A hyphen, an apostrophe and a full stop are all common in names
            // and none of them is part of the name.
            assertThat(NameMatcher.compare("Rahim-Uddin", "Rahim Uddin").verdict())
                    .isEqualTo(NameMatcher.Verdict.MATCH);
            assertThat(NameMatcher.compare("O'Brien", "OBrien").verdict())
                    .isEqualTo(NameMatcher.Verdict.MATCH);
        }

        @Test
        @DisplayName("ignores extra whitespace")
        void ignoresExtraWhitespace() {
            assertThat(NameMatcher.compare("  Rahim   Uddin  ", "Rahim Uddin").verdict())
                    .isEqualTo(NameMatcher.Verdict.MATCH);
        }

        @Test
        @DisplayName("ignores word order")
        void ignoresWordOrder() {
            // The Bangla name order is given-name-first and the English one is
            // family-name-first. The same person types their name either way.
            assertThat(NameMatcher.compare("Mohammed Karim", "Karim Mohammed").verdict())
                    .isEqualTo(NameMatcher.Verdict.MATCH);
        }

        @Test
        @DisplayName("transliterates Bangla to Latin")
        void transliteratesBanglaToLatin() {
            // The document is in Bangla and the form is in English. These are the
            // same name, and the matcher has to see that.
            NameMatcher.NameMatchResult result =
                    NameMatcher.compare("রহিম উদ্দিন", "Rahim Uddin");

            assertThat(result.verdict())
                    .as("a Bangla name on the document and its Latin transliteration "
                            + "on the form are the same name")
                    .isEqualTo(NameMatcher.Verdict.MATCH);
        }

        @Test
        @DisplayName("strips Latin diacritics")
        void stripsLatinDiacritics() {
            assertThat(NameMatcher.compare("José García", "Jose Garcia").verdict())
                    .isEqualTo(NameMatcher.Verdict.MATCH);
        }

        @Test
        @DisplayName("treats Bengali and Western digits as the same number")
        void treatsBengaliAndWesternDigitsAsTheSameNumber() {
            // ১৫ and 15 are the same number. A name is not usually a number,
            // but a document number field goes through the same normalisation
            // path, and the digit handling has to live somewhere.
            assertThat(NameMatcher.normalise("১৫")).isEqualTo("15");
        }

        @Test
        @DisplayName("keeps the Bengali combining marks when transliterating")
        void keepsTheBengaliCombiningMarksWhenTransliterating() {
            // A Bengali name's vowel signs are NON_SPACING_MARK characters. If
            // the diacritic stripper ran BEFORE the transliteration it would
            // delete them and produce a different name.
            //
            // THE WHOLE TRANSLITERATION IS ASSERTED, NOT A LETTER.
            //
            // This test used to assert only `contains("u")`, and it PASSED with
            // the stripper running first. That is a false negative of exactly
            // the kind this project keeps looking for: with the marks stripped
            // the name transliterates to "udadan", which still contains a "u",
            // so the assertion said "the vowel signs survived" while they had
            // been destroyed.
            //
            // The correct output is "uddin" — the signs for the short "u" and
            // the long "i" are what distinguish it from "dad" or "dan". Assert
            // the whole string, because a partial assertion of this shape
            // cannot tell a surviving vowel sign from an accidental "u".
            assertThat(NameMatcher.normalise("উদ্দিন"))
                    .as("the transliteration must keep the vowel signs, so the "
                            + "name must come out as 'uddin' and not as 'udadan' "
                            + "or 'dad'")
                    .isEqualTo("uddin");
        }
    }

    @Nested
    @DisplayName("the result")
    class TheResult {

        @Test
        @DisplayName("carries the score so a reviewer can see how close it was")
        void carriesTheScoreSoAReviewerCanSeeHowCloseItWas() {
            NameMatcher.NameMatchResult result =
                    NameMatcher.compare("Rahiman", "Rahim");

            assertThat(result.score())
                    .as("the score is the point: a MATCH that scored 0.86 and a "
                            + "MATCH that scored 0.99 are different findings")
                    .isGreaterThan(0.0)
                    .isLessThanOrEqualTo(1.0);
        }

        @Test
        @DisplayName("reports an exact match as a perfect score")
        void reportsAnExactMatchAsAPerfectScore() {
            NameMatcher.NameMatchResult result =
                    NameMatcher.compare("Rahim Uddin", "Rahim Uddin");

            assertThat(result.verdict()).isEqualTo(NameMatcher.Verdict.MATCH);
            assertThat(result.score()).isEqualTo(1.0);
        }

        @Test
        @DisplayName("is not a match when it says it is unknown")
        void isNotAMatchWhenItSaysItIsUnknown() {
            // UNKNOWN must never be readable as a pass. If a caller checks
            // `!isMatch()` to decide the name is DIFFERENT, and UNKNOWN were a
            // MISMATCH, then a missing name would be reported as a mismatch
            // finding rather than a review.
            assertThat(NameMatcher.compare(null, "Rahim").isMatch()).isFalse();
            assertThat(NameMatcher.compare(null, "Rahim").isUnknown()).isTrue();
        }
    }

    @Nested
    @DisplayName("the thresholds")
    class TheThresholds {

        @Test
        @DisplayName("are named constants, not magic numbers")
        void areNamedConstantsNotMagicNumbers() {
            // The task requires the threshold to be a CONSTANT with a name and a
            // comment explaining what it trades off. A test cannot check the
            // comment, but it CAN check that the constant exists and that the
            // verdict actually follows it — which is what a magic number inline
            // would break the moment someone changed one of them.
            assertThat(NameMatcher.MATCH_THRESHOLD).isBetween(0.0, 1.0);
            assertThat(NameMatcher.INSUFFICIENT_EVIDENCE_THRESHOLD)
                    .as("the insufficient-evidence band must sit BELOW the match "
                            + "threshold, or the MATCH verdict could never be "
                            + "reached")
                    .isLessThan(NameMatcher.MATCH_THRESHOLD);
        }

        @Test
        @DisplayName("put the band between a match and a mismatch")
        void putTheBandBetweenAMatchAndAMismatch() {
            // A pair in the band comes back UNKNOWN rather than MISMATCH. This
            // is the third verdict the task asks for, and it has to be
            // REACHABLE — a band that nothing ever lands in is not a band, and
            // a test that asserts a band exists without asserting anything
            // lands in it proves nothing.
            //
            // "Rahim" and "Rafiq" are genuinely different names that score
            // 0.787: close enough that the matcher should not claim they are
            // the same name, and close enough that it should not claim they are
            // different people either. A human decides.
            String document = "Rahim";
            String customer = "Rafiq";

            double score = NameMatcher.compare(document, customer).score();
            assertThat(score)
                    .as("this pair is close enough to be ambiguous and far "
                            + "enough to be in the band")
                    .isGreaterThanOrEqualTo(NameMatcher.INSUFFICIENT_EVIDENCE_THRESHOLD);
            assertThat(score)
                    .isLessThan(NameMatcher.MATCH_THRESHOLD);

            assertThat(NameMatcher.compare(document, customer).verdict())
                    .as("a pair in the band is UNKNOWN: a human decides")
                    .isEqualTo(NameMatcher.Verdict.UNKNOWN);
        }
    }

    /**
     * Pins the score to the metric that computes it.
     *
     * <p><strong>WHY THESE TESTS EXIST AT ALL, GIVEN THAT THE OTHER TESTS ALREADY
     * COVER THE VERDICTS.</strong> Because the other tests check the VERDICT, and
     * the verdict is a threshold comparison — so a score that is wrong by a little
     * still passes them. The threshold and the score were chosen by measurement
     * against specific numbers (0.943 / 0.733 / 0.467), and those numbers are the
     * actual specification. If the metric underneath changes, the threshold
     * silently becomes wrong: it may still classify the three named pairs
     * correctly, while classifying pairs nobody thought about incorrectly.
     *
     * <p>So these tests assert the SCORE, against the library directly. They are
     * the ones that would notice a metric drift.
     */
    @Nested
    @DisplayName("the similarity metric")
    class TheSimilarityMetric {

        /**
         * The score for a pair, read from the matcher.
         */
        private double score(String first, String second) {
            return NameMatcher.compare(first, second).score();
        }

        @Test
        @DisplayName("scores the three edges the threshold was measured against")
        void scoresTheThreeEdgesTheThresholdWasMeasuredAgainst() {
            // These are the numbers in NameMatcher's javadoc, and they are the
            // numbers MATCH_THRESHOLD = 0.85 and
            // INSUFFICIENT_EVIDENCE_THRESHOLD = 0.75 were chosen against. If
            // they move, the thresholds have to move with them, and this test is
            // what says so.
            assertThat(score("rahim", "rahiman"))
                    .as("the pair that must MATCH")
                    .isCloseTo(0.943, within(0.001));
            assertThat(score("rahim", "karim"))
                    .as("the pair that must NOT match")
                    .isCloseTo(0.733, within(0.001));
            assertThat(score("rahim", "abdul"))
                    .as("the unrelated pair")
                    .isCloseTo(0.467, within(0.001));
        }

        @Test
        @DisplayName("matches the Apache Commons Text Jaro-Winkler exactly")
        void matchesTheApacheCommonsTextJaroWinklerExactly() {
            // The matcher delegates to Commons Text. This asserts the delegation
            // is faithful over a spread of pairs — including the ones where a
            // subtly different implementation would diverge — so the two cannot
            // drift apart silently.
            //
            // "rafiq" and "rahiman" are the pair that matters: they share four
            // of six characters but in the WRONG ORDER, so the transposition
            // count is odd. See the next test for why that is the pair to
            // care about.
            String[][] pairs = {
                    {"rahim", "rahiman"},
                    {"rahim", "karim"},
                    {"rahim", "abdul"},
                    {"rahim", "rafiq"},
                    {"rafiq", "rahiman"},
                    {"abdul", "abc"},
                    {"rahman", "rafiq"},
                    {"mohammad", "mohammed"},
                    {"rahim", "rahim uddin"},
                    {"uddin", "rahman"},
            };

            JaroWinklerSimilarity library = new JaroWinklerSimilarity();

            for (String[] pair : pairs) {
                assertThat(score(pair[0], pair[1]))
                        .as("the score for '%s' against '%s' must be the "
                                + "library's score", pair[0], pair[1])
                        .isEqualTo(library.apply(pair[0], pair[1]));
            }
        }

        @Test
        @DisplayName("penalises a pair whose matching characters are out of order")
        void penalisesAPairWhoseMatchingCharactersAreOutOfOrder() {
            // THE BUG THIS CLASS ONCE HAD, AND WHY IT WAS A BUG.
            //
            // The metric was hand-rolled here, and it counted transpositions
            // with INTEGER division — `transpositions /= 2`. The standard
            // counts them as a FRACTION (half the number of mismatched matched
            // characters, per Winkler 1990). For a pair with an ODD number of
            // transpositions the integer form rounds the penalty DOWN to
            // nothing, so the pair scores HIGHER than it should.
            //
            // "rafiq" against "rahiman" is such a pair: they share four of six
            // characters, but two of them are in the wrong order. The correct
            // score is 0.676. The hand-rolled version scored 0.741.
            //
            // The direction of that error is the dangerous one: it pushes two
            // DIFFERENT names UP, towards the match threshold, which is how a
            // transcription error slips through a fraud check. It is the
            // opposite of a benign rounding difference.
            //
            // So this test asserts the standard's number, and — more usefully —
            // asserts that the score sits BELOW the threshold where the buggy
            // version put it. If a future change reintroduces the rounding,
            // this fails with a message that says which direction it moved.
            double score = score("rafiq", "rahiman");

            assertThat(score)
                    .as("the transposition penalty must be a fraction, not "
                            + "integer division")
                    .isCloseTo(0.676, within(0.001));
            assertThat(score)
                    .as("the buggy implementation scored 0.741 here, which is "
                            + "above the band and would have let two different "
                            + "names past a human review")
                    .isLessThan(NameMatcher.INSUFFICIENT_EVIDENCE_THRESHOLD);
        }

        @Test
        @DisplayName("uses the prefix scale and the prefix length the class declares")
        void usesThePrefixScaleAndThePrefixLengthTheClassDeclares() {
            // Commons Text's Jaro-Winkler does not expose its prefix scale or
            // its prefix length — they are fixed at the standard values, which
            // are exactly the ones this class declares as constants. So these
            // constants DOCUMENT the library's behaviour rather than configure
            // it, and this test is what keeps that honest: it DERIVES the two
            // numbers from the library's own output rather than trusting its
            // documentation.
            //
            // The scale is derived from the boost's arithmetic. For a pair
            // whose Jaro score is J, a prefix of length p and a scale of s, the
            // score is J + p * s * (1 - J). So:
            //
            //     s = (score - J) / (p * (1 - J))
            //
            // "abcd" against "abcdx" has a Jaro of 0.9333 (four of five
            // characters match, none out of order) and a 4-character prefix.
            // The library scores it 0.960, so s = (0.960 - 0.9333) / (4 *
            // 0.0667) = 0.1.
            JaroWinklerSimilarity library = new JaroWinklerSimilarity();

            final double jaro = 0.9333333333333333;
            final double prefixLength = 4.0;
            double libraryScore = library.apply("abcd", "abcdx");

            double derivedScale =
                    (libraryScore - jaro) / (prefixLength * (1.0 - jaro));

            assertThat(derivedScale)
                    .as("the prefix scale the library applies must be the one "
                            + "this class declares")
                    .isCloseTo(NameMatcher.PREFIX_SCALE, within(0.0001));

            // The window length is derived from a pair that DISCRIMINATES
            // between a 4- and a 5-character window.
            //
            // "abcdef" against "abcdeg" shares FIVE leading characters.
            // "abcdef" against "abcdzf" shares only four. The two pairs have
            // the SAME Jaro score (0.8889) and the same number of matched
            // characters — the only thing that differs between them is
            // whether the fifth leading character matches.
            //
            // The library scores BOTH at 0.9333. So the fifth character
            // contributed nothing: the boost counted four characters and
            // stopped, which is exactly what a 4-character window does. With a
            // 5-character window the first pair would have scored higher.
            //
            // A 4-character window is the correct one here, and the reason is
            // the class's: the boost is meant to reward "the same name, slightly
            // mis-typed". A shared opening of five or more characters is a
            // different signal — two names that merely happen to open the same
            // way, which is not evidence that they are the same name.
            double withFiveCharacterPrefix = library.apply("abcdef", "abcdeg");
            double withFourCharacterPrefix = library.apply("abcdef", "abcdzf");

            assertThat(withFiveCharacterPrefix)
                    .as("a 5-character shared prefix must not be boosted "
                            + "beyond the 4-character window")
                    .isEqualTo(withFourCharacterPrefix);
            assertThat(withFiveCharacterPrefix)
                    .as("the boost must count exactly "
                            + NameMatcher.PREFIX_LENGTH + " characters")
                    .isCloseTo(0.933333333, within(0.0001));
        }
    }
}
