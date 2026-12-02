package com.ekyc.worker.document;

import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;

/**
 * The synthetic capture fixtures.
 *
 * <p><strong>WHY THE FIXTURES ARE GENERATED AND NOT COMMITTED.</strong> MASTER.md's task
 * 8.16 says it plainly: "Unit tests on SYNTHETIC fixtures — generate them in the test, do
 * not commit binary images." A committed image is a file nobody can diff, so a change to it
 * is invisible, and the tests that depend on it break in a way that looks like a regression
 * in the metric. A generated fixture is a few lines of code, and the code says exactly what
 * the picture is.
 *
 * <p><strong>WHY THESE MIRROR THE BROWSER'S FIXTURES.</strong> The browser's fixtures live
 * in {@code ekyc-web/src/capture/fixtures.ts}, and the server's gate is supposed to measure
 * the same photo the same way. If the two sets of fixtures differed, a test could pass
 * here and fail there for reasons that have nothing to do with the product. So the drawing
 * is the same drawing — the same desk, the same document, the same printed detail, the
 * same defect injected into it — and only the language differs.
 *
 * <p><strong>WHY EACH FIXTURE ISOLATES ONE DEFECT.</strong> Each one is the SAME document
 * with exactly ONE thing changed, so a test failure points at the metric rather than at
 * the fixture:
 *
 * <ul>
 *   <li>the SHARP fixture is a document with hard edges and printed detail — the thing the
 *       variance of the Laplacian is supposed to see;</li>
 *   <li>the BLURRED fixture is the same document with the edges smeared, so the only thing
 *       that changed is the sharpness;</li>
 *   <li>the GLARE fixture is the same document with a bright patch, so the only thing that
 *       changed is the blown-out ratio;</li>
 *   <li>the DARK fixture is the same document with every luminance scaled down;</li>
 *   <li>the CUT-OFF fixture is the same document with part of it outside the frame.</li>
 * </ul>
 */
final class CaptureFixtures {

    /**
     * The size of the generated fixtures. Big enough to be real, small enough to be fast.
     *
     * <p>The size is the same as the browser's ({@code 320}x{@code 240}) so the two sets of
     * fixtures measure the same thing — but the gate's own minimum readable size is
     * 640x400, so the fixtures are drawn at twice this and scaled, which keeps the
     * generated shapes in proportion.
     */
    static final int WIDTH = 640;

    static final int HEIGHT = 480;

    private CaptureFixtures() {
    }

    /**
     * The options a fixture can be drawn with.
     *
     * <p><strong>WHY THIS IS NOT A RECORD WITH STATIC FACTORIES.</strong> Because a
     * record's components generate accessors, and a static factory named after a
     * component is an "invalid accessor method" as far as the compiler is concerned.
     * The names here are therefore all distinct from the components, and the component
     * that reads oddly ({@code hasDetail}) is deliberately the positive form so that
     * {@code hasDetail()} reads as the question it answers.
     *
     * @param angle the rotation of the document, in degrees
     * @param brightness the multiplier applied to every pixel. Below 1 is darker.
     * @param blur the radius of the blur applied to the document, in pixels
     * @param cutOff whether the document extends past the edge of the frame
     * @param glare whether a bright reflection patch is drawn onto the document
     * @param hasDetail whether the document has any detail on it at all
     * @param wash how far every pixel of the document is lifted towards white, 0 to 255
     */
    record Options(double angle,
                   double brightness,
                   int blur,
                   boolean cutOff,
                   boolean glare,
                   boolean hasDetail,
                   int wash) {

        /**
         * A document with no defects.
         */
        static Options clean() {
            return new Options(0, 1, 0, false, false, true, 0);
        }

        /**
         * A document rotated by the given angle.
         */
        static Options angled(double angle) {
            return new Options(angle, 1, 0, false, false, true, 0);
        }

        /**
         * A document blurred by the given radius.
         */
        static Options blurred(int blur) {
            return new Options(0, 1, blur, false, false, true, 0);
        }

        /**
         * A document with a glare patch on it.
         */
        static Options withGlare() {
            return new Options(0, 1, 0, false, true, true, 0);
        }

        /**
         * A document with every pixel scaled down.
         */
        static Options darkened(double brightness) {
            return new Options(0, brightness, 0, false, false, true, 0);
        }

        /**
         * A document whose detail has been washed out towards white.
         *
         * <p><strong>WHY THIS IS NOT A BRIGHTNESS MULTIPLIER.</strong> Because a
         * multiplier is capped at 255: the paper is already 235, so multiplying it can
         * only reach white, and a white document still has a printed border and text
         * that keep the contrast ratio above the floor. A photograph that is genuinely
         * OVEREXPOSED has the detail washed out of it — the text and the border are
         * still there, but they are near-white too. So the whole document is lifted
         * towards white by a fixed amount, which is what overexposure does.
         *
         * <p><strong>WHY THE WASH IS CAPPED BELOW THE GLARE THRESHOLD.</strong> Because
         * overexposure and glare are the SAME physical failure — light hitting the
         * sensor at full power — and the gate reports whichever check fires first. A
         * wash of 30 would push the paper past the glare threshold of 245 and the
         * capture would be reported as GLARE, which is a true statement but not the
         * one this fixture is for. The wash here is deliberately small enough to stay
         * under the glare threshold, so the mean rises above the bright bound while
         * nothing is blown out.
         *
         * @param wash how far every pixel of the document is lifted towards white, 0 to 255
         */
        static Options overexposed(int wash) {
            return new Options(0, 1, 0, false, false, true, wash);
        }

        /**
         * A document that runs off the edge of the frame.
         */
        static Options cutOffAtEdge() {
            return new Options(0, 1, 0, true, false, true, 0);
        }

        /**
         * A document with no detail on it at all.
         */
        static Options withoutDetail() {
            return new Options(0, 1, 0, false, false, false, 0);
        }
    }

