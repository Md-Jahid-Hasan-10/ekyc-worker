package com.ekyc.worker.ocr;

import java.util.HashMap;
import java.util.Map;

/**
 * Bangla to Latin transliteration.
 *
 * <p><strong>WHY THIS EXISTS AT ALL.</strong> MASTER.md task 8.10 says it plainly: "the
 * identity matching pipeline compares a Bangla name against a Latin name, so without this
 * every Bangla customer fails the name match." A Bangladeshi customer's ID document is
 * printed in Bangla. The customer's name, as they typed it into the web app, is in
 * Latin script — because that is what their keyboard has. So the two sides of the name
 * match are in DIFFERENT SCRIPTS, and something has to bring them into the same
 * alphabet before any comparison can happen.
 *
 * <p>This is not a nicety. Without it the matcher compares "Rahim" against the Bangla
 * spelling of Rahim, finds them wholly dissimilar, and rejects every Bangla customer —
 * a total failure of the identity check for the entire Bangladeshi customer base.
 *
 * <p><strong>WHY THIS IS AN APPROXIMATION, AND WHY THAT IS ACCEPTABLE HERE.</strong>
 * Because Bangla is an ABUVIDA, and the Latin spelling of a Bangla name is a
 * transliteration, not a translation. There is no single correct Latin spelling: the
 * ya-phala can be written "y" or "z" (Dhaka's Bangla Academy spelling uses "z"), and an
 * inherent vowel is conventionally written "a" or "o" depending on the word. The mapping
 * below is the one this platform standardises on, and it is applied CONSISTENTLY — both
 * the document's Bangla name and the customer's Latin name go through the same
 * normalisation, so a customer who typed "Rahman" and a document reading the Bangla
 * spelling of Rahman land in the same place.
 *
 * <p>What matters for the name match is not that the transliteration is linguistically
 * perfect. It is that it is DETERMINISTIC and that it produces the SAME output for the
 * same input every time, because the matcher compares two normalised strings.
 *
 * <p><strong>WHY SOME OUTPUTS WILL NOT MATCH THE ENGLISH SPELLING EXACTLY, AND WHY THAT
 * IS NOT FIXED HERE.</strong> Because a transliteration is an approximation of a
 * pronunciation, and the English spelling of a Bangla name is often a second
 * approximation on top of it. The name for "Shahriar" is written with the YA-nukta,
 * and this transliterator renders it "shahriyar" — the Bangla Academy spelling writes
 * the same cluster as "ia", so the name also appears as "shahriyar", "shahriar" and
 * "shahryar" in English. Every one of those is a legitimate spelling of the same name,
 * and picking the "right" one here would mean picking a convention this platform has
 * not been told to follow.
 *
 * <p>So this class does NOT try to be right about such names. It produces one
 * deterministic output per input, and the FUZZY MATCH — not the transliteration — is
 * what absorbs the difference between the output and whatever spelling the customer
 * typed. A name matcher with a tolerance for a single inserted or deleted vowel will
 * treat "shahriyar" and "shahriar" as the same name; a matcher that demands character
 * equality will not, and no transliteration could have saved it, because the customer
 * could have typed either spelling.
 *
 * <p><strong>WHY THE IMPLEMENTATION IS CLUSTER-AWARE.</strong> This is the part that a
 * naive character-by-character table gets wrong, and getting it wrong is subtle.
 *
 * <p>Bangla writes a vowel sign AFTER the consonant it modifies. The name for "Rahim" is
 * four codepoints: RA + HA + VOWEL SIGN I + MA. Read as a sequence of letters, the vowel
 * sign sits BETWEEN HA and MA — but it modifies HA, not MA. The Latin spelling is
 * "Rahim": the vowel sign produces an "i" on the HA, and the MA, which has no vowel sign
 * of its own, contributes the schwa "m".
 *
 * <p>A table that emits "ra" + "ha" + "i" + "ma" would produce "rahaima" — which is
 * wrong, and wrong in a way that a threshold could accidentally tolerate. So the
 * transliterator works on CLUSTERS: a consonant together with its nukta, its optional
 * inherent vowel, and any following vowel sign and its modifiers.
 *
 * <p><strong>WHY A CLUSTER THAT ENDS WITH A VIRAMA DROPS ITS INHERENT VOWEL.</strong>
 * Because in Bengali orthography a VIRAMA (U+09CD) explicitly suppresses the inherent
 * vowel of the consonant it follows. The name for "Abdul" is AA + BA + VIRAMA + DA + U +
 * LA — the BA carries a virama and so contributes a bare "b", not a "ba". Getting this
 * wrong turns "Abdul" into "Abbadul", which would then fail to match a customer who
 * typed "Abdul".
 *
 * <p><strong>WHY THE CHARACTERS ARE WRITTEN AS UNICODE ESCAPES.</strong> Because the
 * Bangla block contains characters whose canonical form differs between how a person
 * types them and how they are stored: the RRA and RHA letters can each be one codepoint
 * or a base letter plus a nukta, and a source file that mixes the two forms does not
 * compile — the two-character form is read as an illegal character. Writing the escapes
 * explicitly makes the source unambiguous, and makes the two spellings of the same letter
 * a runtime decision this class handles deliberately.
 */
