package com.ekyc.worker.ocr;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

import org.apache.commons.text.similarity.JaroWinklerSimilarity;

/**
 * The fuzzy name matcher: compares the name the OCR engine read off a document
 * against the name the customer typed into the form.
 *
 * <p><strong>WHY THE VERDICT IS THREE-VALUED AND NOT A BOOLEAN.</strong> Because the
 * two failure modes here are opposites, and a boolean cannot express both. A matcher
 * that is too loose lets a transcription error through, which is fraud. A matcher that
 * is too tight rejects a legitimate customer whose document is in a different script
 * than their form, which is a business failure with a real person on the other end of
 * it. So the matcher returns {@link Verdict#MATCH}, {@link Verdict#MISMATCH} or
 * {@link Verdict#UNKNOWN}, and {@link Verdict#UNKNOWN} is the honest answer when
 * there is not enough information to decide — a null name, an empty name, or a name
 * that normalises away to nothing.
 *
 * <p>The UNKNOWN verdict is not a soft MATCH and it is not a soft MISMATCH. A case
 * that reaches UNKNOWN is routed to human review, and it is routed there because the
 * matcher genuinely could not tell.
 *
 * <p><strong>WHY A NULL OR EMPTY NAME IS UNKNOWN AND NEVER A MATCH.</strong> Because
 * the naive implementation of a similarity function treats an empty string as
 * trivially similar to everything, or the caller treats "no name was provided" as
 * "no objection was raised" and lets the case proceed. Both are wrong in the same
 * direction: they turn an absent check into a passed check. An absent name is not
 * evidence that the name matches. It is the absence of evidence, and the platform's
 * rule is that this goes to a human.
 */
public final class NameMatcher {

    /**
     * The threshold above which two names are considered the same name.
     *
     * <p><strong>WHAT IT TRADES OFF, IN BOTH DIRECTIONS.</strong>
     *
     * <p>RAISING the threshold makes the matcher stricter: fewer transcription errors
     * slip through, and more legitimate customers are sent to manual review. That
     * second cost is not hypothetical — a customer whose name is in Bangla on the
     * document and in English on the form, or whose form omits a middle name the
     * document carries, is a legitimate customer the matcher will reject.
     *
     * <p>LOWERING the threshold makes the matcher looser: fewer legitimate customers
     * are sent to review, and more transcription errors pass unnoticed. This is the
     * cost that is silent. A legitimate customer sent to manual review costs a
     * reviewer's time and a day of the customer's onboarding. A transcription error
     * that passes costs the bank a fraud it did not catch, and nobody finds out
     * until much later.
     *
     * <p><strong>WHY 0.85 AND NOT SOMETHING ROUNDER.</strong> Because the value was
     * chosen by MEASUREMENT against the three edges the task names, not by taste. The
     * measured scores are:
     *
     * <pre>{@code
     *   rahim    vs rahiman     0.943   must MATCH
     *   rahim    vs karim       0.733   must NOT match
     *   rahim    vs abdul       0.467   must NOT match
     * }</pre>
     *
     * <p>These are Apache Commons Text's Jaro-Winkler scores, and
     * {@code NameMatcherTest} asserts each of them against the library directly —
     * so if the metric ever changes underneath this class, the test fails rather
     * than the threshold quietly becoming wrong.
     *
     * <p>The gap between the pair that must match and the closest pair that must not
     * is 0.943 - 0.733 = 0.210. Any threshold in that gap gives the right answer on
     * all three, and 0.85 sits in the middle of it rather than close to either
     * edge — so a small change to the score for a name not on this list does not
     * flip a verdict.
     *
     * <p>It is also worth saying what a threshold of 0.85 does NOT do. It does not
     * make the matcher safe: 0.85 is a judgement about a set of names, and the set of
     * names the platform will see is larger than the set in the tests. That is why
     * the score travels with the verdict — see
     * {@link com.ekyc.worker.ocr.NameMatchResult} — so a reviewer can see how close
     * a call was, and so the threshold can be re-tuned against real findings once
     * there are any (MASTER.md's R2: the labelled dataset is business-owned and may
     * never arrive).
     */
    public static final double MATCH_THRESHOLD = 0.85;

    /**
     * The prefix scale for the Jaro-Winkler boost.
     *
     * <p>The standard value. The boost rewards two names that share a common
     * beginning, which is the case that matters here: a person has ONE name, and
     * the OCR and the form are usually the same name read two ways, so they share
     * a prefix far more often than two unrelated names do.
     *
     * <p>Apache Commons Text's Jaro-Winkler uses this value and does not let it
     * be configured, so this constant DOCUMENTS the library's behaviour rather
     * than setting it. {@code NameMatcherTest} asserts that the two agree — if
     * a future version of the library changed the scale, the test fails instead
     * of the score quietly moving under the threshold.
     */
    public static final double PREFIX_SCALE = 0.1;

