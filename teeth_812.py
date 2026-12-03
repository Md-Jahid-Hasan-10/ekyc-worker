#!/usr/bin/env python3
"""
THE TEETH CHECK FOR TASK 8.12 — the OCR correction service.

Every injection below breaks ONE behaviour that a test in OcrCorrectionServiceIT
names. The test that names it MUST fail, and its failure message must point at
the behaviour rather than at a plumbing error.

The rule this file exists to enforce: a test that passes when the behaviour it
names is broken is not a test. So the check is not "does the suite go red" — it
is "does the RIGHT test go red, with a message about the RIGHT thing".

Run from the worker's directory:  python3 teeth_812.py
"""

import re
import shutil
import subprocess
import sys
from pathlib import Path

SERVICE = Path("src/main/java/com/ekyc/worker/ocr/OcrCorrectionService.java")

# Each injection: (name, the file to patch, the old text, the new text,
#                  the test that must fail, a word that must appear in its failure)
INJECTIONS = [
    (
        "the correction no longer preserves the OCR value",
        [
            (
                '"UPDATE ocr.ocr_results "\n'
                '                            + "SET corrected_value = ?, corrected_at = ?, corrected_by = ? "\n'
                '                            + "WHERE id = ?",',
                '"UPDATE ocr.ocr_results "\n'
                '                            + "SET corrected_value = ?, ocr_value = ?, corrected_at = ?, corrected_by = ? "\n'
                '                            + "WHERE id = ?",',
            ),
            # The extra placeholder needs a value, or the statement fails on arity
            # and the trigger never gets the chance to refuse. The injection has to
            # reach the TRIGGER, not stop one step earlier.
            (
                """                    newValue,
                    Timestamp.from(now),
                    correctedBy,
                    resultId);""",
                """                    newValue,
                    newValue,
                    Timestamp.from(now),
                    correctedBy,
                    resultId);""",
            ),
        ],
        "aCorrectionPreservesTheOcrValue",
        "ocr_value is immutable",
    ),
    (
        "the HIGH RISK flag is no longer raised",
        [("if (criticality == OcrCriticality.CRITICAL) {", "if (false) {")],
        "aCorrectionToACriticalFieldFlagsTheCaseHighRisk",
        "MUST raise a HIGH RISK flag",
    ),
    (
        "the audit write happens OUTSIDE the transaction",
        [
            (
                """            auditWriter.append(new AuditEvent(
                    UUID.randomUUID(),
                    EVENT_OCR_FIELD_CORRECTED,
                    clientId,
                    actor,
                    correctedBy.toString(),
                    null,
                    now,
                    payload));
""",
                """            HOLDER[0] = new AuditEvent(
                    UUID.randomUUID(),
                    EVENT_OCR_FIELD_CORRECTED,
                    clientId,
                    actor,
                    correctedBy.toString(),
                    null,
                    now,
                    payload);
""",
            ),
            (
                """        return inTransaction(() -> {
            tenantContext.setClientId(clientId);
""",
                """        final AuditEvent[] HOLDER = new AuditEvent[1];
        CorrectionOutcome outcome = inTransaction(() -> {
            tenantContext.setClientId(clientId);
""",
            ),
            (
                """                    now,
                    correctedBy);
        });
    }
""",
                """                    now,
                    correctedBy);
        });
        if (HOLDER[0] != null) {
            auditWriter.append(HOLDER[0]);
        }
        return outcome;
    }
""",
            ),
        ],
        "aFailedAuditWriteRollsTheCorrectionBack",
        "MUST be gone",
    ),
    (
        "the risk flag is raised for EVERY field, not just critical ones",
        [("if (criticality == OcrCriticality.CRITICAL) {", "if (true) {")],
        "aCorrectionToANonCriticalFieldDoesNotFlagTheCase",
        "must NOT raise a HIGH RISK flag",
    ),
    (
        "the tenant context is set OUTSIDE the transaction, so RLS denies the write",
        [
            # The context must MOVE out of the transaction, not merely be duplicated
            # outside it. Setting it in both places leaves the in-transaction one in
            # place, so the behaviour does not change and nothing fails — which is
            # exactly the injection that proved nothing the first time round.
            (
                """        return inTransaction(() -> {
            // THE TENANT CONTEXT MUST BE SET INSIDE THE TRANSACTION, AND THIS IS""",
                """        tenantContext.setClientId(clientId);
        return inTransaction(() -> {
            // THE TENANT CONTEXT MUST BE SET INSIDE THE TRANSACTION, AND THIS IS""",
            ),
            (
                """            tenantContext.setClientId(clientId);

            List<UUID> ids = new ArrayList<>();""",
                """            List<UUID> ids = new ArrayList<>();""",
            ),
        ],
        "aCorrectionPreservesTheOcrValue",
        "row-level security",
    ),
]


