package com.ekyc.worker.ocr;

import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * Whether an OCR field is CRITICAL or NON_CRITICAL, and which fields are critical.
 *
 * <p><strong>WHY THE CRITICAL FIELDS ARE NAMED HERE AND NOT DERIVED.</strong> Because
 * "critical" is a statement about what a bank relies on, not a property of the text. A
 * name is critical because a bank uses it to establish identity; an address is not,
 * because a wrong address is a customer-service problem rather than an identity
 * failure. That judgement is a business decision, and it belongs in code that says so
 * in one place, where a reader can see it — not scattered across call sites as a
 * string literal that happens to agree.
 *
 * <p><strong>WHY THE SET IS THE FOUR THE REQUIREMENT NAMES.</strong> MASTER.md's task
 * 8.12 names them: "a correction to a CRITICAL field (name, date of birth, document
 * number, nationality) flags the case as HIGH RISK automatically". Four fields, and
 * this class lists exactly those four.
 *
 * <p><strong>AND WHY THE NAMES ARE THE ENGINE'S FIELD NAMES.</strong> Because the
 * criticality decision is made where the field is written, and the engine's field
 * names are what the reading carries. The comparison is case-insensitive because the
 * names come from two places — the engine and the customer's request — and a
 * capitalisation difference between them must not silently turn a critical field
 * into a non-critical one. A silent demotion here would be a critical field
 * corrected without the HIGH RISK flag, which is the exact failure this class
 * exists to prevent.
 */
public enum OcrCriticality {

    /**
     * The field identifies the customer, and a correction to it flags the case as
     * HIGH RISK.
     */
    CRITICAL,

    /**
     * The field does not identify the customer, and a correction to it does not
     * flag the case.
     */
    NON_CRITICAL;

    /**
     * The field names that are CRITICAL.
     *
     * <p>Lowercase, because the comparison is case-insensitive and the constant is
     * the canonical spelling.
     */
    private static final Set<String> CRITICAL_FIELDS = Set.of(
            "full_name",
            "date_of_birth",
            "document_number",
            "nationality");

    /**
     * The criticality of a field.
     *
     * @param fieldName the engine's field name; may be {@code null}
     * @return {@link #CRITICAL} for one of the four critical fields, and
     *         {@link #NON_CRITICAL} for everything else
     */
    public static OcrCriticality of(String fieldName) {
        if (fieldName == null) {
            return NON_CRITICAL;
        }
        return CRITICAL_FIELDS.contains(fieldName.trim().toLowerCase(Locale.ROOT))
                ? CRITICAL
                : NON_CRITICAL;
    }

    /**
     * Whether the given field name is one of the critical ones.
     *
     * @param fieldName the engine's field name; may be {@code null}
     * @return {@code true} if it is critical
     */
    public static boolean isCritical(String fieldName) {
        return of(fieldName) == CRITICAL;
    }

    /**
     * The critical field names.
     *
     * @return the names, in the canonical lowercase form
     */
    public static Set<String> criticalFieldNames() {
        return CRITICAL_FIELDS;
    }

    /**
     * The field's name, as it appears in the database.
     *
     * @return the stored form — {@code CRITICAL} or {@code NON_CRITICAL}
     */
    public String storedValue() {
        return name();
    }

    /**
     * Parses a stored criticality.
     *
     * @param value the stored value
     * @return the criticality
     * @throws IllegalArgumentException if the value is not one of the two
     */
    public static OcrCriticality parse(String value) {
        return Optional.ofNullable(value)
                .map(candidate -> {
                    for (OcrCriticality criticality : values()) {
                        if (criticality.name().equals(candidate.trim())) {
                            return criticality;
                        }
                    }
                    throw new IllegalArgumentException(
                            "unknown OCR criticality '" + value + "'");
                })
                .orElseThrow(() -> new IllegalArgumentException(
                        "the OCR criticality must not be null"));
    }
}
