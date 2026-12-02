package com.ekyc.worker.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;

/**
 * The audit chain's concurrency and grants boundary.
 *
 * <p><strong>Why these are separate from the tamper cases.</strong> The tamper cases in
 * {@link AuditHashChainIT} answer "does the chain notice an altered row?" — they are
 * about the hash formula. These answer two different questions:
 *
 * <ul>
 *   <li><strong>Is the sequence allocation safe?</strong> MASTER.md forbids
 *       {@code max(sequence_number) + 1} without locking, because two concurrent writers
 *       will collide. A reader-only test could NEVER catch a duplicate allocation — the
 *       whole point is that the collision is only visible when two writers race. So this
 *       has to be a genuinely concurrent test, not a sequential one that happens to
 *       pass.
 *   <li><strong>Can the application role tamper at all?</strong> The tamper cases do their
 *       tampering as the schema owner, because the application role cannot. That is only
 *       a real defence if it is proved, and the proof is a separate test: the app role
 *       must be refused UPDATE and DELETE.
 * </ul>
 *
 * <p><strong>And the payload-hash isolation case.</strong> Case 2 in
 * {@link AuditHashChainIT} changes a payload and leaves the event hash alone — which the
 * EVENT HASH catches on its own, since the payload is one of the eight fields D19
 * covers. So case 2 alone does not prove the {@code payload_hash} column is
 * load-bearing; it only proves that a payload change is caught. The case here changes the
 * payload AND recomputes the event hash over the new payload, so the event hash matches
 * and the row is internally consistent — leaving the payload-hash column as the only
 * thing that can fail.
 */
@Testcontainers
class AuditHashChainConcurrencyIT extends AuditChainTestSupport {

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
    // The payload hash column is independently load-bearing.
    // ---------------------------------------------------------------------

    @Test
    @DisplayName("CASE 2b: TAMPER with a payload AND recompute the event hash -> the payload "
            + "hash column is what catches it")
    void case2bThePayloadHashColumnCatchesAChangeThatTheEventHashDoesNot() {
        UUID clientId = UUID.randomUUID();
        appendTenEvents(clientId);

        // THE FORGERY THIS PROVES.
        //
        // Change the payload AND recompute the event hash over the new payload, so:
        //
        //   - the event hash now MATCHES the row's own contents  -> the event-hash check
        //     passes, and the row is internally consistent;
        //   - the payload hash still reflects the ORIGINAL payload -> the payload-hash
        //     check is the only thing left that fails.
        //
        // Without the payload-hash column, this forgery would be caught only by the chain
        // LINK check, at the event AFTER the altered one — naming the wrong row, and
        // saying "a link is broken" rather than "this payload was changed".
        tamper("UPDATE audit.audit_events SET payload = '{\"documentType\":\"BACK\"}' "
                + "WHERE client_id = '" + clientId + "' AND sequence_number = 7");

        recomputeEventHash(clientId, 7);

        AuditService.VerificationResult result = verify(clientId, 1, 10);

        assertThat(result.valid())
                .as("a changed payload MUST break the verification even when the tamperer "
                        + "also fixes the event hash. The payload hash is computed over the "
                        + "payload ALONE, so it does not need the chain to notice")
                .isFalse();
        assertThat(result.brokenAtSequence())
                .as("the break must be at the event whose payload was altered — NOT at the "
                        + "next one, which is where the chain link would break. The payload "
                        + "hash column is what gives the precise answer")
                .isEqualTo(7L);
        assertThat(result.reason())
                .as("the reason must name the PAYLOAD, not the event hash. The event hash "
                        + "was recomputed and matches — so if the reason mentions the event "
                        + "hash, the payload-hash column is not being checked and the "
                        + "column is redundant")
                .contains("payload");
    }

    // ---------------------------------------------------------------------
    // The allocation must be safe under concurrency.
    // ---------------------------------------------------------------------

