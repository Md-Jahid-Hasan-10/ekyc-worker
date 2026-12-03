package com.ekyc.worker.document.mrz;

/**
 * The ICAO 9303 check digit algorithm, and the character value table it uses.
 *
 * <p><strong>THE ALGORITHM.</strong> For a field of characters:
 *
 * <ol>
 *   <li>Each character has a value: {@code 0}-{@code 9} are {@code 0}-{@code 9},
 *       {@code A}-{@code Z} are {@code 10}-{@code 35}, and the filler {@code <} is
 *       {@code 0}.</li>
 *   <li>Multiply each value by a weight that cycles {@code 7, 3, 1, 7, 3, 1, ...}
 *       from the left.</li>
 *   <li>Sum the products.</li>
 *   <li>The check digit is the sum modulo {@code 10}.</li>
 * </ol>
 *
 * <p><strong>WHY THE WEIGHTS ARE 7, 3, 1 AND NOT 2, 1.</strong> The weights were
 * chosen so that a single-digit error cannot be masked by another error elsewhere
 * in the field. A transposition of two adjacent characters changes the sum in a
 * way that the modulo-10 check detects, unless the two characters differ by a
 * multiple of 10 in value. The 7-3-1 pattern makes that impossible for the
 * adjacent positions — which is the overwhelmingly common forgery and the
 * overwhelmingly common OCR error.
 *
 * <p>That property is the whole reason the check digit is worth computing. A
 * modulo-10 checksum over the ASCII code points would catch some transpositions
 * too, but not reliably enough to be a forgery signal.
 *
 * <p><strong>WHY THE FILLER IS ZERO AND NOT SKIPPED.</strong> The filler still
 * consumes a weight. A field padded with {@code <<} is not the same length as
 * one padded with a single {@code <}, and the padding is part of what the
 * document's issuer signed for. Skipping the filler would compute a different
 * number from the one the issuer computed.
 */
public final class CheckDigit {

    /**
     * The repeating weight pattern.
     */
    private static final int[] WEIGHTS = {7, 3, 1};

    private CheckDigit() {
        throw new AssertionError("no instances");
    }

    /**
     * The value of a single character, per ICAO 9303.
     *
     * @param c the character
     * @return {@code 0}-{@code 9} for digits, {@code 10}-{@code 35} for letters,
     *         and {@code 0} for the filler
     * @throws MrzValidationException if the character is not in the ICAO set
     */
    public static int valueOf(char c) {
        if (c >= '0' && c <= '9') {
            return c - '0';
        }
        if (c >= 'A' && c <= 'Z') {
            return c - 'A' + 10;
        }
        if (c == '<') {
            return 0;
        }
        throw new MrzValidationException(
                MrzValidationCode.ILLEGAL_CHARACTER,
                String.format("'%c' is not a character ICAO 9303 permits", c));
    }

    /**
     * Computes the check digit of a field.
     *
     * @param field the field's characters
     * @return the check digit, {@code 0}-{@code 9}
     * @throws MrzValidationException if the field contains a character outside the
     *                                ICAO set
     */
    public static int compute(CharSequence field) {
        int sum = 0;
        for (int i = 0; i < field.length(); i++) {
            sum += valueOf(field.charAt(i)) * WEIGHTS[i % WEIGHTS.length];
        }
        return sum % 10;
    }

    /**
     * Checks a field against the check digit written beside it.
     *
     * @param field      the field's characters
     * @param checkDigit the digit written after the field
     * @return {@code true} if the written digit is the one the field implies
     * @throws MrzValidationException if the field contains a character outside the
     *                                ICAO set
     */
    public static boolean matches(CharSequence field, char checkDigit) {
        if (checkDigit < '0' || checkDigit > '9') {
            return false;
        }
        return compute(field) == (checkDigit - '0');
    }
}
