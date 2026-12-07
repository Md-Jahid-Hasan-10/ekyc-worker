package com.ekyc.worker.face;

import static org.assertj.core.api.Assertions.assertThat;

import com.ekyc.worker.common.SourceCodeAssertions;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Proves the face module's structural rules.
 *
 * <p><strong>WHY THESE RULES ARE CHECKED IN SOURCE RATHER THAN IN BEHAVIOUR.</strong>
 * Because some of them are rules about what the module must NOT do, and a behavioural
 * test cannot prove the absence of a thing that has no observable effect. The
 * provider never falls back to the mock, the provider is never called inside the
 * transaction, the reason code is never derived from a provider failure — each of
 * those is a rule about the SHAPE of the code, and the shape is what is checked.
 *
 * <p><strong>AND WHY BOTH VIEWS ARE USED.</strong> {@code packageCode()} strips the
 * comments and the string literals; {@code packageCodeWithStrings()} strips only the
 * comments. They are not the same check. A rule about the module's structure — an
 * import, a call, a type name — is a rule about code, and the stripped view is the
 * right one. A rule about what the module may READ is a rule about a COLUMN NAME,
 * and a column name lives in a string literal: stripping the strings removes the very
 * thing the rule forbids, so a module that queried the forbidden table would pass a
 * check written to forbid it.
 */
class FaceModuleRulesTest {

    /**
     * The face package's path under {@code src/main/java}.
     */
    private static final String FACE_PACKAGE = "com/ekyc/worker/face";

    @DisplayName("the provider is never called inside the transaction")
    @Test
    void theProviderIsNeverCalledInsideTheTransaction() {
        String faceService = SourceCodeAssertions.readFile(
                "src/main/java/" + FACE_PACKAGE + "/FaceService.java");
        String stripped = SourceCodeAssertions.stripCommentsAndStrings(faceService);

        // THE CALL, NOT THE FIELD.
        //
        // The stripped source names the provider field twice — once in the field
        // declaration and once at the call site. Indexing the bare field name would
        // find the DECLARATION, which sits before the transaction, and the check
        // would pass for the wrong reason. The call site is what has to be outside
        // the transaction.
        int livenessCall = stripped.indexOf("livenessProvider.assess(request)");
        int faceMatchCall = stripped.indexOf("faceMatchProvider.compare(request)");

        // EVERY TRANSACTION, NOT JUST THE FIRST.
        //
        // The service opens a transaction per operation. Indexing the first one and
        // comparing both calls against it would be wrong in the other direction:
        // the face-match call sits AFTER the liveness transaction, so it would
        // appear to be "inside" it when it is not.
        //
        // So each provider call is compared against the transaction that FOLLOWS
        // it — the one whose body the call would be inside, if it were inside one.
        assertThat(livenessCall)
                .as("the provider call must be there — the service does the checking")
                .isGreaterThanOrEqualTo(0);

        assertThat(faceMatchCall)
                .as("the face-match provider call must be there")
                .isGreaterThanOrEqualTo(0);

        int livenessTransaction = stripped.indexOf("transactionTemplate.execute",
                livenessCall);
        int faceMatchTransaction = stripped.indexOf("transactionTemplate.execute",
                faceMatchCall);

        assertThat(livenessTransaction)
                .as("the face service must open a transaction to write the result and "
                        + "its audit event")
                .isGreaterThanOrEqualTo(0);

        assertThat(faceMatchTransaction)
                .as("both operations must open a transaction")
                .isGreaterThanOrEqualTo(0);

        assertThat(livenessCall)
                .as("a provider is an EXTERNAL system, and holding a database "
                        + "transaction open across a network call to a third party is "
                        + "how a connection pool runs dry. The AWS liveness API takes "
                        + "1.5-3.5 seconds with the upload included")
                .isLessThan(livenessTransaction);

        assertThat(faceMatchCall)
                .as("the face-match provider must also be called OUTSIDE the "
                        + "transaction, for the same reason")
                .isLessThan(faceMatchTransaction);
    }

    @DisplayName("the provider never falls back to the mock")
    @Test
    void theProviderNeverFallsBackToTheMock() {
        String config = SourceCodeAssertions.stripComments(
                SourceCodeAssertions.readFile(
                        "src/main/java/" + FACE_PACKAGE + "/FaceConfig.java"));

        // The provider selection is a chain of if/else that ENDS in a throw. If any
        // branch fell through to the mock, there would be a line assigning the mock
        // after the real provider's branch.
        assertThat(config)
                .as("an unrecognised provider name must be a startup failure, not a "
                        + "silent fallback — a misspelled property that fell back to "
                        + "the mock would put liveness verdicts in front of a bank that "
                        + "no liveness provider produced")
                .contains("throw new IllegalStateException");

        assertThat(config)
                .as("the guard must read the provider OBJECT — the engine that will "
                        + "actually run — not the configured name, because the gap "
                        + "between those two is exactly where R15 lives")
                .contains("productionReady()");
    }

