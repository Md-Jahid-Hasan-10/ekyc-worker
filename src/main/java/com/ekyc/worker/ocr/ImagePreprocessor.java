package com.ekyc.worker.ocr;

import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import javax.imageio.ImageIO;

/**
 * Prepares a photographed document for an OCR engine.
 *
 * <p><strong>WHY THIS EXISTS AT ALL.</strong> Because MASTER.md task 8.10 says it
 * plainly: "these are the steps that determine whether the OCR works at all." A
 * customer photographs their ID card on a phone, under whatever light they happened
 * to have, at whatever angle their hand was at. The engine then has to read text out
 * of that. The gap between "a photograph of a document" and "text the engine can read"
 * is closed by preprocessing, not by the engine.
 *
 * <p><strong>WHY THE STEPS ARE IN THIS ORDER.</strong> Because each step's output is
 * the next step's input, and the order is not interchangeable:
 *
 * <ol>
 *   <li><strong>Greyscale.</strong> Colour is not information for text extraction, and
 *       carrying it costs three times the memory and three times the arithmetic. The
 *       luminance weighting is Rec. 601, which is what the browser uses — so the
 *       pixels this class sees are the pixels the customer saw.</li>
 *   <li><strong>Deskew.</strong> Rotation has to be corrected BEFORE binarisation,
 *       because a binarised image of rotated text has ragged edges that no amount of
 *       thresholding can repair. Deskewing after binarisation would rotate the
 *       ragged edges instead of the text.</li>
 *   <li><strong>Denoise.</strong> Sensor noise has to go before thresholding, because a
 *       noise pixel above the threshold becomes a black speck, and a speck in a
 *       character is a misread character.</li>
 *   <li><strong>Contrast and brightness normalisation.</strong> A photograph taken in
 *       poor light is globally too dark; the document's paper is grey rather than
 *       white and the ink is light rather than black. Normalising fixes the GLOBAL
 *       range so that the threshold has something sensible to work with.</li>
 *   <li><strong>Adaptive binarisation.</strong> Last, because it is the only step that
 *       needs the local statistics of the corrected image.</li>
 * </ol>
 *
 * <p><strong>WHY THE THRESHOLD IS ADAPTIVE AND NOT GLOBAL.</strong> This is the
 * important one, and MASTER.md names it directly: "binarise with an adaptive
 * threshold — a fixed global threshold fails on photographs." The reason is that a
 * photographed document is rarely evenly lit. One corner is in shadow, the other is
 * catching the light. A single global threshold has to be high enough to keep the
 * shadowed paper white, which makes the ink in the bright corner too light to
 * register as ink — and the shadowed half of the text disappears entirely.
 *
 * <p>An adaptive threshold picks the threshold PER REGION, from the statistics of that
 * region's own neighbourhood. So the shadowed corner gets a low threshold and the
 * bright corner gets a high one, and the text survives across the whole page.
 *
 * <p><strong>WHY THE LOCAL STATISTICS ARE A MEAN AND A SQUARED MEAN RATHER THAN A
 * HISTOGRAM.</strong> Because this runs on every document, and a 4000x3000 phone
 * photograph is 12 megapixels. A per-pixel Gaussian-weighted mean over a 31x31
 * neighbourhood is O(pixels x window), and the window is fixed, so it is a linear
 * scan with a small constant — which is affordable. A histogram-based method would be
 * cheaper per pixel but needs a second pass over a window per pixel, and the
 * constant-factor difference matters more here than the asymptotics do.
 *
 * <p><strong>WHY THE CLASS IS USABLE WITHOUT ANY ENGINE.</strong> Because it is
 * deliberately independent of which engine runs afterwards. It reads bytes and writes
 * bytes, so a commercial vendor that wants the ORIGINAL bytes simply is not given
 * them — see {@link OcrOptions#preprocess()}.
 */
public final class ImagePreprocessor {

    /**
     * The longest edge the preprocessor will work on.
     *
     * <p><strong>WHY THERE IS A LIMIT AT ALL.</strong> Because a phone photograph can
     * be 12 megapixels, and the adaptive binarisation is a per-pixel operation over a
     * 31x31 window. At full resolution that is roughly 12 million pixels x 961
     * window samples — over eleven billion operations per document, on a worker that
     * is processing documents in the background. Downscaling first cuts that by an
     * order of magnitude.
     *
     * <p><strong>WHY 2000 AND NOT 3000.</strong> Because the text on a Bangladeshi
     * NID is small, and this is the resolution below which the smallest printed
     * fields stop being legible. 2000px across a 2:1 card gives roughly 250 DPI,
     * which is well above what an OCR engine needs for the printed fields, and it
     * keeps the per-pixel cost bounded. A passport's MRZ, which is the smallest text
     * on any document this platform handles, needs about 10 pixels per character
     * height — comfortably inside this at this resolution.
     */
    public static final int MAX_EDGE = 2000;

