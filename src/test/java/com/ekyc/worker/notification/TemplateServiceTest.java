package com.ekyc.worker.notification;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Proves that the customer notification cannot leak an internal detail.
 *
 * <p><strong>SCENARIO #12: "Assert on the rendered message body, not on the object."</strong>
 * Every test here reads the STRING that would go to the customer. A test that asserted on
 * the parameter map would pass against a template that interpolated a reason code into the
 * text — the map was clean and the body was not. The body is what the customer reads, so
 * the body is what is asserted on.
 *
 * <p><strong>AND WHY THE PARAMETER FILTER IS TESTED SEPARATELY FROM THE TEMPLATE
 * BODIES.</strong> Because the filter is the part that catches a FUTURE change. The
 * template bodies are sanitized today; the filter is what guarantees that a caller
 * passing {@code reasonCode=...} cannot get it into a message, whether the template
 * happens to want it or not.
 */
class TemplateServiceTest {

    private final TemplateService templateService =
            new TemplateService(NotificationTemplates.builtIn());

    // -------------------------------------------------------------------------
    //  The parameter filter
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a reason code passed as a parameter is DROPPED, not rendered")
    void aReasonCodePassedAsAParameterIsDroppedNotRendered() {
        String body = templateService.render(
                NotificationTemplates.DECISION_REJECTED,
                "en",
                Map.of("caseReference", "KYC-1234",
                        "reasonCode", "FACE_MATCH_BELOW_THRESHOLD"));

        assertThat(body)
                .as("MASTER.md scenario #12: a customer notification must never contain an "
                        + "internal reason code. 'We could not verify your identity' is "
                        + "acceptable; 'FACE_MATCH failed with score 0.62 against threshold "
                        + "0.75' is not. The reason code was passed as a PARAMETER — the "
                        + "caller could not have known it would be filtered — so the "
                        + "filter, not the caller's carelessness, is what stopped it")
                .doesNotContain("FACE_MATCH_BELOW_THRESHOLD")
                .doesNotContain("reasonCode");
    }

    @Test
    @DisplayName("the disallowed parameter is DROPPED — not merely absent from today's body")
    void theDisallowedParameterIsDroppedNotMerelyAbsentFromTodaysBody() {
        // THE ASSERTION THAT PROVES THE FILTER, RATHER THAN THE TEMPLATE.
        //
        // The test above asserts that the reason code does not appear in the rendered
        // body — and that test PASSES against a filter that does not exist at all,
        // because no template's body mentions {reasonCode}. It is a true statement about
        // today's bodies and a useless statement about the FILTER.
        //
        // So the filter's effect is asserted directly: the parameter is gone from the
        // set the renderer was given.
        //
        // AND WHY THAT MATTERS. If the parameter were merely KEPT, then the day somebody
        // added {reasonCode} to the rejected-decision body, the reason code would reach
        // the customer — and the body assertion above would STILL PASS, because it was
        // only ever checking the body as it is today. The filter is what makes that
        // future edit impossible.
        Map<String, String> filtered = templateService.filteredParameters(
                NotificationTemplates.DECISION_REJECTED,
                Map.of("caseReference", "KYC-1234",
                        "reasonCode", "FACE_MATCH_BELOW_THRESHOLD"));

        assertThat(filtered)
                .as("the reason code must be DROPPED by the filter, not merely unused by "
                        + "today's template. A kept-but-unused parameter becomes a leak the "
                        + "moment a template starts mentioning it, and a body-only assertion "
                        + "would not notice")
                .containsOnlyKeys("caseReference")
                .doesNotContainKey("reasonCode");

        assertThat(filtered.get("caseReference"))
                .as("the ALLOWED parameter survives — the filter must not be so aggressive "
                        + "that it drops everything, or every notification would be empty")
                .isEqualTo("KYC-1234");
    }

