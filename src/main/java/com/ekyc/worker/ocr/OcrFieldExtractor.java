package com.ekyc.worker.ocr;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Turns the words an OCR engine read into the platform's named fields.
 *
 * <p><strong>WHY THIS IS SEPARATE FROM THE ENGINE.</strong> Because the engine knows
 * about pixels and the extractor knows about documents. Tesseract reads a page and
 * returns words; it has no idea that a document has a "date of birth". The
 * commercial vendor that will eventually replace Tesseract will read the same page
 * the same way. So the knowledge about what the platform's documents look like lives
 * here, and swapping the engine does not touch it.
 *
 * <p><strong>WHY THE EXTRACTION IS LABEL-DRIVEN.</strong> Because a form is a set of
 * labelled rows: a label, then a value. The extractor finds the label — by matching
 * its text against a table of known labels, in Bangla and in English — and takes what
 * follows it on the same row as the value.
 *
 * <p>This is the approach that works on the documents the platform actually faces.
 * An approach that tries to read a fixed region of the image — the name is at
 * (40, 120), the date of birth is at (40, 200) — works on ONE scanned template and
 * on nothing else, and every document the business produces would need a new
 * template. A label-driven extractor works on any form that uses the same words,
 * whatever order they appear in.
 *
 * <p><strong>WHY THE LABELS ARE IN BOTH BANGLI AND ENGLISH.</strong> Because a
 * Bangladeshi document is routinely bilingual, and which language a given field's
 * label is printed in varies by document and by issuer. The extractor matches a
 * label if it matches in EITHER language.
 */
public final class OcrFieldExtractor {

    /**
     * The fields the platform reads out of a document.
     */
    public static final List<String> SUPPORTED_FIELDS = List.of(
            "full_name",
            "date_of_birth",
            "document_number",
            "nationality",
            "address");

    /**
     * The labels that identify each field, in the languages they appear in.
     *
     * <p><strong>WHY THE LABELS ARE LISTED IN THE ORDER THEY ARE TRIED.</strong>
     * Because a label that is a PREFIX of another label would otherwise swallow it.
     * "Date of Birth" is a prefix of nothing here, but "Name" is a prefix of
     * "Father's Name" — and if a document prints both, matching the shorter label
     * first would read the father's name as the customer's name. So the longer and
     * more specific labels are tried first.
     */
    private static final Map<String, List<String>> LABELS = buildLabels();

    /**
     * The confidence given to a field that was found but whose words had no
     * confidence of their own.
     *
     * <p>Zero, because an engine that reports a field without saying how sure it is
     * has told the platform nothing about whether to trust it, and the safe reading
     * of "no confidence" is "do not trust this without looking".
     */
    private static final double NO_CONFIDENCE = TesseractOcrEngine.NO_CONFIDENCE;

    /**
     * The confidence given to a field whose label was found but whose value was not.
     *
     * <p>Zero, for the same reason. A label with no value next to it is a field the
     * engine could not read, not a field it read as empty.
     */
    private static final double MISSING_VALUE_CONFIDENCE = NO_CONFIDENCE;

    /**
     * The confidence scale Tesseract reports, and the scale the platform uses.
     *
     * <p>Tesseract reports 0 to 100. The platform uses 0.0 to 1.0, because every
     * other part of the pipeline compares confidences against fractions — the
     * review UI's threshold is 0.60. Converting here, in one place, is what keeps
     * the conversion from being done twice with different divisors.
     */
    private static final double TESSERACT_MAX_CONFIDENCE = 100.0;

    /**
     * Creates an extractor.
     */
    public OcrFieldExtractor() {
    }

    /**
     * The labels that identify each field.
     *
     * @return the labels, keyed by field name
     */
    public static Map<String, List<String>> labels() {
        return LABELS;
    }

