package com.ekyc.worker.ocr;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

/**
 * Tests the OCR wiring.
 *
 * <p><strong>WHY THE GUARD IS TESTED HERE AND NOT ONLY IN THE API.</strong> Because
 * the API's {@code ProdProfileProviderGuard} checks the provider NAME that the
 * configuration declares, and this guard checks the ENGINE THAT ACTUALLY RUNS.
 * Those are different facts, and the gap between them is where risk R15's
 * failure lives: a configuration that says {@code AWS_REKOGNITION} while the
 * worker is configured with {@code ekyc.ocr.engine: tesseract} passes the API's
 * guard and produces OSS readings.
 */
@DisplayName("OcrConfig")
class OcrConfigTest {

    @Nested
    @DisplayName("choosing the engine")
    class ChoosingTheEngine {

        @Test
        @DisplayName("uses the mock when the property says so")
        void usesTheMockWhenThePropertySaysSo() {
            OcrConfig config = config("mock", "default");

            assertThat(config.ocrEngine().name()).isEqualTo(MockOcrEngine.NAME);
        }

        @Test
        @DisplayName("uses Tesseract when the property says so")
        void usesTesseractWhenThePropertySaysSo() {
            OcrConfig config = config("tesseract", "default");

            assertThat(config.ocrEngine().name()).isEqualTo(TesseractOcrEngine.NAME);
        }

        @Test
        @DisplayName("refuses an engine it does not know")
        void refusesAnEngineItDoesNotKnow() {
            // The refusal is the point. A misspelled property that silently fell
            // back to the mock would put synthetic readings in front of a bank.
            OcrConfig config = config("tessaract", "default");

            assertThatThrownBy(config::ocrEngine)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("tessaract")
                    .hasMessageContaining("mock")
                    .hasMessageContaining("tesseract");
        }
    }

    @Nested
    @DisplayName("the production guard")
    class TheProductionGuard {

        @Test
        @DisplayName("refuses the mock in production")
        void refusesTheMockInProduction() {
            // R15: "Mock/OSS results mistaken for real ones — High — the bank
            // trusts a non-production result."
            OcrConfig config = config("mock", "prod");

            assertThatThrownBy(config::ocrEngine)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("prod")
                    .hasMessageContaining("synthetic");
        }

        @Test
        @DisplayName("refuses the OSS engine in production")
        void refusesTheOssEngineInProduction() {
            // R15's mitigation says "prod refuses mock/OSS" — not just "mock".
            // And U6 is still open: no vendor has been chosen, and no accuracy
            // has been measured against a labelled dataset (R2).
            OcrConfig config = config("tesseract", "prod");

            assertThatThrownBy(config::ocrEngine)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("prod")
                    .hasMessageContaining("open-source");
        }

        @Test
        @DisplayName("allows the mock outside production")
        void allowsTheMockOutsideProduction() {
            // The guard must not stop a developer from running the worker
            // locally. A guard that refuses everywhere is a guard people turn
            // off, and a guard people turn off is not a guard.
            assertThat(config("mock", "default").ocrEngine().name())
                    .isEqualTo(MockOcrEngine.NAME);
            assertThat(config("mock", "sandbox").ocrEngine().name())
                    .isEqualTo(MockOcrEngine.NAME);
            assertThat(config("mock", "test").ocrEngine().name())
                    .isEqualTo(MockOcrEngine.NAME);
        }

        @Test
        @DisplayName("allows the OSS engine outside production")
        void allowsTheOssEngineOutsideProduction() {
            // The OSS engine is the OSS engine, but outside production it is
            // exactly what task 8.10 is for. Refusing it everywhere would mean
            // the engine could never be run, measured, or improved.
            assertThat(config("tesseract", "default").ocrEngine().name())
                    .isEqualTo(TesseractOcrEngine.NAME);
            assertThat(config("tesseract", "sandbox").ocrEngine().name())
                    .isEqualTo(TesseractOcrEngine.NAME);
        }
    }

    @Nested
    @DisplayName("the properties")
    class TheProperties {

        @Test
        @DisplayName("default to the mock engine")
        void defaultToTheMockEngine() {
            // The default is the MOCK, because a developer on a laptop has no
            // native Tesseract library, and a default of "tesseract" would make
            // the worker fail to start with a native-library error that says
            // nothing about the cause.
            assertThat(new OcrProperties().getEngine()).isEqualTo(MockOcrEngine.NAME);
        }

        @Test
        @DisplayName("default to preprocessing")
        void defaultToPreprocessing() {
            // Deskew is the dominant OCR error source for photographed
            // documents, and a photographed document is the common case.
            assertThat(new OcrProperties().isPreprocess()).isTrue();
        }

        @Test
        @DisplayName("default to reading both Bangla and English")
        void defaultToReadingBothBanglaAndEnglish() {
            assertThat(new OcrProperties().getLanguage()).isEqualTo("ben+eng");
        }
    }

    /**
     * Builds a configuration.
     *
     * @param engine  the engine name
     * @param profile the active profile
     * @return the configuration
     */
    private static OcrConfig config(String engine, String profile) {
        OcrProperties properties = new OcrProperties();
        properties.setEngine(engine);

        MockEnvironment environment = new MockEnvironment();
        environment.setActiveProfiles(profile);

        return new OcrConfig(properties, environment);
    }
}
