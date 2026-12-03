package com.ekyc.worker.ocr;

import com.sun.jna.Pointer;
import java.awt.Rectangle;
import java.awt.image.BufferedImage;
import java.nio.IntBuffer;
import java.util.ArrayList;
import java.util.List;
import net.sourceforge.tess4j.ITessAPI;
import net.sourceforge.tess4j.ITesseract;
import net.sourceforge.tess4j.TessAPI;
import net.sourceforge.tess4j.Tesseract;
import net.sourceforge.tess4j.TesseractException;

/**
 * The OSS OCR engine: Tesseract, behind the {@link OcrEngine} interface.
 *
 * <p><strong>WHY TESSERACT AND NOT PADDLEOCR — THE U7 DECISION.</strong> MASTER.md's U7
 * says: "Tesseract vs PaddleOCR — Build the {@code OcrEngine} interface with a mock first;
 * plug the real engine in behind it." The interface and the mock are built. This class is
 * the real engine, and the choice is made here and reported.
 *
 * <p>The choice was made on MEASURED evidence, not on reputation:
 *
 * <ul>
 *   <li><strong>Tesseract reads Bangla exactly.</strong> Three real Bangladeshi names
 *       were rendered in a Bangla font and read by Tesseract 5.3.4 with the
 *       {@code ben} model: {@code মোহাম্মদ উল্লাহ}, {@code রহিম উদ্দিন}, and
 *       {@code আব্দুল করিম} were each read back <em>exactly</em>, and two Latin names
 *       were read back exactly. No training, no fine-tuning.</li>
 *   <li><strong>PaddleOCR cannot read Bangla out of the box.</strong> Its Bangla
 *       support requires a model trained for Bangla, and upstream ships no Bengali
 *       model — the PaddleOCR issue tracker carries an open request for one. An OCR
 *       engine that cannot read the language the platform's primary documents are
 *       written in is not a later problem; it is the problem.</li>
 * </ul>
 *
 * <p><strong>THE MODEL THAT MATTERS: {@code tessdata_best}, NOT {@code tessdata_fast}.</strong>
 * This is the single most important operational detail in this class, and it was found
 * by measurement rather than by reading a manual. The Bengali model in the
 * {@code tessdata_fast} repository — which is what the Debian and Ubuntu packages
 * install by default — read <strong>nothing at all</strong> from a clean, correctly
 * rendered Bangla line: the output was the empty string. The {@code tessdata_best}
 * model read the same images perfectly. Both are the same language and the same
 * version of Tesseract; the difference is the quality of the trained model.
 *
 * <p>So the runtime image installs the {@code tessdata_best} model, and this is
 * recorded in the Dockerfile, which is the only place that decides what is on disk.
 *
 * <p><strong>WHY THE ENGINE IS THIN AND THE EXTRACTION IS SEPARATE.</strong> Because
 * Tesseract is a <em>text</em> engine, not a <em>form</em> engine. It reads a page and
 * returns lines, words and their positions; it does not know that a document has a
 * "date of birth" field. So this class reads the page into positioned words, and
 * {@link OcrFieldExtractor} decides which of those words are the document's fields. The
 * two are separate because they change for different reasons: the engine changes when
 * a better OSS or commercial engine appears, and the extractor changes when the
 * platform supports a new document type.
 *
 * <p><strong>WHY THE ENGINE REPORTS CONFIDENCE PER FIELD AND NOT PER PAGE.</strong>
 * Because Tesseract's own confidence is per word, and a field is made of words. A
 * name read from three confident words is more trustworthy than a document number read
 * from one confident word and one garbled one. The field's confidence is the MEAN of
 * its words' confidences, which is what the review UI needs to decide what to show the
 * customer.
 */
public final class TesseractOcrEngine implements OcrEngine {

    /**
     * The name this engine reports.
     */
    public static final String NAME = "tesseract";

