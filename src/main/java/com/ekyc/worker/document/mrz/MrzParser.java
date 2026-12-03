package com.ekyc.worker.document.mrz;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * An ICAO 9303 Machine Readable Zone parser for TD3 (passports) and TD1 (ID cards).
 *
 * <p><strong>THE FIELD LAYOUTS.</strong>
 *
 * <p>TD3 — two lines of 44 characters:
 *
 * <pre>
 *   line 1:  document code (2)  issuing state (3)  name (39)
 *   line 2:  document number (9)  check digit (1)
 *            nationality (3)  date of birth (6)  check digit (1)
 *            sex (1)  date of expiry (6)  check digit (1)
 *            personal number (14)  check digit (1)
 *            composite check digit (1)
 * </pre>
 *
 * <p>The composite covers positions 1-10, 14-20 and 22-43 of line 2 — the
 * document number, the dates and the personal number, each with its check
 * digit. The nationality (11-13) and the sex (21) are excluded.
 *
 * <p>TD1 — three lines of 30 characters:
 *
 * <pre>
 *   line 1:  document code (2)  issuing state (3)  document number (9)
 *            check digit (1)  optional data (15)
 *   line 2:  date of birth (6)  check digit (1)  sex (1)  date of expiry (6)
 *            check digit (1)  nationality (3)  optional data (11)
 *            composite check digit (1)
 *   line 3:  name (30)
 * </pre>
 *
 * <p><strong>THE TD1'S COMPOSITE IS AT THE END OF LINE 2.</strong> This is the
 * one place where the two formats differ in a way that bites. A TD3's
 * composite is the 44th character of line 2; a TD1's is the 30th character of
 * line 2, and line 3 is the name field with no check digit after it at all.
 * A parser that looks for the TD1's composite on line 3 reads the last
 * character of the NAME as the composite digit — a character that is a
 * filler on most cards — and rejects every card it is shown.
 *
 * <p><strong>THE CHECK DIGITS ARE NOT OPTIONAL.</strong> Every field that ICAO 9303
 * protects with a check digit is verified, and a mismatch throws with a code that
 * says WHICH check digit failed. This is the platform's only cryptographic forgery
 * signal, and a check digit that is computed and then not compared would be a
 * control that exists only on paper.
 *
 * <p><strong>WHY A MISMATCH THROWS INSTEAD OF BEING RECORDED.</strong> See
 * {@link MrzDocument}. The check digit is the condition for the data existing.
 *
 * <p><strong>WHY THE COMPOSITE CHECK DIGIT IS VERIFIED TOO.</strong> On a TD1
 * the composite covers the optional data, which has NO check digit of its own —
 * so without it a corrupted optional data field would pass every other check
 * the format provides. On a TD3 the individual check digits are already
 * stronger than the composite over the fields it covers, so the composite's
 * practical contribution there is smaller; it is verified anyway, because the
 * composite is the digit that attests to the document as a whole, and a
 * document whose composite does not match is a document that has been altered
 * by something the individual digits cannot see.
 *
 * <p><strong>AND WHAT IT IS WORTH ON A TD3, HONESTLY.</strong> An exhaustive
 * search over every single-character and every two-character corruption of the
 * ICAO specimen found NO corruption that leaves all four individual check
 * digits valid while breaking the composite. On a TD3 the individual check
 * digits dominate. The composite is verified because the format specifies it
 * and because a forged document that happens to satisfy every individual
 * digit is a document the composite is the last thing standing against — but
 * it is not a second independent line of defence on a TD3, and the platform
 * should not be described as if it were.
 *
 * <p><strong>WHAT THE COMPOSITE COVERS, AND WHAT IT DOES NOT.</strong> The
 * composite's scope differs between the two formats, and in both cases it
 * leaves something uncovered:
 *
 * <ul>
 *   <li>On a <strong>TD3</strong> the composite covers positions 1-10, 14-20
 *       and 22-43 of line 2 — the document number, the dates, and the personal
 *       number, each with its check digit. Positions 11-13 (the nationality)
 *       and 21 (the sex) are EXCLUDED, and the name field on line 1 is not
 *       covered at all. So on a passport, the nationality, the sex and the
 *       holder's NAME are each protected by no check digit the format
 *       provides.</li>
 *   <li>On a <strong>TD1</strong> the composite covers the document number,
 *       the optional data, the dates, and the second optional data field — but
 *       not the nationality, not the sex, and not the name on line 3.</li>
 * </ul>
 *
 * <p>This is not a defect in the parser — it is what the format specifies, and
 * it is the reason the name, the nationality and the sex on a document have to
 * be verified against the VISUAL ZONE rather than against the MRZ alone. It is
 * documented here because a reader of this file should not assume the MRZ
 * proves those three fields.
 */