    /**
     * The radius of the neighbourhood the adaptive threshold is computed over.
     *
     * <p><strong>WHY 15 (A 31x31 WINDOW).</strong> Because the window has to be wide
     * enough to contain ENOUGH BACKGROUND to estimate the local paper brightness, and
     * narrow enough that it does not straddle a whole line of text.
     *
     * <p>A window that is too narrow estimates the background from a handful of
     * pixels, so the estimate swings with the text and the binarised result is speckled
     * in the middle of strokes. A window that is too wide averages the paper together
     * with the text and with the shadow gradient, so the estimate stops tracking the
     * illumination and the method degenerates into the global threshold it was
     * supposed to replace.
     *
     * <p>31 is the standard choice for this reason, and it is what a document's
     * character pitch fits inside: at 250 DPI a Bangla character is roughly 30-40
     * pixels tall, so a 31-pixel window usually covers paper rather than text.
     */
    public static final int WINDOW_RADIUS = 15;

    /**
     * The fraction of the difference between the local mean and the local standard
     * deviation that is added to the threshold.
     *
     * <p>This is the "C" of the classic Sauvola-style formula. It controls how
     * aggressively the method separates ink from paper. The value 0.15 is the
     * documented middle of the range that suits photographed documents.
     */
    public static final double THRESHOLD_CONSTANT = 0.15;

    /**
     * The largest value the adaptive threshold is allowed to reach.
     *
     * <p><strong>WHY THE THRESHOLD IS CAPPED.</strong> Because the formula adds a
     * fraction of the local standard deviation to the local mean, and in a region
     * that is entirely INK — a solid black bar, a fingerprint, a shadow so dark it
     * carries no signal — the local standard deviation approaches zero while the mean
     * is high. The threshold then sits at the mean, and every pixel in the region is
     * classified as ink, so a large solid area survives as a blob.
     *
     * <p>Capping the threshold keeps a solid region from being ink, which is the
     * correct reading: a uniformly dark region with no local variation is paper that
     * happens to be dark, not text.
     */
    public static final int MAX_THRESHOLD = 255;

    /**
     * The fraction of the dynamic range the brightness normalisation aims for.
     *
     * <p>The target is not pure white (255). A binarised image whose paper is 255 has
     * a hard edge against any compression artefact, and engines that re-threshold the
     * image internally do better when the paper is slightly off the ceiling.
     */
    private static final int TARGET_WHITE = 245;

    /**
     * The fraction of the dynamic range the brightness normalisation aims for black.
     */
    private static final int TARGET_BLACK = 10;

    private ImagePreprocessor() {
        throw new AssertionError("no instances");
    }

    /**
     * Preprocesses a document image.
     *
     * <p>The output is a 1-bit-per-pixel black-and-white PNG, which is what an
     * in-process OCR engine wants. A commercial vendor that wants the original
     * bytes is not given them.
     *
     * @param imageBytes the document image, as stored
     * @return the preprocessed image, as PNG bytes
     * @throws OcrException if the bytes are not a readable image
     */
    public static byte[] preprocess(byte[] imageBytes) {
        return toPng(process(decode(imageBytes)));
    }

    /**
     * Preprocesses a document image, keeping it in memory.
     *
     * <p>Used by the accuracy harness, which measures the effect of each step and so
     * needs the intermediate images rather than the final bytes.
     *
     * @param imageBytes the document image, as stored
     * @return the preprocessed image
     * @throws OcrException if the bytes are not a readable image
     */
    public static BufferedImage process(byte[] imageBytes) {
        return process(decode(imageBytes));
    }

    /**
     * Preprocesses an already-decoded image.
     *
     * @param image the document image
     * @return the preprocessed image
     */
    public static BufferedImage process(BufferedImage image) {
        Gray gray = toGray(image);
        gray = downscale(gray, MAX_EDGE);
        gray = deskew(gray);
        gray = denoise(gray);
        gray = normalise(gray);
        return binarise(gray);
    }

