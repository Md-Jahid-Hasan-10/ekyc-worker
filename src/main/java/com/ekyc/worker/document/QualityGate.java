package com.ekyc.worker.document;

import com.ekyc.contracts.config.CaptureQualityConfig;
import com.ekyc.contracts.domain.ReasonCode;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import javax.imageio.ImageIO;

/**
 * The server-side quality gate on an uploaded document image.
 *
 * <p><strong>THIS IS THE AUTHORITATIVE CHECK.</strong> The in-browser check (MASTER.md
 * task 8.16, in {@code ekyc-web}) is a UX affordance: it tells the customer "the photo
 * is too dark" before they upload it, and saves them a round trip. But a client can
 * bypass the browser check entirely — the customer can turn the camera off and upload a
 * file chosen from their camera roll, and nothing in the browser can stop them. So
 * nothing in the customer's control decides whether their upload is accepted.
 *
 * <p><strong>WHY THE THRESHOLDS ARE THE SHARED CONTRACT'S, NOT LOCAL CONSTANTS.</strong>
 * Because the two checks must agree. A customer who passes the browser check and fails
 * this one has been told their photo is fine and then had it rejected with no
 * explanation of what was wrong with it. The numbers come from
 * {@link CaptureQualityConfig} — the contracts jar, whose {@code capture-quality.json} is
 * the same file the browser reads and is checked against by the web repo's
 * {@code npm run check:thresholds}.
 *
 * <p>What must agree is the NUMBER, not the arithmetic. The metrics themselves — how to
 * compute the variance of the Laplacian, how to find the quadrilateral — are
 * implementations, and each side has one in its own language. So the implementations here
 * MIRROR the browser's: the same luminance weighting, the same box-filter downsample, the
 * same 4-neighbour Laplacian, the same check order. They are written twice because the
 * two repos share no code except the contracts jar (decision D23) — and the risk of them
 * drifting is mitigated by the threshold gate, not by the duplication.
 *
 * <p><strong>WHY THE CHECK ORDER IS FIXED.</strong> Because it is the order a customer
 * can act on:
 *
 * <ol>
 *   <li><strong>Blur first.</strong> A blurry photo has no sharp edges, so the edge
 *       detector finds nothing, so the document is never located and the framing check
 *       has nothing to check. If framing were checked first, every blurry capture would
 *       be reported as "we could not find your document" — which is true and completely
 *       useless. The customer moved the phone; the fix is to hold it still, and "hold it
 *       still" is what a blur diagnosis says.
 *   <li><strong>Then framing.</strong> A document that is cut off cannot be fixed by
 *       better lighting, so it is checked before the lighting. The customer is told to
 *       move the phone back, not to find a lamp.
 *   <li><strong>Then glare.</strong> A reflection is fixed by turning the phone.
 *   <li><strong>Then exposure.</strong> The MEAN before the CONTRAST, because the mean
 *       is the more specific diagnosis: a customer in a dark room who is told "the photo
 *       is too dark" will turn the lights on, which fixes the contrast too.
 * </ol>
 *
 * <p>A customer who is told "too dark" and then moves to a brighter room, only to be
 * told "blurry", has been sent round in a circle.
 *
 * <p><strong>WHY ONLY THE FIRST FAILURE IS REPORTED.</strong> Because a list of six
 * reasons is not an instruction. The customer needs one thing to fix next. The umbrella
 * reason code is {@link ReasonCode#DOCUMENT_QUALITY_FAILED} — the bank's stable
 * identifier — and the specific sub-reason goes in the finding's DETAIL, so a reviewer
 * can see which check failed and the customer-facing message can say what to do.
 */
public class QualityGate {

    /**
     * The MIME types the gate accepts.
     *
     * <p><strong>WHY A WHITELIST AND NOT A BLACKLIST.</strong> Because a blacklist has to
     * be complete, and an incomplete blacklist lets through whatever nobody thought of.
     * A whitelist is complete by construction: only what is named is accepted. The
     * permitted set is exactly the formats a phone camera produces and a browser can
     * decode — JPEG, PNG and HEIC — plus WEBP, which is increasingly the default on
     * Android.
     *
     * <p>HEIC is the awkward one: Java's standard {@code ImageIO} cannot decode it on
     * every JVM, and Apple's phones produce it by default. So HEIC is accepted as a
     * <em>type</em> but the decode is attempted and, if the JVM cannot do it, the image
     * is refused with a specific reason rather than a generic failure.
     */
    private static final List<String> SUPPORTED_MIME_TYPES = List.of(
            "image/jpeg", "image/jpg", "image/png", "image/webp", "image/heic", "image/heif");

    /**
     * The minimum width, in pixels, of an image that is large enough to read.
     *
     * <p>640 pixels wide is the width of the smallest common ID card at a resolution
     * where the text is legible. Below it, the OCR that follows has nothing to read, and
     * a customer who uploads a thumbnail would be told their document was unreadable —
     * a true statement that would arrive as a mysterious failure.
     *
     * <p>The threshold is a named constant with a comment, as MASTER.md's task 8.13
     * requires. It is NOT in the shared JSON, because it is not a measurement the
     * browser takes: the browser has the camera's own resolution, and a capture the
     * browser accepted may still arrive at the server downsampled by the upload path.
     */
    public static final int MIN_IMAGE_WIDTH_PX = 640;

    /**
     * The minimum height, in pixels, of an image that is large enough to read.
     */
    public static final int MIN_IMAGE_HEIGHT_PX = 400;

    /**
     * The thresholds.
     */
    private final CaptureQualityConfig thresholds;

