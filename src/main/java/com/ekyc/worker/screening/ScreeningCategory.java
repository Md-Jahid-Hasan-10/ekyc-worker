package com.ekyc.worker.screening;

import java.util.Locale;
import java.util.Optional;

/**
 * The kind of list a match came from: PEP, sanctions, or adverse media.
 *
 * <p><strong>WHY THE CATEGORY IS PART OF THE MATCH AND NOT OF THE OUTCOME.</strong> The
 * three categories are what a reviewer actually reads. "There is a match" is a fact that
 * requires the next question to be answered; "there is a PEP match" says what the match
 * is about, and PEP, sanctions and adverse media are so different from one another that
 * they are reviewed differently and carry different consequences.
 *
 * <p>And it is NOT part of the outcome because the outcome is about CONFIDENCE in the
 * match, while the category is about WHAT the match is. A sanctions hit and an adverse
 * media hit are both HITs — the same confidence, different content.
 */
public enum ScreeningCategory {

    /**
     * Politically Exposed Person — someone holding, or having held, a prominent public
     * office, or a close relative of one.
     */
    PEP,

    /**
     * A sanctions list — a person or entity subject to a sanction imposed by a
     * regulator, a court or an international body.
     */
    SANCTIONS,

    /**
     * Adverse media — a published report connecting the subject to conduct a bank would
     * want to know about.
     */
    ADVERSE_MEDIA;

    /**
     * The category's name, as it is stored in the database.
     *
     * @return the stored form — {@code PEP}, {@code SANCTIONS} or {@code ADVERSE_MEDIA}
     */
    public String storedValue() {
        return name();
    }

    /**
     * Parses a stored category.
     *
     * @param value the stored value; may be {@code null}
     * @return the category
     * @throws IllegalArgumentException if the value is not one of the three
     */
    public static ScreeningCategory parse(String value) {
        return Optional.ofNullable(value)
                .map(candidate -> {
                    for (ScreeningCategory category : values()) {
                        if (category.name().equals(candidate.trim().toUpperCase(Locale.ROOT))) {
                            return category;
                        }
                    }
                    throw new IllegalArgumentException("unknown screening category '" + value + "'");
                })
                .orElseThrow(() -> new IllegalArgumentException(
                        "the screening category must not be null"));
    }
}