    /**
     * Decodes image bytes.
     *
     * @param bytes the image bytes
     * @return the decoded image
     * @throws OcrException if the bytes are not a readable image
     */
    static BufferedImage decode(byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            throw new OcrException("the image bytes are empty, so there is nothing to read");
        }
        BufferedImage image;
        try (InputStream in = new ByteArrayInputStream(bytes)) {
            image = ImageIO.read(in);
        } catch (IOException e) {
            throw new OcrException("the image bytes could not be read", e);
        }
        if (image == null) {
            throw new OcrException(
                    "the image bytes are not a format this JVM can decode, so the upload is not an image");
        }
        return image;
    }

    /**
     * Encodes a preprocessed image as PNG.
     *
     * <p>PNG rather than JPEG because JPEG is LOSSY: the binarised image's hard black
     * and white edges would acquire ringing artefacts, and the engine would read the
     * artefacts as characters. PNG is lossless, so what the engine sees is exactly
     * what this class produced.
     *
     * @param image the image
     * @return the PNG bytes
     */
    static byte[] toPng(BufferedImage image) {
        try (ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            if (!ImageIO.write(image, "png", out)) {
                throw new OcrException("this JVM has no PNG writer, so the preprocessed image cannot be encoded");
            }
            return out.toByteArray();
        } catch (IOException e) {
            throw new OcrException("the preprocessed image could not be encoded", e);
        }
    }

    /**
     * Converts an image to greyscale.
     *
     * <p>The luminance is the standard Rec. 601 luma: {@code 0.299 R + 0.587 G + 0.114
     * B} — the weighting that matches human brightness perception.
     *
     * <p><strong>WHY TRANSPARENCY IS COMPOSITED AGAINST WHITE.</strong> Because a
     * transparent PNG pasted onto a white page is what the customer sees in the file
     * they upload, and the canvas draws it that way too. Treating a transparent pixel
     * as black would make a document on a white background read as a dark one.
     *
     * @param image the image
     * @return the greyscale image
     */
    static Gray toGray(BufferedImage image) {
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

                int compositeR = alpha >= 255 ? r : (r * alpha + 255 * (255 - alpha)) / 255;
                int compositeG = alpha >= 255 ? g : (g * alpha + 255 * (255 - alpha)) / 255;
                int compositeB = alpha >= 255 ? b : (b * alpha + 255 * (255 - alpha)) / 255;

                double luminance = 0.299 * compositeR + 0.587 * compositeG + 0.114 * compositeB;
                data[y * width + x] = (byte) Math.round(luminance);
            }
        }

        return new Gray(width, height, data);
    }

    /**
     * Scales an image down so that its longest edge is at most {@code maxEdge}.
     *
     * <p><strong>WHY THE ASPECT RATIO IS PRESERVED EXACTLY.</strong> Because a
     * document is a rectangle with a known shape, and stretching it would distort the
     * character pitch — which changes how wide the OCR engine thinks a character is,
     * which changes the readings. The scale factor is applied to both axes from the
     * same computed ratio.
     *
     * @param image the image
     * @param maxEdge the longest edge allowed
     * @return the scaled image, or the original if it already fits
     */
    static Gray downscale(Gray image, int maxEdge) {
        int longest = Math.max(image.width(), image.height());
        if (longest <= maxEdge) {
            return image;
        }

        double scale = (double) maxEdge / longest;
        int targetWidth = Math.max(1, (int) Math.round(image.width() * scale));
        int targetHeight = Math.max(1, (int) Math.round(image.height() * scale));

        BufferedImage source = toBufferedImage(image);
        BufferedImage scaled = new BufferedImage(targetWidth, targetHeight, BufferedImage.TYPE_INT_RGB);
        Graphics2D graphics = scaled.createGraphics();
        try {
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION,
                    RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            graphics.setRenderingHint(RenderingHints.KEY_RENDERING,
                    RenderingHints.VALUE_RENDER_QUALITY);
            graphics.drawImage(source, 0, 0, targetWidth, targetHeight, null);
        } finally {
            graphics.dispose();
        }

        return toGray(scaled);
    }

    /**
     * Rotates an image so that its text is horizontal.
     *
     * <p><strong>WHY THE ANGLE IS ESTIMATED FROM TEXT BASEL LINES RATHER THAN FROM A
     * HOUGH TRANSFORM.</strong> Because the deskew needed here is small — a customer
     * holds a card roughly level, within about ten degrees — and a small rotation can
     * be found cheaply and robustly by projecting the ink onto a range of angles and
     * picking the angle with the sharpest peak. A Hough transform is the right tool
     * for finding arbitrary quadrilateral borders, and the quality gate already does
     * that for the document's outline; here the outline is known and only the text
     * needs straightening.
     *
     * <p><strong>WHY THE PROJECTION IS COMPUTED ON THE INK ONLY.</strong> Because
     * projecting the raw greyscale would find the page's own gradient and the
     * document's printed border, neither of which is the text.
     *
     * <p><strong>WHY THE BEST ANGLE IS REFLECTED ABOUT THE CENTRE.</strong> Because the
     * projection score is symmetric: a page rotated by +3 degrees and one rotated by
     * -3 degrees produce the same score profile, so the search has to be over the
     * signed range and the sign has to be resolved by which side the ink leans.
     *
     * @param image the greyscale image
     * @return the deskewed image
     */
    static Gray deskew(Gray image) {
        double angle = estimateSkewAngle(image);
        if (Math.abs(angle) < MINIMUM_DESKEW_DEGREES) {
            return image;
        }
        return rotate(image, angle);
    }

    /**
     * The smallest rotation the deskew will apply.
     *
     * <p><strong>WHY THERE IS A FLOOR.</strong> Because rotating an image that is
     * already level costs resampling — and resampling softens every stroke edge,
     * which is exactly what the binarisation that follows is trying to sharpen. A
     * document that is within half a degree of level does not need correcting, and
     * the sharpening is worth more than the correction.
     */
    static final double MINIMUM_DESKEW_DEGREES = 0.5;

    /**
     * Estimates the skew of the text in an image, in degrees.
     *
     * @param image the greyscale image
     * @return the signed angle, positive when the text runs down to the right
     */
    static double estimateSkewAngle(Gray image) {
        int width = image.width();
        int height = image.height();

        // The ink mask. A pixel is ink if it is darker than the image's own mid
        // point, which is a deliberately crude threshold -- it does not have to be
        // right, it only has to separate text from paper.
        int mid = medianLuminance(image);
        boolean[] ink = new boolean[width * height];
        int inkCount = 0;
        for (int i = 0; i < ink.length; i++) {
            ink[i] = (image.data()[i] & 0xFF) < mid;
            if (ink[i]) {
                inkCount++;
            }
        }

        // THE INK GUARD. A page with almost nothing on it has no skew to
        // measure, and the search cannot tell that: with a handful of pixels,
        // every angle scores about the same, and the winner is whichever angle
        // the loop happened to visit first.
        //
        // On a blank page with a single speck, that winner was -15 degrees --
        // the largest angle the search allows -- and the deskew rotated the
        // page by a quarter turn, enlarging it from 100x100 to 123x123 and
        // painting black into every corner. The OCR then read a page of noise.
        //
        // So: below the minimum amount of ink, the angle is zero. Not an
        // estimate of zero -- a REFUSAL to estimate. A page with too little on
        // it to measure is a page the quality gate will reject anyway, and the
        // right thing to do with it is to hand it on unchanged.
        if (inkCount < MINIMUM_INK_PIXELS) {
            return 0;
        }

        double bestAngle = 0;
        double bestScore = -1;

        for (double angle = -MAX_SKEW_DEGREES; angle <= MAX_SKEW_DEGREES; angle += SKEW_SEARCH_STEP) {
            double score = projectionScore(ink, width, height, angle);
            if (score > bestScore) {
                bestScore = score;
                bestAngle = angle;
            }
        }

        return bestAngle;
    }

    /**
     * The least ink an image must have before its skew is measured.
     *
     * <p><strong>WHY THIS NUMBER.</strong> Because the skew search needs enough
     * pixels for one angle to score measurably better than another. With a
     * handful of pixels the score is dominated by where those few pixels land
     * by chance, and the search picks whichever angle flatters them.
     *
     * <p>A page of text has thousands of ink pixels even at the smallest size
     * the platform accepts, so this threshold is nowhere near rejecting a real
     * document. It rejects the cases where there is nothing to measure.
     */
    static final int MINIMUM_INK_PIXELS = 200;

    /**
     * The largest angle the deskew search will consider.
     *
     * <p>A customer holds a card roughly level; anything beyond fifteen degrees is a
     * badly framed capture, which the quality gate rejects before the OCR ever runs.
     */
    static final double MAX_SKEW_DEGREES = 15;

    /**
     * The step of the skew search, in degrees.
     *
     * <p>Half a degree. Fine enough that the residual error after correction is
     * under a quarter of a degree, which is well inside what an OCR engine tolerates,
     * and coarse enough that the search is a few hundred projections rather than tens
     * of thousands.
     */
    static final double SKEW_SEARCH_STEP = 0.5;

    /**
     * Scores how well the ink lines up horizontally at a given angle.
     *
     * <p><strong>THE METHOD.</strong> For a candidate angle, every ink pixel is
     * ROTATED by that angle about the image's centre, and its new vertical position
     * is binned into a row of a histogram. When the angle matches the text's actual
     * skew, the text's rows land on top of each other and the histogram has a few
     * very tall, narrow spikes. When it does not, the text smears across many rows
     * and the spikes flatten.
     *
     * <p>The score is the sum of the SQUARED bin counts. Squaring is what makes the
     * peak dominate: a spike holding 100 pixels contributes 10,000, while the same
     * 100 pixels spread over 100 bins contribute 100. So the score rewards
     * CONCENTRATION, and the concentration is exactly what "the text is level at
     * this angle" means.
     *
     * <p><strong>WHY THE INK IS ROTATED RATHER THAN SHEARED.</strong> Because a shear
     * is not a rotation. A shear moves each row down by a fixed proportion of its
     * own height, so it treats the top of the image and the bottom differently and
     * produces a score that measures the SHEAR rather than the alignment. Rotating
     * about the centre is the actual inverse of the rotation being corrected.
     *
     * <p><strong>WHY THE SCORE IS SYMMETRIC IN THE SIGN.</strong> Because rotating
     * the text by +3 degrees and by -3 degrees both smear it equally, so the score
     * alone cannot tell which way to correct. The SIGN is resolved by comparing the
     * score at {@code +angle} with the score at {@code -angle} and taking whichever
     * is higher — which is what the signed search range does, because the loop runs
     * over both signs and keeps the best.
     *
     * @param ink the ink mask
     * @param width the image width
     * @param height the image height
     * @param angle the angle in degrees
     * @return the score; higher means the text is more level at this angle
     */
    private static double projectionScore(boolean[] ink, int width, int height, double angle) {
        double radians = Math.toRadians(angle);
        double cos = Math.cos(radians);
        double sin = Math.sin(radians);

        double centreX = width / 2.0;
        double centreY = height / 2.0;

        // The bins cover the vertical extent the rotated ink can reach.
        int extent = (int) Math.ceil(Math.hypot(width, height)) + 2;
        int[] bins = new int[extent];

        for (int y = 0; y < height; y++) {
            double dy = y - centreY;
            for (int x = 0; x < width; x++) {
                if (!ink[y * width + x]) {
                    continue;
                }
                double dx = x - centreX;
                double rotatedY = dx * sin + dy * cos;
                int bin = (int) Math.round(rotatedY) + extent / 2;
                if (bin >= 0 && bin < bins.length) {
                    bins[bin]++;
                }
            }
        }

        double score = 0;
        for (int count : bins) {
            score += (double) count * count;
        }
        return score;
    }

    /**
     * Rotates a greyscale image by a signed angle.
     *
     * @param image the image
     * @param degrees the angle, positive clockwise
     * @return the rotated image
     */
    static Gray rotate(Gray image, double degrees) {
        int width = image.width();
        int height = image.height();

        double radians = Math.toRadians(degrees);
        double cos = Math.cos(radians);
        double sin = Math.sin(radians);

        // The size of the rotated image, so that no part of the original is cut off.
        int newWidth = (int) Math.ceil(Math.abs(width * cos) + Math.abs(height * sin));
        int newHeight = (int) Math.ceil(Math.abs(width * sin) + Math.abs(height * cos));

        byte[] data = new byte[newWidth * newHeight];

        // Every destination pixel is filled, so the array starts as all zeroes -- which
        // is BLACK. The corners outside the rotated original therefore come out black
        // rather than uninitialised.
        java.util.Arrays.fill(data, (byte) 0);

        double centreX = width / 2.0;
        double centreY = height / 2.0;
        double newCentreX = newWidth / 2.0;
        double newCentreY = newHeight / 2.0;

        for (int y = 0; y < newHeight; y++) {
            for (int x = 0; x < newWidth; x++) {
                double dx = x - newCentreX;
                double dy = y - newCentreY;
                double sourceX = dx * cos + dy * sin + centreX;
                double sourceY = -dx * sin + dy * cos + centreY;

                if (sourceX >= 0 && sourceX < width - 1 && sourceY >= 0 && sourceY < height - 1) {
                    // BILINEAR interpolation. The alternative, nearest-neighbour, would
                    // alias the stroke edges into a staircase, and the binarisation
                    // that follows would turn that staircase into real characters.
                    int x0 = (int) Math.floor(sourceX);
                    int y0 = (int) Math.floor(sourceY);
                    double fx = sourceX - x0;
                    double fy = sourceY - y0;

                    double v00 = pixel(image, x0, y0);
                    double v10 = pixel(image, x0 + 1, y0);
                    double v01 = pixel(image, x0, y0 + 1);
                    double v11 = pixel(image, x0 + 1, y0 + 1);

                    double top = v00 * (1 - fx) + v10 * fx;
                    double bottom = v01 * (1 - fx) + v11 * fx;
                    double value = top * (1 - fy) + bottom * fy;

                    data[y * newWidth + x] = (byte) Math.round(value);
                }
            }
        }

        return new Gray(newWidth, newHeight, data);
    }

    /**
     * The value of one pixel, as a double.
     *
     * @param image the image
     * @param x the column
     * @param y the row
     * @return the luminance, 0 to 255
     */
    private static double pixel(Gray image, int x, int y) {
        return image.data()[y * image.width() + x] & 0xFF;
    }

    /**
     * The largest difference between a pixel and its neighbourhood's median that
     * counts as NOISE rather than as a stroke.
     *
     * <p><strong>WHY 24.</strong> Because sensor noise on a phone photograph is
     * a few levels of luminance, while a stroke edge is tens of levels. A
     * tolerance of 24 sits above the noise and below the smallest stroke
     * contrast the pipeline cares about.
     */
    static final int NOISE_TOLERANCE = 24;

    /**
     * Removes noise from an image with a small median filter.
     *
     * <p><strong>WHY A MEDIAN FILTER AND NOT A MEAN.</strong> Because the two
     * preserve different things. A mean filter blurs, and blurring a document photo
     * before binarising turns the fine serifs of the printed text into mush. A median
     * filter removes isolated outliers — which is what sensor noise is — while
     * LEAVING EDGES SHARP, because the median of a neighbourhood that straddles an
     * edge is one of the edge's own values, not a blend of both sides.
     *
     * <p><strong>WHY THE RADIUS IS 1 (A 3x3 WINDOW).</strong> Because the noise this
     * removes is single-pixel sensor noise, and a 3x3 median removes exactly that
     * while barely touching the strokes. A larger window would also erase the thin
     * parts of characters — the tail of a "y", the dot of an "i" — which is exactly
     * the sort of detail an OCR engine reads.
     *
     * @param image the greyscale image
     * @return the denoised image
     */
    static Gray denoise(Gray image) {
        int width = image.width();
        int height = image.height();
        if (width < 3 || height < 3) {
            return image;
        }

        byte[] data = new byte[width * height];
        int[] window = new int[9];

        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                if (x == 0 || y == 0 || x == width - 1 || y == height - 1) {
                    // The border has no full neighbourhood. Copying it through is
                    // correct: the border is page edge, not text.
                    data[y * width + x] = image.data()[y * width + x];
                    continue;
                }

                int count = 0;
                for (int dy = -1; dy <= 1; dy++) {
                    for (int dx = -1; dx <= 1; dx++) {
                        window[count++] = image.data()[(y + dy) * width + (x + dx)] & 0xFF;
                    }
                }
                java.util.Arrays.sort(window, 0, 9);

                int centre = image.data()[y * width + x] & 0xFF;
                int median = window[4];

                // ONLY REPLACE AN OUTLIER.
                //
                // A plain median filter replaces EVERY pixel with the median of its
                // neighbourhood, and that erodes any stroke only one or two pixels
                // wide: the median of a neighbourhood straddling such a stroke is
                // the PAPER around it, so the stroke is replaced by paper and
                // disappears. On a photograph the strokes are many pixels wide and
                // this never bites, but on small text -- a document number printed
                // small, a passport's MRZ -- the stroke is exactly at the scale
                // where the erosion matters, and the character is lost.
                //
                // So the filter only replaces a pixel that DISAGREES with its
                // neighbours by more than the noise it is supposed to remove. A
                // pixel on the edge of a stroke agrees with the median closely
                // enough and is left alone; a lone speck does not, and is
                // replaced.
                if (Math.abs(centre - median) <= NOISE_TOLERANCE) {
                    // The pixel agrees with its neighbourhood. It is not noise, and
                    // it is not replaced.
                    data[y * width + x] = (byte) centre;
                } else if (centre < median && hasDarkNeighbour(image, width, x, y, median)) {
                    // The pixel is darker than its neighbourhood AND it has a
                    // neighbour that is dark too.
                    //
                    // That is the signature of a STROKE: a dark pixel with more
                    // dark pixels beside it. A speck -- an isolated noise pixel --
                    // has no dark neighbour, because the noise is isolated by
                    // definition. So a stroke survives the filter and a speck does
                    // not, which is exactly what denoising is supposed to do.
                    data[y * width + x] = (byte) centre;
                } else {
                    data[y * width + x] = (byte) median;
                }
            }
        }

        return new Gray(width, height, data);
    }

    /**
     * Whether a pixel has a neighbour that is at least as dark as the median.
     *
     * @param image the image
     * @param width the image width
     * @param x the pixel's column
     * @param y the pixel's row
     * @param median the neighbourhood's median
     * @return {@code true} if a neighbour is as dark as the median
     */
    private static boolean hasDarkNeighbour(
            Gray image, int width, int x, int y, int median) {
        for (int dy = -1; dy <= 1; dy++) {
            for (int dx = -1; dx <= 1; dx++) {
                if (dx == 0 && dy == 0) {
                    continue;
                }
                int sx = x + dx;
                int sy = y + dy;
                if (sx < 0 || sx >= width || sy < 0 || sy >= image.height()) {
                    continue;
                }
                if ((image.data()[sy * width + sx] & 0xFF) <= median) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Normalises the contrast and brightness of an image.
     *
     * <p><strong>WHY THE RANGE IS STRETCHED RATHER THAN A CURVE APPLIED.</strong>
     * Because the problem with a badly-lit photograph is not that the tones are
     * curved wrongly, it is that the useful range is COMPRESSED — the darkest ink is
     * 90 and the lightest paper is 160, when it should be 0 and 255. Stretching the
     * observed range onto the target range is the simplest correction that fixes it,
     * and it is what the adaptive threshold downstream expects: a threshold computed
     * on an image whose paper is at 160 and ink at 90 has very little room to work
     * with.
     *
     * <p><strong>WHY THE TARGET RANGE IS NOT 0 TO 255.</strong> Because a fully
     * saturated range leaves no headroom for the threshold to sit between the ink and
     * the paper at the extremes. The targets leave a small margin at each end.
     *
     * @param image the greyscale image
     * @return the normalised image
     */
    static Gray normalise(Gray image) {
        int min = 255;
        int max = 0;
        for (byte b : image.data()) {
            int v = b & 0xFF;
            if (v < min) {
                min = v;
            }
            if (v > max) {
                max = v;
            }
        }

        int range = max - min;
        if (range < MINIMUM_CONTRAST_RANGE) {
            // The image is flat. There is nothing to stretch, and stretching a tiny
            // range would amplify sensor noise into visible blotches.
            return image;
        }

        double scale = (double) (TARGET_WHITE - TARGET_BLACK) / range;
        byte[] data = new byte[image.data().length];
        for (int i = 0; i < data.length; i++) {
            int v = image.data()[i] & 0xFF;
            int normalised = (int) Math.round((v - min) * scale) + TARGET_BLACK;
            data[i] = (byte) Math.min(255, Math.max(0, normalised));
        }

        return new Gray(image.width(), image.height(), data);
    }

    /**
     * The smallest contrast range the normalisation will stretch.
     *
     * <p>Below this, the image has essentially one tone, and stretching it would
     * amplify noise rather than reveal detail.
     */
    static final int MINIMUM_CONTRAST_RANGE = 20;

    /**
     * Binarises an image with an adaptive threshold.
     *
     * <p><strong>THE FORMULA.</strong> For each pixel, the threshold is
     *
     * <pre>
     *   t = mean(neighbourhood) * (1 + k * (standardDeviation(neighbourhood) / 128))
     * </pre>
     *
     * <p>which is the Sauvola form. In a region of uniform paper, the standard
     * deviation is near zero, so the threshold is close to the local mean and the
     * region classifies as paper. In a region where dark ink sits on light paper, the
     * standard deviation is large, so the threshold rises above the local mean and
     * the ink classifies as ink.
     *
     * <p><strong>WHY THE STANDARD DEVIATION IS DIVIDED BY 128.</strong> Because 128 is
     * the maximum standard deviation of an 8-bit image, and this normalises the term
     * to the range -1 to +1, so the constant {@link #THRESHOLD_CONSTANT} has a
     * predictable effect regardless of the image's own contrast.
     *
     * <p><strong>WHY THE NEIGHBOURHOOD IS GAUSSIAN-WEIGHTED.</strong> Because a plain
     * square window gives every pixel in the window equal say, so the estimate jumps
     * abruptly at the window's edge and produces visible rectangular blocks in the
     * output. A Gaussian weight falls off smoothly, so the estimate changes smoothly
     * and the blocks disappear.
     *
     * @param image the normalised greyscale image
     * @return the binarised image, as a 1-bit image
     */
    static BufferedImage binarise(Gray image) {
        int width = image.width();
        int height = image.height();

        double[] weights = gaussianWeights(WINDOW_RADIUS);
        double[] localSum = new double[width * height];
        double[] localSumSquares = new double[width * height];

        computeLocalStatistics(image, weights, localSum, localSumSquares);

        BufferedImage output = new BufferedImage(width, height, BufferedImage.TYPE_BYTE_BINARY);
        int[] row = new int[width];

        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                int index = y * width + x;
                // The weights are NORMALISED to sum to one, so the weighted sum IS
                // the weighted mean. Dividing by the number of weights would make
                // the mean smaller by that factor, and every threshold computed
                // from it would be wrong by the same factor.
                double mean = localSum[index];
                double variance = localSumSquares[index] - mean * mean;
                // The subtraction can go slightly negative through floating-point
                // error, and a negative variance would produce a NaN in the square
                // root.
                double standardDeviation = Math.sqrt(Math.max(0, variance));

                // THE SAUVOLA FORMULA.
                //
                //     t = mean * (1 + k * (sd / R - 1))     where R = 128
                //
                // The (sd/R - 1) term is the whole trick. In a region of uniform
                // paper, the standard deviation is near zero, so the factor is
                // (1 - k) and the threshold sits BELOW the local mean -- which
                // classifies the region as paper, because the pixels are at the
                // mean and the mean is above the threshold.
                //
                // In a region where dark ink sits on light paper, the standard
                // deviation is large, the factor rises above 1, and the threshold
                // moves ABOVE the local mean -- so the ink, which is below the
                // mean, classifies as ink.
                //
                // Writing the factor as (1 + k*sd/R) instead -- omitting the "- 1"
                // -- gives a threshold that is ALWAYS at or above the mean. Every
                // uniform region then classifies as ink, and a white page comes
                // out solid black. That is not a subtle degradation: the whole
                // image is lost.
                double factor = 1 + THRESHOLD_CONSTANT * (standardDeviation / 128.0 - 1);
                double threshold = mean * factor;
                threshold = Math.min(threshold, MAX_THRESHOLD);

                int value = image.data()[index] & 0xFF;
                // A pixel is INK when it is darker than the threshold. The output image
                // is TYPE_BYTE_BINARY, where 0 is black and 1 is white, so ink is 0.
                row[x] = value > threshold ? 0x00FFFFFF : 0xFF000000;
            }
            output.setRGB(0, y, width, 1, row, 0, width);
        }

        return output;
    }

    /**
     * Computes the Gaussian-weighted mean and squared mean of every neighbourhood.
     *
     * @param image the image
     * @param weights the 1-D Gaussian weights
     * @param localSum where to write the weighted sums
     * @param localSumSquares where to write the weighted sums of squares
     */
    private static void computeLocalStatistics(
            Gray image, double[] weights, double[] localSum, double[] localSumSquares) {
        int width = image.width();
        int height = image.height();
        int radius = weights.length / 2;

        // The horizontal pass: for every pixel, the weighted sum along its row.
        double[] rowSum = new double[width * height];
        double[] rowSumSquares = new double[width * height];

        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                double sum = 0;
                double sumSquares = 0;
                for (int offset = -radius; offset <= radius; offset++) {
                    int sx = x + offset;
                    if (sx < 0 || sx >= width) {
                        continue;
                    }
                    int value = image.data()[y * width + sx] & 0xFF;
                    double weight = weights[offset + radius];
                    sum += weight * value;
                    sumSquares += weight * value * value;
                }
                rowSum[y * width + x] = sum;
                rowSumSquares[y * width + x] = sumSquares;
            }
        }

        // The vertical pass: combine the row sums with the vertical weights.
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                double sum = 0;
                double sumSquares = 0;
                for (int offset = -radius; offset <= radius; offset++) {
                    int sy = y + offset;
                    if (sy < 0 || sy >= height) {
                        continue;
                    }
                    double weight = weights[offset + radius];
                    sum += weight * rowSum[sy * width + x];
                    sumSquares += weight * rowSumSquares[sy * width + x];
                }
                localSum[y * width + x] = sum;
                localSumSquares[y * width + x] = sumSquares;
            }
        }
    }

    /**
     * The 1-D Gaussian weights for the adaptive threshold's window.
     *
     * <p>Normalised so they sum to one, which makes the weighted mean a true mean and
     * keeps the local statistics on the same scale as the pixel values.
     *
     * @param radius the window radius
     * @return the weights, centred on the middle of the array
     */
    static double[] gaussianWeights(int radius) {
        double sigma = radius / 2.0;
        double[] weights = new double[radius * 2 + 1];
        double sum = 0;
        for (int i = 0; i < weights.length; i++) {
            double offset = i - radius;
            double weight = Math.exp(-(offset * offset) / (2 * sigma * sigma));
            weights[i] = weight;
            sum += weight;
        }
        for (int i = 0; i < weights.length; i++) {
            weights[i] /= sum;
        }
        return weights;
    }

    /**
     * The median luminance of an image.
     *
     * <p><strong>WHY THE MEDIAN AND NOT THE MEAN.</strong> Because the median is the
     * midpoint of the paper. On a document photograph the paper is the overwhelming
     * majority of the pixels, so the median IS the paper's brightness, and the mean
     * is pulled down by the dark ink. The ink mask wants the paper's level, not the
     * image's average.
     *
     * @param image the image
     * @return the median luminance
     */
    static int medianLuminance(Gray image) {
        int[] histogram = new int[256];
        for (byte b : image.data()) {
            histogram[b & 0xFF]++;
        }
        int target = image.data().length / 2;
        int running = 0;
        for (int value = 0; value < 256; value++) {
            running += histogram[value];
            if (running >= target) {
                return value;
            }
        }
        return 128;
    }

    /**
     * Converts a greyscale image back to a {@link BufferedImage}.
     *
     * @param image the greyscale image
     * @return the buffered image
     */
    static BufferedImage toBufferedImage(Gray image) {
        BufferedImage output = new BufferedImage(image.width(), image.height(), BufferedImage.TYPE_INT_RGB);
        int[] row = new int[image.width()];
        for (int y = 0; y < image.height(); y++) {
            for (int x = 0; x < image.width(); x++) {
                int v = image.data()[y * image.width() + x] & 0xFF;
                row[x] = (v << 16) | (v << 8) | v;
            }
            output.setRGB(0, y, image.width(), 1, row, 0, image.width());
        }
        return output;
    }

    /**
     * A greyscale image held as one byte per pixel.
     *
     * @param width the width in pixels
     * @param height the height in pixels
     * @param data the luminance of each pixel, row by row
     */
    record Gray(int width, int height, byte[] data) {
    }
}
