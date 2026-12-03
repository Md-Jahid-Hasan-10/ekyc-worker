package com.ekyc.worker.ocr;

import java.nio.file.Path;
import java.util.Arrays;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/**
 * Wires the OCR module.
 *
 * <p><strong>WHY THE ENGINE IS CHOSEN BY A PROPERTY.</strong> Because MASTER.md's
 * capability 12 requires every external capability to sit behind an interface
 * with a dummy and a real implementation, swappable "by configuration, with no
 * code change". OCR is the one most likely to be swapped — the commercial vendor
 * evaluation is a Stage 11 item — so the seam has to be real.
 *
 * <p><strong>WHY AN UNKNOWN ENGINE NAME IS A STARTUP FAILURE.</strong> Because the
 * alternative is a silent fallback to the mock, and a silent fallback in the OCR
 * path means a bank receives readings that a synthetic engine produced and has
 * no way to tell. The check is the same one the document module uses for its
 * storage and key-management providers, for the same reason.
 *
 * <p><strong>AND NOTE THAT THE PROD PROFILE REFUSES THE MOCK.</strong> Because
 * MASTER.md's risk R15 names this exact failure: "Mock/OSS results mistaken for
 * real ones — <em>High</em> — the bank trusts a non-production result", and its
 * mitigation is "prod refuses mock/OSS". The severity is High because the
 * consequence is not a bad reading; it is a bank believing a reading that no OCR
 * engine ever produced.
 *
 * <p><strong>WHY THIS GUARD EXISTS HERE AND NOT ONLY IN THE API.</strong> Because
 * the API already has a {@code ProdProfileProviderGuard}, and it checks the
 * PROVIDER NAME that the configuration declares:
 *
 * <pre>{@code
 * # application-prod.yml
 * ekyc.providers.ocr.name: ${EKYC_OCR_PROVIDER}
 * }</pre>
 *
 * That guard is the right one to have, and it is not duplicated here. But it
 * reads a STRING. This guard reads the ENGINE THAT ACTUALLY RUNS — the object
 * that will produce the readings. Those are different facts, and the gap
 * between them is exactly where R15's failure lives:
 *
 * <ul>
 *   <li>the configuration says {@code AWS_REKOGNITION}, and the worker is
 *       configured with {@code ekyc.ocr.engine: tesseract} — the API's guard
 *       passes, the readings are OSS, and the bank believes a commercial
 *       engine made them;</li>
 *   <li>the configuration says {@code AWS_REKOGNITION}, and a developer
 *       misspelled {@code ekyc.ocr.engine} — this guard refuses the startup
 *       instead of the misspelling silently selecting the mock.</li>
 * </ul>
 *
 * <p>So the two guards are complementary: one checks the DECLARATION, this one
 * checks the IMPLEMENTATION, and both have to pass.
 *
 * <p><strong>AND NOTE THAT THE PROD PROFILE REFUSES THE OSS ENGINE TOO.</strong>
 * The API's guard lists {@code OSS_TESSERACT} among the forbidden names, and
 * this guard refuses the Tesseract engine itself. That is deliberate:
 * MASTER.md's U6 is still open, meaning no OCR vendor has been chosen and no
 * accuracy measurement against a real dataset has been made (R2 — the dataset is
 * business-owned and may never arrive). Until a measured vendor is in place,
 * the readings in production would be unmeasured readings, and the platform's
 * own rules say a pilot bank must be told which provider is live.
 *
 * <p>So this guard is the difference between "the pilot bank was told" and "the
 * pilot bank was not told", and it fails in the direction that leaves the
 * customer protected.
 */
@Configuration
@EnableConfigurationProperties(OcrProperties.class)
public class OcrConfig {

    /**
     * The logger.
     */
    private static final Logger log = LoggerFactory.getLogger(OcrConfig.class);

    /**
     * The profile that must not run an unmeasured engine.
     */
    public static final String PROD_PROFILE = "prod";

    /**
     * The OCR module's properties.
     */
    private final OcrProperties properties;

    /**
     * The active environment, used to detect the {@code prod} profile.
     */
    private final Environment environment;