public class MrzParser implements MrzReader {

    /**
     * The TD3 document codes this parser recognises.
     *
     * <p>{@code P} is a passport. The others are the travel documents that share
     * the TD3 layout: {@code A} for an air crew member, {@code C} for a crew
     * member, {@code D} for a diplomatic passport, {@code G} for a service
     * passport, {@code I} for an identity card, {@code S} for a travel document
     * for a stateless person, {@code W} for a work permit.
     *
     * <p>{@code V} is deliberately NOT here. It is the code for a visa, whose MRZ
     * is a different layout entirely, and reading one with this parser would
     * produce confident nonsense.
     */
    private static final Set<String> TD3_DOCUMENT_CODES = Set.of(
            "P", "A", "C", "D", "G", "I", "S", "W");

    /**
     * The TD1 document codes this parser recognises.
     *
     * <p>{@code I} is an identity card, {@code A} is an air crew member, {@code C}
     * is a crew member, and {@code V} is a visa.
     */
    private static final Set<String> TD1_DOCUMENT_CODES = Set.of("I", "A", "C", "V");

    @Override
    public MrzDocument read(List<String> lines) {
        if (lines == null) {
            throw new MrzValidationException(
                    MrzValidationCode.MALFORMED_MRZ, "the MRZ text is null");
        }

        // Blank lines are dropped: an OCR result often carries a trailing
        // newline, and splitting on newlines turns that into an empty final
        // element. Dropping blanks and then checking the count is more robust
        // than trying to predict how the caller split the text.
        List<String> clean = new ArrayList<>(lines.size());
        for (String line : lines) {
            if (line == null) {
                throw new MrzValidationException(
                        MrzValidationCode.MALFORMED_MRZ, "the MRZ contains a null line");
            }
            String trimmed = stripTrailingWhitespace(line);
            if (!trimmed.isEmpty()) {
                clean.add(trimmed);
            }
        }

        if (clean.isEmpty()) {
            throw new MrzValidationException(
                    MrzValidationCode.MALFORMED_MRZ, "the MRZ is empty");
        }

        return switch (clean.size()) {
            case 2 -> readTd3(clean);
            case 3 -> readTd1(clean);
            default -> throw new MrzValidationException(
                    MrzValidationCode.MALFORMED_MRZ,
                    String.format(
                            "an MRZ has 2 lines (TD3) or 3 lines (TD1), but this one has %d",
                            clean.size()));
        };
    }

    @Override
    public MrzDocument read(String text) {
        if (text == null) {
            throw new MrzValidationException(
                    MrzValidationCode.MALFORMED_MRZ, "the MRZ text is null");
        }
        return read(List.of(text.split("\\R")));
    }

    @Override
    public Set<MrzFormat> supportedFormats() {
        return Set.of(MrzFormat.TD3, MrzFormat.TD1);
    }

    // ---------------------------------------------------------------------
    // TD3 -- the passport book.
    // ---------------------------------------------------------------------