    @Test
    @DisplayName("CONCURRENT writers for one tenant get DISTINCT sequence numbers, and the chain still verifies")
    void concurrentWritersForOneTenantGetDistinctSequenceNumbers() throws Exception {
        UUID clientId = UUID.randomUUID();
        int writers = 8;
        int eventsEach = 5;

        CountDownLatch startLine = new CountDownLatch(1);
        CountDownLatch finished = new CountDownLatch(writers);
        ExecutorService pool = Executors.newFixedThreadPool(writers);
        List<Throwable> failures = new java.util.concurrent.CopyOnWriteArrayList<>();

        try {
            for (int w = 0; w < writers; w++) {
                pool.submit(() -> {
                    try {
                        startLine.await();
                        for (int e = 0; e < eventsEach; e++) {
                            appendEvent(clientId);
                        }
                    } catch (Throwable t) {
                        failures.add(t);
                    } finally {
                        finished.countDown();
                    }
                });
            }

            // Release them all at once, so they genuinely contend.
            startLine.countDown();
            assertThat(finished.await(120, TimeUnit.SECONDS))
                    .as("the concurrent writers must finish")
                    .isTrue();
        } finally {
            pool.shutdownNow();
        }

        assertThat(failures)
                .as("no writer may fail — a unique-index violation on sequence_number would "
                        + "mean two writers allocated the same number, which is exactly the "
                        + "collision the lock exists to prevent")
                .isEmpty();

        // Every event got a DISTINCT sequence number.
        List<Long> sequences = ownerQueryForList(
                "SELECT sequence_number FROM audit.audit_events WHERE client_id = '"
                        + clientId + "' ORDER BY sequence_number ASC");

        assertThat(sequences)
                .as("every concurrent write must have produced a row")
                .hasSize(writers * eventsEach);

        assertThat(sequences.stream().distinct().count())
                .as("every sequence number must be DISTINCT. A duplicate means two writers "
                        + "read the same tail and allocated the same number")
                .isEqualTo(writers * eventsEach);

        // And they are contiguous from 1 — no gaps.
        for (int i = 0; i < sequences.size(); i++) {
            assertThat(sequences.get(i))
                    .as("the sequence numbers must be contiguous from 1")
                    .isEqualTo((long) (i + 1));
        }

        // And the chain verifies — the concurrent writes did not corrupt the links.
        AuditService.VerificationResult result =
                verify(clientId, 1, writers * eventsEach);

        assertNotEmpty(result);
        assertThat(result.valid())
                .as("the chain must verify after concurrent writes. If it does not, the "
                        + "lock serialised the writers but the tail read and the insert were "
                        + "not atomic with respect to each other")
                .isTrue();
    }

    @Test
    @DisplayName("CONCURRENT writers for DIFFERENT tenants do not block each other")
    void concurrentWritersForDifferentTenantsDoNotBlockEachOther() throws Exception {
        UUID clientA = UUID.randomUUID();
        UUID clientB = UUID.randomUUID();

        CountDownLatch startLine = new CountDownLatch(1);
        CountDownLatch finished = new CountDownLatch(2);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        List<Throwable> failures = new java.util.concurrent.CopyOnWriteArrayList<>();

        try {
            for (UUID clientId : List.of(clientA, clientB)) {
                pool.submit(() -> {
                    try {
                        startLine.await();
                        for (int i = 0; i < 5; i++) {
                            appendEvent(clientId);
                        }
                    } catch (Throwable t) {
                        failures.add(t);
                    } finally {
                        finished.countDown();
                    }
                });
            }
            startLine.countDown();
            assertThat(finished.await(60, TimeUnit.SECONDS)).isTrue();
        } finally {
            pool.shutdownNow();
        }

        assertThat(failures).isEmpty();

        AuditService.VerificationResult resultA = verify(clientA, 1, 5);
        AuditService.VerificationResult resultB = verify(clientB, 1, 5);

        assertNotEmpty(resultA);
        assertNotEmpty(resultB);
        assertThat(resultA.valid()).isTrue();
        assertThat(resultB.valid()).isTrue();
    }

    // ---------------------------------------------------------------------
    // The grants are the other, independent defence.
    // ---------------------------------------------------------------------

    @Test
    @DisplayName("the application role can INSERT an audit row but can NOT UPDATE or DELETE one")
    void theApplicationRoleCannotModifyAnAuditRow() throws Exception {
        UUID clientId = UUID.randomUUID();
        appendTenEvents(clientId);

        // The tamper cases in AuditHashChainIT do this as the schema OWNER, because the
        // application role CANNOT do it. That is only a real defence if it is proved
        // rather than assumed — and here it is proved: the app role is refused.
        assertThatThrownBy(() -> {
            try (Connection connection = auditConsumerConnection();
                    Statement statement = connection.createStatement()) {
                statement.executeUpdate(
                        "UPDATE audit.audit_events SET event_type = 'TAMPERED' WHERE client_id = '"
                                + clientId + "'");
            }
        })
                .isInstanceOf(SQLException.class)
                .satisfies(e -> assertThat(e.getMessage()).containsIgnoringCase("permission denied"));

        assertThatThrownBy(() -> {
            try (Connection connection = auditConsumerConnection();
                    Statement statement = connection.createStatement()) {
                statement.executeUpdate(
                        "DELETE FROM audit.audit_events WHERE client_id = '" + clientId + "'");
            }
        })
                .isInstanceOf(SQLException.class)
                .satisfies(e -> assertThat(e.getMessage()).containsIgnoringCase("permission denied"));
    }
}