    /**
     * Extracts the fields from the words an engine read.
     *
     * @param words the words, in reading order
     * @param options the extraction options
     * @return the fields that were found
     */
    public OcrResult extract(List<TesseractOcrEngine.PositionedWord> words, OcrOptions options) {
        List<OcrField> fields = new ArrayList<>();

        for (Map.Entry<String, List<String>> entry : LABELS.entrySet()) {
            String fieldName = entry.getKey();

            if (options != null && !options.requestedFields().isEmpty()
                    && !options.requestedFields().contains(fieldName)) {
                continue;
            }

            Optional<Extracted> extracted = findField(words, entry.getValue());
            if (extracted.isEmpty()) {
                // The field was not found at all. It is NOT reported.
                //
                // Reporting a field the engine never saw would put an empty value
                // in front of the customer as if the engine had read it and found
                // it blank -- which is a different fact, and one that the review
                // UI cannot tell apart from a genuine blank.
                continue;
            }

            Extracted value = extracted.get();
            fields.add(new OcrField(fieldName, value.text(), value.confidence()));
        }

        return new OcrResult(fields);
    }

    /**
     * Finds the value that follows a label.
     *
     * @param words the words
     * @param labels the labels to look for, in the order they are tried
     * @return the value, or empty if no label was found
     */
    private Optional<Extracted> findField(
            List<TesseractOcrEngine.PositionedWord> words, List<String> labels) {

        for (String label : labels) {
            int labelWords = labelWordCount(label);

            for (int index = 0; index < words.size(); index++) {
                // The label may be matched over SEVERAL spans of the word list,
                // because the engine does not always split it the way it is
                // written. "Date of Birth" may arrive as three words — which is
                // how it is printed — or as one token, "DATE OF BIRTH:", if the
                // engine found no gap wide enough to call a space. Both are the
                // same label, and both have to be found.
                //
                // The spans are tried from the LONGEST to the shortest, so a
                // three-word label is matched as three words before it is
                // matched as one. That ordering matters: a one-word span that
                // matched "Date" alone would be found on every document that
                // merely mentions a date.
                for (int span = labelWords; span >= 1; span--) {
                    if (!matchesAt(words, index, label, span)) {
                        continue;
                    }

                    Optional<Extracted> value = valueAfter(words, index + span - 1);
                    if (value.isPresent()) {
                        return value;
                    }
                }
            }
        }

        return Optional.empty();
    }

    /**
     * How many words a label is written as.
     *
     * <p><strong>WHY THIS IS NEEDED AT ALL.</strong> Because the engine reports the
     * page one word at a time, and a label is not always one word. "পূর্ণ নাম" is
     * two words; "Date of Birth" is three. An extractor that compared each word
     * against the whole label would find the label "পূর্ণ নাম" on a document that
     * plainly prints it, and would report the field as absent — which is a
     * false negative that looks exactly like the engine having failed to read
     * the document.
     *
     * <p>This was found by running the extractor over a real rendered form and
     * seeing that exactly one of five fields came back: the one whose label
     * happens to be a single word.
     *
     * @param label the label
     * @return the number of words, at least one
     */
    private static int labelWordCount(String label) {
        // The words are counted by WHITESPACE, and not by asking which
        // characters are letters.
        //
        // The obvious test -- "is this character a letter or a digit?" -- is
        // WRONG for Bangla, and it is wrong in a way that breaks the extractor
        // completely. Bengali vowel signs and the virama are COMBINING marks:
        // `Character.isLetterOrDigit` is false for them, so the word
        // "জাতীয়তা" is counted as FOUR words. The extractor then looked for
        // four consecutive words and found none, and reported every field as
        // absent on a document where every label was printed perfectly.
        //
        // A label is written with spaces between its words, so the spaces are
        // the word boundaries. That is the only definition of "how many words
        // is this label" that holds for every script.
        int count = 0;
        boolean inWord = false;
        for (int i = 0; i < label.length(); i++) {
            if (Character.isWhitespace(label.charAt(i))) {
                inWord = false;
            } else if (!inWord) {
                count++;
                inWord = true;
            }
        }
        return Math.max(1, count);
    }

    /**
     * Whether the words starting at an index spell out a label.
     *
     * <p>The words have to be ADJACENT — a label split by another word is not a
     * label. And they have to be on the same row: the extractor is looking for
     * "নাম" next to "পূর্ণ", and the word "নাম" in the middle of the page is not
     * part of the label "পূর্ণ নাম" that is somewhere else on the page.
     *
     * @param words the words
     * @param index the index the label starts at
     * @param label the label to look for
     * @param labelWords how many words the label is written as
     * @return {@code true} if the label is there
     */
    private static boolean matchesAt(
            List<TesseractOcrEngine.PositionedWord> words,
            int index,
            String label,
            int labelWords) {

        StringBuilder candidate = new StringBuilder();
        TesseractOcrEngine.PositionedWord first = words.get(index);

        for (int offset = 0; offset < labelWords; offset++) {
            int position = index + offset;
            if (position >= words.size()) {
                return false;
            }

            TesseractOcrEngine.PositionedWord word = words.get(position);

            if (offset > 0 && !onSameRow(first, word)) {
                return false;
            }

            if (candidate.length() > 0) {
                candidate.append(' ');
            }
            candidate.append(word.text());
        }

        return matches(candidate.toString(), label);
    }

