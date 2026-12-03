package com.ekyc.worker.ocr;

import java.util.List;

/**
 * Reads structured fields out of a document image.
 *
 * <p><strong>WHY THIS IS AN INTERFACE.</strong> MASTER.md's capability 12 says it plainly:
 * "Every external capability (OCR, liveness, face match, screening, email, SMS) sits
 * behind an interface with a <em>Dummy</em> and a <em>Real</em> implementation. Swap
 * OSS → AWS Rekognition → a commercial vendor by configuration, with no code change."
 *
 * <p>OCR is the capability most likely to be swapped, because its accuracy on Bangladeshi
 * documents is the biggest open technical risk in the platform (MASTER.md's U7, and the
 * OCR accuracy harness at spike #10). The commercial vendor evaluation is a Stage 11
 * item. So the seam has to be real: the pipeline, the storage and the review UI must not
 * know which engine produced the readings.
 *
 * <p><strong>WHY THE ENGINE IS GIVEN BYTES AND NOT AN IMAGE.</strong> Because the engine
 * is not necessarily a Java library. A commercial OCR vendor is an HTTP service, and an
 * HTTP service wants bytes on the wire, not a {@code BufferedImage} in this process. An
 * interface whose parameter is {@code byte[]} can be implemented by an in-process library
 * and by a remote client with the same signature — and the remote client's bytes are
 * exactly the bytes the document was stored as, so no re-encoding happens between the
 * storage and the vendor.
 *
 * <p><strong>WHY THE IMAGE BYTES ARE NOT THE PREPROCESSED BYTES.</strong> Because
 * preprocessing is a decision about how to READ a document, and it is a decision the
 * pipeline should make once, visibly, rather than one each engine makes privately. A
 * commercial vendor may do its own deskewing and binarisation — most do — and feeding it
 * an already-binarised image can make its job worse. So the interface takes the original
 * bytes, and the pipeline preprocesses them only for engines that want preprocessed
 * input. See {@link ImagePreprocessor} for why that is a per-engine choice rather than a
 * pipeline-wide one.
 *
 * <p><strong>WHY THE RESULT CARRIES CONFIDENCE PER FIELD RATHER THAN PER DOCUMENT.</strong>
 * Because a document's fields are read with wildly different reliability — a printed
 * date of birth on a clean scan reads near 1.0, a name in a worn-out photograph of a
 * plastic card reads far lower — and a single document-level score cannot express that.
 * The per-field score is what lets the review UI show the customer the two fields worth
 * checking and leave the other four alone.
 */
public interface OcrEngine extends AutoCloseable {

    /**
     * The name of the engine, for logs and metrics.
     *
     * @return a short stable identifier, e.g. {@code "mock"} or {@code "tesseract"}
     */
    String name();

    /**
     * Reads the fields out of a document image.
     *
     * <p><strong>THE ENGINE IS GIVEN THE DOCUMENT'S BYTES AND IS EXPECTED TO RETURN
     * WHAT IT FOUND — INCLUDING NOTHING.</strong> An engine that finds no fields returns
     * an empty result. It does not throw, and it does not invent a value for a field it
     * could not read. An engine that throws when it cannot read a document turns a
     * customer who uploaded a photo of the wrong thing into a failed job; an engine that
     * returns an empty result turns it into a review screen with nothing on it, and the
     * customer can correct it by hand. The second is a better failure.
     *
     * @param imageBytes the document image's bytes, as stored
     * @return what the engine read; never {@code null}
     * @throws OcrException if the bytes are not a readable image at all — which is a
     *                      different failure from "the image was read and had no fields
     *                      on it", and means the upload was corrupt
     */
    OcrResult extract(byte[] imageBytes);

    /**
     * Reads the fields out of a document image, with the engine's own preferences
     * applied.
     *
     * <p>The convenience form. The overload exists so a caller that has no preferences
     * does not have to construct an empty one.
     *
     * @param imageBytes the document image's bytes
     * @param options the extraction options
     * @return what the engine read; never {@code null}
     * @throws OcrException if the bytes are not a readable image
     */
    default OcrResult extract(byte[] imageBytes, OcrOptions options) {
        return extract(imageBytes);
    }

    /**
     * The field names this engine knows how to read.
     *
     * <p>Used by the pipeline to tell "the engine does not do this field" from "the
     * engine tried and got nothing" — which are different facts, and only the second
     * should put a field in front of the customer for correction.
     *
     * @return the supported field names
     */
    List<String> supportedFields();

    /**
     * Releases anything the engine holds that the garbage collector cannot.
     *
     * <p><strong>WHY THIS IS PART OF THE INTERFACE.</strong> Because an OCR engine
     * may hold NATIVE resources — a Tesseract handle carries tens of megabytes of
     * language models that only the native library can free — and a native handle
     * that is never released is a leak for as long as the process runs. The
     * interface cannot mention Tesseract, but it can say that an engine may need
     * releasing, and Spring calls this on shutdown for a bean that implements it.
     *
     * <p>It is a default no-op, so an engine that holds nothing native — the mock,
     * or a future HTTP client — does not have to implement it.
     *
     * <p>The interface extends {@link AutoCloseable}, so an engine can be used in a
     * try-with-resources. That matters in tests: an engine that is not closed
     * leaves its language models resident, and the native library says so at
     * exit:
     *
     * <pre>
     *   ObjectCache(0x...)::~ObjectCache(): WARNING! LEAK! object ... still
     *   has count 1 (id .../ben.traineddatalstm-word-dawg)
     * </pre>
     */
    @Override
    default void close() {
        // Nothing to release.
    }
}
