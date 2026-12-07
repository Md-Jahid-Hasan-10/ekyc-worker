package com.ekyc.worker.webhook;

import static org.assertj.core.api.Assertions.assertThat;

import com.ekyc.worker.common.SourceCodeAssertions;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Proves the rules that are about the MODULE'S SHAPE rather than its behaviour.
 *
 * <p><strong>WHY THESE CHECKS ARE STRUCTURAL, AND WHY THAT IS THE POINT.</strong> Two of the
 * platform's rules are not about what the code does when it runs — they are about what the
 * code is allowed to BECOME:
 *
 * <ol>
 *   <li><strong>D25 — the bank path is independent of the customer path.</strong> MASTER.md
 *       task 9.7 says: *"Do NOT read {@code notify_customer_on_decision} anywhere in this
 *       module."* A behavioural test cannot prove this. A behavioural test can only prove
 *       that the flag was not consulted <em>on this path, with this data</em> — and a
 *       module that read the flag would satisfy that, because the flag's value happened to
 *       be right. The rule is about a DEPENDENCY, and a dependency is visible in the
 *       source.</li>
 *   <li><strong>The signature comparison is constant-time.</strong> This one is not
 *       assertable by ANY behavioural test. A timing leak is invisible to a test that
 *       asserts on values: the comparison returns the right answer either way, just at a
 *       different speed. The only way to check it is to check that the code uses the
 *       constant-time comparison at all.</li>
 * </ol>
 *
 * <p><strong>WHY THESE ARE CHECKED MECHANICALLY AND NOT BY CONVENTION.</strong> Both rules
 * have the same failure mode: a well-meaning change breaks them, and nothing fails with
 * them. A bank that sets {@code notify_customer_on_decision = false} because it wants to
 * send its own message to the customer MUST still receive every webhook — and a webhook
 * module that read the customer switch would break the bank's integration the moment it
 * took over customer messaging, with no error anywhere.
 *
 * <p><strong>THE COMMENTS ARE STRIPPED BEFORE THE CHECK, AND THE STRINGS ARE NOT — AND
 * THAT DISTINCTION IS THE WHOLE POINT.</strong> The module's own prose legitimately names
 * {@code notify_customer_on_decision} — the sentence that explains why the paths are
 * independent — and that prose lives in COMMENTS, so stripping the comments removes it
 * without removing anything else.
 *
 * <p><strong>THE STRING LITERALS HAVE TO STAY, AND A STRIPPER THAT REMOVED THEM WOULD
 * HAVE MADE THIS WHOLE CLASS VACUOUS.</strong> The forbidden name is a COLUMN NAME, and a
 * column name lives in a string literal: {@code SELECT notify_customer_on_decision FROM
 * client.tenant_settings}. A check that stripped the strings would remove the very thing
 * the rule forbids, and a module that queried the customer switch would pass it. That is
 * not hypothetical: the first version of this test did exactly that, and the teeth check
 * caught it — the injection was CAUGHT by nothing and reported as a BLIND.
 *
 * <p>So there are two views of the same source, and each rule uses the one that can
 * actually see it: {@link SourceCodeAssertions#packageCodeWithStrings(String)} for a rule
 * about what the module READS (a column, a schema, a flag), and
 * {@link SourceCodeAssertions#packageCode(String)} for a rule about the module's
 * STRUCTURE (an import, a call, a type).
 */
class WebhookModuleRulesTest {

    /**
     * The webhook package's own source files.
     */
    private static final String PACKAGE_PATH = "com/ekyc/worker/webhook";

    /**
     * The sample receiver's path — it lives in the TEST sources, because it is a fixture.
     */
    private static final String RECEIVER_PATH =
            "src/test/java/com/ekyc/worker/webhook/SampleWebhookReceiver.java";

    // -------------------------------------------------------------------------
    //  D25 — the bank path is independent of the customer path
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("D25: the webhook module's CODE never names notify_customer_on_decision")
    void theWebhookModuleNeverReadsTheCustomerSwitch() {
        // THE STRING LITERALS ARE KEPT, AND THIS IS THE WHOLE POINT.
        //
        // The forbidden name is a COLUMN NAME, and a column name lives in a string
        // literal — `SELECT notify_customer_on_decision FROM client.tenant_settings`.
        // A check that strips the strings removes the very thing it forbids, so a module
        // that queried the customer switch passed it. The prose that legitimately names
        // the flag lives in COMMENTS, so stripping the comments is enough to remove that
        // and keep the strings.
        Map<String, String> code = SourceCodeAssertions.packageCodeWithStrings(PACKAGE_PATH);

        assertThat(code)
                .as("the webhook package's source files")
                .isNotEmpty();

        code.forEach((path, source) -> assertThat(source)
                .as("%s must not name notify_customer_on_decision — the bank path "
                        + "is independent of the customer path (D25), and a bank that turns "
                        + "the customer switch off must still receive every webhook. A bank "
                        + "that takes over customer messaging would lose its webhooks the "
                        + "moment it did.", path)
                .doesNotContain("notify_customer_on_decision"));
    }

    @Test
    @DisplayName("D25: the webhook module's CODE never names notify_bank_on_decision either")
    void theWebhookModuleNeverReadsTheBankSwitch() {
        // MASTER.md task 9.7: "The only flag this module consults is notify_bank_on_decision,
        // and only to decide whether the bank wants an EMAIL about the decision — never to
        // gate the machine-to-machine webhook itself."
        //
        // So the flag may be consulted for the EMAIL decision and for NOTHING else. The
        // webhook module does not send emails — that is the notification module's job — so
        // the honest reading is that the webhook module consults NEITHER switch. A module
        // that read notify_bank_on_decision would be one refactor away from gating the
        // webhook on it, and the whole point of the rule is that the two are not connected.
        Map<String, String> code = SourceCodeAssertions.packageCodeWithStrings(PACKAGE_PATH);

        code.forEach((path, source) -> assertThat(source)
                .as("%s must not name notify_bank_on_decision — the flag decides "
                        + "whether the bank wants an EMAIL about the decision, and never "
                        + "whether the webhook fires. The webhook module does not send "
                        + "emails, so it has no business reading the flag at all.", path)
                .doesNotContain("notify_bank_on_decision"));
    }

    @Test
    @DisplayName("D25: the webhook module does not import the notification module")
    void theWebhookModuleDoesNotImportTheNotificationModule() {
        // The mirror of the notification module's own assertion. Between the two of them,
        // neither path consults the other's switch: the notification module has no power
        // over the bank path, and the webhook module has none over the customer path.
        //
        // An import is a CODE dependency, so this one uses the fully stripped view.
        Map<String, String> code = SourceCodeAssertions.packageCode(PACKAGE_PATH);

        code.forEach((path, source) -> assertThat(source)
                .as("%s must not import the notification module — the two paths are "
                        + "independent, and a reference is how that independence would "
                        + "quietly end.", path)
                .doesNotContain("com.ekyc.worker.notification")
                .doesNotContain("import com.ekyc.worker.notification"));
    }

    @Test
    @DisplayName("D25: the webhook module never names the notification schema")
    void theWebhookModuleNeverNamesTheNotificationSchema() {
        // The schema is the other half of the same rule. A query against
        // `notification.notification_log` would be a read of the customer path's state,
        // and a query against `notification.*` would be the coupling in a different dress.
        //
        // A schema name in a query is a STRING, so the strings are kept here.
        Map<String, String> code = SourceCodeAssertions.packageCodeWithStrings(PACKAGE_PATH);

        code.forEach((path, source) -> assertThat(source)
                .as("%s must not name the notification schema — the customer path's state "
                        + "is not the bank path's input.", path)
                .doesNotContain("notification."));
    }

    // -------------------------------------------------------------------------
    //  The constant-time comparison
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("the signer compares signatures in constant time")
    void theSignerComparesInConstantTime() {
        // A timing leak is invisible to a value assertion: the comparison returns the right
        // answer either way, just at a different speed, so a behavioural test can never
        // catch its absence. The check is that the code uses the constant-time comparison.
        Map<String, String> code = SourceCodeAssertions.packageCode(PACKAGE_PATH);

        String signer = code.get("src/main/java/com/ekyc/worker/webhook/WebhookSigner.java");
        assertThat(signer)
                .as("the signer must compare signatures with MessageDigest.isEqual — a "
                        + "byte-by-byte comparison that returns early leaks, through timing, "
                        + "how many leading bytes of the signature were correct")
                .contains("MessageDigest.isEqual");
    }

    @Test
    @DisplayName("the sample receiver compares signatures in constant time")
    void theReceiverComparesInConstantTime() {
        // The receiver is the stand-in for the bank's endpoint, and the bank is the party
        // that must not leak its secret through timing. The fixture has to model the
        // behaviour the module is asking banks to implement — a fixture that leaks teaches
        // nothing and hides the bug.
        //
        // The receiver lives in the TEST sources, so it is read from there rather than
        // from the main-source package.
        String receiver = SourceCodeAssertions.stripCommentsAndStrings(
                SourceCodeAssertions.readFile(RECEIVER_PATH));

        assertThat(receiver)
                .as("the sample receiver must compare signatures with MessageDigest.isEqual")
                .contains("MessageDigest.isEqual");
    }

    @Test
    @DisplayName("neither the signer nor the receiver compares signatures byte by byte")
    void neitherComparesByteByByte() {
        // The positive assertion above could be satisfied by a file that ALSO contains an
        // early-returning comparison — a legacy path nobody removed. So the negative check
        // is made too: no signature comparison may return early.
        //
        // The pattern is the one that breaks a comparison early: a loop over the bytes that
        // returns inside the loop.
        List<String> sources = List.of(
                "src/main/java/com/ekyc/worker/webhook/WebhookSigner.java",
                RECEIVER_PATH);

        for (String path : sources) {
            String code = SourceCodeAssertions.stripCommentsAndStrings(
                    SourceCodeAssertions.readFile(path));

            assertThat(code)
                    .as("%s must not contain a byte-by-byte signature comparison — the "
                            + "comparison must be MessageDigest.isEqual, and a second, "
                            + "early-returning comparison elsewhere in the file would leak "
                            + "just the same", path)
                    .doesNotContain("expected[i] != actual[i]")
                    .doesNotContain("signature.charAt(i)");
        }
    }
}
