package com.ekyc.worker.document.mrz;

import java.util.List;

/**
 * Reads a Machine Readable Zone out of a document.
 *
 * <p><strong>WHY THIS IS AN INTERFACE AND NOT A CLASS.</strong> MASTER.md task 8.9
 * says it plainly:
 *
 * <blockquote>
 * Bangladesh NIDs may not use ICAO 9303 MRZ. Build the parser as a standalone,
 * well-tested component behind an interface (MrzReader) so that if the real format
 * differs, only the implementation changes — the forgery signal is too valuable to
 * lose.
 * </blockquote>
 *
 * <p>That is risk R1, and the reasoning behind the interface is the same reasoning
 * as the interface itself: the check-digit algorithm is the platform's ONLY
 * cryptographic forgery signal. A Bangladesh NID, if it turns out to have no MRZ
 * at all, would need a different reader — but it would NOT need a different
 * caller, a different audit record, or a different risk decision. Every caller
 * speaks this interface; only the class behind it changes.
 *
 * <p>The interface is therefore deliberately SMALL. A caller gets a parsed document
 * or an exception with a reason code. It does not get a partially-valid document,
 * and it does not get to choose the format — the reader infers the format from
 * the text, because the caller has an image and not a layout.
 */
public interface MrzReader {

    /**
     * Reads an MRZ from the given lines.
     *
     * <p>The lines may or may not have a trailing newline; the reader normalises
     * that. The order matters: line 1 of a TD3 and line 1 of a TD1 are different
     * fields entirely.
     *
     * @param lines the MRZ lines, in order
     * @return the parsed document
     * @throws MrzValidationException if the text is not a valid MRZ, or if any
     *                                check digit does not match
     */
    MrzDocument read(List<String> lines);

    /**
     * Reads an MRZ from a block of text.
     *
     * <p>The convenience form: the text is split on newlines and handed to
     * {@link #read(List)}.
     *
     * @param text the MRZ text
     * @return the parsed document
     * @throws MrzValidationException if the text is not a valid MRZ, or if any
     *                                check digit does not match
     */
    MrzDocument read(String text);

    /**
     * The formats this reader understands.
     *
     * <p>Callers use this to decide whether to try this reader at all. It is part
     * of the interface rather than an implementation detail because a platform
     * with two readers has to decide BETWEEN them, and it cannot do that without
     * knowing what each one covers.
     *
     * @return the supported formats
     */
    java.util.Set<MrzFormat> supportedFormats();
}
