package com.ekyc.worker.ocr;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Tests the accuracy harness.
 *
 * <p><strong>WHY THE HARNESS IS TESTED AT ALL.</strong> Because the harness is
 * what the OCR's accuracy is judged by, and a harness that reports 100% for an
 * engine that reads nothing is worse than no harness: it would close the
 * question "can the engine read Bangla" with a false yes.
 */
@DisplayName("OcrAccuracyHarness")
class OcrAccuracyHarnessTest {

    @Nested
    @DisplayName("measuring")
    class Measuring {

        @Test
        @DisplayName("reports a perfect score for an engine that reads everything")
        void reportsPerfectScoreForPerfectEngine() {
            OcrAccuracyHarness.Sample sample = new OcrAccuracyHarness.Sample(
                    "sample-001",
                    png(mockDocument(Map.of("full_name", "RAHIM UDDIN"))),
                    Map.of("full_name", "RAHIM UDDIN"));

            OcrAccuracyHarness.Report report = OcrAccuracyHarness.measure(
                    List.of(sample), new MockOcrEngine(), false);

            assertThat(report.sampleCount()).isEqualTo(1);
            assertThat(report.failures()).isEmpty();
            assertThat(report.fields().get("full_name").exactAccuracy()).isEqualTo(1.0);
            assertThat(report.fields().get("full_name").missing()).isZero();
            assertThat(report.fields().get("full_name").unexpected()).isZero();
        }

        @Test
        @DisplayName("counts a field that was not read as missing")
        void countsFieldNotReadAsMissing() {
            // The engine reads nothing, so the field is missing -- which is a
            // DIFFERENT fact from being read wrongly, and the report has to
            // tell them apart.
            OcrAccuracyHarness.Sample sample = new OcrAccuracyHarness.Sample(
                    "sample-001",
                    png(mockDocument(Map.of())),
                    Map.of("full_name", "RAHIM UDDIN"));

            OcrAccuracyHarness.Report report = OcrAccuracyHarness.measure(
                    List.of(sample), new MockOcrEngine(), false);

            OcrAccuracyHarness.FieldAccuracy accuracy = report.fields().get("full_name");
            assertThat(accuracy.missing()).isEqualTo(1);
            assertThat(accuracy.exact()).isZero();
            assertThat(accuracy.unexpected()).isZero();
        }

        @Test
        @DisplayName("counts a field that was not expected but was read as unexpected")
        void countsUnexpectedFieldAsUnexpected() {
            OcrAccuracyHarness.Sample sample = new OcrAccuracyHarness.Sample(
                    "sample-001",
                    png(mockDocument(Map.of("full_name", "RAHIM UDDIN"))),
                    Map.of());

            OcrAccuracyHarness.Report report = OcrAccuracyHarness.measure(
                    List.of(sample), new MockOcrEngine(), false);

            assertThat(report.fields().get("full_name").unexpected()).isEqualTo(1);
        }

        @Test
        @DisplayName("reports the engine's name")
        void reportsTheEnginesName() {
            OcrAccuracyHarness.Report report = OcrAccuracyHarness.measure(
                    List.of(), new MockOcrEngine(), false);

            assertThat(report.engineName()).isEqualTo(MockOcrEngine.NAME);
        }
    }

    @Nested
    @DisplayName("the normalisation")
    class TheNormalisation {

        @Test
        @DisplayName("ignores case")
        void ignoresCase() {
            assertThat(OcrAccuracyHarness.normalise("Rahim Uddin"))
                    .isEqualTo(OcrAccuracyHarness.normalise("RAHIM UDDIN"));
        }

        @Test
        @DisplayName("ignores punctuation")
        void ignoresPunctuation() {
            assertThat(OcrAccuracyHarness.normalise("AB-123-4567"))
                    .isEqualTo(OcrAccuracyHarness.normalise("AB1234567"));
        }

        @Test
        @DisplayName("collapses runs of whitespace")
        void collapsesRunsOfWhitespace() {
            assertThat(OcrAccuracyHarness.normalise("RAHIM   UDDIN"))
                    .isEqualTo("rahim uddin");
        }

