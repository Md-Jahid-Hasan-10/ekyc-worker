package com.ekyc.worker.ocr;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

/**
 * Measures how accurately the OCR pipeline reads a labelled dataset.
 *
 * <p><strong>WHY THIS EXISTS.</strong> MASTER.md task 8.10: "Also build the ACCURACY
 * MEASUREMENT HARNESS (spike #10): a script that runs a labelled dataset through the
 * pipeline and reports per-field accuracy. The dataset itself is business-owned and
 * may not arrive — the harness must exist anyway, so that when it does, measurement
 * is one command."
 *
 * <p><strong>WHY THE HARNESS SHIPS BEFORE THE DATASET.</strong> Because the dataset
 * is business-owned and may never arrive — MASTER.md's risk R2 says so: "The dataset
 * never arrives — blocks measurement only." A harness written after the data
 * arrives is a harness that is written under time pressure, against a dataset
 * nobody has looked at. A harness written now is written against the FORMAT, which
 * is a decision, and the format is the thing that has to be agreed before the
 * business builds the dataset to measure.
 *
 * <p><strong>WHY THE DATASET IS A DIRECTORY OF FILES AND NOT A DATABASE TABLE.</strong>
 * Because the dataset is assembled by people who are not on this platform, and a
 * directory of images with a sidecar file is something a person can produce with a
 * camera and a text editor. A table would need a migration and a load script, and
 * the load script would be a second thing to get wrong.
 *
 * <p><strong>THE DATASET FORMAT.</strong> A directory containing, for each sample:
 *
 * <ul>
 *   <li>an image file, named {@code <sample-id>.png} or {@code <sample-id>.jpg};</li>
 *   <li>a labels file, named {@code <sample-id>.labels}, with one
 *       {@code field_name=value} line per field.</li>
 * </ul>
 *
 * <p>Lines beginning with {@code #} are comments. A blank value is allowed and
 * means "this field is expected to be absent".
 *
 * <p><strong>WHY ACCURACY IS REPORTED PER FIELD AND NOT OVERALL.</strong> Because
 * an overall number hides the thing that matters. A pipeline that reads a date of
 * birth perfectly and a document number badly has an overall accuracy that looks
 * acceptable, and a document number that is read badly is a document number that
 * fails at the border control that checks it. The per-field table is the report a
 * reviewer can act on.
 *
 * <p><strong>WHY EXACT AND NORMALISED ACCURACY ARE BOTH REPORTED.</strong> Because
 * they answer different questions. Exact accuracy asks "did the engine produce the
 * right string". Normalised accuracy asks "did the engine produce the same VALUE",
 * ignoring case, spacing and punctuation — which is the question that matters for a
 * name, and the question that a reviewer looking at the normalised column is asking
 * when they see a mismatch. A field with a high normalised accuracy and a low exact
 * accuracy has a formatting problem, not a reading problem, and those are fixed in
 * different places.
 */
public final class OcrAccuracyHarness {

    /**
     * The name of the harness, for the report header.
     */
    public static final String NAME = "ocr-accuracy";

    private OcrAccuracyHarness() {
        throw new AssertionError("no instances");
    }

    /**
     * One labelled sample.
     *
     * @param id the sample's identifier
     * @param image the image bytes
     * @param labels the expected values, keyed by field name
     */
    public record Sample(String id, byte[] image, Map<String, String> labels) {
    }

    /**
     * The accuracy of one field across the whole dataset.
     *
     * @param fieldName the field's name
     * @param expected how many samples expected a value
     * @param exact how many were read exactly right
     * @param normalised how many were read right after normalisation
     * @param missing how many expected a value and none was read
     * @param unexpected how many had no expected value and one was read
     */
    public record FieldAccuracy(
            String fieldName,
            int expected,
            int exact,
            int normalised,
            int missing,
            int unexpected) {

        /**
         * The exact-match accuracy, 0 to 1.
         *
         * @return the accuracy, or 1 when nothing was expected
         */
        public double exactAccuracy() {
            return expected == 0 ? 1.0 : (double) exact / expected;
        }

        /**
         * The normalised accuracy, 0 to 1.
         *
         * @return the accuracy, or 1 when nothing was expected
         */
        public double normalisedAccuracy() {
            return expected == 0 ? 1.0 : (double) normalised / expected;
        }
    }

    /**
     * The whole report.
     *
     * @param engineName the name of the engine that was measured
     * @param sampleCount how many samples were run
     * @param fields the per-field accuracy, keyed by field name
     * @param failures the samples that failed outright
     */
    public record Report(
            String engineName,
            int sampleCount,
            Map<String, FieldAccuracy> fields,
            List<String> failures) {
    }

    /**
     * Runs the harness over a dataset directory.
     *
     * @param datasetDirectory the directory holding the samples
     * @param engine the engine to measure
     * @param preprocess whether to preprocess the image before the engine sees it
     * @return the report
     * @throws IOException if the dataset cannot be read
     */
    public static Report run(Path datasetDirectory, OcrEngine engine, boolean preprocess)
            throws IOException {
        List<Sample> samples = load(datasetDirectory);
        return measure(samples, engine, preprocess);
    }

