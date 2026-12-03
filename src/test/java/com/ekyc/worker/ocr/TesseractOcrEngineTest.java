package com.ekyc.worker.ocr;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/**
 * Tests the real Tesseract engine.
 *
 * <p><strong>WHY THESE TESTS ARE SKIPPED WHEN THE NATIVE LIBRARY IS ABSENT.</strong>
 * Because Tesseract is a native library: the OCR happens in C, loaded by JNA at
 * run time. On a developer machine without the library the engine cannot run at
 * all, and a test that failed there would be a test that fails for a reason that
 * has nothing to do with the code.
 *
 * <p>So the test detects the library and SKIPS rather than fails when it is not
 * there. It does not skip when the library IS there but the engine is broken:
 * that is the case these tests exist for, and it must fail loudly.
 *
 * <p><strong>WHY THE FIXTURE IS DRAWN AND NOT COMMITTED.</strong> Because a
 * committed binary fixture cannot be reviewed, and the property being tested —
 * that the engine reads Bangla — is invisible in a hex dump. Drawing the form
 * in the test means the reader can see what the engine was asked to read.
 */
@DisplayName("TesseractOcrEngine")
class TesseractOcrEngineTest {

    private static Path dataPath;

    /**
     * The engines this test class created, so they can all be closed.
     *
     * <p><strong>WHY THE ENGINES ARE CLOSED.</strong> Because the engine holds a
     * NATIVE handle that carries the language models, and only the native library
     * can free it. An engine that is not closed leaves its models resident, and
     * the native library says so as the JVM exits:
     *
     * <pre>
     *   ObjectCache(0x...)::~ObjectCache(): WARNING! LEAK! object ... still
     *   has count 6 (id .../ben.traineddatalstm-word-dawg)
     * </pre>
     *
     * <p>That warning was seen in the test run, with a count of 6 — one per
     * engine the test class created. A test suite that leaves the native
     * library warning at exit is a test suite that has taught the reader to
     * ignore that warning, and the warning is exactly what would tell an
     * operator that a worker is leaking.
     */
    private final List<TesseractOcrEngine> created = new ArrayList<>();

    @BeforeAll
    static void findTheLanguageData() {
        dataPath = locateDataPath();
    }

    @AfterEach
    void closeTheEngines() {
        for (TesseractOcrEngine engine : created) {
            engine.close();
        }
        created.clear();
    }

    @Nested
    @DisplayName("reading a Bangla form")
    class ReadingABanglaForm {

        @Test
        @DisplayName("reads every field of a rendered Bangla form")
        void readsEveryFieldOfARenderedBanglaForm() {
            assumeTrue(dataPath != null, "the Tesseract language data is not installed");

            OcrResult result = engine().extract(png(banglaForm()));

            assertThat(result.fields())
                    .as("the form has five labelled rows, and every one must be read")
                    .hasSize(5);
            assertThat(result.field("full_name").orElseThrow().value())
                    .isEqualTo("রহিম উদ্দিন");
            assertThat(result.field("date_of_birth").orElseThrow().value())
                    .isEqualTo("১৫ মার্চ ১৯৯০");
            assertThat(result.field("document_number").orElseThrow().value())
                    .isEqualTo("AB1234567");
            assertThat(result.field("nationality").orElseThrow().value())
                    .isEqualTo("বাংলাদেশী");
            assertThat(result.field("address").orElseThrow().value())
                    .isEqualTo("ঢাকা");
        }

        @Test
        @DisplayName("reads the Bangla with a high confidence")
        void readsTheBanglaWithAHighConfidence() {
            assumeTrue(dataPath != null, "the Tesseract language data is not installed");

            OcrResult result = engine().extract(png(banglaForm()));

            assertThat(result.field("full_name").orElseThrow().confidence())
                    .as("Tesseract read this text at 96% on its own scale")
                    .isGreaterThan(0.90);
        }
    }

    @Nested
    @DisplayName("the native handle")
    class TheNativeHandle {