    /**
     * Creates the gate with the shared thresholds.
     */
    public QualityGate() {
        this(CaptureQualityConfig.load());
    }

    /**
     * Creates the gate with the given thresholds.
     *
     * @param thresholds the thresholds
     */
    public QualityGate(CaptureQualityConfig thresholds) {
        this.thresholds = Objects.requireNonNull(thresholds, "the thresholds are required");
    }

    /**
     * The result of assessing one document image.
     *
     * @param passed whether the image passed the gate
     * @param reason the specific reason it failed, or {@code null} when it passed
     * @param detail a human-readable detail for the finding
     * @param sharpness the variance of the Laplacian that was measured
     * @param glareRatio the proportion of blown-out pixels that was measured
     * @param meanExposure the mean luminance that was measured
     * @param contrastRatio the contrast ratio that was measured
     * @param documentDetected whether a document quadrilateral was found
     */
    public record Assessment(
            boolean passed,
            QualityFailureReason reason,
            String detail,
            double sharpness,
            double glareRatio,
            double meanExposure,
            double contrastRatio,
            boolean documentDetected) {

        /**
         * The umbrella reason code.
         *
         * <p>{@link ReasonCode#DOCUMENT_QUALITY_FAILED} when the gate refused the image,
         * and {@code null} when it passed. The bank stores the umbrella code; the
         * specific sub-reason goes in the detail.
         *
         * @return the reason code, or {@code null}
         */
        public ReasonCode reasonCode() {
            return passed ? null : ReasonCode.DOCUMENT_QUALITY_FAILED;
        }
    }

    /**
     * The specific reason a capture failed.
     *
     * <p><strong>These are the SPECIFIC reasons, not one generic "bad image".</strong>
     * The customer-facing message tells them what to fix — "the photo is too dark", "the
     * edge of the document is cut off" — and a reviewer can see which check failed.
     *
     * <p>These mirror the browser's {@code QualityFailureReason} exactly, so the same
     * photo produces the same reason on both sides.
     */
    public enum QualityFailureReason {

        /** The image is too blurry — the variance of the Laplacian is below the floor. */
        BLURRY,

        /** Too much of the document is blown out by a reflection. */
        GLARE,

        /** The document is too dark to read. */
        TOO_DARK,

        /** The document is overexposed. */
        TOO_BRIGHT,

        /** The document is neither dark nor bright but has nothing legible in it. */
        LOW_CONTRAST,

        /** The document's edge is cut off by the frame. */
        DOCUMENT_CUT_OFF,

        /** No document could be found in the frame at all. */
        DOCUMENT_NOT_DETECTED,

        /** The file is not one of the supported image types. */
        UNSUPPORTED_MIME_TYPE,

        /** The image is smaller than the minimum readable size. */
        IMAGE_TOO_SMALL,

        /** The bytes could not be decoded as an image. */
        UNREADABLE_IMAGE
    }

    /**
     * Assesses an uploaded document image.
     *
     * <p><strong>THE ORDER OF THE CHECKS IS PART OF THE CONTRACT.</strong> The file-type
     * and size checks come first because they are free and they are the ones with no
     * measurement behind them. The image-size check comes before the pixel metrics
     * because a 32-pixel image has no meaningful variance of the Laplacian, and
     * reporting it as "blurry" would be a guess.
     *
     * @param bytes    the uploaded bytes
     * @param mimeType the declared content type
     * @return the assessment
     */
    public Assessment assess(byte[] bytes, String mimeType) {
        if (bytes == null || bytes.length == 0) {
            return failure(QualityFailureReason.UNREADABLE_IMAGE,
                    "the uploaded file is empty.");
        }

        String normalisedMime = normaliseMimeType(mimeType);
        if (!SUPPORTED_MIME_TYPES.contains(normalisedMime)) {
            return failure(QualityFailureReason.UNSUPPORTED_MIME_TYPE,
                    "the file's type is '" + mimeType + "'. The accepted types are "
                            + String.join(", ", SUPPORTED_MIME_TYPES) + ".");
        }

        BufferedImage image = decode(bytes);
        if (image == null) {
            return failure(QualityFailureReason.UNREADABLE_IMAGE,
                    "the file could not be read as an image. It may be damaged, or it may "
                            + "be a HEIC photograph that this server cannot decode — in "
                            + "which case re-taking the photograph as a JPEG will work.");
        }

        // The size check happens inside assessImage, so that a caller holding an
        // already-decoded image cannot skip it.
        return assessImage(image);
    }

