package com.ekyc.worker.ocr;

import java.util.Objects;
import java.util.Set;

/**
 * What the pipeline asks the OCR engine for.
 *
 * <p><strong>WHY THE OPTIONS ARE IMMUTABLE AND BUILT THROUGH A BUILDER.</strong> Because
 * the options are passed across a boundary — into a commercial vendor's HTTP client, or
 * into a library's configuration — and a mutable options object that a caller can change
 * after handing it over is a race that only shows up in production.
 *
 * <p><strong>WHY THERE IS A {@code preprocess} FLAG AT ALL.</strong> Because whether the
 * image should be deskewed and binarised before the engine sees it depends entirely on
 * the engine. An in-process Tesseract wants a clean binarised bitmap. A commercial
 * vendor's API generally wants the ORIGINAL image, because it does its own
 * deskewing and binarisation internally — and it usually does them better, because it
 * has been trained on photographed documents. Feeding a vendor a pre-binarised image
 * strips information its own pipeline wanted.
 *
 * <p>So this is a per-engine choice, and the pipeline makes it from configuration. It is
 * NOT applied globally, because the wrong default here is the difference between a
 * working OCR and a silently worse one.
 */
public final class OcrOptions {

    private final boolean preprocess;
    private final Set<String> requestedFields;
    private final boolean returnRawText;

    private OcrOptions(Builder builder) {
        this.preprocess = builder.preprocess;
        this.requestedFields = Set.copyOf(builder.requestedFields);
        this.returnRawText = builder.returnRawText;
    }

    /**
     * The default options: no preprocessing, every field, no raw text.
     *
     * @return the defaults
     */
    public static OcrOptions defaults() {
        return builder().build();
    }

    /**
     * Starts a builder.
     *
     * @return the builder
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * Whether the pipeline should preprocess the image before the engine sees it.
     *
     * @return {@code true} if preprocessing is wanted
     */
    public boolean preprocess() {
        return preprocess;
    }

    /**
     * The fields the pipeline wants.
     *
     * <p>Empty means "every field the engine supports" — which is not the same as "no
     * fields". An empty set means "read nothing", and there is a separate method for
     * that, because the two are easy to confuse and confusing them would mean the OCR
     * returns nothing and nobody notices why.
     *
     * @return the requested field names; empty means all of them
     */
    public Set<String> requestedFields() {
        return requestedFields;
    }

    /**
     * Whether the engine should also return the raw text it read.
     *
     * <p>The raw text is what a human looks at when the field-level result is not
     * enough — it shows the surrounding lines, which is how an operator tells "the engine
     * misread the third character" from "the engine read the wrong line entirely".
     *
     * @return {@code true} if the raw text is wanted
     */
    public boolean returnRawText() {
        return returnRawText;
    }

    /**
     * Builds {@link OcrOptions}.
     */
    public static final class Builder {

        private boolean preprocess;
        private Set<String> requestedFields = Set.of();
        private boolean returnRawText;

        private Builder() {
        }

        /**
         * Sets whether the image is preprocessed before extraction.
         *
         * @param preprocess whether to preprocess
         * @return this builder
         */
        public Builder preprocess(boolean preprocess) {
            this.preprocess = preprocess;
            return this;
        }

        /**
         * Sets the fields to read.
         *
         * @param fields the field names; empty means all of them
         * @return this builder
         */
        public Builder requestedFields(Set<String> fields) {
            this.requestedFields = fields == null ? Set.of() : Set.copyOf(fields);
            return this;
        }

        /**
         * Sets whether the raw text is wanted.
         *
         * @param returnRawText whether to return the raw text
         * @return this builder
         */
        public Builder returnRawText(boolean returnRawText) {
            this.returnRawText = returnRawText;
            return this;
        }

        /**
         * Builds the options.
         *
         * @return the options
         */
        public OcrOptions build() {
            return new OcrOptions(this);
        }
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        return other instanceof OcrOptions that
                && preprocess == that.preprocess
                && returnRawText == that.returnRawText
                && requestedFields.equals(that.requestedFields);
    }

    @Override
    public int hashCode() {
        return Objects.hash(preprocess, requestedFields, returnRawText);
    }

    @Override
    public String toString() {
        return "OcrOptions[preprocess=" + preprocess
                + ", fields=" + requestedFields
                + ", rawText=" + returnRawText + "]";
    }
}