def run_tests():
    """Run the IT and return (passed, output)."""
    result = subprocess.run(
        ["./mvnw", "-o", "verify", "-Pintegration", "-Dit.test=OcrCorrectionServiceIT"],
        capture_output=True,
        text=True,
        timeout=900,
    )
    return result.returncode == 0, result.stdout + result.stderr


REPORT = Path("target/failsafe-reports/TEST-com.ekyc.worker.ocr.OcrCorrectionServiceIT.xml")


def failures_from_report():
    """The failing test names and their messages, from the failsafe XML report.

    The report is the reliable source: Maven's console output interleaves the
    unit tests, the ITs and the build summary, and a regex over it picks up
    names that are not failures at all.

    The WHOLE failure element is returned, not just its `message` attribute —
    because the attribute is a summary and the detail is in the body. A check
    for "does the message name the defect" has to look at the detail: Spring
    wraps the database's own words ("new row violates row-level security
    policy") in its own summary ("bad SQL grammar"), and the database's words
    are the ones that name the defect.
    """
    if not REPORT.exists():
        return [], ""
    xml = REPORT.read_text()
    names = []
    messages = []
    for match in re.finditer(
        r'<testcase name="([^"]+)"[^>]*>\s*<(?:failure|error)\b(.*?)</(?:failure|error)>',
        xml,
        re.S,
    ):
        names.append(match.group(1))
        messages.append(match.group(2))
    return names, " ".join(messages)


def main():
    if not SERVICE.exists():
        print(f"cannot find {SERVICE} — run this from the worker's directory")
        return 2

    original = SERVICE.read_text()
    backup = SERVICE.with_suffix(".java.bak")

    print("=" * 72)
    print("THE TEETH CHECK — task 8.12, the OCR correction service")
    print("=" * 72)

    # First, the baseline. If the suite is not green to begin with, every
    # injection below would "fail" for the wrong reason.
    print(f"\n[0/{len(INJECTIONS)}] BASELINE — the suite must be green before anything is injected")
    ok, output = run_tests()
    if not ok:
        print("  FAILED: the suite is not green to start with.")
        print(output[-3000:])
        return 1
    print("  OK — 13/13 green")

    caught = 0
    for index, (name, patches, expected_test, expected_word) in enumerate(
        INJECTIONS, start=1
    ):
        print(f"\n[{index}/{len(INJECTIONS)}] INJECT: {name}")
        print(f"        expected to break: {expected_test}")

        source = SERVICE.read_text()
        missing = [
            old
            for old, _ in patches
            if old not in source
        ]
        if missing:
            print("  SKIPPED: an anchor text is not in the file any more.")
            print("           the injection needs updating for the current code.")
            for text in missing:
                print(f"           missing: {text[:70]!r}")
            continue

        shutil.copy(SERVICE, backup)
        try:
            patched = source
            for old, new in patches:
                patched = patched.replace(old, new, 1)
            SERVICE.write_text(patched)

            ok, output = run_tests()
            if ok:
                print("  NOT CAUGHT — the suite stayed green. The test named")
                print(f"  '{expected_test}' does not have teeth.")
                continue

            # The test that failed must be the one that NAMES the broken behaviour.
            failed_names, failed_messages = failures_from_report()
            named = [n for n in failed_names if expected_test in n]

            if not named:
                print("  CAUGHT, but by the WRONG test. Failures were:")
                for n in sorted(set(failed_names)):
                    print(f"    {n}")
                print(f"  expected {expected_test} to fail.")
                continue

            if expected_word.lower() not in failed_messages.lower():
                print(f"  CAUGHT by {expected_test}, but the failure message did not")
                print(f"  mention '{expected_word}' — so it failed for a plumbing")
                print("  reason rather than naming the defect.")
                print(f"  messages were: {failed_messages[:400]}")
                continue

            print(f"  CAUGHT by {expected_test}, and the message names the defect.")
            caught += 1
        finally:
            shutil.move(str(backup), str(SERVICE))
            # THE MTIME MUST BE BUMPED, OR THE RESTORE IS A LIE.
            #
            # shutil.move preserves the original file's modification time. Maven's
            # incremental compile compares mtimes, so after the restore it sees a
            # file whose timestamp is OLDER than the class file it built from the
            # INJECTED source, and it does not recompile. The suite then runs
            # against the injected bytecode and stays red — which looks exactly
            # like "the restore did not work" when it did.
            #
            # So the restored file is touched, and the next build recompiles from
            # it. Without this the script reports a false failure at the end.
            SERVICE.touch()

    # And the suite must be green again with everything restored.
    print("\n[FINAL] RESTORING — the suite must be green again")
    ok, output = run_tests()
    if not ok:
        print("  FAILED: the suite is red after the injections were reverted.")
        print(output[-3000:])
        return 1
    print("  OK — 13/13 green with the original code restored")

    print("\n" + "=" * 72)
    print(f"{caught} of {len(INJECTIONS)} injections caught by the test that names them")
    print("=" * 72)
    return 0 if caught == len(INJECTIONS) else 1


if __name__ == "__main__":
    sys.exit(main())