    /**
     * Measures a set of samples.
     *
     * @param samples the samples
     * @param engine the engine to measure
     * @param preprocess whether to preprocess the image before the engine sees it
     * @return the report
     */
    public static Report measure(List<Sample> samples, OcrEngine engine, boolean preprocess) {
        Map<String, int[]> counts = new LinkedHashMap<>();
        List<String> failures = new ArrayList<>();

        for (Sample sample : samples) {
            byte[] image = sample.image();
            if (preprocess) {
                try {
                    image = ImagePreprocessor.preprocess(image);
                } catch (OcrException e) {
                    failures.add(sample.id() + ": the image could not be preprocessed: "
                            + e.getMessage());
                    continue;
                }
            }

            OcrResult result;
            try {
                result = engine.extract(image);
            } catch (OcrException e) {
                failures.add(sample.id() + ": the engine could not read the image: "
                        + e.getMessage());
                continue;
            }

            Map<String, OcrField> read = result.byName();

            for (Map.Entry<String, String> label : sample.labels().entrySet()) {
                String fieldName = label.getKey();
                String expected = label.getValue();
                OcrField actual = read.get(fieldName);
                String actualValue = actual == null ? null : actual.value();

                int[] counters = counts.computeIfAbsent(fieldName,
                        name -> new int[] {0, 0, 0, 0, 0});

                if (expected == null || expected.isBlank()) {
                    // The field was NOT expected. Reading one is a false positive.
                    if (actualValue != null && !actualValue.isBlank()) {
                        counters[4]++;
                    }
                    continue;
                }

                counters[0]++;
                if (actualValue == null || actualValue.isBlank()) {
                    counters[3]++;
                    continue;
                }
                if (actualValue.equals(expected)) {
                    counters[1]++;
                }
                if (normalise(actualValue).equals(normalise(expected))) {
                    counters[2]++;
                }
            }

            // THE FALSE POSITIVES. The loop above only visits the fields the
            // dataset EXPECTED, so a field the engine read that nobody asked
            // for was never counted -- and the "unexpected" column of the
            // report could only ever be zero. That is the most dangerous kind
            // of gap in an accuracy report: it says "100% accurate" while the
            // engine is reading a date of birth out of a document that has
            // none, which is how a wrong value reaches a customer.
            //
            // So the fields the engine read are compared against the fields
            // the dataset expected, and the ones that do not correspond are
            // counted as unexpected.
            for (Map.Entry<String, OcrField> field : read.entrySet()) {
                String fieldName = field.getKey();
                String value = field.getValue().value();

                if (value == null || value.isBlank()) {
                    continue;
                }

                String expected = sample.labels().get(fieldName);
                if (expected != null && !expected.isBlank()) {
                    // This field WAS expected; it was counted above.
                    continue;
                }

                int[] counters = counts.computeIfAbsent(fieldName,
                        name -> new int[] {0, 0, 0, 0, 0});
                counters[4]++;
            }
        }

        Map<String, FieldAccuracy> fields = new TreeMap<>();
        for (Map.Entry<String, int[]> entry : counts.entrySet()) {
            int[] counters = entry.getValue();
            fields.put(entry.getKey(), new FieldAccuracy(
                    entry.getKey(),
                    counters[0],
                    counters[1],
                    counters[2],
                    counters[3],
                    counters[4]));
        }

        return new Report(engine.name(), samples.size(), fields, List.copyOf(failures));
    }

