package com.ekyc.worker.ocr;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/**
 * Tests the image preprocessor.
 *
 * <p><strong>WHY THE TESTS CHECK THE OUTPUT AND NOT JUST "IT DID NOT THROW".</strong>
 * Because a preprocessor that quietly returns the image unchanged passes every test
 * that only checks it ran, and the OCR gets worse instead of better. So each test
 * here asserts the property the step is supposed to have.
 */
@DisplayName("ImagePreprocessor")
class ImagePreprocessorTest {

    @Nested
    @DisplayName("decoding")
    class Decoding {

        @Test
        @DisplayName("decodes a PNG")
        void decodesPng() {
            BufferedImage decoded = ImagePreprocessor.decode(png(whiteCanvas(40, 30)));

            assertThat(decoded.getWidth()).isEqualTo(40);
            assertThat(decoded.getHeight()).isEqualTo(30);
        }

        @Test
        @DisplayName("rejects empty bytes")
        void rejectsEmptyBytes() {
            assertThatThrownBy(() -> ImagePreprocessor.decode(new byte[0]))
                    .isInstanceOf(OcrException.class)
                    .hasMessageContaining("empty");
        }

        @Test
        @DisplayName("rejects null bytes")
        void rejectsNullBytes() {
            assertThatThrownBy(() -> ImagePreprocessor.decode(null))
                    .isInstanceOf(OcrException.class);
        }

        @Test
        @DisplayName("rejects bytes that are not an image")
        void rejectsBytesThatAreNotAnImage() {
            assertThatThrownBy(() -> ImagePreprocessor.decode("not an image".getBytes()))
                    .isInstanceOf(OcrException.class)
                    .hasMessageContaining("not a format");
        }
    }

    @Nested
    @DisplayName("the pipeline")
    class ThePipeline {

        @Test
        @DisplayName("produces a black and white image")
        void producesBlackAndWhite() {
            BufferedImage source = canvasWithText(200, 100);
            BufferedImage processed = ImagePreprocessor.process(source);

            for (int y = 0; y < processed.getHeight(); y++) {
                for (int x = 0; x < processed.getWidth(); x++) {
                    int rgb = processed.getRGB(x, y);
                    int r = (rgb >>> 16) & 0xFF;
                    int g = (rgb >>> 8) & 0xFF;
                    int b = rgb & 0xFF;
                    assertThat(r == g && g == b)
                            .as("pixel at %d,%d should be greyscale", x, y)
                            .isTrue();
                }
            }
        }

        @Test
        @DisplayName("keeps the ink and drops the background")
        void keepsInkAndDropsBackground() {
            BufferedImage source = canvasWithText(200, 100);
            BufferedImage processed = ImagePreprocessor.process(source);

            assertThat(darkPixelCount(processed))
                    .as("the text should still be there after preprocessing")
                    .isGreaterThan(0);
            assertThat(darkPixelCount(processed))
                    .as("the background should not be all ink")
                    .isLessThan(processed.getWidth() * processed.getHeight() / 4);
        }

        @Test
        @DisplayName("shrinks an image that is larger than the maximum edge")
        void shrinksOversizedImage() {
            BufferedImage source = canvasWithText(
                    ImagePreprocessor.MAX_EDGE + 200, ImagePreprocessor.MAX_EDGE + 200);

            BufferedImage processed = ImagePreprocessor.process(source);

            assertThat(Math.max(processed.getWidth(), processed.getHeight()))
                    .isLessThanOrEqualTo(ImagePreprocessor.MAX_EDGE);
        }

        @Test
        @DisplayName("leaves an image that is already small alone in size")
        void leavesSmallImageAloneInSize() {
            BufferedImage source = canvasWithText(120, 80);

            BufferedImage processed = ImagePreprocessor.process(source);

            // The deskew rotates the image, and a rotation is done on a canvas
            // big enough to hold the rotated page, so the output can be a pixel
            // or two larger in each direction. What matters is that it is not
            // scaled up and not wildly changed.
            assertThat(processed.getWidth()).isBetween(120, 124);
            assertThat(processed.getHeight()).isBetween(80, 84);
        }

        @Test
        @DisplayName("returns PNG bytes that can be decoded again")
        void returnsPngBytesThatCanBeDecodedAgain() {
            BufferedImage source = canvasWithText(200, 100);

            byte[] bytes = ImagePreprocessor.preprocess(png(source));

            BufferedImage again = ImagePreprocessor.decode(bytes);
            assertThat(again.getWidth()).isEqualTo(200);
            assertThat(again.getHeight()).isEqualTo(100);
        }
    }

    @Nested
    @DisplayName("the deskew")
    class TheDeskew {

        @Test
        @DisplayName("straightens a line that was drawn at an angle")
        void straightensAngledLine() {
            // A line of "text" drawn as a slanted bar: the projection profile of a
            // slanted line is smeared, and the profile of a straight one is sharp.
            BufferedImage slanted = slantedCanvas(300, 200, 5.0);
            BufferedImage straight = slantedCanvas(300, 200, 0.0);

            double slantedAngle = ImagePreprocessor.estimateSkewAngle(
                    ImagePreprocessor.toGray(slanted));
            double straightAngle = ImagePreprocessor.estimateSkewAngle(
                    ImagePreprocessor.toGray(straight));

            assertThat(Math.abs(slantedAngle))
                    .as("a 5 degree slant should be measured")
                    .isGreaterThan(1.0);
            assertThat(Math.abs(straightAngle))
                    .as("a straight line should measure as straight")
                    .isLessThan(ImagePreprocessor.MINIMUM_DESKEW_DEGREES);
        }
    }

