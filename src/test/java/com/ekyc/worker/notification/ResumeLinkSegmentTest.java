package com.ekyc.worker.notification;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Proves the resume link fits the SMS the bank actually sends.
 *
 * <p><strong>WHY THIS FILE EXISTS AND WHY IT IS ABOUT THE REAL PROVIDER.</strong>
 * Because MASTER.md task 10.4's SMS requirement is specific: "the SMS carries the RESUME
 * LINK. Verify the message length fits a single SMS segment — the resume URL plus the
 * Bangla text must fit, or the link gets truncated and the customer cannot resume. If
 * it does not fit, use a short link."
 *
 * <p>And because the requirement is not satisfiable with a FULL-LENGTH resume URL. The
 * Bangla body is UCS-2, so its budget is 70 characters, and a full-length resume URL
 * spends most of that on its own. That is a finding, not a detail, and this file is
 * where it is pinned down — because the alternative is that it is discovered during the
 * pilot, on a customer's handset, with the link cut off.
 *
 * <p><strong>AND WHY THE TEMPLATE RENDERER IS IN THE LOOP RATHER THAN A HAND-WRITTEN
 * STRING.</strong> Because the body that goes on the wire is the RENDERED body, and the
 * rendered body is what the segment rule sees. A test with a hand-written approximation
 * would pass while the real body was a character longer.
 */
class ResumeLinkSegmentTest {

    /**
     * The JSON mapper.
     */
    private final ObjectMapper objectMapper = new ObjectMapper();

    /**
     * Renders the resume-link body the way the module does.
     *
     * @param templateKey the template
     * @param locale      the locale
     * @param resumeLink  the link
     * @return the rendered body
     */
    private static String renderResumeLink(String templateKey, String locale,
                                           String resumeLink) {
        return new TemplateService(NotificationTemplates.builtIn())
                .render(templateKey, locale, Map.of("resumeLink", resumeLink));
    }

    @Test
    @DisplayName("the FULL resume-link body does NOT fit in one segment")
    void theFullResumeLinkBodyDoesNotFitInOneSegment() {
        // THE FINDING.
        //
        // A 32-character token on a realistic host gives a URL of around 67
        // characters. The Bangla instruction around it pushes the body past the 70
        // character UCS-2 limit — so the message splits, and on a handset that shows
        // one segment the customer sees a link cut off mid-token.
        String fullLengthLink = "https://ekyc.bank.bd/r/"
                + "a1b2c3d4e5f6a7b8c9d0e1f2a3b4c5d6";

        String body = renderResumeLink(NotificationTemplates.RESUME_LINK, "bn",
                fullLengthLink);

        int characters = body.codePointCount(0, body.length());
        int segments = SmsSegment.segmentCount(body);

        assertThat(SmsSegment.isGsm7(body))
                .as("the body contains Bangla, so it is UCS-2 and its budget is 70 "
                        + "characters — not 160")
                .isFalse();
        assertThat(characters)
                .as("the body is %d characters", characters)
                .isGreaterThan(SmsSegment.UCS2_SINGLE_SEGMENT_LIMIT);
        assertThat(segments)
                .as("so it is %d segments, and the link WILL be truncated", segments)
                .isGreaterThan(1);
    }

    @Test
    @DisplayName("the FULL body cannot fit even with NO link in it")
    void theFullBodyCannotFitEvenWithNoLinkInIt() {
        // WHY THIS IS NOT FIXED BY SHORTENING THE LINK ALONE.
        //
        // The full body's Bangla instruction text alone is 106 characters — over the 70
        // character budget before any link is added. So a short link alone does not
        // rescue the full body; the BODY has to be shorter too. That is why there is a
        // second template.
        String body = renderResumeLink(NotificationTemplates.RESUME_LINK, "bn", "");

        assertThat(body.codePointCount(0, body.length()))
                .as("the instruction text alone is %d characters",
                        body.codePointCount(0, body.length()))
                .isGreaterThan(SmsSegment.UCS2_SINGLE_SEGMENT_LIMIT);
    }

    @Test
    @DisplayName("the SHORT body with a SHORT link DOES fit in one segment")
    void theShortBodyWithAShortLinkDoesFitInOneSegment() {
        // THE FIX THE TASK ASKS FOR.
        //
        // "If it does not fit, use a short link." A short link on the bank's OWN
        // domain — not a third-party shortener, because some carriers filter links
        // from unauthorized domains — plus the short body brings the message back
        // inside one segment.
        String shortLink = "https://ekyc.bank.bd/r/Ab3xK";

        String body = renderResumeLink(NotificationTemplates.RESUME_LINK_SHORT, "bn",
                shortLink);

        assertThat(SmsSegment.fitsInOneSegment(body))
                .as("the body is %d characters, which is inside the 70 character UCS-2 "
                        + "limit", body.codePointCount(0, body.length()))
                .isTrue();
    }