public final class BanglaTransliterator {

    /**
     * The Bangla nukta (U+09BC), which modifies the consonant it follows.
     *
     * <p><strong>WHY THIS IS WRITTEN AS AN ESCAPE.</strong> Because the Bangla nukta is
     * a combining mark whose rendering in an editor is nearly identical to several
     * neighbouring codepoints — and the source file for this class was, at one point,
     * carrying U+C4CD, the TELUGU nukta, which looks the same and behaves differently.
     * Every failure of that kind is silent: the transliterator simply stops recognising
     * the nukta, and a name like the one for "Shahriar" comes out with the mark still
     * attached. Writing the escape removes the ambiguity from the source entirely.
     */
    private static final char NUKTA = '\u09bc';

    /** The Bangla virama (U+09CD), which suppresses the consonant's inherent vowel. */
    private static final char VIRAMA = '্';

    /** The Bangla anusvara (U+0982), a nasalisation mark. */
    private static final char ANUSVARA = 'ং';

    /** The Bangla visarga (U+0983), a breath mark. */
    private static final char VISARGA = 'ঃ';

    /** The Bangla candrabindu (U+0981), a nasalised candrabindu. */
    private static final char CANDRABINDU = 'ঁ';

    /**
     * The consonant letters, and the Latin consonant they produce.
     *
     * <p>The Latin consonant is the bare letter. The inherent vowel is added separately,
     * because whether a consonant carries one depends on what FOLLOWS it — a vowel sign
     * replaces it, and a virama suppresses it.
     */
    private static final Map<Character, String> CONSONANTS = consonants();

    /**
     * The independent vowel letters, which carry their own vowel with no consonant.
     *
     * <p>These are the letters that start a syllable. Their Latin forms are the whole
     * sound, including the inherent vowel.
     */
    private static final Map<Character, String> INDEPENDENT_VOWELS = independentVowels();

    /**
     * The dependent vowel signs, and the Latin vowel they produce.
     *
     * <p>These modify the PRECEDING consonant. A sign produces its vowel and takes the
     * consonant's inherent vowel away.
     *
     * <p><strong>WHY THE E AND AI SIGNS ARE ORDINARY SIGNS HERE.</strong> Because in the
     * BANGLA script the "e" and "ai" signs are written BEFORE the consonant they modify
     * — the KA with an E sign is written with the sign on its left. That is a fact about
     * the Bangla script, and it is easy to carry over into the Latin transliteration by
     * mistake. But the Latin spelling writes the vowel AFTER the consonant: the same
     * letter is "ke" in Latin, not "ek". So the sign is applied like any other, and the
     * transliterator emits the vowel after the consonant's letter.
     */
    private static final Map<Character, String> VOWEL_SIGNS = vowelSigns();

    /**
     * The Bangla digits, and the ASCII digits they produce.
     */
    private static final Map<Character, String> DIGITS = digits();