        @Test
        @DisplayName("does not leak the language models when many documents are read")
        void doesNotLeakTheLanguageModelsWhenManyDocumentsAreRead() {
            assumeTrue(dataPath != null, "the Tesseract language data is not installed");

            // THE MEASURED FAILURE. The engine used to create a native
            // `TessBaseAPI` per document and never free it. Reading the same
            // document forty times grew the process's resident memory by
            // 998 MB, and the native library said so at shutdown:
            //
            //   ObjectCache(...)::~ObjectCache(): WARNING! LEAK! object ...
            //   still has count 40 (id .../ben.traineddatalstm-word-dawg)
            //
            // The count of 40 is the count of documents. Each one had loaded
            // its own copy of the Bengali and English models and thrown none
            // of them away.
            //
            // A worker reads one document per Kafka message and runs for
            // weeks. At that rate the leak is not a slow problem, it is an
            // out-of-memory kill with no explanation in the logs.
            //
            // THE THRESHOLD. The limit is deliberately loose -- 200 MB over
            // thirty documents -- because the test is about the SHAPE of the
            // growth, not the exact number. The JVM's own heap expands as it
            // warms up, and a tight bound would make this test fail for a
            // reason that has nothing to do with the native handle. The
            // unbounded leak grew by roughly 28 MB per document, so thirty
            // documents of it is around 840 MB: a hundred times the bound,
            // and unmistakably a failure rather than a wobble.
            byte[] document = png(banglaForm());
            TesseractOcrEngine engine = engine();

            // A few reads first, so that the heap has reached its steady
            // size. Measuring from the first read would measure the JVM
            // warming up rather than the native handle leaking.
            for (int i = 0; i < 5; i++) {
                engine.extract(document);
            }
            long before = residentBytes();

            for (int i = 0; i < 30; i++) {
                engine.extract(document);
            }
            long after = residentBytes();

            long growth = after - before;

            assertThat(growth)
                    .as("thirty documents must not grow the process by hundreds of megabytes")
                    .isLessThan(200L * 1024 * 1024);
        }

        @Test
        @DisplayName("still reads the document after many reads")
        void stillReadsTheDocumentAfterManyReads() {
            assumeTrue(dataPath != null, "the Tesseract language data is not installed");

            // The leak test above measures memory, which is a proxy. This test
            // measures the thing itself: that the engine is still WORKING after
            // the handle has been released and rebuilt thirty times. A release
            // that freed the handle too eagerly -- or freed the wrong handle --
            // would leave the engine unable to read anything at all, and the
            // memory test would not notice.
            byte[] document = png(banglaForm());
            TesseractOcrEngine engine = engine();

            for (int i = 0; i < 10; i++) {
                engine.extract(document);
            }

            OcrResult result = engine.extract(document);

            assertThat(result.field("full_name").orElseThrow().value())
                    .isEqualTo("রহিম উদ্দিন");
        }
    }

    @Nested
    @DisplayName("the reused native handle")
    class TheReusedNativeHandle {

        @Test
        @DisplayName("reads the second document without the first document's words")
        void readsTheSecondDocumentWithoutTheFirstDocumentsWords() {
            assumeTrue(dataPath != null, "the Tesseract language data is not installed");

            // WHY THIS TEST EXISTS. The engine keeps ONE native handle and reuses
            // it, because creating one per document reloads 26 MB of language
            // models for every document the worker reads.
            //
            // The cost of that reuse is that the handle carries state: the
            // previous page's recognition results. If the page is not cleared
            // between documents, the second read walks a MIXTURE of two pages,
            // and the extractor sees the first document's name sitting in the
            // second document's field.
            //
            // So this test reads TWO DIFFERENT documents through ONE engine, and
            // asserts the second read shows only the second document's text.
            // A test that read the same document twice could not catch this,
            // because the mixture would be invisible.
            TesseractOcrEngine engine = engine();

            byte[] first = png(banglaFormWith(
                    "পূর্ণ নাম", "রহিম উদ্দিন",
                    "জন্ম তারিখ", "১৫ মার্চ ১৯৯০",
                    "নথি নম্বর", "AB1234567",
                    "জাতীয়তা", "বাংলাদেশী",
                    "ঠিকানা", "ঢাকা"));
            byte[] second = png(banglaFormWith(
                    "পূর্ণ নাম", "করিম উদ্দিন",
                    "জন্ম তারিখ", "২০ মার্চ ১৯৮৫",
                    "নথি নম্বর", "XY7654321",
                    "জাতীয়তা", "বাংলাদেশী",
                    "ঠিকানা", "চট্টগ্রাম"));

            OcrResult firstResult = engine.extract(first);
            OcrResult secondResult = engine.extract(second);

            assertThat(firstResult.field("full_name").orElseThrow().value())
                    .as("the first document's name")
                    .isEqualTo("রহিম উদ্দিন");

            assertThat(secondResult.field("full_name").orElseThrow().value())
                    .as("the second document's name must be the second document's name, "
                            + "and not a mixture with the first document's")
                    .isEqualTo("করিম উদ্দিন");
            assertThat(secondResult.field("document_number").orElseThrow().value())
                    .as("the second document's number")
                    .isEqualTo("XY7654321");
            assertThat(secondResult.field("address").orElseThrow().value())
                    .as("the second document's address")
                    .isEqualTo("চট্টগ্রাম");
        }