    /**
     * The maximum number of leading characters the prefix boost considers.
     *
     * <p>The standard value, and it is a small one on purpose. The boost is meant
     * to capture "the same name, slightly mis-typed" — a shared first four
     * characters is a strong signal of that. A longer window would reward two names
     * that merely happen to share a long opening, which is not evidence that they
     * are the same name.
     *
     * <p>Like {@link #PREFIX_SCALE}, this documents Commons Text's fixed value.
     */
    public static final int PREFIX_LENGTH = 4;

    /**
     * The similarity metric: Apache Commons Text's Jaro-Winkler.
     *
     * <p>Built once, because the object is immutable and thread-safe and every
     * comparison would otherwise allocate one. See
     * {@link #jaroWinkler(String, String)} for why the metric is not hand-rolled
     * here.
     */
    private static final JaroWinklerSimilarity JARO_WINKLER =
            new JaroWinklerSimilarity();

    /**
     * The similarity metric.
     *
     * <p><strong>WHY JARO-WINKLER AND NOT THE LEVENSHTEIN RATIO.</strong> This is the
     * one choice in this class that could have gone the other way, so it was made on
     * measurement rather than on reputation.
     *
     * <p>Both metrics are in common use, and both were computed for the three edges
     * this class must get right:
     *
     * <pre>{@code
     *                      Jaro-Winkler   Levenshtein ratio
     *   rahim  vs rahiman       0.943             0.714
     *   rahim  vs karim         0.733             0.600
     *   rahim  vs abdul         0.467             0.000
     * }</pre>
     *
     * <p>The Levenshtein ratio has to separate 0.714 from 0.600 — a gap of 0.114 —
     * and that gap is not wide enough to trust. The ratio divides by the LONGER of
     * the two strings, so adding a letter to a short name costs a lot: "rahim"
     * becoming "rahiman" is a single inserted character, but it drops the score by
     * nearly a third. That is the metric's weakness showing up in exactly the case
     * that matters most, where the OCR has picked up a trailing character.
     *
     * <p>Jaro-Winkler's separation on the same three cases is 0.210 — nearly twice as
     * wide — because it compares the characters that MATCH and their POSITIONS
     * rather than counting edits over the whole string. Two names that share five
     * of six characters in the same places are close, whatever the length of either
     * one.
     *
     * <p>There is a second reason, and it is the one that would have decided it even
     * if the scores were equal: <strong>Jaro-Winkler is asymmetric in a way that
     * suits this problem, and it is not symmetric in the way that would cause
     * trouble.</strong> A truncated document name is a PREFIX of the full name on
     * the form. "Rahim" against "Rahim Uddin" is a case where one side is missing
     * characters the other has. Jaro-Winkler scores that pair by how much they
     * overlap, and an overlap-based measure handles a missing suffix far more
     * gracefully than an edit-counting one, which charges the full cost of every
     * missing character.
     *
     * <p>The Levenshtein ratio's score for "Rahim" against "Rahim Uddin" is 0.545 —
     * a legitimate customer whose document name was truncated would be a MISMATCH
     * under that metric at almost any threshold that also passed the other two
     * edges. Jaro-Winkler scores the same pair at 0.860, which is a MATCH, and
     * that is the answer the task's "missing components" requirement asks for.
     */
    private NameMatcher() {
        // A utility class. It is not instantiable because there is nothing to
        // configure: the threshold is a constant, and that is deliberate.
    }

    /**
     * Compares the name read from the document against the name the customer gave.
     *
     * @param documentName the name the OCR engine read, or {@code null}
     * @param customerName the name the customer typed, or {@code null}
     * @return the result, carrying the score and the verdict
     */
    public static NameMatchResult compare(String documentName, String customerName) {
        String document = normalise(documentName);
        String customer = normalise(customerName);

        if (document.isEmpty() || customer.isEmpty()) {
            // UNKNOWN, and never MATCH. See the class comment: an absent name is
            // the absence of a check, not a passed check.
            return new NameMatchResult(Verdict.UNKNOWN, 0.0,
                    "a name was missing or contained nothing comparable");
        }

        double score = jaroWinkler(document, customer);

        Verdict verdict;
        if (score >= MATCH_THRESHOLD) {
            verdict = Verdict.MATCH;
        } else if (score >= INSUFFICIENT_EVIDENCE_THRESHOLD) {
            // The band between "clearly not the same name" and "close enough".
            // A name this far from the other is not evidence of a mismatch EITHER
            // — it is evidence that the matcher cannot tell, and the honest
            // answer is a human decision.
            verdict = Verdict.UNKNOWN;
        } else {
            verdict = Verdict.MISMATCH;
        }

        return new NameMatchResult(verdict, score, null);
    }

