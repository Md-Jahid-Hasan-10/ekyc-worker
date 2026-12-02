package com.ekyc.worker.audit;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;

/**
 * Proves the audit chain is tamper-evident.
 *
 * <p><strong>What "tamper-evident" has to mean here.</strong> Not "we store a hash". The
 * chain has to make a specific, checkable claim: if any row in a tenant's chain is
 * altered — its payload, its timestamp, its hash, or its existence — then
 * {@link AuditService#verify} says so, and says WHERE. A verification that always returns
 * "valid" is worse than no verification at all, because it is a compliance report that
 * asserts the record is intact when it is not.
 *
 * <p><strong>So every case here tampers with a row and then asserts that verify() noticed.</strong>
 * The tamper is done as the schema OWNER, bypassing the application role — because the
 * application role has no UPDATE and no DELETE on the audit table, and that is the point.
 * The two defences are independent and both are proved: the GRANTS stop the ordinary
 * path, and the CHAIN catches the privileged path.
 *
 * <p><strong>The hardest case is #5</strong> — a tamperer who updates a later event AND
 * recomputes that event's own hash. That forgery passes every per-row check: the row is
 * internally consistent, and its payload hash is correct. It fails only because the row's
 * {@code previous_hash} still points at the predecessor's OLD hash, and the predecessor's
 * hash was not recomputed. That is the case that proves the chain really LINKS rather than
 * merely being internally consistent — and it is the reason the link is checked separately
 * from the row's own hash.
 *
 * <p><strong>The setup lives in {@link AuditChainTestSupport}</strong>, which also backs
 * {@link AuditHashChainConcurrencyIT}. One container, one set of roles, one tenant-context
 * wiring — so the two classes cannot drift apart in how they talk to the database.
 */
@Testcontainers
class AuditHashChainIT extends AuditChainTestSupport {

    /**
     * The container THIS class owns.
     *
     * <p>Each test class declares its own, because Testcontainers stops a static
     * container when the class that declared it finishes. A shared one would be shut
     * down by whichever class finished first.
     */
    @Container
    static final PostgreSQLContainer<?> POSTGRES =
            new PostgreSQLContainer<>("postgres:16-alpine")
                    .withDatabaseName("ekyc")
                    .withUsername("ek_admin")
                    .withPassword("ek_admin")
                    .withCopyFileToContainer(
                            MountableFile.forClasspathResource("db/test-schema-init.sql"),
                            "/docker-entrypoint-initdb.d/10-test-schemas.sql");

    @BeforeAll
    static void pointHelpersAtThisContainersDatabase() {
        useContainer(POSTGRES);
    }

    // ---------------------------------------------------------------------
    // Case 1 — an untampered chain verifies.
    // ---------------------------------------------------------------------

    @Test
    @DisplayName("CASE 1: append 10 events and verify() returns VALID")
    void case1AnUntamperedChainVerifies() {
        UUID clientId = UUID.randomUUID();

        appendTenEvents(clientId);

        AuditService.VerificationResult result = verify(clientId, 1, 10);

        assertThat(result.valid())
                .as("an untampered chain must verify. If it does not, the WRITER and the "
                        + "VERIFIER disagree about the hash formula — which is a different "
                        + "failure from a broken chain, and would make every verification "
                        + "meaningless")
                .isTrue();
        assertThat(result.verifiedCount()).isEqualTo(10);
        assertThat(result.reason()).isNull();
    }

    // ---------------------------------------------------------------------
    // Case 2 — a changed payload is detected.
    // ---------------------------------------------------------------------

    @Test
    @DisplayName("CASE 2: TAMPER with a payload -> verify() returns INVALID and names the sequence")
    void case2AChangedPayloadIsDetected() {
        UUID clientId = UUID.randomUUID();
        appendTenEvents(clientId);

        // The tamper, as the schema OWNER. The application role cannot do this — which is
        // proved by a separate test. This test proves that even somebody who CAN do it
        // leaves a trace.
        tamper("UPDATE audit.audit_events SET payload = '{\"documentType\":\"BACK\"}' "
                + "WHERE client_id = '" + clientId + "' AND sequence_number = 5");

        AuditService.VerificationResult result = verify(clientId, 1, 10);

        assertThat(result.valid())
                .as("a changed payload MUST break the verification. The payload hash is "
                        + "computed over the payload alone, so this is detected even before "
                        + "the chain is considered")
                .isFalse();
        assertThat(result.brokenAtSequence())
                .as("the verification must NAME the broken event, so an operator knows which "
                        + "row to look at")
                .isEqualTo(5L);
        assertThat(result.reason()).contains("payload");
    }

    // ---------------------------------------------------------------------
    // Case 3 — a changed timestamp is detected.
    // ---------------------------------------------------------------------

