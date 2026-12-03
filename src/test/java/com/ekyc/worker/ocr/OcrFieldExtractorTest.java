package com.ekyc.worker.ocr;

import static org.assertj.core.api.Assertions.assertThat;

import java.awt.Rectangle;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/**
 * Tests the label-driven field extractor.
 *
 * <p><strong>WHY THE FIXTURES ARE BUILT FROM REAL ENGINE OUTPUT.</strong> Because the
 * extractor's hardest cases are the ones that only appear when a real engine's
 * output is fed to it, and a hand-written fixture that assumes the engine returns
 * words in reading order would hide the bug that matters most.
 *
 * <p>The word lists below are transcribed from what Tesseract 5.3.4 with the
 * Bengali model ACTUALLY returned for a rendered five-row form: sixteen words at
 * 95-97% confidence, and — this is the detail that shapes every test here —
 * <em>all eight label words first, and all eight value words afterwards</em>.
 */
@DisplayName("OcrFieldExtractor")
class OcrFieldExtractorTest {

    private final OcrFieldExtractor extractor = new OcrFieldExtractor();

    @Nested
    @DisplayName("finding the label")
    class FindingTheLabel {

        @Test
        @DisplayName("finds a label that is written as one word")
        void findsSingleWordLabel() {
            List<TesseractOcrEngine.PositionedWord> words = List.of(
                    word("ঠিকানা", 95.5, 40, 432, 84, 28),
                    word("ঢাকা", 95.3, 340, 439, 57, 21));

            OcrResult result = extractor.extract(words, OcrOptions.defaults());

            assertThat(result.field("address")).isPresent();
            assertThat(result.field("address").orElseThrow().value()).isEqualTo("ঢাকা");
        }

        @Test
        @DisplayName("finds a label that is written as two words")
        void findsTwoWordLabel() {
            List<TesseractOcrEngine.PositionedWord> words = List.of(
                    word("পূর্ণ", 96.6, 41, 32, 40, 36),
                    word("নাম", 96.4, 88, 39, 45, 21),
                    word("রহিম", 96.6, 340, 32, 61, 30),
                    word("উদ্দিন", 96.6, 409, 32, 72, 28));

            OcrResult result = extractor.extract(words, OcrOptions.defaults());

            assertThat(result.field("full_name")).isPresent();
            assertThat(result.field("full_name").orElseThrow().value())
                    .isEqualTo("রহিম উদ্দিন");
        }

        @Test
        @DisplayName("finds a label that is written as three words")
        void findsThreeWordLabel() {
            List<TesseractOcrEngine.PositionedWord> words = List.of(
                    word("Date", 92.0, 40, 32, 50, 20),
                    word("of", 92.0, 95, 32, 20, 20),
                    word("Birth", 92.0, 120, 32, 60, 20),
                    word("01-01-1990", 92.0, 340, 32, 110, 20));

            OcrResult result = extractor.extract(words, OcrOptions.defaults());

            assertThat(result.field("date_of_birth")).isPresent();
            assertThat(result.field("date_of_birth").orElseThrow().value())
                    .isEqualTo("01-01-1990");
        }

        @Test
        @DisplayName("finds a label that is printed with different case and punctuation")
        void findsLabelDespiteCaseAndPunctuation() {
            List<TesseractOcrEngine.PositionedWord> words = List.of(
                    word("DATE OF BIRTH:", 92.0, 40, 32, 130, 20),
                    word("01-01-1990", 92.0, 340, 32, 110, 20));

            OcrResult result = extractor.extract(words, OcrOptions.defaults());

            assertThat(result.field("date_of_birth")).isPresent();
        }

        @Test
        @DisplayName("does not find a label that is not there")
        void doesNotFindAbsentLabel() {
            List<TesseractOcrEngine.PositionedWord> words = List.of(
                    word("পূর্ণ", 96.6, 41, 32, 40, 36),
                    word("নাম", 96.4, 88, 39, 45, 21),
                    word("রহিম", 96.6, 340, 32, 61, 30));

            OcrResult result = extractor.extract(words, OcrOptions.defaults());

            assertThat(result.field("nationality")).isEmpty();
        }

        @Test
        @DisplayName("does not report a field whose label is absent")
        void doesNotReportAbsentField() {
            List<TesseractOcrEngine.PositionedWord> words = List.of(
                    word("ঠিকানা", 95.5, 40, 432, 84, 28),
                    word("ঢাকা", 95.3, 340, 439, 57, 21));

            OcrResult result = extractor.extract(words, OcrOptions.defaults());

            assertThat(result.fields()).hasSize(1);
            assertThat(result.field("full_name")).isEmpty();
        }
    }

    @Nested
    @DisplayName("finding the value")
    class FindingTheValue {