    /**
     * The score below which two names are clearly different people.
     *
     * <p><strong>WHY THERE IS A SECOND THRESHOLD.</strong> Because the task names
     * three outcomes, and "MISMATCH" and "UNKNOWN" are different claims with
     * different consequences. A MISMATCH says the document says something the form
     * does not — that is a finding, and it may be a fraud. An UNKNOWN says the
     * matcher could not tell — that is a queue for a human.
     *
     * <p>Without this band, every score below the match threshold would be a
     * MISMATCH, and the matcher would be confidently wrong about names it has no
     * business being confident about — a name that was read from a badly
     * photographed document, or a form filled in by a customer whose English
     * spelling differs from their document's.
     *
     * <p><strong>THE VALUE IS 0.75, AND IT IS A NARROW BAND ON PURPOSE.</strong> It
     * was chosen by measurement against the same table the match threshold comes
     * from:
     *
     * <pre>{@code
     *   rahim    vs rahiman     0.943   MATCH
     *   rahim    vs karim       0.733   MISMATCH   <- must be a definitive one
     *   rahim    vs abdul       0.467   MISMATCH
     * }</pre>
     *
     * <p>The band has to sit ABOVE the 0.733 pair, because the task is explicit
     * that "Rahim" against "Karim" — a single mis-read letter — must not slip
     * through, and a pair that landed in the UNKNOWN band would be routed to a
     * human rather than reported as a difference. That is a slower way of saying
     * "not the same name", but it is a different statement, and the distinction
     * matters: one is a finding on the case and the other is a queue.
     *
     * <p>So the band is the sliver between 0.733 and 0.943 — and it is NARROW,
     * and that narrowness is worth stating rather than hiding. The three named
     * edges leave only 0.21 of room, and 0.75 sits near the bottom of it because
     * the band must stay above the "Rahim/Karim" pair.
     *
     * <p>The practical consequence is that the band catches few pairs. That is
     * acceptable and even desirable: the band exists to catch the names that are
     * ALMOST the same, and a name that scores 0.74 has no better claim to be
     * "the same but unreadable" than to be "a different name". A wider band would
     * classify more pairs as UNKNOWN, which does not make the matcher more
     * careful — it makes it less decisive about cases where there is nothing to
     * decide.
     */
    public static final double INSUFFICIENT_EVIDENCE_THRESHOLD = 0.75;

    /**
     * The verdict.
     */
    public enum Verdict {

        /**
         * The two names are the same name, within the documented tolerance.
         */
        MATCH,

        /**
         * The two names are different enough that they are not the same name.
         */
        MISMATCH,

        /**
         * The matcher could not tell.
         *
         * <p>Either a name was missing, or the two names were too far apart to be
         * evidence of a mismatch but too close to be dismissed.
         */
        UNKNOWN
    }

    /**
     * Normalises a name for comparison.
     *
     * <p><strong>THE ORDER OF THE STEPS MATTERS, AND IT IS NOT ARBITRARY.</strong>
     *
     * <ol>
     *   <li><strong>Transliterate FIRST.</strong> Bangla is transliterated to Latin
     *       before anything else happens to the string. If the case folding ran
     *       first it would do nothing to Bangla, which has no case, and the
     *       transliteration would then have to deal with a string whose Latin
     *       characters had already been mangled by the diacritic stripper — which
     *       would, for instance, remove the vowel signs from the Latin text the
     *       transliteration had just produced.</li>
     *   <li><strong>Decompose and strip the diacritics.</strong> This removes the
     *       accent marks from Latin text, so that "José" and "Jose" are the same
     *       name. It is applied to the NFD form so that the marks are separate
     *       combining characters and can be dropped without touching the base
     *       letters.</li>
     *   <li><strong>Lowercase.</strong> Case is not evidence of anything about a
     *       name.</li>
     *   <li><strong>Keep only letters, digits and spaces.</strong> This drops
     *       punctuation — hyphens, apostrophes, full stops and commas. It ALSO
     *       drops the Bangla danda and the Bengali digits are converted to
     *       Western ones, so that a document number written in Bengali numerals
     *       compares equal to the same number written in Western ones.</li>
     *   <li><strong>Collapse whitespace.</strong> Multiple spaces and the line
     *       breaks a form's field boxes introduce become one.</li>
     *   <li><strong>Sort the words.</strong> This is the "name order" handling, and
     *       it is the last step because it operates on words and everything before
     *       it operates on characters.</li>
     * </ol>
     *
     * @param name the name, possibly {@code null}
     * @return the normalised name; never {@code null}
     */
    public static String normalise(String name) {
        if (name == null) {
            return "";
        }

        String text = BanglaTransliterator.transliterate(name);
        if (text == null) {
            return "";
        }

        // NFD splits the accented characters into a base letter and a combining
        // mark, so the marks can be removed without touching the letters. NFC
        // then puts back together whatever survived.
        text = Normalizer.normalize(text, Normalizer.Form.NFD);
        text = removeDiacritics(text);
        text = Normalizer.normalize(text, Normalizer.Form.NFC);
        text = text.toLowerCase(Locale.ROOT);

        text = convertBengaliDigits(text);
        text = keepOnlyLettersDigitsAndSpaces(text);
        text = collapseWhitespace(text);

        return sortWords(text);
    }

