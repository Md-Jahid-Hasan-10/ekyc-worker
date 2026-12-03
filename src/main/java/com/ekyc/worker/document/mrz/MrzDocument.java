package com.ekyc.worker.document.mrz;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

/**
 * A parsed Machine Readable Zone.
 *
 * <p>Every field that ICAO 9303 protects with a check digit is present only if its
 * check digit matched. A record therefore cannot exist with a mismatched check
 * digit — the parser throws instead of returning a document with a flag on it.
 *
 * <p><strong>WHY A MISMATCH IS AN EXCEPTION AND NOT A FIELD.</strong> The temptation
 * is to parse everything and report the mismatches alongside. That would let a
 * caller read {@code dateOfExpiry()} and get a date whose check digit does not
 * match — a value that looks entirely ordinary and is exactly the thing the check
 * digit exists to detect. A caller that forgets to check the flag then uses
 * forged data believing it is verified.
 *
 * <p>So the check digit is not a flag on the data. It is the condition for the
 * data existing at all.
 *
 * <p><strong>WHY THE NAMES ARE TRANSLITERATED AND THE REST IS NOT.</strong> The name
 * fields are transliterated out of the ICAO character set — that is what the
 * transliteration table is for. Everything else is already in a form the platform
 * can use: dates are dates, the document number is a document number. Only the
 * names go through the table, because only the names can contain characters that
 * are not representable.
 *
 * <p><strong>WHAT A PARSED MRZ DOES NOT PROVE.</strong> The check digits say
 * that the machine-readable zone is internally consistent — that the digits
 * the issuer's printer wrote agree with the data it printed. They say nothing
 * about whether the document is genuine, and they say nothing at all about the
 * three fields the format leaves uncovered: the NAME, the NATIONALITY and
 * the SEX. On both formats, a rewritten name passes every check digit the
 * format provides.
 *
 * <p>So a parsed MRZ is a strong signal about the ZONE and no signal at all
 * about the DOCUMENT. The name, the nationality and the sex have to be
 * verified against the visual zone — the printed page — before they are
 * treated as the holder's.
 *
 * @param format              the layout this document was read as
 * @param documentCode        the document type code, e.g. {@code P} for a passport
 * @param issuingState        the ISO 3166-1 alpha-3 code of the issuing state
 * @param surname             the surname, transliterated, with the fillers
 *                           rendered as spaces between name components
 * @param givenNames          the given names, transliterated, with the fillers
 *                           rendered as spaces between name components
 * @param documentNumber      the passport or document number
 * @param nationality         the ISO 3166-1 alpha-3 nationality code
 * @param dateOfBirth         the date of birth
 * @param sex                 the sex marker, as written
 * @param dateOfExpiry        the date of expiry
 * @param personalNumber      the optional personal number, if the format has one
 * @param issuingAuthority    the issuing authority, if the format has one
 */
public record MrzDocument(
        MrzFormat format,
        String documentCode,
        String issuingState,
        String surname,
        String givenNames,
        String documentNumber,
        String nationality,
        LocalDate dateOfBirth,
        String sex,
        LocalDate dateOfExpiry,
        Optional<String> personalNumber,
        Optional<String> issuingAuthority) {

    /**
     * The full name, surname first, as ICAO writes it.
     *
     * <p>ICAO 9303 puts the surname FIRST and separates the names with {@code <<}.
     * That ordering is not a quirk to be corrected — it is the document's own
     * convention, and a downstream consumer matching against a printed passport
     * expects it.
     *
     * @return the surname and the given names, joined with a space
     */
    public String fullName() {
        if (givenNames.isEmpty()) {
            return surname;
        }
        if (surname.isEmpty()) {
            return givenNames;
        }
        return surname + " " + givenNames;
    }

    /**
     * Whether this document is expired as of a given date.
     *
     * <p>The expiry date is INCLUSIVE — a passport whose date of expiry is today is
     * valid today. That is how ICAO 9303 and every border authority read it, and
     * the off-by-one that treats it as exclusive rejects a passport on the one day
     * it is still good.
     *
     * @param on the date to test
     * @return {@code true} if the document is expired on that date
     */
    public boolean isExpiredOn(LocalDate on) {
        return dateOfExpiry.isBefore(on);
    }

    /**
     * The given names, split into their separate components.
     *
     * <p>ICAO 9303 Part 6 says that "components within the primary or secondary
     * identifiers shall be separated by a single filler". So a single
     * {@code <} separates one name component from the next — a name written
     * {@code ANNA<MARIA} is TWO given names — and a double {@code <<} separates
     * the surname from the given names.
     *
     * <p>So the components are the space-separated words. Note that this is a
     * reading of what the document says, not a recovery of what the holder is
     * called: the MRZ does not say where one given name ends and the next
     * begins in a way the platform can verify, and a name the MRZ renders as
     * one word may be two.
     *
     * @return the given names as a list
     */
    public List<String> givenNameComponents() {
        return java.util.Arrays.stream(givenNames.split(" "))
                .filter(part -> !part.isEmpty())
                .toList();
    }
}