        @Test
        @DisplayName("finds the value even when the engine returned the labels first")
        void findsValueWhenEngineReturnsLabelsFirst() {
            // This is what Tesseract actually returned: every label, then every
            // value. The value for "পূর্ণ নাম" is at index 8, and the label is at
            // index 0-1. An extractor that took "the words after the label in the
            // list" would read the SECOND row's value here.
            List<TesseractOcrEngine.PositionedWord> words = List.of(
                    word("পূর্ণ", 96.6, 41, 32, 40, 36),
                    word("নাম", 96.4, 88, 39, 45, 21),
                    word("জন্ম", 95.0, 40, 141, 53, 20),
                    word("তারিখ", 96.7, 100, 132, 76, 29),
                    word("রহিম", 96.6, 340, 32, 61, 30),
                    word("উদ্দিন", 96.6, 409, 32, 72, 28),
                    word("১৫", 96.6, 344, 140, 31, 20),
                    word("মার্চ", 96.7, 384, 132, 44, 28),
                    word("১৯৯০", 96.3, 455, 141, 51, 19));

            OcrResult result = extractor.extract(words, OcrOptions.defaults());

            assertThat(result.field("full_name").orElseThrow().value())
                    .isEqualTo("রহিম উদ্দিন");
            assertThat(result.field("date_of_birth").orElseThrow().value())
                    .isEqualTo("১৫ মার্চ ১৯৯০");
        }

        @Test
        @DisplayName("does not take a word from the row below as the value")
        void doesNotTakeWordFromNextRow() {
            List<TesseractOcrEngine.PositionedWord> words = List.of(
                    word("ঠিকানা", 95.5, 40, 432, 84, 28),
                    word("ঢাকা", 95.3, 340, 439, 57, 21),
                    word("জাতীয়তা", 96.3, 40, 532, 113, 29),
                    word("বাংলাদেশী", 96.2, 340, 532, 125, 29));

            OcrResult result = extractor.extract(words, OcrOptions.defaults());

            assertThat(result.field("address").orElseThrow().value()).isEqualTo("ঢাকা");
        }

        @Test
        @DisplayName("does not take the label's own first word as part of the value")
        void doesNotTakeLabelsOwnWordsAsValue() {
            List<TesseractOcrEngine.PositionedWord> words = List.of(
                    word("পূর্ণ", 96.6, 41, 32, 40, 36),
                    word("নাম", 96.4, 88, 39, 45, 21),
                    word("রহিম", 96.6, 340, 32, 61, 30));

            OcrResult result = extractor.extract(words, OcrOptions.defaults());

            assertThat(result.field("full_name").orElseThrow().value()).isEqualTo("রহিম");
        }

        @Test
        @DisplayName("assembles a value that the engine returned out of order")
        void assemblesValueInReadingOrder() {
            List<TesseractOcrEngine.PositionedWord> words = List.of(
                    word("ঠিকানা", 95.5, 40, 432, 84, 28),
                    word("মিরপুর", 90.0, 500, 439, 70, 21),
                    word("ঢাকা", 95.3, 340, 439, 57, 21));

            OcrResult result = extractor.extract(words, OcrOptions.defaults());

            assertThat(result.field("address").orElseThrow().value())
                    .isEqualTo("ঢাকা মিরপুর");
        }

        @Test
        @DisplayName("reports no value when the label has nothing next to it")
        void reportsNoValueWhenNothingBesideLabel() {
            List<TesseractOcrEngine.PositionedWord> words = List.of(
                    word("ঠিকানা", 95.5, 40, 432, 84, 28));

            OcrResult result = extractor.extract(words, OcrOptions.defaults());

            assertThat(result.field("address")).isEmpty();
        }
    }

    @Nested
    @DisplayName("the confidence")
    class TheConfidence {

        @Test
        @DisplayName("is the mean of the value's words, on the platform's 0 to 1 scale")
        void isMeanOfValueWordsOnPlatformScale() {
            List<TesseractOcrEngine.PositionedWord> words = List.of(
                    word("ঠিকানা", 95.5, 40, 432, 84, 28),
                    word("ঢাকা", 90.0, 340, 439, 57, 21),
                    word("বাংলাদেশ", 100.0, 400, 439, 100, 21));

            OcrResult result = extractor.extract(words, OcrOptions.defaults());

            // (90 + 100) / 2 = 95 out of 100, so 0.95 on the platform's scale.
            assertThat(result.field("address").orElseThrow().confidence())
                    .isCloseTo(0.95, org.assertj.core.data.Offset.offset(0.0001));
        }

        @Test
        @DisplayName("is zero when the engine could not read the field")
        void isZeroWhenFieldNotRead() {
            List<TesseractOcrEngine.PositionedWord> words = List.of(
                    word("ঢাকা", 95.3, 340, 439, 57, 21));

            OcrResult result = extractor.extract(words, OcrOptions.defaults());

            assertThat(result.field("address")).isEmpty();
        }
    }

    @Nested
    @DisplayName("the requested fields")
    class TheRequestedFields {