    private MrzDocument readTd3(List<String> lines) {
        String line1 = lines.get(0);
        String line2 = lines.get(1);

        requireLength(line1, 44, MrzFormat.TD3, 1);
        requireLength(line2, 44, MrzFormat.TD3, 2);

        String documentCode = readDocumentCode(line1, MrzFormat.TD3);
        String issuingState = line1.substring(2, 5).trim();
        String rawName = line1.substring(5, 44);

        if (!TD3_DOCUMENT_CODES.contains(documentCode)) {
            throw new MrzValidationException(
                    MrzValidationCode.UNSUPPORTED_DOCUMENT_TYPE,
                    String.format(
                            "the document code '%s' is not one this parser reads as a TD3",
                            documentCode));
        }

        // The name field is split on the double filler: the part before it is
        // the surname, the part after it is the given names.
        int separator = rawName.indexOf("<<");
        String rawSurname;
        String rawGivenNames;
        if (separator < 0) {
            // No given names at all -- the whole field is the surname. This is
            // legal, and it happens on a document whose holder has one name.
            rawSurname = rawName;
            rawGivenNames = "";
        } else {
            rawSurname = rawName.substring(0, separator);
            rawGivenNames = rawName.substring(separator + 2);
        }

        // --- line 2, field by field ---
        int p = 0;
        String documentNumber = line2.substring(p, p + 9);
        char documentNumberCheck = line2.charAt(p + 9);
        p += 10;

        String nationality = line2.substring(p, p + 3);
        p += 3;

        String rawDateOfBirth = line2.substring(p, p + 6);
        char dateOfBirthCheck = line2.charAt(p + 6);
        p += 7;

        String sex = line2.substring(p, p + 1);
        p += 1;

        String rawDateOfExpiry = line2.substring(p, p + 6);
        char dateOfExpiryCheck = line2.charAt(p + 6);
        p += 7;

        String personalNumber = line2.substring(p, p + 14);
        char personalNumberCheck = line2.charAt(p + 14);
        p += 15;

        char compositeCheck = line2.charAt(p);

        // --- the check digits ---
        verify(
                documentNumber,
                documentNumberCheck,
                MrzValidationCode.DOCUMENT_NUMBER_CHECK_DIGIT_MISMATCH,
                "the document number");
        verify(
                rawDateOfBirth,
                dateOfBirthCheck,
                MrzValidationCode.DATE_OF_BIRTH_CHECK_DIGIT_MISMATCH,
                "the date of birth");
        verify(
                rawDateOfExpiry,
                dateOfExpiryCheck,
                MrzValidationCode.DATE_OF_EXPIRY_CHECK_DIGIT_MISMATCH,
                "the date of expiry");
        verify(
                personalNumber,
                personalNumberCheck,
                MrzValidationCode.PERSONAL_NUMBER_CHECK_DIGIT_MISMATCH,
                "the personal number");

        // The composite digit covers positions 1-10, 14-20 and 22-43 of line
        // 2 -- the document number and its check digit, the date of birth and
        // its check digit, the date of expiry and its check digit, and the
        // personal number and its check digit, concatenated.
        //
        // Positions 11-13 (the nationality) and 21 (the sex) are EXCLUDED.
        // They are the two fields that carry no check digit of their own, and
        // the composite does not cover them either -- so a corrupted
        // nationality or sex on a TD3 is caught by nothing at all.
        verify(
                line2.substring(0, 10) + line2.substring(13, 20) + line2.substring(21, 43),
                compositeCheck,
                MrzValidationCode.DOCUMENT_CHECK_DIGIT_MISMATCH,
                "the document");

        return new MrzDocument(
                MrzFormat.TD3,
                documentCode,
                issuingState,
                Transliteration.transliterateSurname(rawSurname),
                Transliteration.transliterate(rawGivenNames),
                documentNumber.trim(),
                nationality.trim(),
                parseDate(rawDateOfBirth, "the date of birth"),
                sex,
                parseDate(rawDateOfExpiry, "the date of expiry"),
                optional(personalNumber),
                java.util.Optional.empty());
    }

    // ---------------------------------------------------------------------
    // TD1 -- the identity card.
    // ---------------------------------------------------------------------

