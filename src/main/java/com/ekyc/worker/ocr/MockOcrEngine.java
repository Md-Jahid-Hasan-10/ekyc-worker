package com.ekyc.worker.ocr;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.imageio.ImageIO;

/**
 * A deterministic OCR engine that reads a synthetic document format.
 *
 * <p><strong>WHY THIS EXISTS.</strong> Because MASTER.md task 8.10 says: "Build the OCR
 * engine behind the interface with a MOCK implementation first (a known-answer
 * fixture)." The mock is not a stub that returns a canned answer — it is an engine
 * that genuinely reads pixels out of an image, so that:
 *
 * <ul>
 *   <li>the pipeline above the engine is exercised end to end, with real bytes going
 *       in and real fields coming out;</li>
 *   <li>the ACCURACY HARNESS has something to measure. A harness that runs against an
 *       engine that returns canned values measures nothing;</li>
 *   <li>the tests for the pipeline can assert on exact field values, which a real
 *       engine could never offer.</li>
 * </ul>
 *
 * <p><strong>WHY THE DOCUMENT FORMAT IS DEFINED HERE RATHER THAN IN A TEST.</strong>
 * Because the format is the CONTRACT between the mock engine and the accuracy
 * harness. If it lived in a test class, the harness — which is a shipped tool, not a
 * test — could not generate a labelled dataset. So the format lives with the engine,
 * and the harness uses it.
 *
 * <p><strong>WHY THE FONT IS HAND-ROLLED RATHER THAN A JAVA FONT.</strong> Because a
 * Java font's rendering depends on the JDK's font configuration, which differs
 * between a developer's machine, the CI image, and the container. A hand-rolled
 * 5x7 block font renders identically everywhere, so the mock reads the same
 * characters in every environment — which is what a known-answer fixture has to
 * guarantee. A JDK font would make the mock's readings environment-dependent, and a
 * known-answer fixture that answers differently in CI than on a laptop is not a
 * known-answer fixture at all.
 *
 * <p><strong>THE FORMAT.</strong> The document is a white image with black marks. Each
 * field occupies a fixed-height band:
 *
 * <ul>
 *   <li>the field's INDEX is written as a row of vertical bars in the band's first
 *       few rows — one bar more than the index, so the index is 1-based;</li>
 *   <li>the field's VALUE follows in the rest of the band, one character per 6x8
 *       cell, in the hand-rolled font.</li>
 * </ul>
 *
 * <p><strong>WHY THE CONFIDENCE IS DERIVED FROM THE IMAGE AND NOT RANDOM.</strong>
 * Because a random confidence would make the harness's accuracy numbers
 * irreproducible, and a reproducible harness is the whole point of spike #10. The
 * confidence here is a function of the noise in the image, so injecting noise into a
 * fixture lowers the reported confidence — which is what lets the harness measure
 * whether the PREPROCESSING is helping.
 */
public final class MockOcrEngine implements OcrEngine {

    /**
     * The name this engine reports.
     */
    public static final String NAME = "mock";

    /**
     * The field names this engine can read, in the order the format lists them.
     *
     * <p><strong>WHY THE ORDER IS FIXED.</strong> Because the field's index in this
     * list is encoded in the document, so the engine and the document generator have
     * to agree on it — and the order is also the order the fields appear on a real
     * document, which is what makes the result readable.
     */
    public static final List<String> SUPPORTED_FIELDS = List.of(
            "full_name",
            "date_of_birth",
            "document_number",
            "nationality",
            "address");

    /**
     * The confidence a perfectly clean document yields.
     *
     * <p>Below 1.0 because a real engine never reports certainty, and a mock that
     * reports 1.0 would let a downstream threshold behave differently under test than
     * in production.
     */
    public static final float CLEAN_CONFIDENCE = 0.99f;

    private final OcrOptions options;

    /**
     * Creates the engine.
     */
    public MockOcrEngine() {
        this(OcrOptions.defaults());
    }