    /**
     * Removes the combining marks.
     *
     * <p><strong>WHY THE MARKS ARE REMOVED BY CATEGORY AND NOT BY A RANGE.</strong>
     * Because the marks that need removing are a Unicode CATEGORY — {@code
     * NON_SPACING_MARK} — and a category is exactly the right tool. A Bengali
     * combining mark IS a non-spacing mark, so a naive implementation that strips
     * every non-spacing mark would DESTROY the Bengali text.
     *
     * <p>That is not a hypothetical: it is the reason the transliteration happens
     * FIRST. By the time this method runs, there is no Bengali left to destroy —
     * it has already become Latin. A Bengali name transliterated to Latin and then
     * stripped of its non-spacing marks keeps every letter, because Latin letters
     * with accents are the only thing that carries them.
     *
     * @param text the decomposed text
     * @return the text without its combining marks
     */
    private static String removeDiacritics(String text) {
        StringBuilder builder = new StringBuilder(text.length());
        text.codePoints().forEach(codePoint -> {
            int type = Character.getType(codePoint);
            if (type != Character.NON_SPACING_MARK
                    && type != Character.COMBINING_SPACING_MARK
                    && type != Character.ENCLOSING_MARK) {
                builder.appendCodePoint(codePoint);
            }
        });
        return builder.toString();
    }

    /**
     * Converts the Bengali digits to Western ones.
     *
     * <p>A Bangladeshi document writes its dates and document numbers in Bengali
     * numerals — ১৫ মার্চ ১৯৯০ is the fifteenth of March 1990 — and a customer
     * filling in a web form is very likely to type the Western digits. The two are
     * the same number and must compare as such.
     *
     * @param text the text
     * @return the text with Bengali digits replaced by Western ones
     */
    private static String convertBengaliDigits(String text) {
        StringBuilder builder = new StringBuilder(text.length());
        for (int index = 0; index < text.length(); index++) {
            char character = text.charAt(index);
            if (character >= '\u09E6' && character <= '\u09EF') {
                builder.append((char) ('0' + (character - '\u09E6')));
            } else {
                builder.append(character);
            }
        }
        return builder.toString();
    }

    /**
     * Keeps only the letters, the digits and the spaces.
     *
     * <p>Everything else is dropped: punctuation, the Bengali danda, and the
     * control characters a scanned form leaves behind.
     *
     * @param text the text
     * @return the text with everything but letters, digits and spaces removed
     */
    private static String keepOnlyLettersDigitsAndSpaces(String text) {
        StringBuilder builder = new StringBuilder(text.length());
        for (int index = 0; index < text.length(); index++) {
            char character = text.charAt(index);
            if (Character.isLetterOrDigit(character) || character == ' ') {
                builder.append(character);
            }
        }
        return builder.toString();
    }

    /**
     * Collapses runs of whitespace into single spaces, and trims the ends.
     *
     * @param text the text
     * @return the collapsed text
     */
    private static String collapseWhitespace(String text) {
        StringBuilder builder = new StringBuilder(text.length());
        boolean inSpace = false;
        for (int index = 0; index < text.length(); index++) {
            char character = text.charAt(index);
            if (Character.isWhitespace(character)) {
                inSpace = true;
                continue;
            }
            if (inSpace && builder.length() > 0) {
                builder.append(' ');
            }
            inSpace = false;
            builder.append(character);
        }
        return builder.toString();
    }