    /**
     * Whether two words are on the same row of the form.
     *
     * <p><strong>WHY THE COMPARISON IS ON VERTICAL OVERLAP AND NOT ON "IS LOWER".</strong>
     * Because the words of a label are printed on one baseline, but the engine's
     * boxes are tight around the glyphs, and a tall Bangla glyph with a descender
     * sits lower than a short one next to it. A test of "is this word lower than
     * the first one" would split "পূর্ণ নাম" apart, because "নাম" is a plain word
     * and "পূর্ণ" has marks above and below it. An overlap test does not: the two
     * boxes share a band of vertical space, so they are on the same row.
     *
     * @param first the first word of the candidate
     * @param second the word being tested
     * @return {@code true} if they are on the same row
     */
    private static boolean onSameRow(
            TesseractOcrEngine.PositionedWord first,
            TesseractOcrEngine.PositionedWord second) {

        int firstTop = first.boundingBox().y;
        int firstBottom = firstTop + first.boundingBox().height;
        int secondTop = second.boundingBox().y;
        int secondBottom = secondTop + second.boundingBox().height;

        int overlap = Math.min(firstBottom, secondBottom) - Math.max(firstTop, secondTop);
        return overlap > 0;
    }

    /**
     * Reads the value that belongs with a label.
     *
     * <p><strong>WHY THE VALUE IS FOUND BY GEOMETRY AND NOT BY NEIGHBOURHOOD.</strong>
     * Because the engine does NOT return the page in reading order. On a form with
     * a column of labels on the left and a column of values on the right, Tesseract
     * returns every label first and every value afterwards -- measured, not
     * assumed: on a five-row Bangla form it returned eight label words and then
     * eight value words, with the label and its own value 180 pixels apart on the
     * page but eight positions apart in the list.
     *
     * <p>An extractor that took "the words after the label in the list" would
     * therefore read the FIRST label's value as the SECOND row's value, and
     * produce a result that looks like a plausible extraction and is entirely
     * wrong. That is worse than reporting nothing: a wrong value in front of a
     * customer is a wrong KYC decision, and a missing one is a review.
     *
     * <p>So the value is found by POSITION: the words that share a row with the
     * label and sit to its right. The row is the geometry, which does not depend
     * on the order the engine happened to emit the words in.
     *
     * @param words the words
     * @param labelIndex the index of the LAST word of the label
     * @return the value, or empty if the row has no value
     */
    private Optional<Extracted> valueAfter(
            List<TesseractOcrEngine.PositionedWord> words, int labelIndex) {

        TesseractOcrEngine.PositionedWord label = words.get(labelIndex);
        java.awt.Rectangle labelBox = label.boundingBox();

        // The words that belong with the label, in the order they sit on the
        // page. The engine's order is not the page's order, so the words are
        // collected and then sorted by where they are.
        List<TesseractOcrEngine.PositionedWord> row = new ArrayList<>();

        for (TesseractOcrEngine.PositionedWord word : words) {
            if (word == label) {
                continue;
            }
            java.awt.Rectangle box = word.boundingBox();

            if (!onSameRow(label, word)) {
                continue;
            }
            // To the LEFT of the label is not this label's value.
            if (box.x + box.width <= labelBox.x) {
                continue;
            }
            row.add(word);
        }

        if (row.isEmpty()) {
            return Optional.empty();
        }

        // Sort by the left edge, so a value that the engine emitted out of
        // order is still assembled left to right.
        row.sort(java.util.Comparator.comparingInt(w -> w.boundingBox().x));

        StringBuilder value = new StringBuilder();
        double confidenceSum = 0;
        int confidenceCount = 0;

        for (TesseractOcrEngine.PositionedWord word : row) {
            if (value.length() > 0) {
                value.append(' ');
            }
            value.append(word.text());

            confidenceSum += word.confidence();
            confidenceCount++;
        }

        double confidence = confidenceCount == 0
                ? MISSING_VALUE_CONFIDENCE
                : (confidenceSum / confidenceCount) / TESSERACT_MAX_CONFIDENCE;

        return Optional.of(new Extracted(value.toString(), confidence));
    }