    /**
     * Draws a synthetic identity document.
     *
     * <p>The document is a light rectangle with a printed border, a photograph patch, and a
     * grid of text-like marks. The marks matter: the blur metric responds to high-frequency
     * detail, and a document with nothing but a flat rectangle would be indistinguishable
     * from a blurred one.
     */
    static BufferedImage draw(Options options) {
        BufferedImage image = new BufferedImage(WIDTH, HEIGHT, BufferedImage.TYPE_INT_RGB);
        Graphics2D graphics = image.createGraphics();
        graphics.setRenderingHint(RenderingHints.KEY_ANTIALIASING,
                RenderingHints.VALUE_ANTIALIAS_ON);

        // -- The background: a mid grey desk -------------------------------------
        graphics.setColor(new java.awt.Color(90, 90, 95));
        graphics.fillRect(0, 0, WIDTH, HEIGHT);

        // -- The document's rectangle, in the frame's coordinates ------------------
        //
        // A CUT-OFF document is one that extends past the edge of the frame. Its centre
        // is pushed sideways and its width is enlarged, so that a real part of the
        // document is outside the picture and the visible part runs flat against the
        // frame's edge. That flat run against the border is exactly the signal the
        // framing check looks for.
        int documentWidth = options.cutOff() ? (int) Math.round(WIDTH * 1.5) : (int) Math.round(WIDTH * 0.62);
        int documentHeight = options.cutOff() ? (int) Math.round(HEIGHT * 0.66) : (int) Math.round(HEIGHT * 0.72);
        double centreX = options.cutOff() ? WIDTH * 0.78 : WIDTH / 2.0;
        double centreY = HEIGHT / 2.0;

        double radians = Math.toRadians(options.angle());
        double cosine = Math.cos(radians);
        double sine = Math.sin(radians);

        double halfWidth = documentWidth / 2.0;
        double halfHeight = documentHeight / 2.0;

        for (int y = 0; y < HEIGHT; y++) {
            for (int x = 0; x < WIDTH; x++) {
                double dx = x - centreX;
                double dy = y - centreY;

                // Rotate the frame's point back into the document's own coordinates.
                double localX = dx * cosine + dy * sine;
                double localY = -dx * sine + dy * cosine;

                if (Math.abs(localX) > halfWidth || Math.abs(localY) > halfHeight) {
                    continue;
                }

                // The document's own coordinates, normalised to 0..1.
                double u = (localX + halfWidth) / documentWidth;
                double v = (localY + halfHeight) / documentHeight;

                double value = 235; // The paper.

                if (options.hasDetail()) {
                    // The printed border.
                    if (u < 0.03 || u > 0.97 || v < 0.05 || v > 0.95) {
                        value = 60;
                    }

                    // The photograph patch, in the top-left.
                    if (u > 0.06 && u < 0.34 && v > 0.1 && v < 0.42) {
                        value = 120;
                    }

                    // The text lines: a grid of short marks. These are the high-frequency
                    // detail the blur metric measures.
                    int lineRow = (int) Math.floor((v - 0.5) / 0.08);
                    if (v > 0.5 && lineRow >= 0 && lineRow < 5) {
                        boolean onLine = ((v - 0.5) % 0.08) < 0.045;
                        if (onLine) {
                            int column = (int) Math.floor((u - 0.08) / 0.05);
                            if (column >= 0 && column < 16 && (column + lineRow) % 3 != 0) {
                                value = 45;
                            }
                        }
                    }
                }

                // -- The wash --------------------------------------------------------
                //
                // Overexposure lifts EVERY pixel of the document towards white, and
                // the printed detail goes with it — a washed-out photograph has the
                // text still there but faded towards the paper's own brightness.
                //
                // The lift is applied to the VALUE rather than as a multiplier,
                // because a multiplier cannot lift the dark print: the border is at
                // 60 and multiplying it by anything below 1 only makes it darker. A
                // wash towards 255 lifts everything, which is what a blown-out
                // photograph looks like.
                if (options.wash() > 0) {
                    value = value + (255 - value) * (options.wash() / 255.0);
                }

                int channel = (int) Math.max(0, Math.min(255,
                        Math.round(value * options.brightness()) + options.wash()));
                graphics.setColor(new java.awt.Color(channel, channel, channel));
                graphics.fillRect(x, y, 1, 1);
            }
        }

        // -- The glare patch -------------------------------------------------------
        if (options.glare()) {
            int glareCentreX = (int) Math.round(centreX);
            int glareCentreY = (int) Math.round(centreY - documentHeight * 0.12);
            int radius = (int) Math.round(Math.min(documentWidth, documentHeight) * 0.22);

            graphics.setColor(java.awt.Color.WHITE);
            for (int y = glareCentreY - radius; y <= glareCentreY + radius; y++) {
                for (int x = glareCentreX - radius; x <= glareCentreX + radius; x++) {
                    if (x < 0 || y < 0 || x >= WIDTH || y >= HEIGHT) {
                        continue;
                    }
                    double distance = Math.hypot(x - glareCentreX, y - glareCentreY);
                    if (distance > radius) {
                        continue;
                    }
                    graphics.fillRect(x, y, 1, 1);
                }
            }
        }

        graphics.dispose();

        BufferedImage result = image;
        if (options.blur() > 0) {
            result = blur(image, options.blur(), 3);
        }
        return result;
    }

