package com.ekyc.worker.document.mrz;

/**
 * The MRZ formats this parser understands.
 *
 * <p>ICAO 9303 defines several Machine Readable Zone layouts. Only two of them are
 * in scope here, because only those two appear on the identity documents this
 * platform accepts:
 *
 * <ul>
 *   <li>{@link #TD3} — the passport book. Two lines of 44 characters.</li>
 *   <li>{@link #TD1} — the identity card. Three lines of 30 characters.</li>
 * </ul>
 *
 * <p><strong>Why the format is detected rather than declared.</strong> The caller
 * of a document parser has an image, not a layout. The format is a property of
 * what was photographed, so the reader infers it from the shape of the text and
 * reports what it inferred — so a caller that guessed wrong gets told, rather
 * than getting a plausible-looking parse of the wrong format.
 */
public enum MrzFormat {

    /** A passport book (TD3): two lines of 44 characters. */
    TD3(2, 44),

    /** An identity card (TD1): three lines of 30 characters. */
    TD1(3, 30);

    private final int lineCount;
    private final int lineLength;

    MrzFormat(int lineCount, int lineLength) {
        this.lineCount = lineCount;
        this.lineLength = lineLength;
    }

    /**
     * The number of lines this format has.
     *
     * @return the line count
     */
    public int lineCount() {
        return lineCount;
    }

    /**
     * The number of characters per line this format has.
     *
     * @return the line length
     */
    public int lineLength() {
        return lineLength;
    }

    /**
     * The total number of characters the MRZ occupies.
     *
     * @return the total length
     */
    public int totalLength() {
        return lineCount * lineLength;
    }
}