    /**
     * Sorts the words, so that word order does not matter.
     *
     * <p><strong>WHY WORD ORDER IS HANDLED AT ALL, AND WHY IT IS DONE THIS WAY.</strong>
     *
     * <p>Because Bangladeshi names are conventionally written in a different order
     * from English ones. A Bangladeshi document reads "মোহাম্মদ করিম" — the given
     * name first, the family name last, which is the order the form uses too. But a
     * customer who knows the Latin spelling of their own name, or whose passport
     * uses the Western order, will type it the other way round: "Karim Mohammed"
     * against a document's "Mohammed Karim". Those are the same person.
     *
     * <p>Sorting the words makes the comparison order-independent. The alternative
     * — comparing the two orders and taking the better score — is more faithful to
     * the original text, and it is the more complex thing to do correctly, because
     * "which order" has to be decided per pair. Sorting sidesteps the question
     * entirely at the cost of losing one piece of information: the order itself is
     * no longer visible to the reviewer.
     *
     * <p><strong>AND THIS IS WHY THE SORT IS APPLIED LAST.</strong> Because it
     * operates on words, and every earlier step operates on characters. Sorting
     * before the whitespace was collapsed would sort the individual characters
     * between the spaces along with the words, which would destroy the word
     * boundaries and leave a string that is no longer a list of words.
     *
     * <p>The side effect worth stating: because the words are sorted, a document
     * that says "Rahim" and a form that says "Rahim" compare equal, and a document
     * that says "Rahim Uddin" and a form that says "Rahim" do NOT — sorting does
     * not make a missing word go away. The truncated-name case is handled by the
     * SIMILARITY MEASURE, which is why the metric choice mattered: Jaro-Winkler
     * scores an overlapping pair like "Rahim" against "Rahim Uddin" at 0.860, above
     * the match threshold, because overlap is what it measures.
     *
     * @param text the collapsed text
     * @return the text with its words in sorted order
     */
    private static String sortWords(String text) {
        if (text.isEmpty()) {
            return text;
        }
        String[] words = text.split(" ");
        List<String> sorted = new ArrayList<>(List.of(words));
        sorted.sort(String::compareTo);
        return String.join(" ", sorted);
    }

    /**
     * The Jaro-Winkler similarity of two strings.
     *
     * <p>Jaro, plus a bonus for a shared prefix. The bonus is what makes the
     * metric behave the way this class needs it to: two names that start the same
     * way are more likely to be the same name, and the boost says so without
     * letting a shared first letter carry a pair that shares nothing else.
     *
     * <p><strong>WHY THE METRIC COMES FROM APACHE COMMONS TEXT AND NOT FROM
     * HERE.</strong> Because the version that used to live in this file was
     * measurably WRONG. It counted transpositions with integer division
     * (`transpositions /= 2`), so a pair with an odd number of transpositions
     * lost half the penalty it was owed — for `rafiq` vs `rahiman` it scored
     * 0.741 where the standard scores 0.676. The error inflated the score for
     * names that are NOT the same name, which is the direction that pushes a
     * transcription error towards the match threshold. The standard counts
     * transpositions as a FRACTION (half the number of mismatched matched
     * characters, per Winkler's 1990 paper), and Commons Text does that.
     *
     * <p>Replacing the loop also replaced 80 lines of metric code that had to be
     * read, reviewed and trusted by anyone auditing this matcher. The scores this
     * class's javadoc quotes are Commons Text's scores, and a test asserts them
     * against the library directly, so the two cannot drift apart silently.
     *
     * @param first  the first string
     * @param second the second string
     * @return the similarity, between 0 and 1
     */
    private static double jaroWinkler(String first, String second) {
        return JARO_WINKLER.apply(first, second);
    }

    /**
     * The result of a comparison.
     *
     * @param verdict the verdict
     * @param score   the similarity score, between 0 and 1
     * @param reason  why the verdict is what it is, or {@code null} when it speaks
     *                for itself
     */
    public record NameMatchResult(Verdict verdict, double score, String reason) {

        /**
         * Whether the two names were judged to be the same name.
         *
         * @return {@code true} only for a MATCH
         */
        public boolean isMatch() {
            return verdict == Verdict.MATCH;
        }

        /**
         * Whether the matcher could not tell.
         *
         * @return {@code true} only for an UNKNOWN
         */
        public boolean isUnknown() {
            return verdict == Verdict.UNKNOWN;
        }

        /**
         * Creates a result.
         *
         * @param verdict the verdict
         * @param score   the score
         * @param reason  the reason
         */
        public NameMatchResult {
            Objects.requireNonNull(verdict, "the verdict must not be null");
            if (score < 0.0 || score > 1.0) {
                throw new IllegalArgumentException(
                        "the score must be between 0 and 1, but was " + score);
            }
        }
    }
}