    /**
     * Creates the configuration.
     *
     * @param properties  the OCR module's properties
     * @param environment the active environment
     */
    public OcrConfig(OcrProperties properties, Environment environment) {
        this.properties = properties;
        this.environment = environment;
    }

    /**
     * The OCR engine, chosen by the {@code engine} property.
     *
     * <p><strong>WHY THE DESTROY METHOD IS NAMED EXPLICITLY.</strong> Because the
     * Tesseract engine holds a NATIVE handle that carries the language models, and
     * only the native library can free it. Without a shutdown callback the handle
     * is never released, and the native library says so as it exits:
     *
     * <pre>
     *   ObjectCache(0x...)::~ObjectCache(): WARNING! LEAK! object ... still
     *   has count 1 (id .../ben.traineddatalstm-word-dawg)
     * </pre>
     *
     * <p>Spring CANNOT infer the destroy method here, because the bean's declared
     * return type is {@link OcrEngine} — and {@code close} was added to that
     * interface as a default no-op, so inference would find it. Naming it says
     * what is intended rather than relying on the inference still holding when
     * the interface changes.
     *
     * @return the engine
     */
    @Bean(destroyMethod = "close")
    public OcrEngine ocrEngine() {
        String choice = properties.getEngine();

        OcrEngine engine;
        if (MockOcrEngine.NAME.equals(choice)) {
            engine = new MockOcrEngine();
        } else if (TesseractOcrEngine.NAME.equals(choice)) {
            engine = new TesseractOcrEngine(
                    OcrOptions.builder().preprocess(properties.isPreprocess()).build(),
                    configuration());
        } else {
            throw new IllegalStateException(
                    "unknown OCR engine '" + choice + "'. Valid values are "
                            + Arrays.toString(new String[] {
                                    MockOcrEngine.NAME, TesseractOcrEngine.NAME})
                            + ". The value is checked rather than defaulted, because a "
                            + "misspelled property that silently fell back to the mock "
                            + "engine would put synthetic readings in front of a bank.");
        }

        guardAgainstUnmeasuredEngine(engine);

        log.info("the OCR module is using the '{}' engine", engine.name());
        return engine;
    }

    /**
     * The Tesseract engine's configuration.
     *
     * @return the configuration
     */
    private TesseractOcrEngineConfiguration configuration() {
        TesseractOcrEngineConfiguration.Builder builder =
                TesseractOcrEngineConfiguration.builder()
                        .language(properties.getLanguage());

        String dataPath = properties.getDataPath();
        if (dataPath != null && !dataPath.isBlank()) {
            builder.dataPath(Path.of(dataPath));
        }

        return builder.build();
    }

    /**
     * Refuses to start the {@code prod} profile with an engine whose readings
     * have not been measured.
     *
     * @param engine the engine to check
     */
    private void guardAgainstUnmeasuredEngine(OcrEngine engine) {
        if (!isProdProfile()) {
            return;
        }
        if (MockOcrEngine.NAME.equals(engine.name())) {
            throw new IllegalStateException(
                    "the '" + PROD_PROFILE + "' profile refuses to start with the '"
                            + MockOcrEngine.NAME + "' OCR engine: it produces synthetic "
                            + "readings that no OCR engine made, and a bank that trusted "
                            + "them would be trusting a result that does not exist. Set "
                            + "ekyc.ocr.engine to a measured engine.");
        }
        if (TesseractOcrEngine.NAME.equals(engine.name())) {
            throw new IllegalStateException(
                    "the '" + PROD_PROFILE + "' profile refuses to start with the '"
                            + TesseractOcrEngine.NAME + "' OCR engine: it is the open-source "
                            + "engine, and its accuracy on Bangladeshi documents has not "
                            + "been measured against a labelled dataset, because that "
                            + "dataset is business-owned and may never arrive (MASTER.md's "
                            + "R2). MASTER.md's R15 mitigation says 'prod refuses "
                            + "mock/OSS'. Configure a measured commercial engine before "
                            + "running in production.");
        }
    }

    /**
     * Whether the {@code prod} profile is active.
     *
     * @return {@code true} if it is
     */
    private boolean isProdProfile() {
        return Arrays.asList(environment.getActiveProfiles()).contains(PROD_PROFILE);
    }
}
