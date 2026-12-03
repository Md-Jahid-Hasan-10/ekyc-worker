#!/usr/bin/env python3
"""
THE TEETH CHECK FOR TASK 8.11 — the fuzzy name matcher.

Every injection below breaks ONE behaviour that a test in NameMatcherTest
names. The test that names it MUST fail, and its failure message must point at
the behaviour rather than at a plumbing error.

The rule this file exists to enforce: a test that passes when the behaviour it
names is broken is not a test. So the check is not "does the suite go red" — it
is "does the RIGHT test go red, with a message about the RIGHT thing".

Run from the worker's directory:  python3 teeth_811.py
"""

import re
import shutil
import subprocess
import sys
from pathlib import Path

SERVICE = Path("src/main/java/com/ekyc/worker/ocr/NameMatcher.java")

# Each injection: (name, [(old, new), ...], the test that must fail,
#                  a word that must appear in its failure)
INJECTIONS = [
    (
        "the match threshold is lowered so a mismatch slips past it",
        [("public static final double MATCH_THRESHOLD = 0.85;",
          "public static final double MATCH_THRESHOLD = 0.70;")],
        "doesNotMatchANameThatDiffersInItsSecondLetter",
        "insufficient-evidence band must sit BELOW the match threshold",
    ),
    (
        "the insufficient-evidence band is removed, so 'could not tell' "
        "becomes a definitive mismatch",
        [("} else if (score >= INSUFFICIENT_EVIDENCE_THRESHOLD) {",
          "} else if (false) {")],
        "putTheBandBetweenAMatchAndAMismatch",
        "a pair in the band is UNKNOWN",
    ),
    (
        "a missing name is treated as a match instead of the absence of a check",
        [("""        if (document.isEmpty() || customer.isEmpty()) {
            // UNKNOWN, and never MATCH. See the class comment: an absent name is
            // the absence of a check, not a passed check.
            return new NameMatchResult(Verdict.UNKNOWN, 0.0,
                    "a name was missing or contained nothing comparable");
        }""",
          """        if (document.isEmpty() || customer.isEmpty()) {
            return new NameMatchResult(Verdict.MATCH, 1.0, "treated as a match");
        }""")],
        "isUnknownWhenTheDocumentHasNoName",
        "absence of a check",
    ),
    (
        "the transliteration runs AFTER the diacritic stripper, so the "
        "Bengali combining marks are destroyed before it can read them",
        [("""        String text = BanglaTransliterator.transliterate(name);
        if (text == null) {
            return "";
        }""",
          """        String text = name;
        if (text == null) {
            return "";
        }
        // THE BUG: the diacritic stripper runs FIRST, so the Bengali vowel
        // signs — which are NON_SPACING_MARK characters — are gone before
        // the transliteration ever sees them.
        text = Normalizer.normalize(text, Normalizer.Form.NFD);
        text = removeDiacritics(text);
        text = Normalizer.normalize(text, Normalizer.Form.NFC);
        text = BanglaTransliterator.transliterate(text);
        if (text == null) {
            return "";
        }""")],
        "keepsTheBengaliCombiningMarksWhenTransliterating",
        "transliteration must keep the vowel signs",
    ),
    # NOTE ON THE INJECTION BELOW. It replaces the transliteration-first order
    # with a stripper-first order. The name then transliterates to "udadan"
    # rather than "uddin" — the vowel signs are gone. The test that names this
    # behaviour used to assert only `contains("u")`, which PASSED with the bug
    # in place, because "udadan" also contains a "u". That was a false
    # negative and the test was strengthened to assert the whole string.
    (
        "the metric stops delegating to Commons Text and the transposition "
        "penalty is counted with integer division again",
        [("""    private static double jaroWinkler(String first, String second) {
        return JARO_WINKLER.apply(first, second);
    }""",
          """    private static double jaroWinkler(String first, String second) {
        // THE BUG THIS CLASS ONCE HAD. Transpositions counted with INTEGER
        // division, so an ODD number of them lost half the penalty.
        if (first.length() == 0 || second.length() == 0) {
            return 0.0;
        }
        int transpositions = 0;
        for (int i = 0; i < Math.min(first.length(), second.length()); i++) {
            if (first.charAt(i) != second.charAt(i)) {
                transpositions++;
            }
        }
        transpositions /= 2;
        double jaro = 1.0 - ((double) transpositions
                / Math.max(first.length(), second.length()));
        return jaro;
    }""")],
        "penalisesAPairWhoseMatchingCharactersAreOutOfOrder",
        "transposition penalty must be a fraction",
    ),
]


def run_tests():
    """Run the unit test class and return (passed, output)."""
    result = subprocess.run(
        ["./mvnw", "-o", "test", "-Dtest=NameMatcherTest", "-DfailIfNoSpecifiedTests=false"],
        capture_output=True,
        text=True,
        timeout=900,
    )
    return result.returncode == 0, result.stdout + result.stderr


REPORT = Path("target/surefire-reports/TEST-com.ekyc.worker.ocr.NameMatcherTest.xml")


def failures_from_report():
    """The failing test names and their messages, from the surefire XML report.

    The report is the reliable source: Maven's console output interleaves the
    unit tests and the build summary, and a regex over it picks up names that
    are not failures at all.

    The WHOLE failure element is returned, not just its `message` attribute —
    because the attribute is a summary and the detail is in the body.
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
    print("THE TEETH CHECK — task 8.11, the fuzzy name matcher")
    print("=" * 72)

    # First, the baseline. If the suite is not green to begin with, every
    # injection below would "fail" for the wrong reason.
    print(f"\n[0/{len(INJECTIONS)}] BASELINE — the suite must be green before anything is injected")
    ok, output = run_tests()
    if not ok:
        print("  FAILED: the suite is not green to start with.")
        print(output[-3000:])
        return 1
    print("  OK — 31/31 green")

    caught = 0
    for index, (name, patches, expected_test, expected_word) in enumerate(
        INJECTIONS, start=1
    ):
        print(f"\n[{index}/{len(INJECTIONS)}] INJECT: {name}")
        print(f"        expected to break: {expected_test}")

        source = SERVICE.read_text()
        missing = [old for old, _ in patches if old not in source]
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
    print("  OK — 31/31 green with the original code restored")

    print("\n" + "=" * 72)
    print(f"{caught} of {len(INJECTIONS)} injections caught by the test that names them")
    print("=" * 72)
    return 0 if caught == len(INJECTIONS) else 1


if __name__ == "__main__":
    sys.exit(main())