    /**
     * Assesses an already-decoded image.
     *
     * <p>Separate from {@link #assess(byte[], String)} so the pixel metrics can be tested
     * against synthetic fixtures without going through an encoder.
     *
     * <p><strong>WHY THE SIZE CHECK IS HERE AND NOT ONLY IN
     * {@link #assess(byte[], String)}.</strong> Because the size check is a property of
     * the IMAGE, not of the byte array. A caller that already holds a decoded image —
     * the OCR path, the auto-crop path, a future caller — must not be able to skip it by
     * arriving through the other door. A 32-pixel image has no meaningful variance of
     * the Laplacian, and reporting it as "blurry" would be a guess: the honest answer is
     * that it is too small to read.
     *
     * @param image the image
     * @return the assessment
     */
    public Assessment assessImage(BufferedImage image) {
        if (image == null) {
            return failure(QualityFailureReason.UNREADABLE_IMAGE,
                    "there was no image to check.");
        }

        if (image.getWidth() < MIN_IMAGE_WIDTH_PX || image.getHeight() < MIN_IMAGE_HEIGHT_PX) {
            return failure(QualityFailureReason.IMAGE_TOO_SMALL,
                    "the image is " + image.getWidth() + "x" + image.getHeight()
                            + " pixels. It must be at least " + MIN_IMAGE_WIDTH_PX + "x"
                            + MIN_IMAGE_HEIGHT_PX + " for the text on the document to be "
                            + "readable.");
        }

        GrayImage gray = toGray(image);

        // -- The detection, which the region metrics depend on -----------------
        Quadrilateral document = detectDocument(gray, thresholds.frame().cannyLowThreshold(),
                thresholds.frame().cannyHighThreshold(),
                thresholds.frame().minDocumentVertices());
        Region region = documentRegion(gray, document);

        // -- The metrics --------------------------------------------------------
        //
        // The blur metric runs on the DOWNSAMPLED image and the others on the DOCUMENT
        // REGION of the original. The blur threshold was calibrated on a full
        // downsampled frame, so it uses the downsampled original rather than the
        // cropped region.
        GrayImage analysis = downsampleToWidth(gray, thresholds.blur().analysisWidth());
        double sharpness = varianceOfLaplacian(analysis);

        double[] exposure = exposure(gray, region);
        double meanExposure = exposure[0];
        double standardDeviation = exposure[1];
        double contrastRatio = meanExposure > 0 ? standardDeviation / meanExposure : 0;

        double glareRatio = glareRatio(gray, region, thresholds.glare().luminanceThreshold());

        // -- The checks, in the order a customer can act on ----------------------
        //
        // 1. BLUR. A blurry photo has no sharp edges, so the detector finds nothing
        //    and the framing check has nothing to check. Reporting "we could not find
        //    your document" for a blurry photo is true and useless; "hold the phone
        //    still" is the fix.
        if (sharpness < thresholds.blur().minVariance()) {
            return failure(QualityFailureReason.BLURRY,
                    "the photograph is too blurry. Hold the phone still and take it again.",
                    sharpness, glareRatio, meanExposure, contrastRatio, document != null);
        }

        // 2. FRAMING. A cut-off document cannot be fixed by better lighting, so it is
        //    checked before the lighting.
        if (document == null) {
            return failure(QualityFailureReason.DOCUMENT_NOT_DETECTED,
                    "no document could be found in the photograph. Make sure the whole "
                            + "document is in the picture.",
                    sharpness, glareRatio, meanExposure, contrastRatio, false);
        }

        if (!isFullyInsideFrame(document, gray)) {
            return failure(QualityFailureReason.DOCUMENT_CUT_OFF,
                    "the edge of the document is cut off. Move the phone back so the whole "
                            + "document is in the picture.",
                    sharpness, glareRatio, meanExposure, contrastRatio, true);
        }

        // 3. GLARE. A reflection is fixed by turning the phone.
        if (glareRatio > thresholds.glare().maxRatio()) {
            return failure(QualityFailureReason.GLARE,
                    "there is a glare on the document. Move the phone or turn it slightly "
                            + "so the light is not reflected off the page.",
                    sharpness, glareRatio, meanExposure, contrastRatio, true);
        }

        // 4. EXPOSURE. The mean before the contrast — the mean is the more specific
        //    diagnosis, and turning the lights on fixes both.
        if (meanExposure < thresholds.exposure().minMean()) {
            return failure(QualityFailureReason.TOO_DARK,
                    "the photograph is too dark. Take it somewhere with more light.",
                    sharpness, glareRatio, meanExposure, contrastRatio, true);
        }

        // The contrast catches what the mean cannot: a photo that is neither dark nor
        // bright but has nothing in it. It is checked BEFORE the "too bright" bound,
        // because a flat white card is above the bright bound AND flat, and "we cannot
        // see any detail on the card" is the diagnosis that helps.
        if (contrastRatio < thresholds.exposure().minContrastRatio()) {
            return failure(QualityFailureReason.LOW_CONTRAST,
                    "there is not enough detail on the document to read it. Try again in "
                            + "better light, with the document flat and fully visible.",
                    sharpness, glareRatio, meanExposure, contrastRatio, true);
        }

        if (meanExposure > thresholds.exposure().maxMean()) {
            return failure(QualityFailureReason.TOO_BRIGHT,
                    "the photograph is too bright. Take it again with less light on the "
                            + "document.",
                    sharpness, glareRatio, meanExposure, contrastRatio, true);
        }

        return new Assessment(true, null, null, sharpness, glareRatio, meanExposure,
                contrastRatio, true);
    }

    // ---------------------------------------------------------------------
    // The image arithmetic. This MIRRORS ekyc-web's src/capture/{image,metrics}.ts.
    // ---------------------------------------------------------------------

    /**
     * A greyscale image.
     *
     * @param width  the width
     * @param height the height
     * @param data   the luminance of each pixel, row-major
     */
    record GrayImage(int width, int height, byte[] data) {

        int at(int x, int y) {
            if (x < 0 || y < 0 || x >= width || y >= height) {
                return 0;
            }
            return data[y * width + x] & 0xFF;
        }
    }

    /**
     * A region of an image, in pixel coordinates.
     */
    record Region(int left, int top, int right, int bottom) {
    }

    /**
     * A point in pixel coordinates.
     */
    record Point(double x, double y) {
    }

    /**
     * The four corners of a detected document.
     */
    record Quadrilateral(Point topLeft, Point topRight, Point bottomRight, Point bottomLeft) {

        List<Point> corners() {
            return List.of(topLeft, topRight, bottomRight, bottomLeft);
        }
    }

