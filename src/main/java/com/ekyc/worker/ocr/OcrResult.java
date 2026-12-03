package com.ekyc.worker.ocr;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * What the OCR engine read out of a document image.
 *
 * <p><strong>WHY THE FIELDS ARE A LIST AND NOT A MAP.</strong> Because a document can
 * contain the SAME field name twice — a passport has the name in the MRZ and in the
 * visual inspection zone, and a NID has the date of birth printed in two places. A map
 * would silently drop one of them, and which one it kept would depend on the iteration
 * order. So the engine reports every reading it found, and the pipeline decides what to
 * do with duplicates. Dropping a reading is a decision; it is not something a data
 * structure should do behind the engine's back.
 *
 * <p><strong>WHY THE FIELDS ARE IN INSERTION ORDER.</strong> Because a document's fields
 * have a natural reading order, and the review UI shows them in that order — the name
 * before the date of birth, not in whatever order a hash map happened to produce. The
 * order is the order the engine found them in, which is the order they appear on the
 * document.
 */
public final class OcrResult {

    private final List<OcrField> fields;

    /**
     * Creates a result.
     *
     * @param fields the readings, in the order they were found
     */
    public OcrResult(List<OcrField> fields) {
        this.fields = List.copyOf(Objects.requireNonNull(fields, "the fields must not be null"));
    }

    /**
     * Creates a result with no readings.
     *
     * @return the empty result
     */
    public static OcrResult empty() {
        return new OcrResult(List.of());
    }

    /**
     * Every reading the engine made.
     *
     * @return the fields, in reading order
     */
    public List<OcrField> fields() {
        return fields;
    }

    /**
     * The first reading of the named field.
     *
     * <p>The FIRST one, not the highest-confidence one, because the engine reads a
     * document in order and the first occurrence of a field is the one the issuer
     * considers primary. A later repeat of the same field — the MRZ's copy, or a
     * perforation's echo — is a secondary rendering. Choosing the best-scoring one
     * instead would mean the pipeline's answer depended on the engine's confidence
     * calibration rather than on the document.
     *
     * @param fieldName the field's name
     * @return the first reading, or empty if the field was not read
     */
    public Optional<OcrField> field(String fieldName) {
        return fields.stream()
                .filter(field -> field.fieldName().equals(fieldName))
                .findFirst();
    }

    /**
     * Every reading of the named field.
     *
     * @param fieldName the field's name
     * @return the readings, in reading order; empty if the field was not read
     */
    public List<OcrField> fieldsNamed(String fieldName) {
        return fields.stream()
                .filter(field -> field.fieldName().equals(fieldName))
                .toList();
    }

    /**
     * The readings as a map, keeping the FIRST reading of each field name.
     *
     * <p>Convenient for callers that want one value per field and do not care about
     * the duplicates — the risk scorer, for instance, which needs a date of birth and
     * not a list of them.
     *
     * @return the map, in reading order
     */
    public Map<String, OcrField> byName() {
        Map<String, OcrField> map = new LinkedHashMap<>();
        for (OcrField field : fields) {
            map.putIfAbsent(field.fieldName(), field);
        }
        return map;
    }

    /**
     * Whether the engine read no fields at all.
     *
     * @return {@code true} if there are no readings
     */
    public boolean isEmpty() {
        return fields.isEmpty();
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        return other instanceof OcrResult that && fields.equals(that.fields);
    }

    @Override
    public int hashCode() {
        return fields.hashCode();
    }

    @Override
    public String toString() {
        return "OcrResult" + fields;
    }
}