    @Test
    @DisplayName("EVERY disallowed parameter is dropped, not just the reason code")
    void everyDisallowedParameterIsDropped() {
        Map<String, String> filtered = templateService.filteredParameters(
                NotificationTemplates.DECISION_REJECTED,
                Map.of("caseReference", "KYC-1234",
                        "riskScore", "0.62",
                        "threshold", "0.75",
                        "providerName", "aws-rekognition",
                        "modelVersion", "rekognition-2024",
                        "reviewerComment", "the document looked odd"));

        assertThat(filtered)
                .as("every one of the six things MASTER.md names as forbidden must be "
                        + "dropped by the filter — a filter that stopped only the reason "
                        + "code would let a risk score through")
                .containsOnlyKeys("caseReference");
    }

    @Test
    @DisplayName("a risk score, a threshold, a provider name and a model version are all dropped")
    void aRiskScoreAThresholdAProviderNameAndAModelVersionAreAllDropped() {
        Map<String, String> parameters = new LinkedHashMap<>();
        parameters.put("caseReference", "KYC-1234");
        parameters.put("riskScore", "0.62");
        parameters.put("threshold", "0.75");
        parameters.put("providerName", "aws-rekognition");
        parameters.put("modelVersion", "rekognition-2024");
        parameters.put("reviewerComment", "the document looked odd");

        String body = templateService.render(
                NotificationTemplates.DECISION_REJECTED, "en", parameters);

        assertThat(body)
                .as("the six things MASTER.md names as forbidden in a customer "
                        + "notification: a reason code, a risk score, a threshold, a "
                        + "provider name, a model version and a reviewer comment")
                .doesNotContain("0.62")
                .doesNotContain("0.75")
                .doesNotContain("aws-rekognition")
                .doesNotContain("rekognition-2024")
                .doesNotContain("the document looked odd")
                .doesNotContain("riskScore")
                .doesNotContain("threshold")
                .doesNotContain("providerName")
                .doesNotContain("modelVersion")
                .doesNotContain("reviewerComment");
    }

    @Test
    @DisplayName("an allowed parameter IS rendered")
    void anAllowedParameterIsRendered() {
        String body = templateService.render(
                NotificationTemplates.DECISION_APPROVED,
                "en",
                Map.of("caseReference", "KYC-1234"));

        assertThat(body)
                .as("the filter must not be so aggressive that it drops everything — a "
                        + "notification with no reference in it is a notification the "
                        + "customer cannot quote")
                .contains("KYC-1234");
    }

    @Test
    @DisplayName("a disallowed parameter does not appear even as a leftover placeholder")
    void aDisallowedParameterDoesNotAppearEvenAsALeftoverPlaceholder() {
        String body = templateService.render(
                NotificationTemplates.DECISION_REJECTED,
                "en",
                Map.of("caseReference", "KYC-1234", "riskScore", "0.62"));

        assertThat(body)
                .as("the parameter was dropped, so nothing should remain of it — not the "
                        + "value and not the placeholder. A leftover '{riskScore}' in a "
                        + "customer's message would tell the customer that the platform has "
                        + "a risk score, which is itself a disclosure")
                .doesNotContain("riskScore")
                .doesNotContain("{riskScore}");
    }

    @Test
    @DisplayName("the allow-list is PER TEMPLATE, not global")
    void theAllowListIsPerTemplateNotGlobal() {
        assertThat(templateService.allowedParameters(NotificationTemplates.BRANCH_ALERT))
                .as("the branch alert names the branch — which is a fact about the branch, "
                        + "not about the customer")
                .contains("branchName");

        assertThat(templateService.allowedParameters(NotificationTemplates.DECISION_REJECTED))
                .as("but a CUSTOMER's decision notice has no business naming a branch, and "
                        + "a global allow-list would let it")
                .doesNotContain("branchName");
    }