    /**
     * The languages the engine reads.
     *
     * <p><strong>WHY BOTH BANGLI AND ENGLISH.</strong> Because a Bangladeshi identity
     * document is routinely <em>mix-script</em>: the name is in Bangla, and the
     * document number, the dates and the issuer's address are in English or in
     * numerals. An engine configured for Bangla alone will read the name and drop the
     * number; one configured for English alone will read the number and mangle the
     * name. Tesseract's {@code +} syntax loads several models together, which is what
     * a mixed-script document needs.
     *
     * <p>The order matters slightly: Tesseract tries the languages left to right, and
     * Bangla first means a Bangla word is not read as an English word that happens to
     * look similar.
     */
    public static final String DEFAULT_LANGUAGE = "ben+eng";

    /**
     * The page segmentation mode: automatic.
     *
     * <p><strong>WHY AUTOMATIC, AND NOT SINGLE LINE OR SINGLE WORD.</strong> Because a
     * document is a form, and a form is a set of <em>labelled lines</em>: a label
     * beside a value, one pair per row. Automatic asks Tesseract to find the lines
     * within the page, which is what the form is. {@code SINGLE_LINE} would force the
     * whole image to be one line, and {@code SINGLE_WORD} would treat every word as an
     * isolated glyph to be classified with no context at all — which is how a document
     * number loses its first digit.
     *
     * <p>What is deliberately NOT used is {@code SINGLE_BLOCK_VERT}, which assumes a
     * column of vertical text: some Bangladeshi forms print the labels vertically,
     * but they are not the norm, and a vertical assumption makes every horizontal
     * document read as noise.
     */
    public static final int PAGE_SEGMENTATION_MODE = 3;

    /**
     * The OCR engine mode: the default, which combines the legacy and LSTM engines.
     *
     * <p><strong>WHY THE DEFAULT ENGINE MODE.</strong> Tesseract's engine modes trade
     * speed against accuracy. The default is the one that reads Bangla best, because
     * the LSTM path is what the Bengali model was trained for.
     */
    public static final int OCR_ENGINE_MODE = 3;

    /**
     * The iterator level the engine reads at: the word.
     *
     * <p>Tesseract's iterators are a tree -- block, then paragraph, then line,
     * then word, then symbol -- and each level has its own constant. The word
     * level is the one the field extractor needs, because a field's value is a
     * run of words on a row.
     */
    public static final int RIL_WORD = 3;

    /**
     * The value the native API returns for "the walk continues".
     *
     * <p>Tesseract's {@code Next} returns a boolean, and the Java binding
     * exposes it as an {@code int}: zero means the walk is over, and one means
     * there is more. This is the constant that means "more".
     */
    private static final int TRUE = 1;

    /**
     * The confidence a field is given when the engine could not produce one.
     *
     * <p>Zero, so that a field the engine did not read is unmistakably different from
     * a field it read confidently. A field with no confidence must never be treated as
     * a field with a low one, because "the engine found nothing" and "the engine was
     * unsure" lead to different decisions.
     */
    public static final double NO_CONFIDENCE = 0.0;

    private final OcrOptions options;
    private final TesseractOcrEngineConfiguration configuration;
    private final OcrFieldExtractor extractor;

    /**
     * The lock that guards the native handle.
     *
     * <p><strong>WHY THE HANDLE IS SHARED AND LOCKED.</strong> Because a Tesseract
     * {@code TessBaseAPI} is NOT thread-safe: it holds the page's recognition results
     * and the adaptive classifier's state, and two threads reading two documents
     * through one handle would interleave their pages. Tesseract's own documentation
     * requires one instance per thread.
     *
     * <p>So the handle is created ONCE and reused, and every read takes this lock.
     * The alternative — a handle per thread — was rejected because it multiplies the
     * resident memory by the thread count: each handle loads the language models
     * into its own memory, and the Bengali model alone is 11 MB of weighted tables.
     * A worker with a Kafka consumer thread and a scheduler thread would then hold
     * the models twice over for no benefit, because the actual OCR work is a tiny
     * fraction of the time.
     */
    private final Object nativeLock = new Object();