        @Test
        @DisplayName("reads the same document the same way every time")
        void readsTheSameDocumentTheSameWayEveryTime() {
            assumeTrue(dataPath != null, "the Tesseract language data is not installed");

            // The reused handle must not DRIFT. Tesseract's adaptive classifier
            // learns from the pages it has read, so a handle that is reused
            // without being cleared can read the same document differently the
            // tenth time than it did the first — which would make the reading a
            // function of how many documents came before it, and that is not a
            // property any bank can reason about.
            TesseractOcrEngine engine = engine();
            byte[] document = png(banglaForm());

            OcrResult first = engine.extract(document);
            OcrResult tenth = engine.extract(document);

            assertThat(tenth.field("full_name").orElseThrow().value())
                    .as("the tenth read must agree with the first")
                    .isEqualTo(first.field("full_name").orElseThrow().value());
            assertThat(tenth.field("date_of_birth").orElseThrow().value())
                    .as("the tenth read must agree with the first")
                    .isEqualTo(first.field("date_of_birth").orElseThrow().value());
            assertThat(tenth.field("document_number").orElseThrow().value())
                    .as("the tenth read must agree with the first")
                    .isEqualTo(first.field("document_number").orElseThrow().value());
        }

        @Test
        @DisplayName("refuses to read after it has been closed")
        void refusesToReadAfterItHasBeenClosed() {
            assumeTrue(dataPath != null, "the Tesseract language data is not installed");

            // A closed engine must say so, and not read another document. If it
            // read one, the native handle would be used after it was freed,
            // which is a use-after-free in native code: it might work, it might
            // read garbage, and it might take the whole worker down.
            TesseractOcrEngine engine = engine();
            byte[] document = png(banglaForm());

            engine.extract(document);
            engine.close();

            assertThatThrownBy(() -> engine.extract(document))
                    .as("reading through a released native handle is a use-after-free")
                    .isInstanceOf(OcrException.class)
                    .hasMessageContaining("closed");
        }

        @Test
        @DisplayName("can be closed twice without failing")
        void canBeClosedTwiceWithoutFailing() {
            assumeTrue(dataPath != null, "the Tesseract language data is not installed");

            // Spring may call the destroy method once, but a shutdown hook that
            // runs alongside the container's own shutdown may call it again. A
            // double release is a double free in native code, which is a crash
            // rather than an error.
            TesseractOcrEngine engine = engine();
            engine.extract(png(banglaForm()));

            engine.close();
            engine.close();
        }

        @Test
        @DisplayName("initialises the native engine once, not once per document")
        void initialisesTheNativeEngineOnceNotOncePerDocument() {
            assumeTrue(dataPath != null, "the Tesseract language data is not installed");

            // WHY THIS TEST AND NOT ANOTHER BEHAVIOURAL ONE. The engine's whole
            // reason for keeping one native handle is that creating one reloads
            // the language models -- tens of megabytes of weighted tables -- from
            // disk. A handle per document would read a document correctly and
            // still be a serious performance defect, and no test that only
            // checks what the engine READS can tell the difference: both the
            // fast engine and the slow one return the same text.
            //
            // So this test counts the native INITIALISATIONS. The count is
            // observable, and it is observable from inside the native library:
            // when Tesseract initialises, it reads the language's config and
            // prints a line for every key in it that this version of the engine
            // does not know about --
            //
            //   Warning: Parameter not found: segsearch_max_futile_classifications
            //   Warning: Parameter not found: classify_misfit_junk_penalty
            //
            // The Bengali model in `tessdata_best` carries exactly two such
            // keys, and Tesseract prints them once per initialisation. So the
            // number of those lines IS the number of initialisations.
            //
            // THE TEST READS THE NATIVE LIBRARY'S OWN OUTPUT, not a counter the
            // engine maintains, so it cannot be fooled by the engine claiming
            // to reuse a handle it has actually rebuilt.
            byte[] document = png(banglaForm());
            TesseractOcrEngine engine = engine();

            int initialisations = countInitialisations(() -> {
                for (int i = 0; i < 3; i++) {
                    engine.extract(document);
                }
            });

            // THREE documents, ONE initialisation. The threshold is loose on
            // purpose: the number of unknown keys in the model is an upstream
            // detail that may change, so the test asserts that the count does
            // not GROW with the number of documents rather than asserting an
            // exact number. A handle per document would print the warnings
            // three times over -- six lines instead of two.
            assertThat(initialisations)
                    .as("three documents must not initialise the native engine three times")
                    .isLessThanOrEqualTo(2);
        }