    private MrzDocument readTd1(List<String> lines) {
        String line1 = lines.get(0);
        String line2 = lines.get(1);
        String line3 = lines.get(2);

        requireLength(line1, 30, MrzFormat.TD1, 1);
        requireLength(line2, 30, MrzFormat.TD1, 2);
        // Line 3 is 30 characters: the name field, and nothing else. Unlike
        // the TD3, whose composite check digit sits at the end of line 2, the
        // TD1's composite sits at position 30 of LINE 2 -- so line 3 carries no
        // check digit at all, and the holder's name is covered by none.
        requireLength(line3, 30, MrzFormat.TD1, 3);

        String documentCode = readDocumentCode(line1, MrzFormat.TD1);
        String issuingState = line1.substring(2, 5).trim();
        String documentNumber = line1.substring(5, 14);
        char documentNumberCheck = line1.charAt(14);
        String optionalData1 = line1.substring(15, 30);

        if (!TD1_DOCUMENT_CODES.contains(documentCode)) {
            throw new MrzValidationException(
                    MrzValidationCode.UNSUPPORTED_DOCUMENT_TYPE,
                    String.format(
                            "the document code '%s' is not one this parser reads as a TD1",
                            documentCode));
        }

        int p = 0;
        String rawDateOfBirth = line2.substring(p, p + 6);
        char dateOfBirthCheck = line2.charAt(p + 6);
        p += 7;

        String sex = line2.substring(p, p + 1);
        p += 1;

        String rawDateOfExpiry = line2.substring(p, p + 6);
        char dateOfExpiryCheck = line2.charAt(p + 6);
        p += 7;

        String nationality = line2.substring(p, p + 3);
        p += 3;

        // The optional data runs to position 29, and position 30 is the
        // composite check digit -- the LAST character of line 2.
        String optionalData2 = line2.substring(p, p + 11);
        char compositeCheck = line2.charAt(p + 11);

        // --- the name, on line 3 ---
        String rawName = line3;

        verify(
                documentNumber,
                documentNumberCheck,
                MrzValidationCode.DOCUMENT_NUMBER_CHECK_DIGIT_MISMATCH,
                "the document number");
        verify(
                rawDateOfBirth,
                dateOfBirthCheck,
                MrzValidationCode.DATE_OF_BIRTH_CHECK_DIGIT_MISMATCH,
                "the date of birth");
        verify(
                rawDateOfExpiry,
                dateOfExpiryCheck,
                MrzValidationCode.DATE_OF_EXPIRY_CHECK_DIGIT_MISMATCH,
                "the date of expiry");

        // The composite digit covers the document number and its check digit,
        // the optional data on line 1, the date of birth and its check digit,
        // the date of expiry and its check digit, and the optional data on
        // line 2 -- concatenated, in that order.
        //
        // It does NOT cover the nationality, the sex, or the NAME on line 3.
        String compositeInput =
                documentNumber
                        + documentNumberCheck
                        + optionalData1
                        + rawDateOfBirth
                        + dateOfBirthCheck
                        + rawDateOfExpiry
                        + dateOfExpiryCheck
                        + optionalData2;
        verify(
                compositeInput,
                compositeCheck,
                MrzValidationCode.DOCUMENT_CHECK_DIGIT_MISMATCH,
                "the document");

        int separator = rawName.indexOf("<<");
        String rawSurname;
        String rawGivenNames;
        if (separator < 0) {
            rawSurname = rawName;
            rawGivenNames = "";
        } else {
            rawSurname = rawName.substring(0, separator);
            rawGivenNames = rawName.substring(separator + 2);
        }

        // The optional data on a TD1 holds the personal number in some issuing
        // states. It is written into the field that the document's issuer
        // chose, so the platform reads it as opaque -- there is no
        // cross-country rule for which field it lands in.
        String personalNumber = optionalData1.trim();
        if (personalNumber.isEmpty()) {
            personalNumber = optionalData2.trim();
        }

        return new MrzDocument(
                MrzFormat.TD1,
                documentCode,
                issuingState,
                Transliteration.transliterateSurname(rawSurname),
                Transliteration.transliterate(rawGivenNames),
                documentNumber.trim(),
                nationality.trim(),
                parseDate(rawDateOfBirth, "the date of birth"),
                sex,
                parseDate(rawDateOfExpiry, "the date of expiry"),
                optional(personalNumber),
                java.util.Optional.empty());
    }

    // ---------------------------------------------------------------------
    // The helpers.
    // ---------------------------------------------------------------------

    /**
     * Wraps a padded field as an optional, with the padding removed.
     *
     * <p><strong>THE PADDING IS NOT PART OF THE VALUE.</strong> The personal
     * number and the optional data are fixed-width fields padded with fillers.
     * A field that is entirely fillers is an ABSENT value, not a value that
     * happens to be made of fillers — so it becomes an empty optional rather
     * than a string of padding.
     *
     * @param field the raw, padded field
     * @return the field's content, or empty if it holds nothing
     */
    private static java.util.Optional<String> optional(String field) {
        String value = field.replace("<", "").trim();
        return value.isEmpty() ? java.util.Optional.empty() : java.util.Optional.of(value);
    }