    /**
     * Normalises a value for the normalised-accuracy comparison.
     *
     * <p><strong>WHY THE NORMALISATION IS THE SAME ONE THE NAME MATCHER USES.</strong>
     * Because the question the normalised column answers is "is this the same name,
     * the same number, the same date" — and the answer has to be the same one the
     * platform gives at runtime. If the harness used a different normalisation than
     * the matcher, the harness would report a mismatch the matcher accepts, and the
     * report would send a reviewer looking for a bug that is not there.
     *
     * @param value the value
     * @return the normalised value
     */
    static String normalise(String value) {
        if (value == null) {
            return "";
        }
        StringBuilder out = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            int codePoint = value.codePointAt(i);
            if (Character.isLetter(codePoint) || Character.isDigit(codePoint)
                    || isCombiningMark(codePoint)) {
                // The COMBINING MARKS ARE KEPT, and this is not a detail.
                //
                // A Bengali word is built from letters and combining marks, and
                // `Character.isLetterOrDigit` is false for a mark. Dropping the
                // marks turns "ঢাকা" into "ঢকা" -- a different word -- and the
                // normalised comparison then reports a mismatch for two readings
                // that are in fact identical, or hides a real difference
                // between two that are not.
                out.appendCodePoint(Character.toLowerCase(codePoint));
            } else if (Character.isWhitespace(codePoint)) {
                out.append(' ');
            }
            // Everything else -- punctuation -- is dropped.
            if (Character.charCount(codePoint) == 2) {
                i++;
            }
        }
        // Collapse the runs of whitespace that the substitution may have created.
        String collapsed = out.toString().trim().replaceAll("\\s+", " ");
        return collapsed;
    }

    /**
     * Whether a character is a combining mark.
     *
     * @param codePoint the character
     * @return {@code true} if it is a mark that belongs to the letter before it
     */
    private static boolean isCombiningMark(int codePoint) {
        int type = Character.getType(codePoint);
        return type == Character.NON_SPACING_MARK
                || type == Character.COMBINING_SPACING_MARK
                || type == Character.ENCLOSING_MARK;
    }

    /**
     * Loads the samples from a dataset directory.
     *
     * @param datasetDirectory the directory
     * @return the samples, sorted by identifier so the run is reproducible
     * @throws IOException if the directory cannot be read
     */
    public static List<Sample> load(Path datasetDirectory) throws IOException {
        if (!Files.isDirectory(datasetDirectory)) {
            throw new IOException("the dataset directory '" + datasetDirectory
                    + "' does not exist, so there is nothing to measure");
        }

        List<Sample> samples = new ArrayList<>();

        try (var paths = Files.list(datasetDirectory)) {
            List<Path> labelFiles = paths
                    .filter(path -> path.getFileName().toString().endsWith(".labels"))
                    .sorted()
                    .toList();

            for (Path labelFile : labelFiles) {
                String name = labelFile.getFileName().toString();
                String id = name.substring(0, name.length() - ".labels".length());

                Optional<Path> image = findImage(datasetDirectory, id);
                if (image.isEmpty()) {
                    throw new IOException("the sample '" + id + "' has labels but no image");
                }

                samples.add(new Sample(
                        id,
                        Files.readAllBytes(image.get()),
                        parseLabels(Files.readAllLines(labelFile, StandardCharsets.UTF_8))));
            }
        }

        return samples;
    }

    /**
     * Finds the image file for a sample.
     *
     * @param datasetDirectory the directory
     * @param id the sample's identifier
     * @return the image path, or empty if there is none
     */
    private static Optional<Path> findImage(Path datasetDirectory, String id) {
        for (String extension : List.of(".png", ".jpg", ".jpeg")) {
            Path candidate = datasetDirectory.resolve(id + extension);
            if (Files.isRegularFile(candidate)) {
                return Optional.of(candidate);
            }
        }
        return Optional.empty();
    }

    /**
     * Parses a labels file.
     *
     * @param lines the file's lines
     * @return the labels, keyed by field name
     */
    static Map<String, String> parseLabels(List<String> lines) {
        Map<String, String> labels = new LinkedHashMap<>();
        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                continue;
            }
            int separator = trimmed.indexOf('=');
            if (separator < 0) {
                continue;
            }
            String fieldName = trimmed.substring(0, separator).trim();
            String value = trimmed.substring(separator + 1).trim();
            if (!fieldName.isEmpty()) {
                labels.put(fieldName, value);
            }
        }
        return labels;
    }

    /**
     * Writes the report as text.
     *
     * @param report the report
     * @param out where to write it
     */
    public static void writeReport(Report report, PrintStream out) {
        out.println("== " + NAME + " ==");
        out.println("engine:    " + report.engineName());
        out.println("samples:   " + report.sampleCount());
        out.println();

        if (report.fields().isEmpty()) {
            out.println("no labelled fields were found, so there is nothing to report");
        } else {
            out.printf("%-22s %8s %8s %10s %10s %10s%n",
                    "field", "expected", "exact", "exact %", "normal %", "missing");
            out.println("-".repeat(74));
            for (FieldAccuracy field : report.fields().values()) {
                out.printf("%-22s %8d %8d %9.1f%% %9.1f%% %10d%n",
                        field.fieldName(),
                        field.expected(),
                        field.exact(),
                        field.exactAccuracy() * 100,
                        field.normalisedAccuracy() * 100,
                        field.missing());
            }
        }

        if (!report.failures().isEmpty()) {
            out.println();
            out.println("failures:");
            for (String failure : report.failures()) {
                out.println("  " + failure);
            }
        }
    }

    /**
     * The command-line entry point.
     *
     * <p><strong>WHY THE HARNESS IS A MAIN METHOD AND NOT ONLY A LIBRARY.</strong>
     * Because MASTER.md says "so that when it does, measurement is one command".
     * A harness that has to be driven from a test class is two commands and a
     * context switch.
     *
     * @param args the dataset directory, then optionally {@code --preprocess}
     */
    public static void main(String[] args) throws IOException {
        if (args.length == 0) {
            System.err.println("usage: " + NAME + " <dataset-directory> [--preprocess]");
            System.err.println();
            System.err.println("The dataset directory holds, for each sample:");
            System.err.println("  <sample-id>.png      the document image");
            System.err.println("  <sample-id>.labels   one field_name=value line per field");
            System.exit(2);
        }

        Path dataset = Path.of(args[0]);
        boolean preprocess = List.of(args).contains("--preprocess");

        OcrEngine engine = new MockOcrEngine();
        Report report = run(dataset, engine, preprocess);
        writeReport(report, System.out);
    }
}
