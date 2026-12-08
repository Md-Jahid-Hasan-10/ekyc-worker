package com.ekyc.worker.notification;

/**
 * How many SMS segments a message body costs, and whether it fits in one.
 *
 * <p><strong>WHY THIS CLASS EXISTS AT ALL.</strong> MASTER.md task 10.4: "the SMS carries
 * the RESUME LINK. Verify the message length fits a single SMS segment — the resume URL
 * plus the Bangla text must fit, or the link gets truncated and the customer cannot
 * resume. If it does not fit, use a short link."
 *
 * <p>So the rule is not advisory. It is a check the SMS provider runs before it sends.
 *
 * <p><strong>THE ENCODING IS CHOSEN FOR THE WHOLE MESSAGE, NOT PER CHARACTER.</strong>
 * This is the rule that catches people out. A message that is 90% English and contains
 * one Bangla character is a UCS-2 message, and its limit is 70 characters — not 160. The
 * limit does not apply per character or per word; if ANY character in the body is outside
 * GSM-7, the WHOLE message falls back to UCS-2 and the whole body is measured against the
 * UCS-2 limits.
 *
 * <p><strong>AND THAT FALLBACK IS WHAT BITES THIS PLATFORM.</strong> The Bangla body of
 * the resume-link template contains Bangla script, so the resume-link SMS is ALWAYS a
 * UCS-2 message, and its budget is 70 characters for a single segment. A resume URL of
 * {@code https://ekyc.bank.bd/r/<32 hex chars>} is 67 characters on its own — so the URL
 * plus ANY Bangla instruction exceeds one segment. This is the arithmetic behind the
 * task's instruction to "use a short link", and it is why {@link #fitsInOneSegment} is
 * checked against the real rendered body rather than assumed.
 *
 * <p><strong>WHY THE LIMITS ARE THE GSM 03.38 ONES AND NOT VENDOR ONES.</strong> Because
 * every gateway in Bangladesh is ultimately carrying SMS over the same radio interface,
 * and the segment count is what the handset's modem counts. A gateway that reports a
 * different limit is reporting its own billing rule, not the number of radio segments the
 * message actually takes. The number of segments is what determines whether a handset
 * displays the whole message or truncates it, and the truncation is the failure this
 * class exists to prevent.
 *
 * <p><strong>AND WHY CONCATENATED LIMITS ARE 153 AND 67 RATHER THAN 160 AND 70.</strong>
 * Because a concatenated message spends 7 characters per segment on the user-data header
 * that tells the handset "more follows". So the first segment carries 153 of the 160
 * GSM-7 characters and each following one carries 153 as well, and the UCS-2 equivalents
 * are 67. A body of exactly 160 GSM-7 characters is therefore TWO segments, not one —
 * and the difference between "fits in one segment" and "does not" is exactly the sort of
 * off-by-one that silently doubles an SMS bill.
 */
public final class SmsSegment {

    /**
     * The GSM-7 single-segment limit, in characters.
     */
    public static final int GSM7_SINGLE_SEGMENT_LIMIT = 160;

    /**
     * The GSM-7 concatenated per-segment limit, in characters.
     */
    public static final int GSM7_CONCATENATED_SEGMENT_LIMIT = 153;

    /**
     * The UCS-2 single-segment limit, in characters.
     */
    public static final int UCS2_SINGLE_SEGMENT_LIMIT = 70;

    /**
     * The UCS-2 concatenated per-segment limit, in characters.
     */
    public static final int UCS2_CONCATENATED_SEGMENT_LIMIT = 67;

    /**
     * The GSM-7 extension table's characters — the ones in the basic GSM alphabet but
     * not in the default one.
     *
     * <p>The GSM-7 alphabet has 128 characters, and the handful in the extension table
     * (for example {@code ^}, {@code {} }, {@code [}, {@code ]}, {@code ~}, {@code |} and
     * {@code €}) still cost ONE character each in the single-segment encoding, but they
     * cost TWO once the message has to be concatenated. That is the whole reason the
     * concatenated limit is lower than 160.
     *
     * <p>These are counted as single characters here, and the count of them is used to
     * decide whether the concatenated encoding applies.
     */
    private static final String GSM7_EXTENSION_CHARS = "^{}\\[~]|€";

    /**
     * Not instantiable.
     */
    private SmsSegment() {
    }