    @Test
    @DisplayName("the resume link template allows ONLY the link")
    void theResumeLinkTemplateAllowsOnlyTheLink() {
        assertThat(templateService.allowedParameters(NotificationTemplates.RESUME_LINK))
                .as("the link IS the credential, and nothing else about the journey belongs "
                        + "in a message that carries it")
                .containsExactly("resumeLink");
    }

    // -------------------------------------------------------------------------
    //  The rendered body
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a REJECTED decision's rendered body contains no internal detail")
    void aRejectedDecisionsRenderedBodyContainsNoInternalDetail() {
        // THE SCENARIO #12 TEST, PROPER.
        //
        // The assertion is on the BODY — the string that goes to the customer — and it
        // covers every category MASTER.md names.
        String body = templateService.render(
                NotificationTemplates.DECISION_REJECTED,
                "en",
                Map.of("caseReference", "KYC-1234"));

        assertThat(body)
                .as("the customer notification is the most likely place in the whole product "
                        + "to leak an internal detail, because it is the one message that "
                        + "carries a decision")
                .doesNotContain("FACE_MATCH")
                .doesNotContain("NID_MISMATCH")
                .doesNotContain("OCR_LOW_CONFIDENCE")
                .doesNotContain("LIVENESS_FAILED")
                .doesNotContain("PEP_HIT")
                .doesNotContain("SANCTIONS_HIT")
                .doesNotContain("threshold")
                .doesNotContain("score")
                .doesNotContain("provider")
                .doesNotContain("modelVersion")
                .doesNotContain("0.")
                .doesNotContain("_");
    }

    @Test
    @DisplayName("a REJECTED decision says what it could not do, in plain words")
    void aRejectedDecisionSaysWhatItCouldNotDoInPlainWords() {
        String body = templateService.render(
                NotificationTemplates.DECISION_REJECTED,
                "en",
                Map.of("caseReference", "KYC-1234"));

        assertThat(body)
                .as("MASTER.md names the acceptable shape: 'We could not verify your "
                        + "identity'. The message must also tell the customer WHAT TO DO, "
                        + "which here is 'a bank representative will contact you'")
                .containsIgnoringCase("could not verify")
                .containsIgnoringCase("contact");
    }

    @Test
    @DisplayName("every template has a BANGLA body")
    void everyTemplateHasABanglaBody() {
        for (String templateKey : templateService.templateKeys()) {
            String bangla = templateService.render(templateKey, "bn", Map.of());
            assertThat(bangla)
                    .as("template '%s' must have a Bangla body — a customer in Bangla who "
                            + "receives an English notice cannot read it, and a notice "
                            + "nobody can read is not a notice", templateKey)
                    .isNotEmpty()
                    .doesNotContain(templateKey);
        }
    }

    @Test
    @DisplayName("every template's Bangla body differs from its English body")
    void everyTemplatesBanglaBodyDiffersFromItsEnglishBody() {
        for (String templateKey : templateService.templateKeys()) {
            String bangla = templateService.render(templateKey, "bn", Map.of());
            String english = templateService.render(templateKey, "en", Map.of());

            assertThat(bangla)
                    .as("template '%s' — if the Bangla body is the English body, then the "
                            + "customer gets an English message and the template SET has a "
                            + "Bangla entry that is a lie", templateKey)
                    .isNotEqualTo(english);
        }
    }

    @Test
    @DisplayName("an unknown locale falls back to BANGLA, not to English")
    void anUnknownLocaleFallsBackToBanglaNotToEnglish() {
        String body = templateService.render(
                NotificationTemplates.DECISION_REJECTED, "fr", Map.of());

        assertThat(body)
                .as("Bangla is this product's default locale, and a missing locale is a "
                        + "configuration gap — the gap must not degrade the pilot's primary "
                        + "language to the secondary one")
                .isEqualTo(templateService.render(
                        NotificationTemplates.DECISION_REJECTED, "bn", Map.of()))
                .contains("রেফারেন্স");
    }