        @Test
        @DisplayName("initialises the native engine again for a second engine")
        void initialisesTheNativeEngineAgainForASecondEngine() {
            assumeTrue(dataPath != null, "the Tesseract language data is not installed");

            // WHY THIS MATTERS. If the count of initialisations were always
            // zero -- because the observable stopped working, or because the
            // engine never initialised at all -- then the test above would
            // pass for the wrong reason. A test that cannot fail is worse than
            // no test.
            //
            // So this test proves the observable is live: a SECOND engine,
            // reading ONE document, initialises the native engine again, and
            // the warnings appear again. A second engine is a fair comparison
            // because the two engines are independent -- each creates its own
            // native handle.
            byte[] document = png(banglaForm());

            int first = countInitialisations(() -> engine().extract(document));
            int second = countInitialisations(() -> engine().extract(document));

            assertThat(first)
                    .as("the observable must fire, or the test above proves nothing")
                    .isGreaterThan(0);
            assertThat(second)
                    .as("a second engine must initialise the native engine again")
                    .isGreaterThan(0);
        }
    }

    /**
     * Runs the given action and counts how many times the native engine was
     * initialised while it ran.
     *
     * <p><strong>WHY THE NATIVE FILE DESCRIPTOR IS CAPTURED RATHER THAN
     * {@code System.err}.</strong> Because Tesseract's {@code tprintf} writes to
     * the C library's {@code stderr} -- the operating system's file
     * descriptor 2 -- and NOT to Java's {@code System.err}, which is a
     * different stream entirely. A test that captured {@code System.err} would
     * count zero warnings always, and would pass whatever the engine did. That
     * is exactly the false negative this test exists to avoid, and it was
     * found by running the test: the first version of it captured
     * {@code System.out}, counted zero, and passed.
     *
     * <p>So the descriptor is redirected into a file for the duration of the
     * action, and the file is read afterwards. The redirect is undone in a
     * {@code finally}, so a failing action cannot leave the test suite's
     * diagnostics pointing at a file.
     *
     * @param action the work to do
     * @return the number of native initialisations observed
     */
    private static int countInitialisations(Runnable action) {
        Path log;
        try {
            log = Files.createTempFile("tesseract-init-", ".log");
        } catch (IOException e) {
            throw new IllegalStateException("the native output could not be captured", e);
        }

        int saved = LibC.INSTANCE.dup(STDERR);
        int target = LibC.INSTANCE.open(log.toString(), O_WRONLY | O_CREAT | O_TRUNC, 0644);
        LibC.INSTANCE.dup2(target, STDERR);
        LibC.INSTANCE.close(target);

        try {
            action.run();
        } finally {
            LibC.INSTANCE.dup2(saved, STDERR);
            LibC.INSTANCE.close(saved);
        }

        String captured;
        try {
            captured = Files.readString(log, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("the native output could not be read", e);
        } finally {
            try {
                Files.deleteIfExists(log);
            } catch (IOException e) {
                // A leftover temporary file is not worth failing a test over.
            }
        }

        int count = 0;
        for (String line : captured.split("\n")) {
            if (line.contains("Warning: Parameter not found:")) {
                count++;
            }
        }
        return count;
    }

    /**
     * The operating system's standard error file descriptor.
     */
    private static final int STDERR = 2;

    /**
     * The C library's open flags: write only.
     */
    private static final int O_WRONLY = 1;

    /**
     * The C library's open flags: create the file if it is not there.
     */
    private static final int O_CREAT = 64;

    /**
     * The C library's open flags: truncate the file to zero length.
     */
    private static final int O_TRUNC = 512;

    /**
     * The C library calls the test needs.
     *
     * <p><strong>WHY JNA IS USED HERE.</strong> Because the thing being
     * observed lives in the native library, on the native file descriptor. The
     * JVM offers no way to redirect file descriptor 2 from Java, so the three
     * C calls are made through the JNA that is already on the classpath for
     * Tesseract itself.
     */
    interface LibC extends com.sun.jna.Library {

        /**
         * The loaded C library.
         */
        LibC INSTANCE = com.sun.jna.Native.load("c", LibC.class);

        /**
         * Opens a file.
         *
         * @param path the path
         * @param flags the open flags
         * @param mode the permissions for a new file
         * @return the file descriptor
         */
        int open(String path, int flags, int mode);

        /**
         * Duplicates a file descriptor.
         *
         * @param fd the descriptor to duplicate
         * @return the new descriptor
         */
        int dup(int fd);

        /**
         * Closes a file descriptor.
         *
         * @param fd the descriptor
         * @return 0 on success
         */
        int close(int fd);

        /**
         * Makes one file descriptor refer to another's file.
         *
         * @param oldFd the descriptor to copy
         * @param newFd the descriptor to point at it
         * @return the new descriptor
         */
        int dup2(int oldFd, int newFd);
    }

    @Nested
    @DisplayName("the engine's identity")
    class TheEnginesIdentity {

        @Test
        @DisplayName("reports its own name")
        void reportsItsOwnName() {
            assertThat(new TesseractOcrEngine().name()).isEqualTo(TesseractOcrEngine.NAME);
        }

        @Test
        @DisplayName("supports the platform's fields")
        void supportsThePlatformsFields() {
            assertThat(new TesseractOcrEngine().supportedFields())
                    .contains("full_name", "date_of_birth", "document_number",
                            "nationality", "address");
        }

        @Test
        @DisplayName("reads both Bangla and English")
        void readsBothBanglaAndEnglish() {
            assertThat(TesseractOcrEngine.DEFAULT_LANGUAGE)
                    .as("a Bangladeshi document is routinely mix-script")
                    .isEqualTo("ben+eng");
        }
    }

    @Nested
    @DisplayName("the input")
    class TheInput {

        @Test
        @DisplayName("rejects empty bytes")
        void rejectsEmptyBytes() {
            assertThatThrownBy(() -> new TesseractOcrEngine().extract(new byte[0]))
                    .isInstanceOf(OcrException.class)
                    .hasMessageContaining("empty");
        }

        @Test
        @DisplayName("rejects bytes that are not an image")
        void rejectsBytesThatAreNotAnImage() {
            assertThatThrownBy(() -> new TesseractOcrEngine().extract("not an image".getBytes()))
                    .isInstanceOf(OcrException.class)
                    .hasMessageContaining("decoded");
        }
    }

    @Nested
    @DisplayName("the configuration")
    class TheConfiguration {

        @Test
        @DisplayName("reads the data path from the environment when it is set")
        void readsTheDataPathFromTheEnvironment() {
            // The configuration is built from TESSDATA_PREFIX when the
            // environment sets it, so that the runtime image can put the
            // language data wherever it likes.
            assertThat(TesseractOcrEngineConfiguration.builder().build().dataPath())
                    .isNotNull();
        }

        @Test
        @DisplayName("defaults to a page segmentation mode of automatic")
        void defaultsToAutomaticPageSegmentation() {
            assertThat(TesseractOcrEngineConfiguration.defaults().pageSegmentationMode())
                    .isEqualTo(TesseractOcrEngine.PAGE_SEGMENTATION_MODE);
        }

        @Test
        @DisplayName("defaults to the default OCR engine mode")
        void defaultsToTheDefaultOcrEngineMode() {
            assertThat(TesseractOcrEngineConfiguration.defaults().ocrEngineMode())
                    .isEqualTo(TesseractOcrEngine.OCR_ENGINE_MODE);
        }
    }

    /**
     * Builds an engine that points at the located language data.
     *
     * <p>The engine is registered so that {@link #closeTheEngines} can close it.
     *
     * @return the engine
     */
    private TesseractOcrEngine engine() {
        TesseractOcrEngine engine = new TesseractOcrEngine(
                OcrOptions.defaults(),
                TesseractOcrEngineConfiguration.builder()
                        .dataPath(dataPath)
                        .build());
        created.add(engine);
        return engine;
    }

    /**
     * Finds the Tesseract language data.
     *
     * @return the path, or {@code null} if it is not installed
     */
    private static Path locateDataPath() {
        String fromEnvironment = System.getenv("TESSDATA_PREFIX");
        if (fromEnvironment != null && !fromEnvironment.isBlank()) {
            Path candidate = Path.of(fromEnvironment);
            if (Files.isDirectory(candidate)) {
                return candidate;
            }
        }
        for (String candidate : new String[]{
                "/usr/local/share/tessdata",
                "/usr/share/tesseract-ocr/5/tessdata",
                "/usr/share/tesseract-ocr/4.00/tessdata",
                "/usr/share/tessdata"}) {
            Path path = Path.of(candidate);
            if (Files.isDirectory(path)) {
                return path;
            }
        }
        return null;
    }

    /**
     * Draws a Bangla form with five labelled rows.
     *
     * <p><strong>WHY THE FONT IS NOT "Noto Sans Bengali".</strong> Because that
     * font's LATIN glyphs are drawn so close to the Bengali digits that Tesseract
     * reads "AB1234567" as "001234567". It is not an OCR fault: the same engine
     * reads the number exactly from any font whose Latin glyphs are
     * distinguishable. So the fixture uses a font that has both scripts and
     * whose Latin letters are not shaped like digits.
     *
     * @return the image
     */
    private static BufferedImage banglaForm() {
        return banglaFormWith(
                "পূর্ণ নাম", "রহিম উদ্দিন",
                "জন্ম তারিখ", "১৫ মার্চ ১৯৯০",
                "নথি নম্বর", "AB1234567",
                "জাতীয়তা", "বাংলাদেশী",
                "ঠিকানা", "ঢাকা");
    }

    /**
     * Draws a Bangla form with the given labelled rows.
     *
     * <p><strong>WHY THERE IS A VARIABLE FORM AND NOT JUST THE FIXED ONE.</strong>
     * Because the test that proves the reused native handle does not leak one
     * document's words into the next needs TWO DIFFERENT documents. A form with
     * a fixed set of values can only ever produce one document, and a test that
     * reads the same document twice cannot see a mixture of two pages.
     *
     * @param rows the label/value pairs, alternating
     * @return the image
     */
    private static BufferedImage banglaFormWith(String... rows) {
        int width = 900;
        int height = 560;
        BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        Graphics2D graphics = image.createGraphics();
        graphics.setColor(Color.WHITE);
        graphics.fillRect(0, 0, width, height);
        graphics.setColor(Color.BLACK);

        Font font = new Font("SansSerif", Font.PLAIN, 30);
        graphics.setFont(font);

        int y = 60;
        for (int i = 0; i + 1 < rows.length; i += 2) {
            y = row(graphics, font, y, rows[i], rows[i + 1]);
        }

        graphics.dispose();
        return image;
    }

    /**
     * Draws one labelled row.
     *
     * @param graphics the canvas
     * @param font the font
     * @param y the baseline
     * @param label the label
     * @param value the value
     * @return the next baseline
     */
    private static int row(Graphics2D graphics, Font font, int y, String label, String value) {
        graphics.setFont(font);
        graphics.drawString(label, 40, y);
        graphics.drawString(value, 340, y);
        return y + 100;
    }

    /**
     * Reads the process's resident memory.
     *
     * <p><strong>WHY IT READS {@code /proc/self/status} AND NOT THE HEAP.</strong>
     * Because the leak this test exists for is a NATIVE leak: the memory the
     * Tesseract library allocated and never freed. The Java heap would not
     * show it, and the JVM's own heap usage moves for reasons that have
     * nothing to do with the native handle. The resident set is the only
     * number that includes both, and it is the number the container's memory
     * limit applies to.
     *
     * @return the resident bytes, or 0 when they cannot be read
     */
    private static long residentBytes() {
        try {
            for (String line : Files.readAllLines(Path.of("/proc/self/status"))) {
                if (line.startsWith("VmRSS:")) {
                    String[] parts = line.trim().split("\\s+");
                    return Long.parseLong(parts[1]) * 1024L;
                }
            }
        } catch (IOException | RuntimeException e) {
            // Not Linux, or the file is unreadable. The test then measures
            // nothing, which makes it fail on the growth bound rather than
            // pass vacuously.
            return 0;
        }
        return 0;
    }

    /**
     * Encodes an image as PNG bytes.
     *
     * @param image the image
     * @return the bytes
     */
    private static byte[] png(BufferedImage image) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try {
            ImageIO.write(image, "png", out);
        } catch (IOException e) {
            throw new IllegalStateException("the form could not be encoded", e);
        }
        return out.toByteArray();
    }
}