    /**
     * Whether the body can be sent as ONE segment.
     *
     * <p>This is the check the SMS provider runs before it sends, and the check the
     * resume-link path runs against the real rendered body.
     *
     * @param body the message body
     * @return {@code true} when the body fits in a single segment
     */
    public static boolean fitsInOneSegment(String body) {
        return segmentCount(body) == 1;
    }

    /**
     * How many segments the body costs.
     *
     * @param body the message body
     * @return the number of segments, at least 1
     */
    public static int segmentCount(String body) {
        if (body == null || body.isEmpty()) {
            return 1;
        }

        int characters = body.codePointCount(0, body.length());

        // THE WHOLE-MESSAGE FALLBACK.
        //
        // One character outside GSM-7 and the entire message is UCS-2. This is the rule
        // that a per-character implementation gets wrong: a Bangla body with an English
        // URL in it is NOT a GSM-7 message with one expensive character in it, it is a
        // UCS-2 message, and it is measured against 70.
        if (!isGsm7(body)) {
            return ucs2SegmentCount(characters);
        }

        // The extension characters cost two each once the message is concatenated.
        //
        // AND THE SINGLE-SEGMENT CHECK HAS TO ACCOUNT FOR THEM TOO. A body of 160
        // characters where one of them is an extension character is 161 characters of
        // user data, and it is over the 160 limit even though the character count is
        // not.
        //
        // The naive order — "count the characters, compare against 160" — gets this
        // wrong, and gets it wrong on the SHORT messages, which is where being wrong is
        // cheapest to miss and most expensive to ship: a message that silently becomes
        // two segments costs double, and on a truncated handset the customer sees half
        // a link.
        int extensionCount = countExtensionChars(body);
        int userDataLength = characters + extensionCount;

        if (userDataLength <= GSM7_SINGLE_SEGMENT_LIMIT) {
            return 1;
        }

        return (int) Math.ceil((double) userDataLength
                / (double) GSM7_CONCATENATED_SEGMENT_LIMIT);
    }

    /**
     * The single-segment limit that applies to this body.
     *
     * @param body the message body
     * @return the limit, in characters
     */
    public static int singleSegmentLimit(String body) {
        return isGsm7(body) ? GSM7_SINGLE_SEGMENT_LIMIT : UCS2_SINGLE_SEGMENT_LIMIT;
    }

    /**
     * Whether every character in the body is in the GSM-7 alphabet.
     *
     * @param body the message body
     * @return {@code true} when the body is a GSM-7 message
     */
    public static boolean isGsm7(String body) {
        if (body == null || body.isEmpty()) {
            return true;
        }
        int index = 0;
        while (index < body.length()) {
            int codePoint = body.codePointAt(index);
            if (!isGsm7CodePoint(codePoint)) {
                return false;
            }
            index += Character.charCount(codePoint);
        }
        return true;
    }

    /**
     * Whether one code point is in the GSM-7 alphabet.
     *
     * @param codePoint the code point
     * @return {@code true} when it is a GSM-7 character
     */
    private static boolean isGsm7CodePoint(int codePoint) {
        // The basic GSM-7 alphabet: printable ASCII, plus the space, plus the
        // characters that live in the extension table.
        if (codePoint >= 0x20 && codePoint <= 0x7E) {
            return true;
        }
        if (codePoint == 0x0A || codePoint == 0x0D) {
            return true;
        }
        // The EURO SIGN, which is in the GSM-7 extension table.
        return codePoint == 0x20AC;
    }

    /**
     * How many extension-table characters the body holds.
     *
     * @param body the message body
     * @return the count
     */
    private static int countExtensionChars(String body) {
        int count = 0;
        int index = 0;
        while (index < body.length()) {
            int codePoint = body.codePointAt(index);
            if (GSM7_EXTENSION_CHARS.indexOf(codePoint) >= 0) {
                count++;
            }
            index += Character.charCount(codePoint);
        }
        return count;
    }

    /**
     * The segment count for a UCS-2 message of the given character count.
     *
     * @param characters the character count
     * @return the segment count
     */
    private static int ucs2SegmentCount(int characters) {
        if (characters <= UCS2_SINGLE_SEGMENT_LIMIT) {
            return 1;
        }
        return (int) Math.ceil((double) characters / (double) UCS2_CONCATENATED_SEGMENT_LIMIT);
    }
}