        @Test
        @DisplayName("keeps the combining marks a Bangla word is built from")
        void keepsCombiningMarks() {
            // "ঢাকা" and "ঢাকা" are the same word. A normalisation that drops
            // the marks turns them into different strings, and the report then
            // counts a perfect reading as a mismatch.
            assertThat(OcrAccuracyHarness.normalise("ঢাকা"))
                    .isEqualTo(OcrAccuracyHarness.normalise("ঢাকা"));
            assertThat(OcrAccuracyHarness.normalise("জাতীয়তা"))
                    .isEqualTo(OcrAccuracyHarness.normalise("জাতীয়তা"));
        }

        @Test
        @DisplayName("treats a null value as the empty string")
        void treatsNullAsEmpty() {
            assertThat(OcrAccuracyHarness.normalise(null)).isEmpty();
        }
    }

    @Nested
    @DisplayName("the dataset")
    class TheDataset {

        @Test
        @DisplayName("loads a sample and its labels")
        void loadsSampleAndItsLabels(@TempDir Path directory) throws IOException {
            Files.write(directory.resolve("sample-001.png"),
                    png(mockDocument(Map.of("full_name", "RAHIM UDDIN"))));
            Files.writeString(directory.resolve("sample-001.labels"),
                    "# a comment\nfull_name=RAHIM UDDIN\n");

            List<OcrAccuracyHarness.Sample> samples =
                    OcrAccuracyHarness.load(directory);

            assertThat(samples).hasSize(1);
            assertThat(samples.get(0).id()).isEqualTo("sample-001");
            assertThat(samples.get(0).labels()).containsEntry("full_name", "RAHIM UDDIN");
        }

        @Test
        @DisplayName("rejects a directory that does not exist")
        void rejectsMissingDirectory(@TempDir Path directory) {
            Path missing = directory.resolve("not-there");

            assertThatThrownBy(() -> OcrAccuracyHarness.load(missing))
                    .isInstanceOf(IOException.class);
        }

        @Test
        @DisplayName("parses a labels file")
        void parsesLabelsFile() {
            Map<String, String> labels = OcrAccuracyHarness.parseLabels(List.of(
                    "# a comment",
                    "full_name=RAHIM UDDIN",
                    "",
                    "document_number=AB1234567"));

            assertThat(labels).hasSize(2);
            assertThat(labels).containsEntry("full_name", "RAHIM UDDIN");
            assertThat(labels).containsEntry("document_number", "AB1234567");
        }
    }

    @Nested
    @DisplayName("the report")
    class TheReport {

        @Test
        @DisplayName("writes the accuracy of each field")
        void writesTheAccuracyOfEachField() {
            OcrAccuracyHarness.Report report = new OcrAccuracyHarness.Report(
                    "mock",
                    2,
                    Map.of("full_name", new OcrAccuracyHarness.FieldAccuracy(
                            "full_name", 2, 1, 2, 1, 0)),
                    List.of());

            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            OcrAccuracyHarness.writeReport(report, new PrintStream(out, true,
                    StandardCharsets.UTF_8));

            String text = out.toString(StandardCharsets.UTF_8);
            assertThat(text).contains("full_name");
            assertThat(text).contains("50");
        }
    }

    /**
     * Draws a mock document.
     *
     * @param fields the fields
     * @return the image
     */
    private static java.awt.image.BufferedImage mockDocument(Map<String, String> fields) {
        return MockOcrEngine.MockDocument.draw(new LinkedHashMap<>(fields));
    }

    /**
     * Encodes an image as PNG bytes.
     *
     * @param image the image
     * @return the bytes
     */
    private static byte[] png(java.awt.image.BufferedImage image) {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        try {
            javax.imageio.ImageIO.write(image, "png", out);
        } catch (IOException e) {
            throw new IllegalStateException("the document could not be encoded", e);
        }
        return out.toByteArray();
    }
}