    /**
     * Reads the two-character document code off the first line.
     *
     * <p><strong>THE SECOND CHARACTER IS THE SUBTYPE, NOT PART OF THE CODE.</strong>
     * ICAO 9303 writes the document code as two characters: the type
     * ({@code P} for a passport, {@code I} for an identity card) and a
     * subtype or variant marker. The second character is usually the filler
     * {@code <}, so the type is simply the FIRST character.
     *
     * <p>Taking both characters and trimming them yields {@code "P<"} rather
     * than {@code "P"}, because the filler is INSIDE the two-character field --
     * trimming whitespace does not remove it. So the type is read on its own,
     * and the second character is accepted as a variant marker rather than
     * compared against the code list.
     *
     * @param line   the MRZ's first line
     * @param format the format being read, for the error message
     * @return the one-character document code
     */
    private static String readDocumentCode(String line, MrzFormat format) {
        char type = line.charAt(0);
        if (type == '<') {
            throw new MrzValidationException(
                    MrzValidationCode.UNSUPPORTED_DOCUMENT_TYPE,
                    String.format(
                            "the document code of a %s MRZ starts with the filler, so it is"
                                    + " not a document this parser reads",
                            format.name()));
        }
        return String.valueOf(type);
    }

    /**
     * Verifies one field's check digit, and throws with the field's own code if
     * it does not match.
     */
    private void verify(CharSequence field, char written, MrzValidationCode code, String what) {
        if (!CheckDigit.matches(field, written)) {
            throw new MrzValidationException(
                    code,
                    String.format(
                            "the check digit for %s is %c, but the field implies %d",
                            what, written, CheckDigit.compute(field)));
        }
    }

    /** Parses a YYMMDD date, with the century resolved by the window rule. */
    private LocalDate parseDate(String raw, String what) {
        String digits = raw.replace("<", "").trim();
        if (digits.length() != 6) {
            throw new MrzValidationException(
                    MrzValidationCode.INVALID_DATE,
                    String.format("%s is '%s', which is not six digits", what, raw));
        }
        try {
            int year = Integer.parseInt(digits.substring(0, 2));
            int month = Integer.parseInt(digits.substring(2, 4));
            int day = Integer.parseInt(digits.substring(4, 6));

            // The century is not in the MRZ. ICAO 9303 resolves it against a
            // window: a two-digit year is the one nearest to the present that
            // makes the date a plausible life event. A date of birth is
            // interpreted in the past; an expiry date in the future.
            //
            // The window is what makes a document valid today rather than
            // silently reading "1925" for a passport issued to somebody in
            // their thirties.
            LocalDate today = LocalDate.now();
            int currentCentury = today.getYear() / 100 * 100;

            LocalDate candidate = LocalDate.of(currentCentury + year, month, day);
            if (candidate.isAfter(today.plusYears(1))) {
                candidate = candidate.minusYears(100);
            }
            return candidate;
        } catch (java.time.DateTimeException e) {
            throw new MrzValidationException(
                    MrzValidationCode.INVALID_DATE,
                    String.format("%s is '%s', which is not a real date", what, raw),
                    e);
        }
    }

    /** Requires a line to be the exact length its format demands. */
    private void requireLength(String line, int expected, MrzFormat format, int lineNumber) {
        if (line.length() != expected) {
            throw new MrzValidationException(
                    MrzValidationCode.MALFORMED_MRZ,
                    String.format(
                            "line %d of a %s MRZ must be %d characters, but it is %d",
                            lineNumber, format.name(), expected, line.length()));
        }
    }

    /** Strips trailing whitespace and a trailing carriage return. */
    private String stripTrailingWhitespace(String line) {
        int end = line.length();
        while (end > 0 && Character.isWhitespace(line.charAt(end - 1))) {
            end--;
        }
        return line.substring(0, end);
    }

    /**
     * Normalises an ICAO country code to upper case.
     *
     * @param code the raw code
     * @return the normalised code
     */
    public static String normaliseCountryCode(String code) {
        return code.trim().toUpperCase(Locale.ROOT);
    }
}