    /**
     * The Latin vowel that a consonant contributes when nothing overrides it.
     *
     * <p><strong>WHY IT IS "a" AND NOT A SCHWA SYMBOL.</strong> Because this is a
     * name-matching normaliser, not a phonetic transcription. The Bengali schwa is
     * realised phonetically as a very short vowel that a Latin transcription writes as
     * "a" or "o" depending on the word. Writing it as "a" consistently gives "Rahim"
     * rather than a spelling with a schwa in it, and "Rahim" is the spelling the customer
     * typed and the spelling an officer reads on the passport. The consistency is what
     * matters; the choice of "a" over "o" is the one this platform standardises on.
     */
    private static final String INHERENT_VOWEL = "a";

    /**
     * Whether a consonant with no vowel sign of its own carries the inherent vowel.
     *
     * <p><strong>THE RULE.</strong> A bare consonant — one with no vowel sign and no
     * virama — does not always contribute its inherent vowel. It contributes it when:
     *
     * <ul>
     *   <li>it is the FIRST consonant of its word — always; or</li>
     *   <li>it is not the last consonant of its word, AND the next consonant in the
     *       word neither carries a vowel sign nor is part of a conjunct.</li>
     * </ul>
     *
     * <p><strong>WHY A WORD-INITIAL CONSONANT ALWAYS KEEPS ITS VOWEL.</strong> Because
     * there is nothing before it to attach to, so it has to be a syllable of its own.
     * The name for "Rahim" is RA + HA + VOWEL-SIGN-I + MA, and it is "Rahim" — the RA
     * is its own syllable "ra", and the HA with its vowel sign is the syllable "hi". A
     * rule that instead treated the RA as the onset of the following syllable would
     * write "rhim", which matches no customer on earth.
     *
     * <p><strong>WHY A CONSONANT BEFORE A VOWEL-SIGNED CONSONANT LOSES ITS VOWEL.</strong>
     * Because then it is the ONSET of that syllable rather than a syllable itself. The
     * name for "Salma" is SA-AA-sign, LA, MA-AA-sign, and it is "Salma": the bare LA
     * is the onset of the final "ma" syllable, so it is written "l" and not "la". The
     * same applies to the HA in the name for "Rahman" — the bare HA is the onset of the
     * "ma" syllable, so the name is "Rahman" and not "Rahaman".
     *
     * <p><strong>WHY A WORD-FINAL CONSONANT LOSES ITS VOWEL.</strong> Because the
     * inherent vowel is not pronounced at the end of a Bengali word. The name for
     * "Rahim" ends in a bare MA and is spelled "Rahim", not "Rahima"; the name for
     * "Abdul" ends in a bare LA and is spelled "Abdul".
     *
     * <p><strong>WHY A CONSONANT BEFORE A CONJUNCT LOSES ITS VOWEL.</strong> Because it
     * is the onset of the conjunct, not a syllable. In the name for "Mohammad" the bare
     * MA before the VIRAMA is the onset of the "mm" cluster, so it contributes no vowel
     * of its own — and the name is "Mohammad", not "Mohammad".
     *
     * @param text the whole text
     * @param start the index of the consonant
     * @return {@code true} if the consonant contributes its inherent vowel
     */
    private static boolean carriesInherentVowel(String text, int start) {
        int i = start + 1;

        // Skip the nukta, which belongs to this consonant.
        if (i < text.length() && text.charAt(i) == NUKTA) {
            i++;
        }

        // A virama belongs to this consonant and suppresses its vowel.
        if (i < text.length() && text.charAt(i) == VIRAMA) {
            return false;
        }

        // A vowel sign replaces the inherent vowel.
        if (i < text.length() && VOWEL_SIGNS.containsKey(text.charAt(i))) {
            return false;
        }

        // This consonant is bare. Is it the FIRST consonant of its word?
        if (isWordInitial(text, start)) {
            return true;
        }

        // Is it the LAST consonant of its word? The check is on the IMMEDIATE next
        // character: a space, or the end of the text, ends the word. Looking further
        // ahead would find the next word's consonants and mistake them for this
        // word's.
        if (i >= text.length() || Character.isWhitespace(text.charAt(i))) {
            return false;
        }

        // The next consonant in this word decides. If it carries a vowel sign, this
        // consonant is its onset; if it is part of a conjunct, this consonant is the
        // onset of that conjunct. Either way it contributes no vowel of its own.
        int next = indexOfNextConsonant(text, i);
        if (next < 0) {
            // Nothing consonant follows in this word, so this one is word-final.
            return false;
        }
        return !nextConsonantBeginsASyllable(text, next);
    }