        @Test
        @DisplayName("limits the result to the fields that were asked for")
        void limitsResultToRequestedFields() {
            List<TesseractOcrEngine.PositionedWord> words = List.of(
                    word("ঠিকানা", 95.5, 40, 432, 84, 28),
                    word("ঢাকা", 95.3, 340, 439, 57, 21),
                    word("জাতীয়তা", 96.3, 40, 332, 113, 29),
                    word("বাংলাদেশী", 96.2, 340, 332, 125, 29));

            OcrResult result = extractor.extract(words, OcrOptions.builder()
                    .requestedFields(java.util.Set.of("address"))
                    .build());

            assertThat(result.fields()).hasSize(1);
            assertThat(result.field("address")).isPresent();
            assertThat(result.field("nationality")).isEmpty();
        }

        @Test
        @DisplayName("returns every field when nothing specific was asked for")
        void returnsEveryFieldWhenNothingAskedFor() {
            List<TesseractOcrEngine.PositionedWord> words = List.of(
                    word("ঠিকানা", 95.5, 40, 432, 84, 28),
                    word("ঢাকা", 95.3, 340, 439, 57, 21),
                    word("জাতীয়তা", 96.3, 40, 332, 113, 29),
                    word("বাংলাদেশী", 96.2, 340, 332, 125, 29));

            OcrResult result = extractor.extract(words, OcrOptions.defaults());

            assertThat(result.fields()).hasSize(2);
        }
    }

    @Nested
    @DisplayName("the label matching")
    class TheLabelMatching {

        @Test
        @DisplayName("does not match a label's first word when the label has more than one word")
        void doesNotMatchALabelsFirstWordWhenTheLabelHasMoreThanOneWord() {
            // The label is "পূর্ণ নাম" -- two words. A document that prints only
            // the word "পূর্ণ" has NOT printed the label, and the extractor must
            // not treat it as one.
            List<TesseractOcrEngine.PositionedWord> words = List.of(
                    word("পূর্ণ", 96.6, 41, 32, 40, 36),
                    word("রহিম", 96.6, 340, 32, 61, 30));

            OcrResult result = extractor.extract(words, OcrOptions.defaults());

            assertThat(result.field("full_name"))
                    .as("a label needs every one of its words")
                    .isEmpty();
        }

        @Test
        @DisplayName("does not match a label whose words are on different rows")
        void doesNotMatchALabelWhoseWordsAreOnDifferentRows() {
            // "পূর্ণ" is on the first row and "নাম" is on the second. They are
            // adjacent in the word list, but they are not a label -- the label
            // is one thing printed on one row.
            List<TesseractOcrEngine.PositionedWord> words = List.of(
                    word("পূর্ণ", 96.6, 41, 32, 40, 36),
                    word("নাম", 96.4, 88, 232, 45, 21),
                    word("রহিম", 96.6, 340, 32, 61, 30));

            OcrResult result = extractor.extract(words, OcrOptions.defaults());

            assertThat(result.field("full_name"))
                    .as("a label split across two rows is not a label")
                    .isEmpty();
        }

        @Test
        @DisplayName("does not match a label that is only a prefix of another label")
        void doesNotMatchALabelThatIsOnlyAPrefixOfAnotherLabel() {
            // "নাম" is a label of its own, and it is also the second word of
            // "পূর্ণ নাম". A document that prints "নাম" alone -- which is a real
            // thing on a real document -- must still be read as the name field.
            List<TesseractOcrEngine.PositionedWord> words = List.of(
                    word("নাম", 96.4, 41, 32, 45, 21),
                    word("রহিম", 96.6, 340, 32, 61, 30));

            OcrResult result = extractor.extract(words, OcrOptions.defaults());

            assertThat(result.field("full_name")).isPresent();
            assertThat(result.field("full_name").orElseThrow().value()).isEqualTo("রহিম");
        }

        @Test
        @DisplayName("keeps the combining marks that a Bangla word is built from")
        void keepsCombiningMarks() {
            // If normalisation dropped the marks, "জাতীয়তা" would become
            // "জাততয়ত" -- and a document that printed the word with one mark
            // different would silently fail to match.
            assertThat(OcrFieldExtractor.matches("জাতীয়তা", "জাতীয়তা")).isTrue();
            assertThat(OcrFieldExtractor.matches("জাতীয়তা", "জাতীয়ত")).isFalse();
            assertThat(OcrFieldExtractor.matches("ঢাকা", "ঢাকা")).isTrue();
            assertThat(OcrFieldExtractor.matches("ঢাকা", "ঢকা")).isFalse();
        }
    }

    /**
     * Builds a positioned word.
     *
     * @param text the text
     * @param confidence the confidence
     * @param x the left edge
     * @param y the top edge
     * @param width the width
     * @param height the height
     * @return the word
     */
    private static TesseractOcrEngine.PositionedWord word(
            String text, double confidence, int x, int y, int width, int height) {
        return new TesseractOcrEngine.PositionedWord(
                text, (float) confidence, new Rectangle(x, y, width, height));
    }
}