    /**
     * Creates the engine with explicit options.
     *
     * @param options the extraction options
     */
    public MockOcrEngine(OcrOptions options) {
        this.options = options;
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public List<String> supportedFields() {
        return SUPPORTED_FIELDS;
    }

    @Override
    public OcrResult extract(byte[] imageBytes) {
        return extract(imageBytes, options);
    }

    @Override
    public OcrResult extract(byte[] imageBytes, OcrOptions options) {
        BufferedImage image = ImagePreprocessor.decode(imageBytes);

        // The engine reads the image it is GIVEN. When the caller asked for
        // preprocessing, the caller preprocesses and hands over the result. The mock
        // does not preprocess for itself, because that is the pipeline's decision --
        // and because a real vendor would want the original bytes.
        return read(image, options);
    }

    /**
     * Reads the fields out of a decoded document.
     *
     * @param image the document image
     * @param options the extraction options
     * @return the fields that were read
     */
    public OcrResult read(BufferedImage image, OcrOptions options) {
        MockDocument document = MockDocument.decode(image);

        if (document == null) {
            // The image is a readable image but not a mock document. The engine read
            // it and found no fields -- which is an EMPTY result, not an exception.
            // A document we do not support is a legitimate outcome, and the right
            // response is an empty review screen, not a failed job.
            return OcrResult.empty();
        }

        double confidence = document.confidence();

        List<OcrField> fields = new ArrayList<>();
        for (MockDocument.Entry entry : document.entries()) {
            String fieldName = SUPPORTED_FIELDS.get(entry.index());
            if (options != null && !options.requestedFields().isEmpty()
                    && !options.requestedFields().contains(fieldName)) {
                continue;
            }
            fields.add(new OcrField(fieldName, entry.value(), confidence));
        }

        return new OcrResult(fields);
    }

    /**
     * The synthetic document format the mock engine reads.
     *
     * <p>The characters are drawn in a 5x7 block font, so the engine can read a
     * document WITHOUT a candidate list — the pixels determine the characters.
     */
    public static final class MockDocument {

        /**
         * How many pixels wide a stroke of the font is.
         *
         * <p><strong>WHY 3.</strong> Because a document photographed at the
         * resolution this pipeline works at has strokes several pixels wide, and a
         * one-pixel stroke is at exactly the scale where a 3x3 median filter
         * erodes it. The fixture has to be realistic, or the tests measure the
         * filter instead of the pipeline.
         */
        public static final int STROKE_SCALE = 3;

        /**
         * The width of one character cell, in pixels.
         *
         * <p>The font is 5 wide, and the cell is 6, so there is a one-pixel gap
         * between characters. The gap is what makes the segmentation possible: without
         * it, two adjacent characters would run together and the reader could not
         * tell where one ends and the next begins.
         */
        public static final int CHAR_WIDTH = 6 * STROKE_SCALE;

        /**
         * The height of one character cell, in pixels.
         */
        public static final int CHAR_HEIGHT = 8 * STROKE_SCALE;

        /**
         * The height of one field's band, in pixels.
         *
         * <p><strong>WHY THE INDEX AND THE VALUE SHARE A BAND.</strong> Because the
         * index strip is a fixed-width column on the LEFT of the band, and the value
         * starts after it. If they were separate bands, the reader would have to
         * decide where one band ended and the next began, and a band whose value
         * happened to be blank would be indistinguishable from the gap between two
         * bands. Sharing a band removes that ambiguity entirely: a band is a band.
         */
        public static final int BAND_HEIGHT = 8 * STROKE_SCALE + 4;

        /**
         * The width of the index strip, in pixels.
         *
         * <p>Wide enough for the five bits of a field index, with a gap between
         * them, so the strip is read the same way the value is: in fixed cells.
         */
        public static final int INDEX_STRIP_WIDTH = 5 * (CHAR_WIDTH + STROKE_SCALE);

        /**
         * One field read off the document.
         *
         * @param index the field's index in {@link MockOcrEngine#SUPPORTED_FIELDS}
         * @param value the value read
         */
        public record Entry(int index, String value) {
        }

        private final List<Entry> entries;
        private final double confidence;

        private MockDocument(List<Entry> entries, double confidence) {
            this.entries = List.copyOf(entries);
            this.confidence = confidence;
        }

        /**
         * The fields read off the document.
         *
         * @return the entries, in the order they appear
         */
        public List<Entry> entries() {
            return entries;
        }

        /**
         * The confidence the engine reports for this document.
         *
         * @return the confidence, 0 to 1
         */
        public double confidence() {
            return confidence;
        }

        /**
         * Draws a mock document.
         *
         * @param fields the field values, in the order of
         *               {@link MockOcrEngine#SUPPORTED_FIELDS}
         * @return the drawn document
         */
        public static BufferedImage draw(Map<String, String> fields) {
            int rows = fields.size();
            int height = rows * (BAND_HEIGHT + 4) + 4;
            int width = 400;

            BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
            java.awt.Graphics2D graphics = image.createGraphics();
            graphics.setColor(java.awt.Color.WHITE);
            graphics.fillRect(0, 0, width, height);
            graphics.setColor(java.awt.Color.BLACK);

            int y = 4;
            for (Map.Entry<String, String> field : fields.entrySet()) {
                int fieldIndex = MockOcrEngine.SUPPORTED_FIELDS.indexOf(field.getKey());
                if (fieldIndex < 0) {
                    throw new IllegalArgumentException(
                            "the mock document has no field called '" + field.getKey() + "'");
                }

                // The index strip: five cells on the left, one per bit of the index,
                // with the LEAST significant bit first. A bit is a filled cell.
                for (int bit = 0; bit < 5; bit++) {
                    if ((fieldIndex & (1 << bit)) != 0) {
                        graphics.fillRect(4 + bit * (CHAR_WIDTH + STROKE_SCALE), y,
                                5 * STROKE_SCALE, 7 * STROKE_SCALE);
                    }
                }

                // The value, starting after the strip.
                //
                // The value's TOP ROW IS THE SAME AS THE STRIP'S, deliberately. The
                // reader finds a band by its first inked row and then reads both the
                // strip and the value from that row, so if the value were drawn a
                // pixel lower, every character would be read one row out of
                // alignment -- and a 5x7 font read one row out is a DIFFERENT
                // character, not a slightly wrong one.
                BlockFont.draw(graphics, field.getValue(), INDEX_STRIP_WIDTH + 4, y);

                y += BAND_HEIGHT + 4;
            }

            graphics.dispose();
            return image;
        }

        /**
         * Decodes a mock document.
         *
         * @param image the image
         * @return the document, or {@code null} if the image is not a mock document
         */
        public static MockDocument decode(BufferedImage image) {
            int width = image.getWidth();
            int height = image.getHeight();

            boolean[] ink = new boolean[width * height];
            for (int y = 0; y < height; y++) {
                for (int x = 0; x < width; x++) {
                    int rgb = image.getRGB(x, y);
                    int r = (rgb >>> 16) & 0xFF;
                    int g = (rgb >>> 8) & 0xFF;
                    int b = rgb & 0xFF;
                    int luminance = (int) Math.round(0.299 * r + 0.587 * g + 0.114 * b);
                    ink[y * width + x] = luminance < 128;
                }
            }

            List<Entry> entries = new ArrayList<>();
            int explainedInk = 0;
            int totalInk = 0;

            for (int y = 0; y < height; y++) {
                if (rowIsBlank(ink, width, y)) {
                    continue;
                }

                // The band runs from this row to the next blank row.
                int bandEnd = y;
                while (bandEnd < height && !rowIsBlank(ink, width, bandEnd)) {
                    bandEnd++;
                }

                int index = readIndex(ink, width, y);
                String value = readValue(ink, width, y, bandEnd, INDEX_STRIP_WIDTH + 4);

                for (int row = y; row < bandEnd; row++) {
                    for (int x = 0; x < width; x++) {
                        if (ink[row * width + x]) {
                            totalInk++;
                        }
                    }
                }
                explainedInk += (bandEnd - y) * INDEX_STRIP_WIDTH;

                y = bandEnd - 1;

                if (index >= 0 && index < MockOcrEngine.SUPPORTED_FIELDS.size() && !value.isEmpty()) {
                    entries.add(new Entry(index, value));
                }
            }

            if (entries.isEmpty()) {
                return null;
            }

            // The confidence is a function of how much of the ink is NOT accounted for
            // by the characters. A clean document has almost no unexplained ink; a
            // noisy one has a lot.
            double unexplained = Math.max(0, totalInk - explainedInk);
            double noiseRatio = totalInk == 0 ? 0 : unexplained / (double) totalInk;
            double confidence = CLEAN_CONFIDENCE * (1 - Math.min(0.9, noiseRatio));

            return new MockDocument(entries, Math.max(0.05, confidence));
        }

        /**
         * Reads the field index from the index strip.
         *
         * <p>The strip is five cells, each either filled or blank, holding the
         * index's five bits with the least significant bit first. A cell is filled
         * if ANY of its pixels is ink, so a partially-thresholded cell still reads
         * correctly.
         *
         * @param ink the ink mask
         * @param width the image width
         * @param top the band's first row
         * @return the index, or -1 if the strip is unreadable
         */
        private static int readIndex(boolean[] ink, int width, int top) {
            int index = 0;
            for (int bit = 0; bit < 5; bit++) {
                int cellLeft = 4 + bit * (CHAR_WIDTH + STROKE_SCALE);
                if (cellLeft + 5 * STROKE_SCALE > width) {
                    return -1;
                }
                boolean filled = false;
                for (int row = top; row < top + 7 * STROKE_SCALE && row < top + BAND_HEIGHT;
                        row++) {
                    for (int column = 0; column < 5 * STROKE_SCALE; column++) {
                        if (row < 0 || row * width + cellLeft + column >= ink.length) {
                            continue;
                        }
                        if (ink[row * width + cellLeft + column]) {
                            filled = true;
                            break;
                        }
                    }
                    if (filled) {
                        break;
                    }
                }
                if (filled) {
                    index |= (1 << bit);
                }
            }
            return index;
        }

        /**
         * Whether a row has no ink in it.
         *
         * @param ink the ink mask
         * @param width the image width
         * @param y the row
         * @return {@code true} if the row is blank
         */
        private static boolean rowIsBlank(boolean[] ink, int width, int y) {
            for (int x = 0; x < width; x++) {
                if (ink[y * width + x]) {
                    return false;
                }
            }
            return true;
        }

        /**
         * Reads the value in a band.
         *
         * <p>The value is segmented into 6-pixel cells and each cell is matched
         * against the block font. The value ENDS at the last cell with any ink in it,
         * so trailing blank cells are not part of the value.
         *
         * @param ink the ink mask
         * @param width the image width
         * @param top the first row of the value
         * @param bottom the row after the last row of the value
         * @return the value read
         */
        private static String readValue(
                boolean[] ink, int width, int top, int bottom, int valueLeft) {
            if (bottom <= top) {
                return "";
            }

            // Find the last column with any ink, so the value's cells are known.
            int lastInkedColumn = -1;
            for (int x = valueLeft; x < width; x++) {
                for (int y = top; y < bottom; y++) {
                    if (ink[y * width + x]) {
                        lastInkedColumn = x;
                        break;
                    }
                }
            }
            if (lastInkedColumn < 0) {
                return "";
            }

            StringBuilder value = new StringBuilder();
            for (int cell = 0; cell * CHAR_WIDTH + valueLeft <= lastInkedColumn; cell++) {
                int cellLeft = valueLeft + cell * CHAR_WIDTH;
                String character = readCharacter(ink, width, top, bottom, cellLeft);
                if (character.isEmpty()) {
                    break;
                }
                value.append(character);
            }
            return value.toString();
        }

        /**
         * Reads one character from a cell.
         *
         * @param ink the ink mask
         * @param width the image width
         * @param top the first row of the value
         * @param bottom the row after the last row of the value
         * @param cellLeft the cell's left column
         * @return the character, or an empty string if the cell is blank
         */
        private static String readCharacter(
                boolean[] ink, int width, int top, int bottom, int cellLeft) {
            boolean[] cell = new boolean[5 * 7];
            boolean anyInk = false;

            // The cell is sampled at the stroke scale: each font pixel is
            // STROKE_SCALE wide, so the reader samples the CENTRE of each font
            // pixel's block rather than its top-left corner.
            for (int row = 0; row < 7; row++) {
                int y = top + row * STROKE_SCALE + STROKE_SCALE / 2;
                if (y >= bottom) {
                    break;
                }
                for (int column = 0; column < 5; column++) {
                    int x = cellLeft + column * STROKE_SCALE + STROKE_SCALE / 2;
                    if (x >= width) {
                        continue;
                    }
                    boolean on = ink[y * width + x];
                    cell[row * 5 + column] = on;
                    anyInk |= on;
                }
            }

            if (!anyInk) {
                return "";
            }

            String best = "";
            int bestScore = -1;
            for (Map.Entry<Character, boolean[]> glyph : BlockFont.GLYPHS.entrySet()) {
                int score = 0;
                for (int i = 0; i < cell.length; i++) {
                    if (cell[i] == glyph.getValue()[i]) {
                        score++;
                    }
                }
                if (score > bestScore) {
                    bestScore = score;
                    best = String.valueOf(glyph.getKey());
                }
            }
            return best;
        }

        /**
         * Encodes a mock document as PNG bytes.
         *
         * @param fields the field values
         * @return the PNG bytes
         */
        public static byte[] drawToPng(Map<String, String> fields) {
            BufferedImage image = draw(fields);
            try (ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                ImageIO.write(image, "png", out);
                return out.toByteArray();
            } catch (IOException e) {
                throw new IllegalStateException("the mock document could not be encoded", e);
            }
        }

        /**
         * Decodes a mock document from PNG bytes.
         *
         * @param bytes the PNG bytes
         * @return the document, or {@code null} if the bytes are not a mock document
         */
        public static MockDocument decodeFromPng(byte[] bytes) {
            try (InputStream in = new ByteArrayInputStream(bytes)) {
                BufferedImage image = ImageIO.read(in);
                return image == null ? null : decode(image);
            } catch (IOException e) {
                throw new IllegalStateException("the mock document could not be decoded", e);
            }
        }
    }

    /**
     * A hand-rolled 5x7 block font.
     *
     * <p><strong>WHY NOT A JAVA FONT.</strong> Because a JDK font's rendering depends
     * on the font configuration of whichever machine runs the tests, so the same
     * document would be read differently on a laptop, in CI, and in the container.
     * The mock's readings have to be identical everywhere, or the known-answer
     * fixture stops being a known-answer fixture.
     *
     * <p>Each glyph is 35 booleans: five columns by seven rows, row-major.
     */
    public static final class BlockFont {

        /**
         * The glyph shapes, one row of five characters per line.
         *
         * <p>'#' is ink and '.' is paper.
         *
         * <p><strong>WHY THIS IS DECLARED BEFORE {@link #GLYPHS}.</strong> Because a
         * class's static fields are initialised in the order they are DECLARED, and
         * {@code GLYPHS} is built from this table. If the table were declared after
         * it, {@code GLYPHS} would be built from a null table and the class would
         * fail to initialise — with a failure that looks like a bug in the font
         * rather than in the declaration order.
         */
        private static final String[][] GLYPH_SOURCE = {
                {"A", ".###.", "#...#", "#...#", "#####", "#...#", "#...#", "#...#"},
                {"B", "####.", "#...#", "#...#", "####.", "#...#", "#...#", "####."},
                {"C", ".###.", "#...#", "#....", "#....", "#....", "#...#", ".###."},
                {"D", "####.", "#...#", "#...#", "#...#", "#...#", "#...#", "####."},
                {"E", "#####", "#....", "#....", "####.", "#....", "#....", "#####"},
                {"F", "#####", "#....", "#....", "####.", "#....", "#....", "#...."},
                {"G", ".###.", "#...#", "#....", "#.###", "#...#", "#...#", ".###."},
                {"H", "#...#", "#...#", "#...#", "#####", "#...#", "#...#", "#...#"},
                {"I", ".###.", "..#..", "..#..", "..#..", "..#..", "..#..", ".###."},
                {"J", "..###", "...#.", "...#.", "...#.", "...#.", "#..#.", ".##.."},
                {"K", "#...#", "#..#.", "#.#..", "##...", "#.#..", "#..#.", "#...#"},
                {"L", "#....", "#....", "#....", "#....", "#....", "#....", "#####"},
                {"M", "#...#", "##.##", "#.#.#", "#.#.#", "#...#", "#...#", "#...#"},
                {"N", "#...#", "##..#", "#.#.#", "#..##", "#...#", "#...#", "#...#"},
                {"O", ".###.", "#...#", "#...#", "#...#", "#...#", "#...#", ".###."},
                {"P", "####.", "#...#", "#...#", "####.", "#....", "#....", "#...."},
                {"Q", ".###.", "#...#", "#...#", "#...#", "#.#.#", "#..#.", ".##.#"},
                {"R", "####.", "#...#", "#...#", "####.", "#.#..", "#..#.", "#...#"},
                {"S", ".####", "#....", "#....", ".###.", "....#", "....#", "####."},
                {"T", "#####", "..#..", "..#..", "..#..", "..#..", "..#..", "..#.."},
                {"U", "#...#", "#...#", "#...#", "#...#", "#...#", "#...#", ".###."},
                {"V", "#...#", "#...#", "#...#", "#...#", "#...#", ".#.#.", "..#.."},
                {"W", "#...#", "#...#", "#...#", "#.#.#", "#.#.#", "##.##", "#...#"},
                {"X", "#...#", "#...#", ".#.#.", "..#..", ".#.#.", "#...#", "#...#"},
                {"Y", "#...#", "#...#", ".#.#.", "..#..", "..#..", "..#..", "..#.."},
                {"Z", "#####", "....#", "...#.", "..#..", ".#...", "#....", "#####"},
                {"a", ".###.", "....#", ".####", "#...#", ".####", "....#", ".###."},
                {"b", "#....", "#....", "####.", "#...#", "#...#", "#...#", "####."},
                {"c", ".###.", "#...#", "#....", "#....", "#....", "#...#", ".###."},
                {"d", "....#", "....#", ".####", "#...#", "#...#", "#...#", ".####"},
                {"e", ".###.", "#...#", "#####", "#....", "#....", "#...#", ".###."},
                {"f", "..##.", ".#..#", ".#...", "####.", ".#...", ".#...", ".#..."},
                {"g", ".####", "#...#", "#...#", ".####", "....#", "#...#", ".###."},
                {"h", "#....", "#....", "####.", "#...#", "#...#", "#...#", "#...#"},
                {"i", "..#..", ".....", ".##..", "..#..", "..#..", "..#..", ".###."},
                {"j", "...#.", ".....", "..##.", "...#.", "...#.", "#..#.", ".##.."},
                {"k", "#....", "#....", "#..#.", "#.#..", "##...", "#.#..", "#..#."},
                {"l", ".##..", "..#..", "..#..", "..#..", "..#..", "..#..", ".###."},
                {"m", ".....", ".....", "##.#.", "#.#.#", "#.#.#", "#.#.#", "#...#"},
                {"n", ".....", ".....", "####.", "#...#", "#...#", "#...#", "#...#"},
                {"o", ".....", ".....", ".###.", "#...#", "#...#", "#...#", ".###."},
                {"p", ".....", ".....", "####.", "#...#", "#...#", "####.", "#...."},
                {"q", ".....", ".....", ".####", "#...#", ".####", "....#", "....#"},
                {"r", ".....", ".....", "#.##.", "##..#", "#....", "#....", "#...."},
                {"s", ".....", ".....", ".####", "#....", ".###.", "....#", "####."},
                {"t", ".#...", ".#...", "####.", ".#...", ".#...", ".#..#", "..##."},
                {"u", ".....", ".....", "#...#", "#...#", "#...#", "#...#", ".###."},
                {"v", ".....", ".....", "#...#", "#...#", "#...#", ".#.#.", "..#.."},
                {"w", ".....", ".....", "#...#", "#.#.#", "#.#.#", "#.#.#", ".#.#."},
                {"x", ".....", ".....", "#...#", ".#.#.", "..#..", ".#.#.", "#...#"},
                {"y", ".....", ".....", "#...#", "#...#", ".####", "....#", ".###."},
                {"z", ".....", ".....", "#####", "...#.", "..#..", ".#...", "#####"},
                {"0", ".###.", "#...#", "#..##", "#.#.#", "##..#", "#...#", ".###."},
                {"1", "..#..", ".##..", "..#..", "..#..", "..#..", "..#..", ".###."},
                {"2", ".###.", "#...#", "....#", "...#.", "..#..", ".#...", "#####"},
                {"3", "####.", "....#", "....#", ".###.", "....#", "....#", "####."},
                {"4", "...#.", "..##.", ".#.#.", "#..#.", "#####", "...#.", "...#."},
                {"5", "#####", "#....", "####.", "....#", "....#", "#...#", ".###."},
                {"6", ".###.", "#...#", "#....", "####.", "#...#", "#...#", ".###."},
                {"7", "#####", "....#", "...#.", "..#..", ".#...", ".#...", ".#..."},
                {"8", ".###.", "#...#", "#...#", ".###.", "#...#", "#...#", ".###."},
                {"9", ".###.", "#...#", "#...#", ".####", "....#", "#...#", ".###."},
                // The space has a VISIBLE marker on its baseline.
                //
                // A blank cell would be indistinguishable from the end of the
                // value, so "Rahim Uddin" would be read as "Rahim" and "Uddin"
                // would be silently lost. A short underline at the bottom of the
                // cell marks the space as a character rather than as the end.
                {" ", ".....", ".....", ".....", ".....", ".....", ".....", "#####"},
                {"-", ".....", ".....", ".....", "#####", ".....", ".....", "....."},
                {".", ".....", ".....", ".....", ".....", ".....", ".##..", ".##.."},
                {",", ".....", ".....", ".....", ".....", ".##..", ".##..", ".#..."},
                {"/", "....#", "...#.", "..#..", "..#..", ".#...", "#....", "#...."},
                {"'", "..#..", "..#..", ".....", ".....", ".....", ".....", "....."},
        };

        /**
         * The glyphs, keyed by the character they draw.
         */
        public static final Map<Character, boolean[]> GLYPHS = buildGlyphs();

        private BlockFont() {
        }

        /**
         * Draws a string onto a graphics context.
         *
         * @param graphics where to draw
         * @param text the text
         * @param x the left column
         * @param y the top row
         */
        public static void draw(java.awt.Graphics2D graphics, String text, int x, int y) {
            int cell = 0;
            for (int i = 0; i < text.length(); i++) {
                char character = text.charAt(i);
                boolean[] glyph = GLYPHS.get(character);
                if (glyph != null) {
                    for (int row = 0; row < 7; row++) {
                        for (int column = 0; column < 5; column++) {
                            if (glyph[row * 5 + column]) {
                                // Each font pixel is drawn as a SCALE x SCALE block.
                                //
                                // A one-pixel stroke would not be a realistic
                                // fixture. Real document text, at the resolution
                                // this pipeline works at, has strokes several
                                // pixels wide -- and a one-pixel stroke is
                                // exactly the scale at which a 3x3 median filter
                                // erodes it, so a one-pixel fixture would be
                                // testing the filter rather than the pipeline.
                                graphics.fillRect(
                                        x + cell * MockDocument.CHAR_WIDTH
                                                + column * MockDocument.STROKE_SCALE,
                                        y + row * MockDocument.STROKE_SCALE,
                                        MockDocument.STROKE_SCALE,
                                        MockDocument.STROKE_SCALE);
                            }
                        }
                    }
                }
                cell++;
            }
        }

        /**
         * Builds the glyph table from the readable strings.
         *
         * @return the glyphs
         */
        private static Map<Character, boolean[]> buildGlyphs() {
            Map<Character, boolean[]> glyphs = new LinkedHashMap<>();
            for (String[] entry : GLYPH_SOURCE) {
                char character = entry[0].charAt(0);
                boolean[] bits = new boolean[35];
                for (int row = 0; row < 7; row++) {
                    String line = entry[1 + row];
                    for (int column = 0; column < 5; column++) {
                        bits[row * 5 + column] = line.charAt(column) == '#';
                    }
                }
                glyphs.put(character, bits);
            }
            return Map.copyOf(glyphs);
        }
    }
}