    /**
     * Whether the consonant at {@code index} is the first consonant of its word.
     *
     * @param text the whole text
     * @param index the index of the consonant
     * @return {@code true} if nothing precedes it in the same word
     */
    private static boolean isWordInitial(String text, int index) {
        for (int i = index - 1; i >= 0; i--) {
            char c = text.charAt(i);
            if (Character.isWhitespace(c)) {
                return true;
            }
            if (CONSONANTS.containsKey(c) || INDEPENDENT_VOWELS.containsKey(c)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Finds the next consonant at or after {@code from}, within the current word.
     *
     * @param text the whole text
     * @param from where to start looking
     * @return the index of the next consonant, or {@code -1} if the word ends first
     */
    private static int indexOfNextConsonant(String text, int from) {
        for (int i = from; i < text.length(); i++) {
            char c = text.charAt(i);
            if (Character.isWhitespace(c)) {
                return -1;
            }
            if (CONSONANTS.containsKey(c)) {
                return i;
            }
            if (INDEPENDENT_VOWELS.containsKey(c)) {
                return -1;
            }
        }
        return -1;
    }

    /**
     * Whether the consonant at {@code index} begins a syllable of its own.
     *
     * <p><strong>WHY THE SCAN SKIPS THE MARKS THAT BELONG TO THE CONSONANT
     * ITSELF.</strong> Because a vowel sign attaches to the consonant on its LEFT, and
     * the characters between two consonants belong to the FIRST of them, not to the
     * second. So a consonant's own nukta, virama and vowel sign have to be stepped over
     * before the question "does the NEXT consonant carry a vowel sign?" can be answered.
     *
     * <p>Getting this wrong is a small mistake with a visible effect: the name for
     * "Rahim" is RA + HA + VOWEL-SIGN-I + MA. The vowel sign belongs to the HA. If the
     * scan treats it as belonging to the MA, then the RA concludes that the HA begins a
     * syllable of its own, and drops its own inherent vowel — and the name becomes
     * "rhim" instead of "rahim", which matches no customer on earth.
     *
     * @param text the whole text
     * @param index the index of the consonant
     * @return {@code true} if the consonant carries a vowel sign, or is part of a
     *         conjunct
     */
    private static boolean nextConsonantBeginsASyllable(String text, int index) {
        int i = index + 1;

        // The marks that belong to THIS consonant: a nukta, and a virama that makes it
        // part of a conjunct with the consonant that follows.
        if (i < text.length() && text.charAt(i) == NUKTA) {
            i++;
        }
        if (i < text.length() && text.charAt(i) == VIRAMA) {
            // A virama means this consonant is part of a conjunct with the next one, so
            // it starts no syllable of its own.
            return true;
        }
        if (i < text.length() && VOWEL_SIGNS.containsKey(text.charAt(i))) {
            // The vowel sign belongs to this consonant, so it is a syllable.
            return true;
        }

        // This consonant is bare. It begins a syllable of its own only if the consonant
        // after it does too — otherwise it is the onset of that consonant's syllable.
        int next = indexOfNextConsonant(text, i);
        if (next < 0) {
            return false;
        }
        return nextConsonantBeginsASyllable(text, next);
    }

    private BanglaTransliterator() {
        throw new AssertionError("no instances");
    }

    /**
     * Transliterates Bangla text into Latin.
     *
     * <p><strong>TEXT THAT IS ALREADY LATIN IS PASSED THROUGH UNCHANGED.</strong> A
     * document may carry a name in Bangla and a document number in ASCII, and a caller
     * may not know which it has. So the method does not assume the input is Bangla: it
     * transliterates what is Bangla and leaves everything else exactly as it found it.
     * That is what lets the name matcher normalise both sides of a comparison with ONE
     * method.
     *
     * @param text the text; may be {@code null}
     * @return the transliterated text, or {@code null} if the input was {@code null}
     */
    public static String transliterate(String text) {
        if (text == null) {
            return null;
        }

        StringBuilder out = new StringBuilder(text.length());
        int i = 0;
        while (i < text.length()) {
            char c = text.charAt(i);

            // The independent vowels and the consonants both start a cluster. Anything
            // else is either a sign (handled below) or a character this table does not
            // know, which is copied through untouched.
            if (INDEPENDENT_VOWELS.containsKey(c)) {
                out.append(INDEPENDENT_VOWELS.get(c));
                i++;
                continue;
            }

            if (CONSONANTS.containsKey(c)) {
                i = appendConsonantCluster(text, i, out);
                continue;
            }

            if (DIGITS.containsKey(c)) {
                out.append(DIGITS.get(c));
                i++;
                continue;
            }

            if (c == ANUSVARA || c == CANDRABINDU) {
                out.append('n');
                i++;
                continue;
            }

            if (c == VISARGA) {
                out.append('h');
                i++;
                continue;
            }

            // A virama with no consonant before it, or any character the table does not
            // know, is copied through. Dropping an unknown character would silently
            // change a name, and a name that changed silently is a name that fails to
            // match — which looks like a mismatch rather than like a bug.
            out.append(c);
            i++;
        }

        return out.toString();
    }

    /**
     * Appends one consonant cluster — a consonant with its nukta, and any vowel sign
     * that modifies it.
     *
     * @param text the whole text
     * @param start the index of the consonant
     * @param out the output buffer
     * @return the index just past the cluster
     */
    private static int appendConsonantCluster(String text, int start, StringBuilder out) {
        int i = start;
        char consonant = text.charAt(i);
        i++;

        // The nukta modifies the consonant. A nukta with no consonant before it was
        // already handled by the caller (it is copied through), so here it always has
        // one.
        boolean hasNukta = i < text.length() && text.charAt(i) == NUKTA;
        if (hasNukta) {
            i++;
        }

        out.append(consonantLatin(consonant, hasNukta));

        // A virama after the consonant suppresses the inherent vowel. It is emitted
        // AFTER the consonant's Latin letter, and it means the next consonant is written
        // with no vowel of its own.
        boolean suppressed = false;
        if (i < text.length() && text.charAt(i) == VIRAMA) {
            i++;
            suppressed = true;
        }

        // A vowel sign modifies this consonant. It REPLACES the inherent vowel.
        if (i < text.length() && VOWEL_SIGNS.containsKey(text.charAt(i))) {
            char sign = text.charAt(i);
            i++;
            out.append(VOWEL_SIGNS.get(sign));
        } else if (!suppressed) {
            // No vowel sign and no virama: the consonant may still carry its inherent
            // vowel, unless it is word-final or is the onset of the next syllable.
            if (carriesInherentVowel(text, start)) {
                out.append(INHERENT_VOWEL);
            }
        }

        return i;
    }

    /**
     * The Latin letter a Bangla consonant contributes.
     *
     * <p><strong>WHY THE NUKTA CHANGES THREE LETTERS AND NOT TWO.</strong> Because
     * Bangla has three letters that can be written either as a base consonant plus a
     * nukta or as a single precomposed codepoint, and the two spellings must produce
     * the SAME Latin letter or the same name transliterates two different ways
     * depending on which spelling the document used:
     *
     * <ul>
     *   <li>the retroflex DDA plus a nukta is "r", not "d";</li>
     *   <li>the retroflex DDHA plus a nukta is "rh", not "dh";</li>
     *   <li>the YA plus a nukta is "y", not "j".</li>
     * </ul>
     *
     * <p>The third is the one that matters for names. The name for "Shahriar" is
     * written with the YA-nukta, and transliterating it as "j" produces "shahrijar" —
     * which matches no customer on earth, because the customer spelled it with a "y".
     *
     * <p><strong>WHY THE PRECOMPOSED FORMS ARE NOT HANDLED HERE.</strong> Because
     * U+09DC, U+09DD and U+09DF are already in the consonant table under their own
     * entries, so a document that uses the precomposed spelling and a document that
     * uses the base-plus-nukta spelling arrive at the same Latin letter by two
     * different routes.
     *
     * @param consonant the Bangla consonant
     * @param hasNukta whether a nukta follows it
     * @return the Latin letters
     */
    private static String consonantLatin(char consonant, boolean hasNukta) {
        if (hasNukta) {
            if (consonant == 'ড') {
                return "r";
            }
            if (consonant == 'ঢ') {
                return "rh";
            }
            if (consonant == 'য') {
                return "y";
            }
        }
        return CONSONANTS.get(consonant);
    }

    private static Map<Character, String> consonants() {
        Map<Character, String> map = new HashMap<>();
        map.put('ক', "k");   // KA
        map.put('খ', "kh");  // KHA
        map.put('গ', "g");   // GA
        map.put('ঘ', "gh");  // GHA
        map.put('ঙ', "ng");  // NGA
        map.put('চ', "ch");  // CA
        map.put('ছ', "chh"); // CHA
        map.put('জ', "j");   // JA
        map.put('ঝ', "jh");  // JHA
        map.put('ঞ', "ny");  // NYA
        map.put('ট', "t");   // TTA
        map.put('ঠ', "th");  // TTHA
        map.put('ড', "d");   // DDA
        map.put('ঢ', "dh");  // DDHA
        map.put('ণ', "n");   // NNA
        map.put('ত', "t");   // TA
        map.put('থ', "th");  // THA
        map.put('দ', "d");   // DA
        map.put('ধ', "dh");  // DHA
        map.put('ন', "n");   // NA
        map.put('প', "p");   // PA
        map.put('ফ', "f");   // PHA
        map.put('ব', "b");   // BA
        map.put('ভ', "bh");  // BHA
        map.put('ম', "m");   // MA
        map.put('য', "j");   // YA
        map.put('র', "r");   // RA
        map.put('ল', "l");   // LA
        map.put('শ', "sh");  // SHA
        map.put('ষ', "sh");  // SSA
        map.put('স', "s");   // SA
        map.put('হ', "h");   // HA
        map.put('\u09dc', "r");   // RRA (also produced by DDA + nukta)
        map.put('\u09dd', "rh");  // RHA (also produced by DDHA + nukta)
        map.put('\u09df', "y");   // YYA (also produced by YA + nukta)
        map.put('ৎ', "t");   // KHANDA TA
        map.put('ৰ', "r");   // RA WITH MIDDLE DIAGONAL
        map.put('ৱ', "r");   // RA WITH LOWER DIAGONAL
        return map;
    }

    private static Map<Character, String> independentVowels() {
        Map<Character, String> map = new HashMap<>();
        map.put('অ', "a");   // A
        map.put('আ', "a");   // AA
        map.put('ই', "i");   // I
        map.put('ঈ', "i");   // II
        map.put('উ', "u");   // U
        map.put('ঊ', "u");   // UU
        map.put('ঋ', "ri");  // VOCALIC R
        map.put('ঌ', "ri");  // VOCALIC L
        map.put('এ', "e");   // E
        map.put('ঐ', "ai");  // AI
        map.put('ও', "o");   // O
        map.put('ঔ', "au");  // AU
        return map;
    }

    private static Map<Character, String> vowelSigns() {
        Map<Character, String> map = new HashMap<>();
        map.put('া', "a");   // AA
        map.put('ি', "i");   // I
        map.put('ী', "i");   // II
        map.put('ু', "u");   // U
        map.put('ূ', "u");   // UU
        map.put('ৃ', "ri");  // VOCALIC R
        map.put('ৄ', "ri");  // VOCALIC RR
        map.put('ে', "e");   // E
        map.put('ৈ', "ai");  // AI
        map.put('ো', "o");   // O
        map.put('ৌ', "au");  // AU
        return map;
    }

    private static Map<Character, String> digits() {
        Map<Character, String> map = new HashMap<>();
        for (int digit = 0; digit <= 9; digit++) {
            map.put((char) (0x09E6 + digit), String.valueOf(digit));
        }
        return map;
    }

    /**
     * Whether the text contains any Bangla character.
     *
     * <p>Used by the name matcher to decide whether transliteration is needed at all,
     * rather than transliterating unconditionally and paying for the scan.
     *
     * @param text the text; may be {@code null}
     * @return {@code true} if the text contains a Bangla character
     */
    public static boolean containsBangla(String text) {
        if (text == null) {
            return false;
        }
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (CONSONANTS.containsKey(c)
                    || INDEPENDENT_VOWELS.containsKey(c)
                    || VOWEL_SIGNS.containsKey(c)
                    || DIGITS.containsKey(c)) {
                return true;
            }
        }
        return false;
    }
}