    @Test
    @DisplayName("the SHORT body with a FULL-length link does NOT fit")
    void theShortBodyWithAFullLengthLinkDoesNotFit() {
        // THE TWO HALVES OF THE FIX ARE BOTH NEEDED.
        //
        // A short body with a long link is still two segments, and it is still a
        // truncated link. So the deployment needs BOTH: the short template AND a short
        // link from the API's side.
        String fullLengthLink = "https://ekyc.bank.bd/r/"
                + "a1b2c3d4e5f6a7b8c9d0e1f2a3b4c5d6";

        String body = renderResumeLink(NotificationTemplates.RESUME_LINK_SHORT, "bn",
                fullLengthLink);

        assertThat(SmsSegment.fitsInOneSegment(body))
                .as("the body is %d characters", body.codePointCount(0, body.length()))
                .isFalse();
    }

    @Test
    @DisplayName("the real SMS provider REFUSES a resume link that will not fit")
    void theRealSmsProviderRefusesAResumeLinkThatWillNotFit() {
        // AND THE REFUSAL HAPPENS BEFORE THE GATEWAY IS CALLED.
        //
        // The endpoint points at a port nothing is listening on. If the provider
        // called it, the failure would be a TRANSPORT failure — and the test would
        // prove nothing about the segment rule. A TRANSIENT failure instead of an
        // INVALID_RECIPIENT one proves the refusal came first.
        SslWirelessSmsNotificationProvider provider =
                new SslWirelessSmsNotificationProvider(
                        "http://127.0.0.1:1/send-sms", "secret-token", "EKYCBANK",
                        "880", Duration.ofMillis(500), objectMapper);

        String tooLong = renderResumeLink(NotificationTemplates.RESUME_LINK_SHORT, "bn",
                "https://ekyc.bank.bd/r/a1b2c3d4e5f6a7b8c9d0e1f2a3b4c5d6");

        assertThatThrownBy(() -> provider.send(NotificationChannel.SMS,
                "+8801712345678", tooLong))
                .isInstanceOf(NotificationDeliveryException.class)
                .satisfies(thrown -> {
                    NotificationDeliveryException failure =
                            (NotificationDeliveryException) thrown;
                    assertThat(failure.failure())
                            .as("a body that will be truncated is refused BEFORE the "
                                    + "call, so the failure is about the message and not "
                                    + "about the transport")
                            .isEqualTo(NotificationProviderFailure.INVALID_RECIPIENT);
                    assertThat(failure.getMessage())
                            .as("the message has to say what to do about it")
                            .contains("short link");
                });
    }

    @Test
    @DisplayName("the SHORT template still treats the link as a credential")
    void theShortTemplateStillTreatsTheLinkAsACredential() {
        NotificationTemplates templates = NotificationTemplates.builtIn();

        assertThat(templates.carriesCredential(NotificationTemplates.RESUME_LINK_SHORT))
                .as("the short template carries the SAME resume token, so the log body "
                        + "must omit it in exactly the way the full one does")
                .isTrue();

        String logBody = new TemplateService(templates).renderForLog(
                NotificationTemplates.RESUME_LINK_SHORT, "bn",
                Map.of("resumeLink", "https://ekyc.bank.bd/r/SECRET-TOKEN-123"));

        assertThat(logBody)
                .as("THE LINK IS THE CREDENTIAL. A log that carries the resume token is a "
                        + "credential store")
                .doesNotContain("SECRET-TOKEN-123");
    }

    @Test
    @DisplayName("the English resume-link body is measured at the same limit")
    void theEnglishResumeLinkBodyIsMeasuredAtTheSameLimit() {
        // THE LOCALE DOES NOT CHANGE THE ARITHMETIC'S SHAPE, ONLY ITS LIMIT.
        //
        // The English body is pure ASCII, so it is GSM-7 and its budget is 160 — but
        // the URL is the same length in both locales, so the English body can fit where
        // the Bangla one does not. This matters because the fallback locale is Bangla
        // (the module's FALLBACK_LOCALE), so the BANGLA case is the one that has to
        // work.
        String link = "https://ekyc.bank.bd/r/Ab3xK";

        String english = renderResumeLink(NotificationTemplates.RESUME_LINK_SHORT,
                "en", link);
        String bangla = renderResumeLink(NotificationTemplates.RESUME_LINK_SHORT,
                "bn", link);

        assertThat(SmsSegment.isGsm7(english)).isTrue();
        assertThat(SmsSegment.isGsm7(bangla)).isFalse();
        assertThat(SmsSegment.singleSegmentLimit(english))
                .isEqualTo(SmsSegment.GSM7_SINGLE_SEGMENT_LIMIT);
        assertThat(SmsSegment.singleSegmentLimit(bangla))
                .isEqualTo(SmsSegment.UCS2_SINGLE_SEGMENT_LIMIT);
    }
}