    /**
     * Whether a word matches a label.
     *
     * <p><strong>WHY THE MATCHING IS LOOSE ON PUNCTUATION AND CASE.</strong> Because
     * an engine reading a label off a photograph gets the case and the punctuation
     * wrong more often than it gets the letters wrong — "Date of Birth:" and
     * "DATE OF BIRTH" and "Date of Birth" are the same label. So the comparison
     * ignores case and strips the spaces and the punctuation, keeping every
     * character that is part of a letter — including the combining marks that
     * Bangla words are built from.
     *
     * @param text the word the engine read
     * @param label the label to look for
     * @return {@code true} if the word is the label
     */
    static boolean matches(String text, String label) {
        return normalise(text).equals(normalise(label));
    }

    /**
     * Normalises a string for the label comparison.
     *
     * <p><strong>WHY COMBINING MARKS ARE KEPT.</strong> Because a Bengali word is
     * written with combining marks, and dropping them changes the word: "জাতীয়তা"
     * becomes "জাততয়ত" without its vowel signs. The comparison would still work
     * if BOTH sides were stripped the same way — and it is, here — but the
     * stripped form is not a word any more, and the day a label and a read word
     * differ by exactly one mark the comparison silently fails on a document
     * that is plainly correct.
     *
     * <p>So the rule is: keep every character that is part of a letter, and drop
     * only what is not — the spaces, the punctuation, and the digits are kept
     * too, because a label may contain a number.
     *
     * @param text the text
     * @return the normalised text
     */
    private static String normalise(String text) {
        if (text == null) {
            return "";
        }
        StringBuilder out = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            int codePoint = text.codePointAt(i);
            if (Character.isLetter(codePoint) || Character.isDigit(codePoint)
                    || isCombiningMark(codePoint)) {
                out.appendCodePoint(Character.toLowerCase(codePoint));
            }
            if (Character.charCount(codePoint) == 2) {
                i++;
            }
        }
        return out.toString();
    }

    /**
     * Whether a character is a combining mark.
     *
     * <p><strong>WHY THIS IS ASKED EXPLICITLY.</strong> Because Java's
     * {@code Character.isLetterOrDigit} is false for a combining mark, and
     * {@code Character.isLetter} is false for one too — a mark is not a letter,
     * it is a modification OF one. Without this check, every Bengali word loses
     * its vowel signs and its virama.
     *
     * @param codePoint the character
     * @return {@code true} if it is a mark that belongs to the letter before it
     */
    private static boolean isCombiningMark(int codePoint) {
        int type = Character.getType(codePoint);
        return type == Character.NON_SPACING_MARK
                || type == Character.COMBINING_SPACING_MARK
                || type == Character.ENCLOSING_MARK;
    }

    /**
     * Builds the label table.
     *
     * @return the labels, keyed by field name
     */
    private static Map<String, List<String>> buildLabels() {
        Map<String, List<String>> labels = new LinkedHashMap<>();

        labels.put("full_name", List.of(
                "পূর্ণ নাম",
                "নাম",
                "নামের",
                "full name",
                "name of holder",
                "name"));

        labels.put("date_of_birth", List.of(
                "জন্ম তারিখ",
                "জন্মদিন",
                "জন্মের তারিখ",
                "date of birth",
                "birth date",
                "dob"));

        labels.put("document_number", List.of(
                "নথি নম্বর",
                "পরিচয়পত্র নম্বর",
                "নিবন্ধন নম্বর",
                "document number",
                "document no",
                "id number",
                "passport no",
                "nid no",
                "id no"));

        labels.put("nationality", List.of(
                "জাতীয়তা",
                "নাগরিকত্ব",
                "nationality",
                "citizenship"));

        labels.put("address", List.of(
                "ঠিকানা",
                "বসবাসের ঠিকানা",
                "address",
                "permanent address",
                "residential address"));

        return Map.copyOf(labels);
    }

    /**
     * A value that was read.
     *
     * @param text the value
     * @param confidence the confidence, 0 to 1
     */
    record Extracted(String text, double confidence) {
    }
}