    @Test
    @DisplayName("CASE 3: TAMPER with occurred_at -> verify() returns INVALID")
    void case3AChangedTimestampIsDetected() {
        UUID clientId = UUID.randomUUID();
        appendTenEvents(clientId);

        tamper("UPDATE audit.audit_events SET occurred_at = occurred_at + interval '1 day' "
                + "WHERE client_id = '" + clientId + "' AND sequence_number = 3");

        AuditService.VerificationResult result = verify(clientId, 1, 10);

        assertThat(result.valid())
                .as("a changed timestamp MUST break the verification. The timestamp is one of "
                        + "the eight fields the D19 formula covers, so a changed one changes "
                        + "the event hash")
                .isFalse();
        assertThat(result.brokenAtSequence()).isEqualTo(3L);
    }

    // ---------------------------------------------------------------------
    // Case 4 — a DELETED event is detected.
    // ---------------------------------------------------------------------

    @Test
    @DisplayName("CASE 4: DELETE an event from the middle -> verify() returns INVALID")
    void case4ADeletedEventIsDetected() {
        UUID clientId = UUID.randomUUID();
        appendTenEvents(clientId);

        tamper("DELETE FROM audit.audit_events WHERE client_id = '" + clientId
                + "' AND sequence_number = 4");

        AuditService.VerificationResult result = verify(clientId, 1, 10);

        assertThat(result.valid())
                .as("a DELETED event MUST break the verification. This is the case the "
                        + "per-row hash checks cannot see on their own — the rows that remain "
                        + "are each individually intact — and it is caught by the LINK check, "
                        + "because event 5 still points at event 4's hash and event 4 is gone")
                .isFalse();
        assertThat(result.brokenAtSequence())
                .as("the break must be reported at the event whose link is broken — the one "
                        + "AFTER the deleted event, because that is the link that no longer "
                        + "connects")
                .isEqualTo(5L);
    }

    // ---------------------------------------------------------------------
    // Case 5 — the cleverest forgery: a recomputed hash that does not fix the link.
    // ---------------------------------------------------------------------

    @Test
    @DisplayName("CASE 5: TAMPER with a later event AND recompute its own hash -> verify() returns INVALID")
    void case5AForgeryThatRecomputesItsOwnHashIsDetected() {
        UUID clientId = UUID.randomUUID();
        appendTenEvents(clientId);

        // THE CLEVEREST FORGERY.
        //
        // Change event 7's event_type, then recompute event 7's OWN hash so the row is
        // internally consistent. Every per-row check now passes: the payload is unchanged
        // so its payload hash is still right, and the event hash matches the row's own
        // contents.
        //
        // It STILL fails, because event 7's previous_hash points at event 6's hash — and
        // event 6 was not touched, so event 6's hash is still the original one, while
        // event 7's recomputed hash was computed against event 7's OWN (unchanged)
        // previous_hash. The forgery breaks at event 8, whose previous_hash points at
        // event 7's ORIGINAL hash, which the forgery changed.
        //
        // This is the case that proves the chain really LINKS. A design that only checked
        // each row against itself would report this chain as VALID.
        tamper("UPDATE audit.audit_events SET event_type = 'FORGED' "
                + "WHERE client_id = '" + clientId + "' AND sequence_number = 7");

        // Recompute event 7's own hash, over the row's own (now altered) contents. The
        // previous_hash is deliberately left as it was — that is what makes the forgery
        // detectable at the NEXT link.
        recomputeEventHash(clientId, 7);

        AuditService.VerificationResult result = verify(clientId, 1, 10);

        assertThat(result.valid())
                .as("a forgery that recomputes its own hash MUST still break the "
                        + "verification. The row is internally consistent — so this is the "
                        + "case that proves the chain LINKS rather than merely being "
                        + "self-consistent")
                .isFalse();
        assertThat(result.brokenAtSequence())
                .as("the break is at the event AFTER the forged one: the forged event 7 "
                        + "changed its hash, and event 8 still points at event 7's ORIGINAL "
                        + "hash, so the link from 8 back to 7 is broken")
                .isEqualTo(8L);
        assertThat(result.reason()).contains("link");
    }

    // ---------------------------------------------------------------------
    // Case 6 — the chain is per client.
    // ---------------------------------------------------------------------

    @Test
    @DisplayName("CASE 6: the chain is PER CLIENT — tampering with client A leaves client B valid")
    void case6TheChainIsPerClient() {
        UUID clientA = UUID.randomUUID();
        UUID clientB = UUID.randomUUID();

        appendTenEvents(clientA);
        appendTenEvents(clientB);

        tamper("UPDATE audit.audit_events SET payload = '{\"documentType\":\"BACK\"}' "
                + "WHERE client_id = '" + clientA + "' AND sequence_number = 5");

        AuditService.VerificationResult resultA = verify(clientA, 1, 10);
        AuditService.VerificationResult resultB = verify(clientB, 1, 10);

        assertThat(resultA.valid())
                .as("client A's chain must be reported as broken")
                .isFalse();

        assertThat(resultB.valid())
                .as("client B's chain must STILL be valid. The chain is PER CLIENT — a "
                        + "single global chain would make one tenant's tampering look like "
                        + "everybody's, and would not survive a tenant's deletion")
                .isTrue();
        assertThat(resultB.verifiedCount()).isEqualTo(10);
    }
}