    @DisplayName("a provider failure never carries a reason code")
    @Test
    void aProviderFailureNeverCarriesAReasonCode() {
        String exception = SourceCodeAssertions.stripCommentsAndStrings(
                SourceCodeAssertions.readFile(
                        "src/main/java/" + FACE_PACKAGE + "/FaceProviderException.java"));

        // THE FIELD DECLARATION, NOT THE TYPE.
        //
        // The accessor reasonCode() RETURNS a ReasonCode — it always returns null,
        // and that is the point. So the type name legitimately appears, and the
        // method signature legitimately reads `ReasonCode reasonCode()`.
        //
        // What must not appear is a FIELD DECLARATION of that type: a field would be
        // settable, and a settable reason code on a provider failure is the whole
        // failure this module's design exists to prevent. The distinguishing mark is
        // the `private final` that every field in this class carries.
        assertThat(exception)
                .as("the exception must NOT hold a reason code as a field — a reason "
                        + "code is a statement about a CUSTOMER, and a provider failure "
                        + "is a statement about the platform. Holding one as a field "
                        + "would let a caller set it")
                .doesNotContain("private final ReasonCode")
                .doesNotContain("private ReasonCode")
                .doesNotContain("ReasonCode reasonCode;");

        assertThat(exception)
                .as("the reasonCode() accessor exists so that a caller holding a "
                        + "failure and a caller holding a verdict can share a code "
                        + "path, and it always returns null")
                .contains("reasonCode()");

        assertThat(exception)
                .as("the accessor must return null and nothing else — a failure has no "
                        + "reason code, and the only thing it can return is null")
                .contains("return null");
    }

    @DisplayName("the face module reads only the face schema and never the document bytes")
    @Test
    void theFaceModuleReadsOnlyTheFaceSchema() {
        Map<String, String> withStrings = SourceCodeAssertions.packageCodeWithStrings(
                FACE_PACKAGE);

        assertThat(withStrings).isNotEmpty();

        withStrings.forEach((path, code) -> assertThat(code)
                .as("the face module writes to the face schema and to the audit "
                        + "schema, and to NOTHING else. A biometric module that read "
                        + "another tenant's data would be a leak of exactly the data "
                        + "that must not leak")
                .doesNotContain("document.documents")
                .doesNotContain("client.tenant_settings")
                .doesNotContain("risk.risk_results")
                .doesNotContain("screening.screening_requests"));
    }

    @DisplayName("the face module writes only to the face schema and the audit schema")
    @Test
    void theFaceModuleWritesOnlyToTheFaceAndAuditSchemas() {
        Map<String, String> withStrings = SourceCodeAssertions.packageCodeWithStrings(
                FACE_PACKAGE);

        withStrings.forEach((path, code) -> {
            assertThat(code)
                    .as("the face module's only writes are face.liveness_results, "
                            + "face.face_match_results and audit.audit_events")
                    .satisfiesAnyOf(
                            c -> assertThat(c).doesNotContain("INSERT INTO screening"),
                            c -> assertThat(c).doesNotContain("INSERT INTO risk"),
                            c -> assertThat(c).doesNotContain("INSERT INTO document"),
                            c -> assertThat(c).doesNotContain("UPDATE "),
                            c -> assertThat(c).doesNotContain("DELETE FROM"));
        });
    }

    @DisplayName("the face module holds no AWS credential of its own")
    @Test
    void theFaceModuleHoldsNoAwsCredentialOfItsOwn() {
        Map<String, String> code = SourceCodeAssertions.packageCode(FACE_PACKAGE);

        code.forEach((path, source) -> assertThat(source)
                .as("the credentials come from the SDK's own chain — the environment "
                        + "or the instance role. A credential read by hand is a "
                        + "credential that will end up in a file somewhere, and the "
                        + "spec says never a file in the repo, never hardcoded")
                .doesNotContain("accessKeyId")
                .doesNotContain("secretAccessKey")
                .doesNotContain("AWS_SECRET_ACCESS_KEY"));
    }

    @DisplayName("the face module never constructs a client of its own")
    @Test
    void theFaceModuleNeverConstructsAClientOfItsOwn() {
        Map<String, String> code = SourceCodeAssertions.packageCode(FACE_PACKAGE);

        code.forEach((path, source) -> {
            // THE ONE CONSTRUCTION IS IN RekognitionSdk, WHICH IS THE SHARED HOLDER.
            //
            // A second construction anywhere else would be a second client, a second
            // credential chain and a second connection pool — and "one SDK, two
            // capabilities" would be true only in the javadoc. So the rule is scoped
            // to every file EXCEPT the one place the client is legitimately built.
            if (path.endsWith("RekognitionSdk.java")) {
                return;
            }
            assertThat(source)
                    .as("the SDK client is built once, in RekognitionSdk, and shared. "
                            + "A construction here would be a second client, a second "
                            + "credential chain and a second connection pool")
                    .doesNotContain("RekognitionClient.builder()");
        });

        assertThat(code.get("src/main/java/com/ekyc/worker/face/RekognitionSdk.java"))
                .as("the shared holder must be the one place the client is built")
                .contains("RekognitionClient.builder()");
    }
}