    @Test
    @DisplayName("a null locale falls back to BANGLA")
    void aNullLocaleFallsBackToBangla() {
        String body = templateService.render(
                NotificationTemplates.DECISION_REJECTED, null, Map.of());

        assertThat(body).contains("রেফারেন্স");
    }

    @Test
    @DisplayName("a missing value leaves the placeholder VISIBLE")
    void aMissingValueLeavesThePlaceholderVisible() {
        String body = templateService.render(
                NotificationTemplates.DECISION_REJECTED, "en", Map.of());

        assertThat(body)
                .as("a missing value is a bug in the caller, and a rendered body with a "
                        + "literal '{caseReference}' in it is VISIBLE — an operator reading "
                        + "the message sees the placeholder and knows something did not "
                        + "render. An empty string would hide the bug behind a sentence "
                        + "that reads as though it were complete")
                .contains("{caseReference}");
    }

    @Test
    @DisplayName("an unknown template is a FAILURE, not a silent empty message")
    void anUnknownTemplateIsAFailureNotASilentEmptyMessage() {
        assertThatThrownBy(() -> templateService.render("decision.nonsense", "en", Map.of()))
                .as("a fallback would send a customer a message nobody wrote — and the bank "
                        + "would hold a log saying it had told its customer")
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("unknown notification template");
    }

    @Test
    @DisplayName("the template set carries every template the service can ask for")
    void theTemplateSetCarriesEveryTemplateTheServiceCanAskFor() {
        assertThat(templateService.templateKeys())
                .as("the four decision templates, the branch alert and the TWO resume "
                        + "links — the full one for the channels with room, and the short "
                        + "one for the SMS, which does not have room")
                .containsExactlyInAnyOrder(
                        NotificationTemplates.DECISION_APPROVED,
                        NotificationTemplates.DECISION_REJECTED,
                        NotificationTemplates.DECISION_MANUAL_REVIEW,
                        NotificationTemplates.BRANCH_ALERT,
                        NotificationTemplates.RESUME_LINK,
                        NotificationTemplates.RESUME_LINK_SHORT);
    }

    @Test
    @DisplayName("NO template's allow-list contains anything that could carry internal detail")
    void noTemplatesAllowListContainsAnythingThatCouldCarryInternalDetail() {
        // THE STRUCTURAL GUARANTEE.
        //
        // The per-template allow-lists are where a reviewer looks when a new fact is
        // proposed for a template. So the guarantee is asserted MECHANICALLY: no
        // allow-list anywhere may name a parameter that could carry a reason code, a
        // score, a threshold, a provider, a model version or a reviewer's comment.
        //
        // A template that wanted a risk score would have to add it here — and this test
        // would fail.
        Set<String> forbidden = Set.of(
                "reasonCode", "reasonDetail", "riskScore", "score", "threshold",
                "providerName", "modelVersion", "reviewerComment", "matchedName",
                "category", "outcome", "recommendedStatus");

        for (String templateKey : templateService.templateKeys()) {
            assertThat(templateService.allowedParameters(templateKey))
                    .as("template '%s' must not allow a parameter that could carry internal "
                            + "detail into a customer's message", templateKey)
                    .doesNotContainAnyElementsOf(forbidden);
        }
    }

    // -------------------------------------------------------------------------
    //  The credential
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("the resume link's LOG body does not carry the token")
    void theResumeLinksLogBodyDoesNotCarryTheToken() {
        String link = "https://example.com/resume/SECRET-TOKEN-123";

        String sent = templateService.render(
                NotificationTemplates.RESUME_LINK, "bn", Map.of("resumeLink", link));
        String logged = templateService.renderForLog(
                NotificationTemplates.RESUME_LINK, "bn", Map.of("resumeLink", link));

        assertThat(sent)
                .as("the CUSTOMER gets the link — that is the whole point of the message, "
                        + "and it is why the redaction is in the LOG rather than in the send")
                .contains("SECRET-TOKEN-123");

        assertThat(logged)
                .as("THE LINK IS THE CREDENTIAL. A notification log that carries the resume "
                        + "token is a credential store, and a credential store with a "
                        + "different retention rule than the audit trail is a leak")
                .doesNotContain("SECRET-TOKEN-123")
                .doesNotContain("https://example.com")
                .doesNotContain("{resumeLink}");
    }