    /**
     * Converts an image to greyscale.
     *
     * <p>The luminance is the standard Rec. 601 luma: {@code 0.299 R + 0.587 G + 0.114 B}.
     * It is the weighting that matches human brightness perception, and it is the
     * weighting the browser uses — or the two would measure different things on the
     * same photo.
     */
    static GrayImage toGray(BufferedImage image) {
        int width = image.getWidth();
        int height = image.getHeight();
        byte[] data = new byte[width * height];

        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                int argb = image.getRGB(x, y);
                int alpha = (argb >>> 24) & 0xFF;
                int r = (argb >>> 16) & 0xFF;
                int g = (argb >>> 8) & 0xFF;
                int b = argb & 0xFF;

                // Composite against white. A PNG with transparency, pasted onto a white
                // page, is what the customer sees in the file they upload — and the
                // canvas draws it that way too. Treating a transparent pixel as black
                // would make a document on a white background read as a dark one, and
                // the exposure check would fail a perfectly good capture.
                int compositeR = alpha >= 255 ? r : (r * alpha + 255 * (255 - alpha)) / 255;
                int compositeG = alpha >= 255 ? g : (g * alpha + 255 * (255 - alpha)) / 255;
                int compositeB = alpha >= 255 ? b : (b * alpha + 255 * (255 - alpha)) / 255;

                double luminance = 0.299 * compositeR + 0.587 * compositeG + 0.114 * compositeB;
                data[y * width + x] = (byte) Math.round(luminance);
            }
        }

        return new GrayImage(width, height, data);
    }

    /**
     * The variance of the Laplacian, over the whole image.
     *
     * <p><strong>Why the Laplacian and not a gradient.</strong> The Laplacian responds to
     * second derivatives, so it responds to an EDGE and not to a gentle ramp. A document
     * has edges everywhere: text, the photo, the printed border, the security features.
     * A blurred document has almost none, and its Laplacian variance collapses.
     *
     * <p><strong>Why the VARIANCE and not the mean.</strong> The mean absolute Laplacian
     * of a blurred image is near zero for the same reason — there is no structure. But the
     * variance additionally rewards CONTRAST between the edges and the flat areas, which
     * is what separates a sharp document from a flat grey one.
     *
     * <p><strong>Why the border pixels are excluded.</strong> The Laplacian is computed
     * with a 3x3 neighbourhood, so the outermost pixel ring has no full neighbourhood.
     * Treating those as zero would drag the variance down by however much border there
     * is — and a small downsampled image has proportionally more border, so the metric
     * would quietly depend on the image size.
     */
    static double varianceOfLaplacian(GrayImage image) {
        if (image.width() < 3 || image.height() < 3) {
            return 0;
        }

        double sum = 0;
        double sumSquares = 0;
        long count = 0;

        for (int y = 1; y < image.height() - 1; y++) {
            for (int x = 1; x < image.width() - 1; x++) {
                // The 4-neighbour Laplacian: L = -4c + up + down + left + right. The
                // diagonal terms of the full 8-neighbour kernel are dropped because
                // they double-count the centre pixel's contribution and make the kernel
                // more sensitive to the exact downsample alignment.
                int centre = image.at(x, y);
                double laplacian = -4.0 * centre
                        + image.at(x, y - 1)
                        + image.at(x, y + 1)
                        + image.at(x - 1, y)
                        + image.at(x + 1, y);

                sum += laplacian;
                sumSquares += laplacian * laplacian;
                count++;
            }
        }

        if (count == 0) {
            return 0;
        }

        double mean = sum / count;
        double variance = sumSquares / count - mean * mean;
        // Floating point can push a tiny negative variance to a small negative number.
        return variance > 0 ? variance : 0;
    }

    /**
     * The proportion of pixels above a luminance threshold — the GLARE metric.
     */
    static double glareRatio(GrayImage image, Region region, int luminanceThreshold) {
        int width = region.right() - region.left();
        int height = region.bottom() - region.top();
        if (width <= 0 || height <= 0) {
            return 0;
        }

        int blown = 0;
        for (int y = region.top(); y < region.bottom(); y++) {
            for (int x = region.left(); x < region.right(); x++) {
                if (image.at(x, y) >= luminanceThreshold) {
                    blown++;
                }
            }
        }

        return (double) blown / ((double) width * height);
    }

    /**
     * The mean and the standard deviation of the luminance — the EXPOSURE metric.
     *
     * @return {@code {mean, standardDeviation}}
     */
    static double[] exposure(GrayImage image, Region region) {
        int width = region.right() - region.left();
        int height = region.bottom() - region.top();
        if (width <= 0 || height <= 0) {
            return new double[] {0, 0};
        }

        double sum = 0;
        for (int y = region.top(); y < region.bottom(); y++) {
            for (int x = region.left(); x < region.right(); x++) {
                sum += image.at(x, y);
            }
        }
        double mean = sum / ((double) width * height);

        double sumSquares = 0;
        for (int y = region.top(); y < region.bottom(); y++) {
            for (int x = region.left(); x < region.right(); x++) {
                double difference = image.at(x, y) - mean;
                sumSquares += difference * difference;
            }
        }
        double variance = sumSquares / ((double) width * height);

        return new double[] {mean, variance > 0 ? Math.sqrt(variance) : 0};
    }

    /**
     * Downsamples an image to a target width, preserving the aspect ratio.
     *
     * <p><strong>Why a BOX filter rather than a bilinear one.</strong> This is the blur
     * metric's analysis step, and it exists to average away sensor noise while keeping
     * the structure. A box filter does that with no ringing: a bilinear filter overshoots
     * at high-contrast edges, and the overshoot adds high-frequency energy that the
     * Laplacian then reports as sharpness that is not there.
     */
    static GrayImage downsampleToWidth(GrayImage image, int targetWidth) {
        if (image.width() <= targetWidth || targetWidth <= 0) {
            return image;
        }

        double scale = (double) targetWidth / image.width();
        int targetHeight = Math.max(1, (int) Math.round(image.height() * scale));
        byte[] data = new byte[targetWidth * targetHeight];

        for (int y = 0; y < targetHeight; y++) {
            int sourceTop = (int) Math.floor((double) y * image.height() / targetHeight);
            int sourceBottom = Math.min(image.height(),
                    (int) Math.ceil((double) (y + 1) * image.height() / targetHeight));

            for (int x = 0; x < targetWidth; x++) {
                int sourceLeft = (int) Math.floor((double) x * image.width() / targetWidth);
                int sourceRight = Math.min(image.width(),
                        (int) Math.ceil((double) (x + 1) * image.width() / targetWidth));

                long sum = 0;
                long count = 0;
                for (int sy = sourceTop; sy < sourceBottom; sy++) {
                    for (int sx = sourceLeft; sx < sourceRight; sx++) {
                        sum += image.at(sx, sy);
                        count++;
                    }
                }

                data[y * targetWidth + x] = (byte) (count == 0 ? 0 : Math.round((double) sum / count));
            }
        }

        return new GrayImage(targetWidth, targetHeight, data);
    }

    // ---------------------------------------------------------------------
    // The document detection.
    // ---------------------------------------------------------------------

    /**
     * Finds the document's quadrilateral in an image, or {@code null} when there is none.
     *
     * <p>{@code null} is a legitimate answer, not a failure. The caller falls back to
     * the un-cropped image, because a slightly crooked document beats a failed capture.
     */
    static Quadrilateral detectDocument(
            GrayImage image, int lowThreshold, int highThreshold, int minVertices) {

        GrayImage edges = detectEdges(image, lowThreshold, highThreshold);
        List<Point> component = largestConnectedComponent(edges);
        if (component.size() < minVertices) {
            return null;
        }

        List<Point> hull = convexHull(component);
        if (hull.size() < 4) {
            return null;
        }

        return fourCornersOf(hull);
    }

    /**
     * The edges of an image, by the Canny operator.
     *
     * <p><strong>Why Canny and not a plain gradient threshold.</strong> A plain threshold
     * on the gradient finds every bit of texture in the photo — the grain of the paper,
     * the weave of a shirt, the noise on the lens. The document's outline is a much
     * stronger, much longer contour, and what the detector needs is the OUTLINE, not
     * every edge in the image.
     */
    static GrayImage detectEdges(GrayImage image, int lowThreshold, int highThreshold) {
        int width = image.width();
        int height = image.height();
        byte[] edges = new byte[width * height];
        if (width < 3 || height < 3) {
            return new GrayImage(width, height, edges);
        }

        // -- Step 1: the gradients ---------------------------------------------
        float[] magnitude = new float[width * height];
        float[] direction = new float[width * height];

        for (int y = 1; y < height - 1; y++) {
            for (int x = 1; x < width - 1; x++) {
                double gx = -image.at(x - 1, y) + image.at(x + 1, y)
                        - 2.0 * image.at(x - 1, y - 1) + 2.0 * image.at(x + 1, y - 1)
                        - image.at(x - 1, y + 1) + image.at(x + 1, y + 1);

                double gy = -image.at(x - 1, y - 1)
                        - 2.0 * image.at(x, y - 1) - image.at(x + 1, y - 1)
                        + image.at(x - 1, y + 1) + 2.0 * image.at(x, y + 1)
                        + image.at(x + 1, y + 1);

                int index = y * width + x;
                magnitude[index] = (float) Math.hypot(gx, gy);
                direction[index] = (float) Math.atan2(gy, gx);
            }
        }

        // -- Step 2: non-maximum suppression -----------------------------------
        float[] suppressed = new float[width * height];

        for (int y = 1; y < height - 1; y++) {
            for (int x = 1; x < width - 1; x++) {
                int index = y * width + x;
                float angle = direction[index];

                // The two neighbours along the gradient direction. The angle is
                // quantised into four sectors, and each sector maps to a pair of
                // neighbours — the standard Canny approximation.
                float neighbourA;
                float neighbourB;
                double degrees = ((angle * 180.0) / Math.PI + 180.0) % 180.0;

                if (degrees < 22.5 || degrees >= 157.5) {
                    neighbourA = magnitude[index - 1];
                    neighbourB = magnitude[index + 1];
                } else if (degrees < 67.5) {
                    neighbourA = magnitude[index - width + 1];
                    neighbourB = magnitude[index + width - 1];
                } else if (degrees < 112.5) {
                    neighbourA = magnitude[index - width];
                    neighbourB = magnitude[index + width];
                } else {
                    neighbourA = magnitude[index - width - 1];
                    neighbourB = magnitude[index + width + 1];
                }

                float value = magnitude[index];
                suppressed[index] = value >= neighbourA && value >= neighbourB ? value : 0;
            }
        }

        // -- Step 3: hysteresis -------------------------------------------------
        //
        // A pixel above the high threshold is definitely an edge. A pixel above the low
        // threshold is an edge ONLY if it is connected to one that is. Hysteresis is what
        // removes the texture noise: a grain edge is weak and isolated, and it is
        // dropped; the document's border is strong, and it is kept.
        boolean[] visited = new boolean[width * height];
        int[] stack = new int[width * height];

        for (int index = 0; index < suppressed.length; index++) {
            if (suppressed[index] < highThreshold || visited[index]) {
                continue;
            }

            int stackSize = 0;
            stack[stackSize++] = index;
            visited[index] = true;

            while (stackSize > 0) {
                int current = stack[--stackSize];
                edges[current] = (byte) 255;

                int cx = current % width;
                int cy = current / width;

                for (int dy = -1; dy <= 1; dy++) {
                    for (int dx = -1; dx <= 1; dx++) {
                        if (dx == 0 && dy == 0) {
                            continue;
                        }
                        int nx = cx + dx;
                        int ny = cy + dy;
                        if (nx < 0 || ny < 0 || nx >= width || ny >= height) {
                            continue;
                        }
                        int neighbour = ny * width + nx;
                        if (visited[neighbour]) {
                            continue;
                        }
                        float value = suppressed[neighbour];
                        if (value >= highThreshold
                                || (value >= lowThreshold && value < highThreshold)) {
                            visited[neighbour] = true;
                            stack[stackSize++] = neighbour;
                        }
                    }
                }
            }
        }

        return new GrayImage(width, height, edges);
    }

    /**
     * The largest connected component of the non-zero pixels of an edge image.
     *
     * <p>Eight-connectivity, because a diagonal edge — which is exactly what a tilted
     * document's border is — is not connected under four-connectivity. A document held
     * at 20 degrees would be four separate edges under four-connectivity, and the
     * largest component would be a quarter of the border.
     */
    static List<Point> largestConnectedComponent(GrayImage edges) {
        int width = edges.width();
        int height = edges.height();
        boolean[] visited = new boolean[width * height];
        List<Point> largest = new ArrayList<>();

        int[] stack = new int[width * height];

        for (int start = 0; start < edges.data().length; start++) {
            if (edges.data()[start] == 0 || visited[start]) {
                continue;
            }

            List<Point> component = new ArrayList<>();
            int stackSize = 0;
            stack[stackSize++] = start;
            visited[start] = true;

            while (stackSize > 0) {
                int current = stack[--stackSize];
                int cx = current % width;
                int cy = current / width;
                component.add(new Point(cx, cy));

                for (int dy = -1; dy <= 1; dy++) {
                    for (int dx = -1; dx <= 1; dx++) {
                        if (dx == 0 && dy == 0) {
                            continue;
                        }
                        int nx = cx + dx;
                        int ny = cy + dy;
                        if (nx < 0 || ny < 0 || nx >= width || ny >= height) {
                            continue;
                        }
                        int neighbour = ny * width + nx;
                        if (visited[neighbour] || edges.data()[neighbour] == 0) {
                            continue;
                        }
                        visited[neighbour] = true;
                        stack[stackSize++] = neighbour;
                    }
                }
            }

            if (component.size() > largest.size()) {
                largest = component;
            }
        }

        return largest;
    }

    /**
     * The convex hull of a set of points, by Andrew's monotone chain.
     *
     * <p>The hull of the document's edge pixels is the document's OUTLINE. The hull of a
     * rectangle's pixels is the rectangle — the corners come out exactly, because a
     * corner is an extreme point in both directions and the chain keeps it.
     */
    static List<Point> convexHull(List<Point> points) {
        if (points.size() < 3) {
            return new ArrayList<>(points);
        }

        List<Point> sorted = new ArrayList<>(points);
        sorted.sort((a, b) -> {
            int byX = Double.compare(a.x(), b.x());
            return byX != 0 ? byX : Double.compare(a.y(), b.y());
        });

        List<Point> lower = new ArrayList<>();
        for (Point point : sorted) {
            while (lower.size() >= 2
                    && cross(lower.get(lower.size() - 2), lower.get(lower.size() - 1), point) <= 0) {
                lower.remove(lower.size() - 1);
            }
            lower.add(point);
        }

        List<Point> upper = new ArrayList<>();
        for (int i = sorted.size() - 1; i >= 0; i--) {
            Point point = sorted.get(i);
            while (upper.size() >= 2
                    && cross(upper.get(upper.size() - 2), upper.get(upper.size() - 1), point) <= 0) {
                upper.remove(upper.size() - 1);
            }
            upper.add(point);
        }

        lower.remove(lower.size() - 1);
        upper.remove(upper.size() - 1);
        lower.addAll(upper);
        return lower;
    }

    private static double cross(Point o, Point a, Point b) {
        return (a.x() - o.x()) * (b.y() - o.y()) - (a.y() - o.y()) * (b.x() - o.x());
    }

    /**
     * Reduces a convex hull to its four corners.
     *
     * <p><strong>Why the corners are picked by AREA and not by extreme projection.</strong>
     * A convex hull of a document's edge pixels has one vertex at (or very near) each
     * corner of the document, and some number of extra vertices along the edges. The area
     * criterion has no failure mode that a turn-angle criterion has: a one-pixel wobble
     * in a straight edge produces two vertices with a sharp turn between them, and those
     * can be sharper than a real corner that the edge detector rounded off — but a wobble
     * along an edge barely changes the enclosed area, while a wrong corner changes it a
     * lot.
     */
    static Quadrilateral fourCornersOf(List<Point> hull) {
        if (hull.size() == 4) {
            return toQuadrilateral(hull);
        }
        if (hull.size() < 4) {
            return null;
        }

        List<Point> candidates = extremeVertices(hull);
        if (candidates.size() < 4) {
            return null;
        }

        List<Point> best = null;
        double bestArea = -1;

        for (int a = 0; a < candidates.size() - 3; a++) {
            for (int b = a + 1; b < candidates.size() - 2; b++) {
                for (int c = b + 1; c < candidates.size() - 1; c++) {
                    for (int d = c + 1; d < candidates.size(); d++) {
                        List<Point> combination =
                                List.of(candidates.get(a), candidates.get(b),
                                        candidates.get(c), candidates.get(d));
                        double area = polygonAreaOf(combination);
                        if (area > bestArea) {
                            bestArea = area;
                            best = combination;
                        }
                    }
                }
            }
        }

        return best == null ? null : toQuadrilateral(best);
    }

    /**
     * The hull vertices that are extreme in at least one direction.
     *
     * <p>A corner of the document is the topmost, bottommost, leftmost or rightmost
     * point of the hull — always, because it is the meeting of two straight edges. A
     * vertex in the middle of an edge is none of those.
     */
    static List<Point> extremeVertices(List<Point> hull) {
        double minX = Double.POSITIVE_INFINITY;
        double maxX = Double.NEGATIVE_INFINITY;
        double minY = Double.POSITIVE_INFINITY;
        double maxY = Double.NEGATIVE_INFINITY;

        for (Point point : hull) {
            minX = Math.min(minX, point.x());
            maxX = Math.max(maxX, point.x());
            minY = Math.min(minY, point.y());
            maxY = Math.max(maxY, point.y());
        }

        List<Point> extremes = new ArrayList<>();
        for (Point point : hull) {
            if (point.x() == minX || point.x() == maxX
                    || point.y() == minY || point.y() == maxY) {
                extremes.add(point);
            }
        }
        return extremes;
    }

    /**
     * The area of a quadrilateral, by the shoelace formula.
     */
    static double polygonAreaOf(List<Point> points) {
        if (points.size() < 3) {
            return 0;
        }
        double sum = 0;
        for (int i = 0; i < points.size(); i++) {
            Point current = points.get(i);
            Point next = points.get((i + 1) % points.size());
            sum += current.x() * next.y() - next.x() * current.y();
        }
        return Math.abs(sum) / 2;
    }

    /**
     * Puts four corners into the top-left, top-right, bottom-right, bottom-left order.
     *
     * <p><strong>WHY THE CYCLIC SORT AROUND THE CENTROID.</strong> Once the four corners
     * are known, they have to be put in the order they go AROUND the shape. Sorting by
     * angle around the centroid gives that order directly. Any other method has to work
     * out which pairs are adjacent and which are opposite, which is exactly the part
     * that goes wrong.
     *
     * <p><strong>WHY THE ROTATION IS CHOSEN BY THE TOP EDGE'S MIDPOINT.</strong> A cyclic
     * sort gives four rotations of the same cycle. The longest edge is NOT the right
     * rule: for an identity card the long edges are the two horizontal ones, and the
     * longest of them could be either the top or the bottom. A card photographed upside
     * down would then be rectified upside down, and the OCR would read a card that is
     * the right way up in the picture but the wrong way up in the output. The midpoint
     * rule cannot be fooled that way.
     */
    static Quadrilateral toQuadrilateral(List<Point> corners) {
        double centreX = 0;
        double centreY = 0;
        for (Point corner : corners) {
            centreX += corner.x() / corners.size();
            centreY += corner.y() / corners.size();
        }

        List<Point> ordered = new ArrayList<>(corners);
        // The comparator captures the centre, so the accumulator variables cannot be
        // reused directly — a lambda may only capture an effectively-final value.
        final double cx = centreX;
        final double cy = centreY;
        ordered.sort((a, b) -> Double.compare(
                Math.atan2(a.y() - cy, a.x() - cx),
                Math.atan2(b.y() - cy, b.x() - cx)));

        // The cyclic order runs counter-clockwise in image coordinates (y grows
        // downwards), so the edges may need reversing to put the left-hand end first.
        int topEdgeIndex = 0;
        double highestMidpoint = Double.POSITIVE_INFINITY;
        for (int i = 0; i < ordered.size(); i++) {
            Point from = ordered.get(i);
            Point to = ordered.get((i + 1) % ordered.size());
            double midpointY = (from.y() + to.y()) / 2;
            if (midpointY < highestMidpoint) {
                highestMidpoint = midpointY;
                topEdgeIndex = i;
            }
        }

        Point topFrom = ordered.get(topEdgeIndex);
        Point topTo = ordered.get((topEdgeIndex + 1) % ordered.size());

        // The bottom edge is the one OPPOSITE the top edge — the edge that shares no
        // corner with it.
        Point bottomFrom = null;
        Point bottomTo = null;
        for (int i = 0; i < ordered.size(); i++) {
            Point from = ordered.get(i);
            Point to = ordered.get((i + 1) % ordered.size());
            boolean sharesCorner = from == topFrom || from == topTo
                    || to == topFrom || to == topTo;
            if (!sharesCorner) {
                bottomFrom = from;
                bottomTo = to;
                break;
            }
        }
        if (bottomFrom == null || bottomTo == null) {
            return null;
        }

        boolean topGoesLeftToRight = topFrom.x() <= topTo.x();
        Point topLeft = topGoesLeftToRight ? topFrom : topTo;
        Point topRight = topGoesLeftToRight ? topTo : topFrom;

        boolean bottomGoesLeftToRight = bottomFrom.x() <= bottomTo.x();
        Point bottomLeft = bottomGoesLeftToRight ? bottomFrom : bottomTo;
        Point bottomRight = bottomGoesLeftToRight ? bottomTo : bottomFrom;

        return new Quadrilateral(topLeft, topRight, bottomRight, bottomLeft);
    }

    /**
     * The region the document occupies, or the whole image when no document was
     * detected.
     */
    static Region documentRegion(GrayImage image, Quadrilateral document) {
        if (document == null) {
            return new Region(0, 0, image.width(), image.height());
        }

        int left = (int) Math.floor(Math.min(document.topLeft().x(), document.bottomLeft().x()));
        int top = (int) Math.floor(Math.min(document.topLeft().y(), document.topRight().y()));
        int right = (int) Math.ceil(Math.max(document.topRight().x(), document.bottomRight().x()));
        int bottom = (int) Math.ceil(Math.max(document.bottomLeft().y(), document.bottomRight().y()));

        return new Region(left, top, right, bottom);
    }

    /**
     * Whether the detected document is fully inside the frame.
     *
     * <p><strong>WHY THE CORNER CHECK ALONE IS NOT ENOUGH.</strong> A corner outside the
     * frame is by definition a cut-off edge, but a cut-off corner is exactly what the
     * detector CANNOT see: the edge of a document that runs off the picture is not a
     * corner, it is a line running to the border of the image. So the corner check only
     * catches a document whose corner is detected near the edge, and a document that has
     * been cut in half is detected as a shape whose visible boundary lies flat against
     * the frame.
     *
     * <p><strong>So the framing check has two parts.</strong> The corners must be inside
     * the frame with a margin, AND the document's boundary must not RUN ALONG the
     * frame's border.
     */
    boolean isFullyInsideFrame(Quadrilateral document, GrayImage image) {
        int inset = thresholds.frame().minCornerInset();

        for (Point corner : document.corners()) {
            if (corner.x() < inset
                    || corner.y() < inset
                    || corner.x() > image.width() - 1 - inset
                    || corner.y() > image.height() - 1 - inset) {
                return false;
            }
        }

        // The document must also cover enough of the frame. A detection that found a
        // small rectangle somewhere in a photograph of a document is not a detection of
        // the document, and accepting it would pass a capture of a document held far
        // away.
        double area = polygonAreaOf(document.corners());
        double frameArea = (double) image.width() * image.height();
        if (frameArea == 0 || area / frameArea < thresholds.frame().minAreaRatio()) {
            return false;
        }

        return !runsAlongFrameBorder(document.corners(), image);
    }

    /**
     * Whether the document's boundary runs along the frame's border.
     *
     * <p>For each of the four sides of the detected quadrilateral, it asks whether the
     * side lies against the edge of the picture. A cut-off document's cut edge is a line,
     * and it lies flat against the frame. Its corners are the two points where that line
     * meets the frame, and those corners ARE inside the picture — so the corner check
     * passes and the framing is wrong. That is exactly the failure this catches.
     */
    boolean runsAlongFrameBorder(List<Point> corners, GrayImage image) {
        int inset = thresholds.frame().minCornerInset();

        // The fraction of a side that must lie against the border for the side to count
        // as cut off. A side that is merely CLOSE to the border is not cut off.
        double requiredFraction = 0.5;

        for (int i = 0; i < corners.size(); i++) {
            Point from = corners.get(i);
            Point to = corners.get((i + 1) % corners.size());

            double length = Math.hypot(to.x() - from.x(), to.y() - from.y());
            if (length == 0) {
                continue;
            }

            int samples = Math.max(2, (int) Math.ceil(length));
            int against = 0;

            for (int s = 0; s <= samples; s++) {
                double t = (double) s / samples;
                double x = from.x() + (to.x() - from.x()) * t;
                double y = from.y() + (to.y() - from.y()) * t;

                boolean touchesLeft = x <= inset;
                boolean touchesRight = x >= image.width() - 1 - inset;
                boolean touchesTop = y <= inset;
                boolean touchesBottom = y >= image.height() - 1 - inset;

                if (touchesLeft || touchesRight || touchesTop || touchesBottom) {
                    against++;
                }
            }

            if (against / (double) (samples + 1) >= requiredFraction) {
                return true;
            }
        }

        return false;
    }

    // ---------------------------------------------------------------------
    // Helpers.
    // ---------------------------------------------------------------------

    /**
     * Decodes the bytes into an image, or returns {@code null} when they are not a
     * decodable image.
     */
    private static BufferedImage decode(byte[] bytes) {
        try {
            BufferedImage image = ImageIO.read(new ByteArrayInputStream(bytes));
            if (image == null) {
                return null;
            }
            // ImageIO can produce an image with an alpha channel; the greyscale
            // conversion composites it against white either way, so there is nothing to
            // normalise here.
            return image;
        } catch (IOException e) {
            return null;
        }
    }

    /**
     * Normalises a MIME type for the whitelist check.
     *
     * <p>Lower-cased, and with any parameters (such as {@code ; charset=...}) stripped.
     * A browser sends {@code image/jpeg}; a hand-written client might send
     * {@code IMAGE/JPEG}, and it should not be refused for its casing.
     */
    private static String normaliseMimeType(String mimeType) {
        if (mimeType == null) {
            return "";
        }
        String normalised = mimeType.trim().toLowerCase(java.util.Locale.ROOT);
        int parameterStart = normalised.indexOf(';');
        if (parameterStart >= 0) {
            normalised = normalised.substring(0, parameterStart).trim();
        }
        return normalised;
    }

    private Assessment failure(QualityFailureReason reason, String detail) {
        return failure(reason, detail, 0, 0, 0, 0, false);
    }

    private Assessment failure(
            QualityFailureReason reason,
            String detail,
            double sharpness,
            double glareRatio,
            double meanExposure,
            double contrastRatio,
            boolean documentDetected) {
        return new Assessment(false, reason, detail, sharpness, glareRatio, meanExposure,
                contrastRatio, documentDetected);
    }
}