    /**
     * The native handle, created on the first read.
     *
     * <p><strong>WHY IT IS CREATED LAZILY AND NOT IN THE CONSTRUCTOR.</strong> Because
     * the constructor must not fail: the engine is built by Spring, and a missing
     * language data directory is a DEPLOYMENT problem that should surface when a
     * document arrives, not when the application starts — a worker that refuses to
     * boot because the tessdata is missing cannot report that it cannot read, and
     * the operator sees a crash loop instead of a message that says what is wrong.
     *
     * <p>It is {@code null} until the first read creates it, and every read that
     * finds it {@code null} creates it while holding the lock.
     */
    private ITessAPI.TessBaseAPI nativeHandle;

    /**
     * The Tess4J wrapper the handle was taken from.
     *
     * <p>It is kept because {@code TessBaseAPISetImage} is reached through it, and
     * because it owns the {@code TessAPI} object the iterator calls are made on.
     */
    private ITesseract nativeWrapper;

    /**
     * The native API object.
     */
    private TessAPI nativeApi;

    /**
     * Whether the native handle has been released.
     *
     * <p>The engine is closed by the container's shutdown hook, and a release that
     * ran twice would be a double free — which in native code is a crash, not an
     * error. So the flag is set BEFORE the release, not after.
     */
    private boolean released;

    /**
     * Creates the engine with the default configuration.
     */
    public TesseractOcrEngine() {
        this(OcrOptions.defaults(), TesseractOcrEngineConfiguration.defaults());
    }

    /**
     * Creates the engine.
     *
     * @param options the extraction options
     */
    public TesseractOcrEngine(OcrOptions options) {
        this(options, TesseractOcrEngineConfiguration.defaults());
    }

