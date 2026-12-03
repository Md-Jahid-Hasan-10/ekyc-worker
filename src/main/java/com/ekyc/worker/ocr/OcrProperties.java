package com.ekyc.worker.ocr;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The OCR module's properties.
 *
 * <p><strong>WHY THE ENGINE IS A PROPERTY AND NOT A CONSTANT.</strong> Because
 * MASTER.md's U6 is the open question "which OCR vendor", and U7 was answered as
 * "Tesseract, behind the interface, with the commercial vendor a config change
 * away". A constant would make that answer untrue: swapping the engine would
 * mean a code change, a rebuild, and a redeploy — and the vendor evaluation is
 * a Stage 11 item that may not happen for months.
 *
 * <p><strong>WHY THE DEFAULT IS THE MOCK AND NOT TESSERACT.</strong> Because the
 * default is what a developer gets when they run the worker with no OCR
 * configuration at all, and a developer on a laptop does not have the native
 * Tesseract library installed. A default of {@code tesseract} would make the
 * worker fail to start on every developer's machine, and the failure would be
 * a native-library error that says nothing about the cause.
 *
 * <p>But the default is the MOCK, and the mock is labelled — the mock's engine
 * name is {@code mock}, and every result it produces carries that name. So a
 * deployment that forgot to configure the engine is running a labelled mock,
 * not a silent one, and the label is what makes it visible.
 *
 * <p>And that is exactly why the {@code prod} profile REFUSES the mock: see
 * {@link OcrConfig}.
 */
@ConfigurationProperties(prefix = "ekyc.ocr")
public class OcrProperties {

    /**
     * The engine to use.
     *
     * <p>Either {@code mock} or {@code tesseract}. An unknown value is a startup
     * failure rather than a fallback, for the reason given in
     * {@link OcrConfig}: a misspelled property that silently fell back to the
     * mock would put a fake reading in front of a bank.
     */
    private String engine = MockOcrEngine.NAME;

    /**
     * Whether the document is preprocessed before the engine reads it.
     *
     * <p>The default is {@code true} because the Tesseract engine reads a
     * PHOTOGRAPH far better than a scan, and a photographed document is the
     * common case: MASTER.md's own words call deskew "the dominant OCR error
     * source for photographed documents".
     */
    private boolean preprocess = true;

    /**
     * The directory holding the Tesseract language data.
     *
     * <p>Empty means "use {@code TESSDATA_PREFIX} if it is set, and the
     * runtime image's path if it is not". The default is the path the worker's
     * Dockerfile creates, so a deployment that installs the image and sets
     * nothing gets a working engine.
     */
    private String dataPath = "";

    /**
     * The languages the Tesseract engine reads.
     *
     * <p>The default is {@code ben+eng}, because a Bangladeshi document mixes
     * the two scripts: the labels and the personal details are in Bangla, and
     * the document number, the MRZ and the printed field names are in Latin.
     * A Bengali-only model cannot read the Latin half.
     */
    private String language = TesseractOcrEngine.DEFAULT_LANGUAGE;

    /**
     * The engine to use.
     *
     * @return the engine name
     */
    public String getEngine() {
        return engine;
    }

    /**
     * Sets the engine to use.
     *
     * @param engine the engine name
     */
    public void setEngine(String engine) {
        this.engine = engine;
    }

    /**
     * Whether the document is preprocessed before the engine reads it.
     *
     * @return {@code true} when preprocessing is on
     */
    public boolean isPreprocess() {
        return preprocess;
    }

    /**
     * Sets whether the document is preprocessed before the engine reads it.
     *
     * @param preprocess whether to preprocess
     */
    public void setPreprocess(boolean preprocess) {
        this.preprocess = preprocess;
    }

    /**
     * The directory holding the Tesseract language data.
     *
     * @return the path, or an empty string to use the environment's
     */
    public String getDataPath() {
        return dataPath;
    }

    /**
     * Sets the directory holding the Tesseract language data.
     *
     * @param dataPath the path
     */
    public void setDataPath(String dataPath) {
        this.dataPath = dataPath;
    }

    /**
     * The languages the Tesseract engine reads.
     *
     * @return the language string
     */
    public String getLanguage() {
        return language;
    }

    /**
     * Sets the languages the Tesseract engine reads.
     *
     * @param language the language string
     */
    public void setLanguage(String language) {
        this.language = language;
    }
}