    @Test
    @DisplayName("the log body is NOT the sent body for the resume link")
    void theLogBodyIsNotTheSentBodyForTheResumeLink() {
        // AND THE TWO MUST BE DIFFERENT STRINGS.
        //
        // If they were the same, the redaction would be doing nothing — the log would
        // carry the token and the test above would be asserting on a coincidence rather
        // than on a rule.
        String link = "https://example.com/resume/SECRET-TOKEN-123";

        assertThat(templateService.renderForLog(
                NotificationTemplates.RESUME_LINK, "bn", Map.of("resumeLink", link)))
                .as("the log body is the same MESSAGE with the credential taken out — an "
                        + "operator reading the log can see THAT a resume link was sent, "
                        + "just not WHERE")
                .isNotEqualTo(templateService.render(
                        NotificationTemplates.RESUME_LINK, "bn", Map.of("resumeLink", link)));
    }

    @Test
    @DisplayName("a credential-carrying template with NO log body is a FAILURE")
    void aCredentialCarryingTemplateWithNoLogBodyIsAFailure() {
        // THE HOLE THIS TEST CLOSES.
        //
        // If `logBody` fell back to the sent body for a template that carries a
        // credential but declares no log body, the token would go straight into the log
        // — silently, because the row would look ordinary. So the fallback is an ERROR
        // for a credential-carrying template.
        Map<String, Map<String, String>> bodies = new LinkedHashMap<>();
        bodies.put(NotificationTemplates.RESUME_LINK,
                Map.of("en", "Continue: {resumeLink}.", "bn", "চালিয়ে যান: {resumeLink}।"));

        Map<String, Set<String>> allowed = new LinkedHashMap<>();
        allowed.put(NotificationTemplates.RESUME_LINK, Set.of("resumeLink"));

        NotificationTemplates broken = new NotificationTemplates(
                bodies, allowed, Map.of(), Set.of(NotificationTemplates.RESUME_LINK));

        TemplateService brokenService = new TemplateService(broken);

        assertThatThrownBy(() -> brokenService.renderForLog(
                NotificationTemplates.RESUME_LINK, "en",
                Map.of("resumeLink", "https://example.com/resume/SECRET-TOKEN-123")))
                .as("a credential-carrying template with no LOG body must fail loudly. "
                        + "Falling back to the sent body would write the credential into "
                        + "the notification log, and nothing would report a problem")
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("carries a credential")
                .hasMessageContaining("no LOG body");
    }

    @Test
    @DisplayName("ONLY the resume link carries a credential")
    void onlyTheResumeLinkCarriesACredential() {
        assertThat(NotificationTemplates.builtIn().carriesCredential(
                NotificationTemplates.RESUME_LINK))
                .as("the resume link IS the credential — the API minted it and it is the "
                        + "thing that lets the customer continue")
                .isTrue();

        assertThat(NotificationTemplates.builtIn().carriesCredential(
                NotificationTemplates.RESUME_LINK_SHORT))
                .as("the SHORT resume link carries the SAME token, so it is a credential "
                        + "in exactly the same way")
                .isTrue();

        for (String templateKey : templateService.templateKeys()) {
            if (templateKey.equals(NotificationTemplates.RESUME_LINK)
                    || templateKey.equals(NotificationTemplates.RESUME_LINK_SHORT)) {
                continue;
            }
            assertThat(NotificationTemplates.builtIn().carriesCredential(templateKey))
                    .as("template '%s' does not carry a credential. A decision notice "
                            + "carries a reference the customer quotes, and a branch alert "
                            + "carries a case reference — neither is a secret", templateKey)
                    .isFalse();
        }
    }
}
