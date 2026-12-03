package com.ekyc.worker.ocr;

import java.nio.file.Path;
import java.util.Objects;

/**
 * Where the Tesseract engine finds its language data, and how it reads.
 *
 * <p><strong>WHY THE DATA PATH IS CONFIGURATION AND NOT A CONSTANT.</strong> Because
 * the language data is a deployment artefact, not a code artefact. It lives in the
 * runtime image at a path the image chooses, and a developer running the engine
 * locally has it somewhere else. Hard-coding either path makes the engine work in
 * exactly one place.
 *
 * <p><strong>WHY THE DEFAULT IS AN ENVIRONMENT VARIABLE RATHER THAN A HARD-CODED
 * PATH.</strong> Because Tesseract's own convention is an environment variable, and
 * following it means the same image works whether the engine is driven by this
 * application or by the {@code tesseract} command line in the same container. Two
 * engines reading the same directory cannot disagree about which model they used.
 */
public final class TesseractOcrEngineConfiguration {

    /**
     * The environment variable that names the Tesseract data directory.
     */
    public static final String DATA_PATH_VARIABLE = "TESSDATA_PREFIX";

    /**
     * The default data path.
     *
     * <p>The path inside the runtime image, which is where the worker's
     * Dockerfile installs the language models — see the Dockerfile's
     * {@code TESSDATA_PREFIX}.
     *
     * <p>This is the FALLBACK, not the primary answer. The runtime image sets
     * {@code TESSDATA_PREFIX}, and that variable wins, so this constant only
     * applies where the variable is absent — a developer's machine, or a test.
     * It is nonetheless kept pointing at a path the image actually populates,
     * so that a deployment which loses the environment variable gets a working
     * engine rather than a "tessdata not found" failure.
     */
    public static final Path DEFAULT_DATA_PATH = Path.of("/usr/local/share/tessdata");

    private final Path dataPath;
    private final String language;
    private final int pageSegmentationMode;
    private final int ocrEngineMode;

    private TesseractOcrEngineConfiguration(
            Path dataPath, String language, int pageSegmentationMode, int ocrEngineMode) {
        this.dataPath = dataPath;
        this.language = language;
        this.pageSegmentationMode = pageSegmentationMode;
        this.ocrEngineMode = ocrEngineMode;
    }

    /**
     * The default configuration.
     *
     * <p>The data path comes from {@code TESSDATA_PREFIX} when it is set, and from
     * {@link #DEFAULT_DATA_PATH} when it is not. The fallback is not a guess — it is
     * the layout of the image the Dockerfile builds — but the environment variable
     * wins, because that is what a developer or a different image would set.
     *
     * @return the defaults
     */
    public static TesseractOcrEngineConfiguration defaults() {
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
     * The directory holding the language data.
     *
     * @return the path
     */
    public Path dataPath() {
        return dataPath;
    }

    /**
     * The languages to read, in the {@code +}-separated form Tesseract expects.
     *
     * @return the language string
     */
    public String language() {
        return language;
    }

    /**
     * The page segmentation mode.
     *
     * @return the mode
     */
    public int pageSegmentationMode() {
        return pageSegmentationMode;
    }

    /**
     * The OCR engine mode.
     *
     * @return the mode
     */
    public int ocrEngineMode() {
        return ocrEngineMode;
    }

    /**
     * Builds {@link TesseractOcrEngineConfiguration}.
     */
    public static final class Builder {

        private Path dataPath;
        private String language = TesseractOcrEngine.DEFAULT_LANGUAGE;
        private int pageSegmentationMode = TesseractOcrEngine.PAGE_SEGMENTATION_MODE;
        private int ocrEngineMode = TesseractOcrEngine.OCR_ENGINE_MODE;

        private Builder() {
        }

        /**
         * Sets the language data directory.
         *
         * @param dataPath the directory
         * @return this builder
         */
        public Builder dataPath(Path dataPath) {
            this.dataPath = dataPath;
            return this;
        }

        /**
         * Sets the languages to read.
         *
         * @param language the language string, e.g. {@code "ben+eng"}
         * @return this builder
         */
        public Builder language(String language) {
            this.language = language;
            return this;
        }

        /**
         * Sets the page segmentation mode.
         *
         * @param mode the mode
         * @return this builder
         */
        public Builder pageSegmentationMode(int mode) {
            this.pageSegmentationMode = mode;
            return this;
        }

        /**
         * Sets the OCR engine mode.
         *
         * @param mode the mode
         * @return this builder
         */
        public Builder ocrEngineMode(int mode) {
            this.ocrEngineMode = mode;
            return this;
        }

        /**
         * Builds the configuration.
         *
         * @return the configuration
         */
        public TesseractOcrEngineConfiguration build() {
            Path resolved = dataPath;
            if (resolved == null) {
                String fromEnvironment = System.getenv(DATA_PATH_VARIABLE);
                resolved = fromEnvironment == null || fromEnvironment.isBlank()
                        ? DEFAULT_DATA_PATH
                        : Path.of(fromEnvironment);
            }
            return new TesseractOcrEngineConfiguration(
                    resolved,
                    Objects.requireNonNull(language, "the language must not be null"),
                    pageSegmentationMode,
                    ocrEngineMode);
        }
    }
}