    @Nested
    @DisplayName("the denoise")
    class TheDenoise {

        @Test
        @DisplayName("does not smear an isolated speckle across the page")
        void doesNotSmearAnIsolatedSpeckle() {
            BufferedImage source = whiteCanvas(100, 100);
            // A single dark pixel in the middle of a white field.
            source.setRGB(50, 50, Color.BLACK.getRGB());

            BufferedImage processed = ImagePreprocessor.process(source);

            // The DENOISE deliberately preserves strokes -- it is there to keep
            // the thin strokes of Bangla letters, which a naive blur would
            // erase -- and so it leaves a lone pixel alone. What the pipeline
            // must guarantee is that the speckle does not GROW: the page comes
            // out with the one pixel on it and nothing else, rather than the
            // thousands of pixels a spurious rotation used to paint.
            assertThat(darkPixelCount(processed))
                    .as("the speckle must not be smeared across the page")
                    .isLessThanOrEqualTo(1);
        }
    }

    @Nested
    @DisplayName("the ink guard")
    class TheInkGuard {

        @Test
        @DisplayName("refuses to measure the skew of a page with almost nothing on it")
        void refusesToMeasureTheSkewOfABlankPage() {
            // A blank page with a single speck. There is no skew here to
            // measure, and the search cannot tell that -- so it used to return
            // the largest angle it allows, which rotated the page by a quarter
            // turn and painted black into every corner.
            BufferedImage source = whiteCanvas(100, 100);
            source.setRGB(50, 50, Color.BLACK.getRGB());

            double angle = ImagePreprocessor.estimateSkewAngle(
                    ImagePreprocessor.toGray(source));

            assertThat(angle)
                    .as("a page with too little ink has no skew to measure")
                    .isZero();
        }

        @Test
        @DisplayName("does not rotate a page that has almost nothing on it")
        void doesNotRotateAPageThatHasAlmostNothingOnIt() {
            BufferedImage source = whiteCanvas(100, 100);
            source.setRGB(50, 50, Color.BLACK.getRGB());

            BufferedImage processed = ImagePreprocessor.process(source);

            assertThat(processed.getWidth())
                    .as("the page should not have been rotated")
                    .isEqualTo(100);
            assertThat(processed.getHeight()).isEqualTo(100);
            assertThat(darkPixelCount(processed))
                    .as("the rotation should not have painted the corners black")
                    .isLessThan(10);
        }

        @Test
        @DisplayName("still measures the skew of a page that has text on it")
        void stillMeasuresTheSkewOfAPageWithText() {
            BufferedImage source = slantedCanvas(300, 200, 5.0);

            double angle = ImagePreprocessor.estimateSkewAngle(
                    ImagePreprocessor.toGray(source));

            assertThat(Math.abs(angle))
                    .as("a page with plenty of ink still gets its skew measured")
                    .isGreaterThan(1.0);
        }
    }

    @Nested
    @DisplayName("the binarisation")
    class TheBinarisation {

        @Test
        @DisplayName("separates dark ink from a light background")
        void separatesInkFromBackground() {
            BufferedImage source = whiteCanvas(100, 100);
            for (int x = 10; x < 90; x++) {
                source.setRGB(x, 50, Color.BLACK.getRGB());
            }

            BufferedImage processed = ImagePreprocessor.process(source);

            assertThat(darkPixelCount(processed)).isGreaterThan(70);
        }
    }

    /**
     * Counts the pixels that are dark enough to be ink.
     *
     * @param image the image
     * @return the count
     */
    private static int darkPixelCount(BufferedImage image) {
        int count = 0;
        for (int y = 0; y < image.getHeight(); y++) {
            for (int x = 0; x < image.getWidth(); x++) {
                int rgb = image.getRGB(x, y);
                int luminance = ((rgb >>> 16) & 0xFF) * 299 / 1000
                        + ((rgb >>> 8) & 0xFF) * 587 / 1000
                        + (rgb & 0xFF) * 114 / 1000;
                if (luminance < 128) {
                    count++;
                }
            }
        }
        return count;
    }

    /**
     * A blank white canvas.
     *
     * @param width the width
     * @param height the height
     * @return the image
     */
    private static BufferedImage whiteCanvas(int width, int height) {
        BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        Graphics2D graphics = image.createGraphics();
        graphics.setColor(Color.WHITE);
        graphics.fillRect(0, 0, width, height);
        graphics.dispose();
        return image;
    }

    /**
     * A canvas with some black text-like marks on it.
     *
     * @param width the width
     * @param height the height
     * @return the image
     */
    private static BufferedImage canvasWithText(int width, int height) {
        BufferedImage image = whiteCanvas(width, height);
        Graphics2D graphics = image.createGraphics();
        graphics.setColor(Color.BLACK);
        for (int row = 0; row < 4; row++) {
            int y = 20 + row * 20;
            for (int x = 15; x < width - 15; x += 12) {
                graphics.fillRect(x, y, 7, 10);
            }
        }
        graphics.dispose();
        return image;
    }

    /**
     * A canvas with a slanted bar across it.
     *
     * @param width the width
     * @param height the height
     * @param degrees the slant
     * @return the image
     */
    private static BufferedImage slantedCanvas(int width, int height, double degrees) {
        BufferedImage image = whiteCanvas(width, height);
        Graphics2D graphics = image.createGraphics();
        graphics.setColor(Color.BLACK);
        graphics.translate(width / 2, height / 2);
        graphics.rotate(Math.toRadians(degrees));
        graphics.fillRect(-width, -3, width * 2, 6);
        graphics.dispose();
        return image;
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
            throw new IllegalStateException("the image could not be encoded", e);
        }
        return out.toByteArray();
    }
}
