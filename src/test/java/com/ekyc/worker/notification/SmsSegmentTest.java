package com.ekyc.worker.notification;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Proves the SMS segment arithmetic.
 *
 * <p><strong>WHY THIS FILE IS A UNIT TEST AND NOT PART OF AN INTEGRATION TEST.</strong>
 * Because the arithmetic is the load-bearing part of task 10.4's requirement that the
 * resume link fit in one segment, and because an integration test that sends a real SMS
 * to check its length is not a test — it is a bill.
 */
class SmsSegmentTest {

    @Test
    @DisplayName("an English message of 160 characters is one segment")
    void anEnglishMessageOf160CharactersIsOneSegment() {
        String body = "a".repeat(160);

        assertThat(SmsSegment.segmentCount(body))
                .as("160 GSM-7 characters is exactly the single-segment limit")
                .isEqualTo(1);
        assertThat(SmsSegment.fitsInOneSegment(body)).isTrue();
    }

    @Test
    @DisplayName("an English message of 161 characters is two segments")
    void anEnglishMessageOf161CharactersIsTwoSegments() {
        String body = "a".repeat(161);

        assertThat(SmsSegment.segmentCount(body))
                .as("one character past the limit is a second segment")
                .isEqualTo(2);
        assertThat(SmsSegment.fitsInOneSegment(body)).isFalse();
    }

    @Test
    @DisplayName("a Bangla message of 70 characters is one segment")
    void aBanglaMessageOf70CharactersIsOneSegment() {
        String body = "আ".repeat(70);

        assertThat(SmsSegment.segmentCount(body))
                .as("70 UCS-2 characters is exactly the single-segment limit")
                .isEqualTo(1);
    }

    @Test
    @DisplayName("a Bangla message of 71 characters is two segments")
    void aBanglaMessageOf71CharactersIsTwoSegments() {
        String body = "আ".repeat(71);

        assertThat(SmsSegment.segmentCount(body)).isEqualTo(2);
    }

    @Test
    @DisplayName("ONE Bangla character drops the WHOLE message to the UCS-2 limit")
    void oneBanglaCharacterDropsTheWholeMessageToTheUcs2Limit() {
        // THE CASE THAT A PER-CHARACTER IMPLEMENTATION GETS WRONG.
        //
        // 150 ASCII characters plus ONE Bangla character. A per-character counting
        // implementation would call this a 151-character GSM-7 message and say it fits
        // in one segment. It is not: the encoding is chosen for the whole message, so
        // this is a UCS-2 message of 151 characters, which is three segments.
        String body = "a".repeat(150) + "আ";

        assertThat(SmsSegment.isGsm7(body))
                .as("the message contains a character outside GSM-7")
                .isFalse();
        assertThat(SmsSegment.singleSegmentLimit(body))
                .as("the limit that applies is the UCS-2 one, not the GSM-7 one")
                .isEqualTo(SmsSegment.UCS2_SINGLE_SEGMENT_LIMIT);
        assertThat(SmsSegment.segmentCount(body))
                .as("151 UCS-2 characters is three segments of 67")
                .isEqualTo(3);
        assertThat(SmsSegment.fitsInOneSegment(body)).isFalse();
    }

    @Test
    @DisplayName("a Bangla message with a URL in it is measured at the UCS-2 limit")
    void aBanglaMessageWithAUrlInItIsMeasuredAtTheUcs2Limit() {
        // THE SHAPE THIS PLATFORM ACTUALLY SENDS.
        //
        // The resume-link body is a Bangla sentence with a URL in it. The URL is ASCII
        // and would fit in a GSM-7 message on its own; the Bangla around it is what
        // makes the whole thing UCS-2.
        String body = "আপনার পরিচয় যাচাই চালিয়ে যান: https://ekyc.bank.bd/r/abc123।";

        assertThat(SmsSegment.isGsm7(body)).isFalse();
        assertThat(SmsSegment.singleSegmentLimit(body))
                .isEqualTo(SmsSegment.UCS2_SINGLE_SEGMENT_LIMIT);
    }

    @Test
    @DisplayName("an extension character costs double once the message is concatenated")
    void anExtensionCharacterCostsDoubleOnceTheMessageIsConcatenated() {
        // The GSM-7 extension characters cost ONE character in a single-segment
        // message and TWO in a concatenated one.
        //
        // So 153 'a's plus one '|' is 154 characters of text but 155 characters of
        // user data. That still fits in ONE 160-character segment, because the
        // single-segment limit is 160 and not 153 — the lower 153 limit applies only
        // once the message has to be split.
        String fits = "a".repeat(153) + "|";

        assertThat(SmsSegment.segmentCount(fits))
                .as("155 characters of user data is within the 160 single-segment limit")
                .isEqualTo(1);

        // BUT 160 'a's plus one '|' is 161 characters of text and 162 of user data,
        // which is over the 160 single-segment limit AND over the 153 concatenated
        // one — so it is two segments.
        String splits = "a".repeat(160) + "|";

        assertThat(SmsSegment.segmentCount(splits))
                .as("162 characters of user data exceeds the 160 single-segment limit, "
                        + "and 162 over the 153 concatenated limit is two segments")
                .isEqualTo(2);
    }

    @Test
    @DisplayName("a message of exactly 153 characters is one segment")
    void aMessageOfExactly153CharactersIsOneSegment() {
        String body = "a".repeat(153);

        assertThat(SmsSegment.segmentCount(body))
                .as("153 GSM-7 characters is the concatenated limit and is still one segment")
                .isEqualTo(1);
    }

    @Test
    @DisplayName("an empty body is one segment, not zero")
    void anEmptyBodyIsOneSegmentNotZero() {
        assertThat(SmsSegment.segmentCount(""))
                .as("a zero-segment count would divide by zero downstream")
                .isEqualTo(1);
        assertThat(SmsSegment.segmentCount(null)).isEqualTo(1);
    }

    @Test
    @DisplayName("a surrogate pair is counted as ONE character")
    void aSurrogatePairIsCountedAsOneCharacter() {
        // A character outside the BMP — an emoji, for example — is two Java chars but
        // ONE character to the handset. Counting UTF-16 code units would report twice
        // the real length and would reject a message that fits.
        String body = "😀".repeat(70);

        assertThat(SmsSegment.segmentCount(body))
                .as("70 astral characters is 140 UTF-16 units but 70 characters")
                .isEqualTo(1);
    }

    @Test
    @DisplayName("the REAL resume-link body does NOT fit in one segment")
    void theRealResumeLinkBodyDoesNotFitInOneSegment() {
        // THE FINDING THIS TASK EXISTS TO PRODUCE.
        //
        // The built-in Bangla resume-link template, with a realistic full-length resume
        // URL, is more than one segment. That is why the short link is not an
        // optimisation — it is a requirement.
        String body = new TemplateService(NotificationTemplates.builtIn())
                .render(NotificationTemplates.RESUME_LINK, "bn",
                        Map.of("resumeLink", "https://ekyc.bank.bd/r/"
                                + "a".repeat(32)));

        int segments = SmsSegment.segmentCount(body);

        assertThat(segments)
                .as("the full-length resume URL plus the Bangla instruction is %d UCS-2 "
                        + "characters, which is %d segments. The resume link needs a SHORT "
                        + "link to fit in one, and the task says to use one",
                        body.codePointCount(0, body.length()), segments)
                .isGreaterThan(1);
    }
}
