package com.ekyc.worker.document.mrz;

import java.util.Map;

/**
 * The ICAO 9303 transliteration table, and the name-field handling that uses it.
 *
 * <p><strong>WHAT TRANSLITERATION DOES HERE.</strong> The MRZ name fields are not
 * plain text: they are restricted to a 39-character set (A-Z, 0-9, space and the
 * filler), and a name that cannot be written in that set is written in a
 * LATINISED form. So the MRZ of a Bangladeshi passport may carry
 * {@code HOSSAIN} where the document itself says something in Bangla.
 *
 * <p>The table below maps each permitted character to what it means. The two
 * entries that are not one-to-one are the ones worth explaining:
 *
 * <ul>
 *   <li>{@code <} is the filler. It means "nothing here" or "a separator",
 *       depending on position, and it is removed from the result.</li>
 *   <li>{@code @} does not appear in the name fields in practice. In the ICAO
 *       transliteration table it is a filler too, and it is treated as one.</li>
 * </ul>
 *
 * <p><strong>WHY THE TABLE IS A MAP AND NOT A FORMULA.</strong> Because ICAO 9303
 * is not a simple offset. The digits and letters occupy contiguous ranges, but the
 * filler does not fit between them, and the table is the specification. Encoding
 * the table as a formula would be a re-derivation of the spec, and a
 * re-derivation is a place for the spec and the code to disagree.
 */
public final class Transliteration {

    /**
     * The ICAO 9303 transliteration table for the characters that appear in MRZ
     * name fields.
     *
     * <p>Every permitted character maps to its output. The filler maps to the
     * empty string, because a filler is removed rather than replaced.
     */
    private static final Map<Character, String> TABLE = buildTable();

    private Transliteration() {
        throw new AssertionError("no instances");
    }

    private static Map<Character, String> buildTable() {
        Map<Character, String> table = new java.util.HashMap<>();

        // The filler characters. They carry no content and are removed.
        table.put('<', "");
        table.put('@', "");

        // The space is in the ICAO 9303 name-field character set, so it is
        // permitted -- and it maps to itself. It is rare in practice (an
        // issuer writes a space as the filler), but rejecting it would make
        // the parser reject a document the format allows.
        table.put(' ', " ");

        // Digits map to themselves.
        for (char c = '0'; c <= '9'; c++) {
            table.put(c, String.valueOf(c));
        }

        // Letters map to themselves. ICAO 9303's table for A-Z is the identity
        // on the Latin characters -- the transliteration is in the ISSUER's
        // hands, not the reader's. The reader's job is to reject characters
        // outside the set, which is what the table's absence does.
        for (char c = 'A'; c <= 'Z'; c++) {
            table.put(c, String.valueOf(c));
        }

        return java.util.Collections.unmodifiableMap(table);
    }

    /**
     * Whether a character appears in the ICAO 9303 name-field character set.
     *
     * @param c the character
     * @return {@code true} if the character is permitted
     */
    public static boolean isPermitted(char c) {
        return TABLE.containsKey(c);
    }

    /**
     * Transliterates a name field.
     *
     * <p><strong>THE FILLER CARRIES MEANING, AND WHICH MEANING DEPENDS ON
     * POSITION.</strong> ICAO 9303 Part 4 §5.1.1 writes the name field as a
     * PRIMARY identifier (the surname) and a SECONDARY identifier (the given
     * names), and the fillers are how the two are separated:
     *
     * <ul>
     *   <li>A <strong>double</strong> filler {@code <<} separates the primary
     *       identifier from the secondary one — the surname from the given
     *       names.</li>
     *   <li>A <strong>single</strong> filler {@code <} separates one name
     *       COMPONENT from the next. ICAO 9303 Part 6 states it plainly:
     *       "Components within the primary or secondary identifiers shall be
     *       separated by a single filler." So {@code ANNA<MARIA} is the two
     *       given names "ANNA MARIA".</li>
     *   <li>A <strong>run</strong> of fillers at the END of the field is
     *       padding, and carries nothing.</li>
     * </ul>
     *
     * <p><strong>WHY BOTH FILLER RUNS BECOME A SPACE.</strong> Because a single
     * filler and a double filler differ only in what they separate, and the
     * rendering is the same in both cases: two words. The one thing they must
     * NOT both become is nothing — deleting the fillers turns "ANNA MARIA" into
     * "ANNAMARIA", which is a different name, and a name that does not match
     * the document is a name that fails the matching that follows it.
     *
     * <p><strong>AND WHY THERE IS NO HYPHEN RULE.</strong> The ICAO 9303 name
     * field's character set is A-Z, 0-9, the space and the filler. It has NO
     * hyphen. Some issuers write a hyphenated name by breaking the name into
     * two components — "ANNE-MARIE" is written {@code ANNE<MARIE} — and this
     * parser renders that as "ANNE MARIE". The hyphen itself is not in the
     * data, so it cannot be recovered, and inventing one would be asserting
     * something the document never said.
     *
     * @param field the raw name field
     * @return the transliterated name
     * @throws MrzValidationException if the field contains a character outside the
     *                                ICAO set
     */
    public static String transliterate(String field) {
        // The raw field, with every character validated first. Validating
        // before transforming means an illegal character is reported as
        // illegal rather than being silently dropped by a transformation that
        // does not know what it was.
        for (int i = 0; i < field.length(); i++) {
            char c = field.charAt(i);
            if (!TABLE.containsKey(c)) {
                throw new MrzValidationException(
                        MrzValidationCode.ILLEGAL_CHARACTER,
                        String.format(
                                "'%c' is not a character ICAO 9303 permits in a name field", c));
            }
        }

        // The field with its trailing padding removed. The padding is the run
        // of fillers at the end, and it carries nothing.
        int end = field.length();
        while (end > 0 && field.charAt(end - 1) == '<') {
            end--;
        }
        String trimmed = field.substring(0, end);

        StringBuilder out = new StringBuilder(trimmed.length());
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c == '<') {
                // A filler: a separator between two name components, or
                // between the primary and the secondary identifier. Either
                // way it renders as a space. A RUN of fillers is one
                // separator, not several, so the run is collapsed into the
                // single space that a run of spaces would become anyway.
                if (out.length() > 0 && out.charAt(out.length() - 1) != ' ') {
                    out.append(' ');
                }
            } else {
                out.append(c);
            }
        }

        return out.toString().trim().replaceAll("\\s+", " ");
    }

    /**
     * Transliterates a surname field.
     *
     * <p><strong>THE SEPARATOR MUST BE FOUND IN THE RAW FIELD, NOT IN THE
     * TRANSLITERATED ONE.</strong> The surname and the given names are separated
     * by a double filler {@code <<}, and {@link #transliterate(String)} renders a
     * filler as a space — so after transliteration the separator is
     * indistinguishable from the space between two given names. Splitting on
     * the transliterated text would take "ANNA MARIA" apart at a space and
     * return "ANNA" as the surname.
     *
     * <p>So the separator is located in the RAW field, and only the part before
     * it is transliterated. The surname is the part before the first double
     * filler; everything after it belongs to the given names.
     *
     * @param field the raw surname field
     * @return the transliterated surname
     * @throws MrzValidationException if the field contains a character outside the
     *                                ICAO set
     */
    public static String transliterateSurname(String field) {
        int separator = field.indexOf("<<");
        String surname = separator >= 0 ? field.substring(0, separator) : field;
        return transliterate(surname).trim();
    }
}