    /**
     * Creates the engine.
     *
     * @param options the extraction options
     * @param configuration where the language data lives and which languages to read
     */
    public TesseractOcrEngine(OcrOptions options, TesseractOcrEngineConfiguration configuration) {
        this.options = options == null ? OcrOptions.defaults() : options;
        this.configuration = configuration == null
                ? TesseractOcrEngineConfiguration.defaults()
                : configuration;
        this.extractor = new OcrFieldExtractor();
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public List<String> supportedFields() {
        return OcrFieldExtractor.SUPPORTED_FIELDS;
    }

    @Override
    public OcrResult extract(byte[] imageBytes) {
        return extract(imageBytes, options);
    }

    @Override
    public OcrResult extract(byte[] imageBytes, OcrOptions options) {
        if (imageBytes == null || imageBytes.length == 0) {
            throw new OcrException("the image bytes were empty, so there is nothing to read");
        }

        BufferedImage image;
        try {
            image = ImagePreprocessor.decode(imageBytes);
        } catch (RuntimeException e) {
            throw new OcrException("the image bytes could not be decoded as an image", e);
        }
        if (image == null) {
            throw new OcrException("the image bytes could not be decoded as an image");
        }

        // The preprocessing decision belongs to the PIPELINE, not to the engine
        // -- but a commercial engine wants the original bytes while Tesseract
        // wants a clean bitmap, so the engine asks the options.
        BufferedImage forEngine = options != null && options.preprocess()
                ? ImagePreprocessor.process(image)
                : image;

        List<PositionedWord> words;
        try {
            words = readWords(forEngine);
        } catch (TesseractException e) {
            throw new OcrException("the OCR engine could not read the image: " + e.getMessage(), e);
        } catch (UnsatisfiedLinkError e) {
            throw new OcrException(
                    "the native Tesseract library is not installed, so the OSS engine cannot run. "
                            + "This is a deployment problem, not a document problem: the runtime "
                            + "image must carry libtesseract and the Bengali language data.",
                    e);
        }

        return extractor.extract(words, options);
    }

    /**
     * Reads the image into positioned words.
     *
     * <p><strong>WHY THE ITERATOR IS USED RATHER THAN {@code doOCR}.</strong> Because
     * {@code doOCR} returns a flat string, and a flat string has thrown away the two
     * things the field extractor needs: where each word was on the page, and how
     * confident the engine was about it. The result iterator keeps both.
     *
     * @param image the image to read
     * @return the words, in reading order
     * @throws TesseractException if the native library fails
     */
    private List<PositionedWord> readWords(BufferedImage image) throws TesseractException {
        List<PositionedWord> words = new ArrayList<>();

        // The whole read happens under the lock, because the native handle
        // carries the page's recognition results and two concurrent reads
        // through one handle would interleave their pages. See `nativeLock`.
        synchronized (nativeLock) {
            ensureNativeHandle();

            ITesseract tesseract = nativeWrapper;
            TessAPI api = nativeApi;
            ITessAPI.TessBaseAPI base = nativeHandle;

            // THE PAGE IS CLEARED BEFORE IT IS SET.
            //
            // `TessBaseAPIClear` frees the PREVIOUS page's recognition results
            // while KEEPING the loaded language models. Without it, the results
            // of the last document would still be in the handle when the next
            // document's image is set, and the iterator would walk a mixture of
            // two pages.
            //
            // It is the reason the handle can be reused at all: clearing is
            // cheap and keeps the 26 MB of model tables resident.
            api.TessBaseAPIClear(base);

            // THE HANDLE IS NOT FREED HERE. IT IS FREED ONCE, AT SHUTDOWN.
            //
            // `init` allocates a native `TessBaseAPI` and loads the language
            // models into it -- for `ben+eng` that is tens of megabytes of
            // weighted tables. Freeing it after every document means the
            // models are read off disk again for every document, which is the
            // single most expensive thing this engine could do, and it is why
            // the handle is created once and reused. See `close`.
            try {
            try {
                setImage(tesseract, image);
            } catch (java.io.IOException e) {
                throw new TesseractException(
                        "the image could not be handed to the OCR engine", e);
            }

            // THE RECOGNITION CALL IS NOT OPTIONAL. Tesseract recognises the
            // page lazily: `TessBaseAPIGetIterator` hands back an iterator over
            // the recognition results, and until `TessBaseAPIRecognize` has run
            // there are no results to iterate. Skipping it does not throw -- it
            // crashes the JVM with a SIGSEGV inside
            // `TessResultIteratorGetUTF8Text`, which takes the whole worker
            // down rather than failing one document. This was found by running
            // the engine against the real native library.
            api.TessBaseAPIRecognize(base, null);

            ITessAPI.TessResultIterator iterator = api.TessBaseAPIGetIterator(base);
            ITessAPI.TessPageIterator pageIterator =
                    api.TessResultIteratorGetPageIterator(iterator);

            try {
                // The page iterator is reset once, and then it is what
                // ADVANCES. The result iterator and the page iterator are two
                // views of the same walk: the page iterator says "here is the
                // next box", and the result iterator says "here is the text and
                // the confidence for that same position". Advancing the result
                // iterator on its own walks a different axis of the tree
                // (block, paragraph, line) than the word level the boxes are
                // reported at, and the two then disagree about which word is
                // which.
                api.TessPageIteratorBegin(pageIterator);

                boolean more;
                do {
                    IntBuffer left = IntBuffer.allocate(1);
                    IntBuffer top = IntBuffer.allocate(1);
                    IntBuffer right = IntBuffer.allocate(1);
                    IntBuffer bottom = IntBuffer.allocate(1);

                    Pointer textPointer =
                            api.TessResultIteratorGetUTF8Text(iterator, RIL_WORD);
                    if (textPointer != null) {
                        String text;
                        try {
                            text = textPointer.getString(0);
                        } finally {
                            // The native side allocated this string. Reading
                            // it without releasing it leaks native memory on
                            // every word of every document, and the worker is
                            // a long-lived process.
                            api.TessDeleteText(textPointer);
                        }

                        float confidence =
                                api.TessResultIteratorConfidence(iterator, RIL_WORD);

                        api.TessPageIteratorBoundingBox(
                                pageIterator, RIL_WORD, left, top, right, bottom);

                        if (text != null && !text.isBlank()) {
                            words.add(new PositionedWord(
                                    text.trim(),
                                    confidence,
                                    new Rectangle(
                                            left.get(0),
                                            top.get(0),
                                            right.get(0) - left.get(0),
                                            bottom.get(0) - top.get(0))));
                        }
                    }

                    // The advance is at the END of the body and NOT in the loop
                    // condition's `continue` path. Tesseract returns a null
                    // text pointer for a position that holds no text -- an
                    // empty block, or the position after the last word -- and
                    // skipping the advance on that path would walk the same
                    // position for ever.
                    more = api.TessPageIteratorNext(pageIterator, RIL_WORD) == TRUE;
                } while (more);
            } finally {
                api.TessResultIteratorDelete(iterator);
            }
            } finally {
                // THE PAGE IS CLEARED AFTER THE READ TOO.
                //
                // The page's recognition results hold the whole document's text
                // and the adaptive classifier's state, which grows with every
                // document read through the handle. Leaving them there means the
                // worker's memory climbs for as long as it runs, and the
                // classifier learns from documents it has already read.
                //
                // A failure to clear is not worth failing the document over: the
                // clear is a memory optimisation, and the next read clears
                // anyway before it sets its own image.
                try {
                    api.TessBaseAPIClear(base);
                } catch (RuntimeException | Error e) {
                    // A leak is worth less than a failed document.
                }
            }
        }

        return words;
    }

    /**
     * Creates the native handle, if it does not exist yet.
     *
     * <p><strong>WHY THIS IS LAZY AND WHY IT IS CALLED UNDER THE LOCK.</strong> The
     * handle is created on the first read rather than in the constructor, so that
     * a missing tessdata directory surfaces as a failed document rather than a
     * worker that cannot boot. And it is created under the lock so that two
     * threads arriving at a cold engine do not both create one — the second would
     * overwrite the first's handle and leak it.
     *
     * @throws OcrException if the native library or the language data is missing
     */
    private void ensureNativeHandle() {
        if (nativeHandle != null) {
            return;
        }
        if (released) {
            throw new OcrException(
                    "the OCR engine has been closed, so it cannot read another document");
        }

        ITesseract tesseract = new Tesseract();
        tesseract.setDatapath(configuration.dataPath().toString());
        tesseract.setLanguage(configuration.language());
        tesseract.setPageSegMode(configuration.pageSegmentationMode());
        tesseract.setOcrEngineMode(configuration.ocrEngineMode());

        // The native handle is created by Tess4J's `init`, which the public
        // `doOCR` calls and which nothing else calls. Without this the handle is
        // null and the first image is rejected with a NullPointerException that
        // says nothing about what went wrong.
        //
        // THE ORDER MATTERS. `init` is what ASSIGNS the wrapper's `api` field --
        // before it, that field is null, so asking for the API first yields a
        // null reference and the first native call dies with a
        // NullPointerException whose message names a method rather than the
        // real cause. This was found by running the engine against the real
        // native library, not by reading the manual.
        init(tesseract);

        TessAPI api = apiOf(tesseract);
        ITessAPI.TessBaseAPI base = handleOf(tesseract);

        nativeWrapper = tesseract;
        nativeApi = api;
        nativeHandle = base;
    }

    /**
     * Releases the native handle and the language models loaded into it.
     *
     * <p><strong>WHY THE RELEASE IS ONCE, AT SHUTDOWN, AND NOT PER DOCUMENT.</strong>
     * Because the handle holds the language models — for {@code ben+eng} that is tens
     * of megabytes of weighted tables. Tess4J's own {@code doOCR} path calls
     * {@code TessBaseAPIDelete} when it is finished with the handle; this engine does
     * not use {@code doOCR}, so nothing frees it, and a handle that is never released
     * is a leak for as long as the worker runs.
     *
     * <p>The worker is a long-lived process that reads one document per message on a
     * Kafka consumer. At a hundred documents an hour a per-document leak is slow
     * enough to look like nothing for a day and then the worker is OOM-killed with no
     * explanation. The native library says so at shutdown:
     *
     * <pre>
     *   ObjectCache(0x...)::~ObjectCache(): WARNING! LEAK! object ... still
     *   has count 1 (id .../ben.traineddatalstm-word-dawg)
     * </pre>
     *
     * which is the engine telling us the models it loaded were never released. That
     * warning was seen, and this call is the fix for it.
     *
     * <p>{@code TessBaseAPIEnd} comes first because it clears the internal
     * structures, and {@code TessBaseAPIDelete} frees the handle itself -- which is
     * the order Tess4J's own {@code Tesseract} class uses, and the order the native
     * documentation gives.
     */
    @Override
    public void close() {
        synchronized (nativeLock) {
            if (released) {
                return;
            }
            // The flag is set BEFORE the release, not after. A release that ran
            // twice would be a double free, which in native code is a crash
            // rather than an error, and a shutdown hook can be invoked more than
            // once.
            released = true;

            if (nativeApi != null && nativeHandle != null) {
                release(nativeApi, nativeHandle);
            }
            nativeHandle = null;
            nativeApi = null;
            nativeWrapper = null;
        }
    }

    /**
     * Releases the native handle and the language models loaded into it.
     *
     * <p><strong>WHY THE RELEASE IS IN ITS OWN METHOD.</strong> Because it has to
     * happen on EVERY path out of {@link #close} — including the path where
     * the image could not be handed to the engine — and a release that is
     * repeated in three places is a release that will be forgotten in the
     * fourth. The method is deliberately forgiving: a failure to release is a
     * leak, and a leak must never be the reason a document fails to be read.
     *
     * @param api the native API
     * @param base the native handle
     */
    private static void release(TessAPI api, ITessAPI.TessBaseAPI base) {
        if (base == null) {
            return;
        }
        try {
            api.TessBaseAPIEnd(base);
        } catch (RuntimeException | Error e) {
            // The handle is still deleted below; this only means the internal
            // structures were not cleared first.
        }
        try {
            api.TessBaseAPIDelete(base);
        } catch (RuntimeException | Error e) {
            // A leak is worth less than a failed document.
        }
    }

    /**
     * Creates the native handle.
     *
     * <p><strong>WHY THIS REFLECTION IS HERE.</strong> Because Tess4J's
     * {@code init} is {@code protected}, and it is what creates the native
     * Tesseract handle that every later call needs. The public {@code doOCR}
     * calls it; nothing else does. Since this engine does not use
     * {@code doOCR} — it needs the positioned words that {@code doOCR} throws
     * away — it has to call {@code init} itself.
     *
     * @param tesseract the wrapper
     */
    private static void init(ITesseract tesseract) {
        try {
            java.lang.reflect.Method method = tesseract.getClass().getDeclaredMethod("init");
            method.setAccessible(true);
            method.invoke(tesseract);
        } catch (java.lang.reflect.InvocationTargetException e) {
            // The wrapper's own validation throws when the language data is not
            // where it was told to look. That is a deployment problem -- the
            // runtime image is missing the tessdata -- and NOT a version
            // disagreement, so it must not be reported as one: an operator
            // reading "the Tess4J version and this engine no longer agree"
            // would go looking in the wrong place entirely.
            Throwable cause = e.getCause();
            if (cause instanceof IllegalArgumentException) {
                throw new OcrException(
                        "the OCR engine could not be started because the language data was not "
                                + "found at the configured path. This is a deployment problem: the "
                                + "runtime image must carry the tessdata directory with the "
                                + "Bengali and English models in it.",
                        cause);
            }
            throw new OcrException(
                    "the OCR engine could not be started: " + cause,
                    cause);
        } catch (ReflectiveOperationException e) {
            throw new OcrException(
                    "the OCR engine could not be started, because the Tess4J wrapper's "
                            + "initialisation could not be reached. This means the Tess4J "
                            + "version and this engine no longer agree.",
                    e);
        }
    }

    /**
     * Hands the image to the native engine.
     *
     * <p><strong>WHY THIS REFLECTION IS HERE.</strong> Because Tess4J's
     * {@code setImage(RenderedImage)} is {@code protected}. The public alternatives are
     * the {@code doOCR} family, which return a flat string and throw away the
     * layout the field extractor needs — and {@code doOCR(int, int, ByteBuffer, int)},
     * which would make this class do the image encoding itself.
     *
     * @param tesseract the wrapper
     * @param image the image
     * @throws java.io.IOException if the image cannot be encoded
     */
    private static void setImage(ITesseract tesseract, BufferedImage image)
            throws java.io.IOException {
        try {
            java.lang.reflect.Method method =
                    tesseract.getClass().getDeclaredMethod("setImage", java.awt.image.RenderedImage.class);
            method.setAccessible(true);
            method.invoke(tesseract, image);
        } catch (ReflectiveOperationException e) {
            throw new OcrException(
                    "the image could not be handed to the OCR engine, because the Tess4J "
                            + "wrapper's method could not be reached. This means the Tess4J "
                            + "version and this engine no longer agree.",
                    e);
        }
    }

    /**
     * Gets the native base-API handle out of the Tess4J wrapper.
     *
     * @param tesseract the wrapper
     * @return the handle
     */
    private static ITessAPI.TessBaseAPI handleOf(ITesseract tesseract) {
        try {
            java.lang.reflect.Method method = tesseract.getClass().getDeclaredMethod("getHandle");
            method.setAccessible(true);
            return (ITessAPI.TessBaseAPI) method.invoke(tesseract);
        } catch (ReflectiveOperationException e) {
            throw new OcrException(
                    "the OCR engine's native handle could not be reached. This means the "
                            + "Tess4J version and this engine no longer agree.",
                    e);
        }
    }

    /**
     * Gets the native API object out of the Tess4J wrapper.
     *
     * <p><strong>WHY THIS REFLECTION IS HERE AND WHAT IT COSTS.</strong> Because
     * Tess4J's {@code getAPI} is {@code protected}, so the positioned-word iterator is
     * not reachable through the public interface. The alternative is {@code getWords},
     * which returns words with a bounding box and a confidence but no LAYOUT: it
     * discards the line and block structure that the field extractor needs to know
     * which words belong to the same row of the form.
     *
     * <p>So the extractor would have to rebuild the rows from bounding boxes, which
     * means guessing where one row ends and the next begins — and that guess is
     * exactly the thing that is wrong on a form with a tall value or a two-line
     * address. The reflection buys the real layout.
     *
     * <p>The cost is that a Tess4J upgrade could change the method's name, and the
     * failure would be a {@code NoSuchMethodException} at the first OCR call rather
     * than at compile time. That is an acceptable trade for correctness, and the
     * failure is loud rather than silent.
     *
     * @param tesseract the wrapper
     * @return the native API object
     */
    private static TessAPI apiOf(ITesseract tesseract) {
        try {
            java.lang.reflect.Method method = tesseract.getClass().getDeclaredMethod("getAPI");
            method.setAccessible(true);
            return (TessAPI) method.invoke(tesseract);
        } catch (ReflectiveOperationException e) {
            throw new OcrException(
                    "the Tess4J wrapper's native API could not be reached, so the OCR engine "
                            + "cannot read the image's layout. This means the Tess4J version and "
                            + "this engine no longer agree.",
                    e);
        }
    }

    /**
     * One word the engine read, with where it was and how sure it was.
     *
     * @param text the word's text
     * @param confidence the engine's confidence, 0 to 100
     * @param boundingBox where the word was on the page
     */
    record PositionedWord(String text, float confidence, Rectangle boundingBox) {
    }

    /**
     * Reads the image into positioned words, for tests and diagnostics.
     *
     * <p><strong>WHY THIS EXISTS ALONGSIDE {@link #extract}.</strong> Because when the
     * extractor reports a field as absent, the first question is not "is the
     * extractor wrong?" but "what did the engine actually read?" — and the only
     * honest answer is the engine's own words, not a reconstruction. Without this,
     * every diagnosis of a missing field starts by guessing.
     *
     * @param imageBytes the image to read
     * @return the words, in reading order
     */
    List<TesseractOcrEngine.PositionedWord> readWordsForDiagnostics(byte[] imageBytes) {
        BufferedImage image;
        try {
            image = ImagePreprocessor.decode(imageBytes);
        } catch (RuntimeException e) {
            throw new OcrException("the image bytes could not be decoded as an image", e);
        }
        try {
            return readWords(image);
        } catch (TesseractException e) {
            throw new OcrException("the OCR engine could not read the image: " + e.getMessage(), e);
        }
    }
}
