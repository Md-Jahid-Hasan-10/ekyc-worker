package com.ekyc.worker.ocr;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.awt.image.BufferedImage;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/**
 * Tests the mock OCR engine.
 *
 * <p><strong>WHY THE MOCK IS TESTED AT ALL.</strong> Because the mock is what the
 * rest of the pipeline is developed against, and a mock that returns plausible
 * but wrong values is worse than no mock: the pipeline's tests would pass against
 * data the real engine would never produce.
 */
@DisplayName("MockOcrEngine")
class MockOcrEngineTest {

    @Nested
    @DisplayName("reading a document")
    class ReadingADocument {

        @Test
        @DisplayName("reads back every field it was given")
        void readsBackEveryField() {
            Map<String, String> fields = new LinkedHashMap<>();
            fields.put("full_name", "RAHIM UDDIN");
            fields.put("document_number", "AB1234567");
            fields.put("nationality", "BANGLADESH");

            BufferedImage image = MockOcrEngine.MockDocument.draw(fields);

            OcrResult result = new MockOcrEngine().extract(imageBytes(image));

            assertThat(result.field("full_name").orElseThrow().value()).isEqualTo("RAHIM UDDIN");
            assertThat(result.field("document_number").orElseThrow().value()).isEqualTo("AB1234567");
            assertThat(result.field("nationality").orElseThrow().value()).isEqualTo("BANGLADESH");
        }

        @Test
        @DisplayName("reads a field whose value contains a space")
        void readsFieldWithSpace() {
            Map<String, String> fields = new LinkedHashMap<>();
            fields.put("address", "DHAKA");

            BufferedImage image = MockOcrEngine.MockDocument.draw(fields);

            OcrResult result = new MockOcrEngine().extract(imageBytes(image));

            assertThat(result.field("address").orElseThrow().value()).isEqualTo("DHAKA");
        }

        @Test
        @DisplayName("reports only the fields the document carries")
        void reportsOnlyTheFieldsPresent() {
            Map<String, String> fields = new LinkedHashMap<>();
            fields.put("full_name", "RAHIM UDDIN");

            BufferedImage image = MockOcrEngine.MockDocument.draw(fields);

            OcrResult result = new MockOcrEngine().extract(imageBytes(image));

            assertThat(result.fields()).hasSize(1);
            assertThat(result.field("date_of_birth")).isEmpty();
        }

        @Test
        @DisplayName("gives the fields a high confidence")
        void givesHighConfidence() {
            Map<String, String> fields = new LinkedHashMap<>();
            fields.put("full_name", "RAHIM UDDIN");

            BufferedImage image = MockOcrEngine.MockDocument.draw(fields);

            OcrResult result = new MockOcrEngine().extract(imageBytes(image));

            assertThat(result.field("full_name").orElseThrow().confidence())
                    .isEqualTo(MockOcrEngine.CLEAN_CONFIDENCE);
        }
    }

    @Nested
    @DisplayName("the engine's identity")
    class TheEnginesIdentity {

        @Test
        @DisplayName("reports its own name")
        void reportsItsOwnName() {
            assertThat(new MockOcrEngine().name()).isEqualTo(MockOcrEngine.NAME);
        }

        @Test
        @DisplayName("supports the platform's fields")
        void supportsThePlatformsFields() {
            assertThat(new MockOcrEngine().supportedFields())
                    .contains("full_name", "date_of_birth", "document_number",
                            "nationality", "address");
        }
    }

    @Nested
    @DisplayName("the input")
    class TheInput {

        @Test
        @DisplayName("rejects empty bytes")
        void rejectsEmptyBytes() {
            assertThatThrownBy(() -> new MockOcrEngine().extract(new byte[0]))
                    .isInstanceOf(OcrException.class);
        }

        @Test
        @DisplayName("rejects bytes that are not an image")
        void rejectsBytesThatAreNotAnImage() {
            assertThatThrownBy(() -> new MockOcrEngine().extract("not an image".getBytes()))
                    .isInstanceOf(OcrException.class);
        }
    }

    /**
     * Encodes an image as PNG bytes.
     *
     * @param image the image
     * @return the bytes
     */
    private static byte[] imageBytes(BufferedImage image) {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        try {
            javax.imageio.ImageIO.write(image, "png", out);
        } catch (java.io.IOException e) {
            throw new IllegalStateException("the mock document could not be encoded", e);
        }
        return out.toByteArray();
    }
}
