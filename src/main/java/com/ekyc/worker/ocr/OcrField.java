package com.ekyc.worker.ocr;

import java.util.Objects;

/**
 * One field the OCR engine read out of a document, with the confidence it read it with.
 *
 * <p><strong>WHY A CONFIDENCE NUMBER AND NOT A BOOLEAN.</strong> Because "the engine is
 * unsure" and "the engine is sure it is wrong" are different situations, and a boolean
 * collapses them. A field read at 0.95 confidence is a field the pipeline can use without
 * a human looking; a field read at 0.30 confidence is a field the customer should be
 * asked about. The review UI (task 8.18) renders exactly this distinction — it shows the
 * low-confidence fields and leaves the rest alone — and a boolean cannot drive that.
 *
 * <p><strong>WHY THE CONFIDENCE IS A {@code double} AND NOT A PERCENT.</strong> Because a
 * percentage is a number that has to be divided by 100 to be compared with anything, and
 * the division is a place where an off-by-100 hides. The unit here is the same unit the
 * pipeline compares against, so no conversion happens at the call site.
 *
 * <p><strong>WHY THE VALUE IS A STRING AND NOT AN OBJECT.</strong> Because the OCR engine
 * reads TEXT. The date of birth it reads is the string on the document — {@code "1990-01-15"}
 * or {@code "15.01.1990"} or {@code "১৫ জানুয়ারি ১৯৯০"} — and turning that into a typed value
 * is a PARSING decision, made after the customer has had a chance to correct the field
 * (task 8.12). Parsing it inside the engine would mean the engine silently discarded the
 * original text, and the original text is what the audit trail has to preserve.
 */
public final class OcrField {

    /**
     * The confidence below which the field is treated as needing a human's eye.
     *
     * <p><strong>WHAT IT TRADES OFF.</strong> A low threshold shows the customer more
     * fields to check, which costs the customer time but costs the bank a miss. A high
     * threshold shows fewer fields, which saves the customer time but risks a wrong value
     * going through unexamined.
     *
     * <p>0.60 is chosen because it is BELOW the point where a character-level reading is
     * usually right, but ABOVE the point where the reading is usually noise. In practice
     * the engine's own behaviour differs by field: a printed date of birth on a clean
     * scan reads above 0.9, and a hand-written annotation on a damaged document reads
     * below 0.4. So 0.60 separates "the engine read something" from "the engine read
     * nothing useful", which is the line the review UI needs.
     */
    public static final double LOW_CONFIDENCE_THRESHOLD = 0.60;

    private final String fieldName;
    private final String value;
    private final double confidence;

    /**
     * Creates a field.
     *
     * @param fieldName the field's name, e.g. {@code "full_name"} or {@code "date_of_birth"}
     * @param value the text the engine read; may be {@code null} when the engine found
     *              the field's position but could not read it
     * @param confidence the confidence, from 0.0 to 1.0
     */
    public OcrField(String fieldName, String value, double confidence) {
        this.fieldName = Objects.requireNonNull(fieldName, "the field name must not be null");
        this.value = value;
        this.confidence = confidence;
    }

    /**
     * The field's name.
     *
     * @return the name
     */
    public String fieldName() {
        return fieldName;
    }

    /**
     * The text the engine read.
     *
     * @return the value, possibly {@code null}
     */
    public String value() {
        return value;
    }

    /**
     * How confident the engine is.
     *
     * @return the confidence, from 0.0 to 1.0
     */
    public double confidence() {
        return confidence;
    }

    /**
     * Whether the field should be shown to the customer for review.
     *
     * @return {@code true} if the confidence is at or below
     *         {@link #LOW_CONFIDENCE_THRESHOLD}
     */
    public boolean needsReview() {
        return confidence <= LOW_CONFIDENCE_THRESHOLD;
    }

    /**
     * Whether the engine read nothing at all.
     *
     * @return {@code true} if the value is null or blank
     */
    public boolean isEmpty() {
        return value == null || value.isBlank();
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof OcrField that)) {
            return false;
        }
        return fieldName.equals(that.fieldName)
                && Objects.equals(value, that.value)
                && Double.compare(confidence, that.confidence) == 0;
    }

    @Override
    public int hashCode() {
        return Objects.hash(fieldName, value, confidence);
    }

    @Override
    public String toString() {
        return "OcrField[" + fieldName + "=" + value + " @" + confidence + "]";
    }
}