    /**
     * A frame full of texture but with no document in it.
     *
     * <p><strong>WHY THIS FIXTURE EXISTS.</strong> Because the obvious "no document"
     * fixture — a flat grey frame — is reported as BLURRY, not DOCUMENT_NOT_DETECTED.
     * That is not a bug: a flat frame has no high-frequency detail, so the blur check
     * fires first, and the blur check fires first precisely because it is the check
     * that can explain the others. So to reach DOCUMENT_NOT_DETECTED the frame has to
     * be SHARP and yet have no document in it.
     *
     * <p>So this draws scattered texture — speckle, not a closed shape. The speckle gives
     * the Laplacian something to measure, and the absence of a closed contour means the
     * detector finds no quadrilateral.
     */
    static BufferedImage drawSceneWithoutDocument() {
        BufferedImage image = new BufferedImage(WIDTH, HEIGHT, BufferedImage.TYPE_INT_RGB);
        Graphics2D graphics = image.createGraphics();

        graphics.setColor(new java.awt.Color(120, 120, 125));
        graphics.fillRect(0, 0, WIDTH, HEIGHT);

        // A deterministic speckle — a fixed-seed random, so the fixture is the same
        // every run. A fixture that changed between runs would be a flaky test.
        java.util.Random random = new java.util.Random(20260902L);
        for (int i = 0; i < 4000; i++) {
            int x = random.nextInt(WIDTH);
            int y = random.nextInt(HEIGHT);
            int size = 1 + random.nextInt(3);
            int shade = 40 + random.nextInt(180);
            graphics.setColor(new java.awt.Color(shade, shade, shade));
            graphics.fillRect(x, y, size, size);
        }

        graphics.dispose();
        return image;
    }

    /**
     * Blurs an image with a box blur, repeated.
     *
     * <p>Repeated rather than once, because a single box blur produces a box-shaped kernel
     * and a visible square halo. Three passes approximate a Gaussian closely enough for a
     * fixture, and the point of the fixture is to be BLURRY, not to be a particular blur.
     */
    static BufferedImage blur(BufferedImage image, int radius, int passes) {
        BufferedImage current = image;

        for (int pass = 0; pass < passes; pass++) {
            BufferedImage out = new BufferedImage(current.getWidth(), current.getHeight(),
                    BufferedImage.TYPE_INT_RGB);
            int width = current.getWidth();
            int height = current.getHeight();

            for (int y = 0; y < height; y++) {
                for (int x = 0; x < width; x++) {
                    long sum = 0;
                    long count = 0;
                    for (int dy = -radius; dy <= radius; dy++) {
                        for (int dx = -radius; dx <= radius; dx++) {
                            int sx = x + dx;
                            int sy = y + dy;
                            if (sx < 0 || sy < 0 || sx >= width || sy >= height) {
                                continue;
                            }
                            sum += current.getRGB(sx, sy) & 0xFF;
                            count++;
                        }
                    }
                    int value = (int) (count == 0 ? 0 : Math.round((double) sum / count));
                    out.setRGB(x, y, (value << 16) | (value << 8) | value);
                }
            }
            current = out;
        }
        return current;
    }
}
