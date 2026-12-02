package com.ekyc.worker.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ekyc.worker.common.TenantContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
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
 * The two defences are independent and both are proved here: the GRANTS stop the ordinary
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
 * <p><strong>Why the concurrency test is here.</strong> MASTER.md forbids
 * {@code max(sequence_number) + 1} without locking. This test runs several writers for the
 * SAME tenant at once and asserts that every one of them got a DISTINCT sequence number
 * and that the resulting chain verifies. A reader-only test could never catch a duplicate
 * allocation — the whole point is that the collision is only visible under concurrency.
 */
@Testcontainers
class AuditHashChainIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("ekyc")
            .withUsername("ek_admin")
            .withPassword("ek_admin")
            .withCopyFileToContainer(
                    MountableFile.forClasspathResource("db/test-schema-init.sql"),
                    "/docker-entrypoint-initdb.d/10-test-schemas.sql");

    private static final String APP_ROLE_PASSWORD = "ekyc_local_dev";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /**
     * The audit consumer's DataSource.
     *
     * <p><strong>ONE instance, shared by everything.</strong> This is not a style choice.
     * Spring binds a transaction's connection to the DataSource INSTANCE, so a template
     * built on a different instance than the transaction manager would use a different
     * connection — and the tenant context, which is set through {@code set_config} on the
     * connection it runs on, would land on a connection the INSERT never uses. The INSERT
     * would then be denied by the RLS policy with "new row violates row-level security
     * policy", and the failure would look like a policy problem rather than a wiring one.
     */
    private static DataSource auditConsumerDataSource;

    private static synchronized DataSource auditConsumerDataSource() {
        if (auditConsumerDataSource == null) {
            var dataSource = new DriverManagerDataSource();
            dataSource.setDriverClassName("org.postgresql.Driver");
            dataSource.setUrl(POSTGRES.getJdbcUrl());
            dataSource.setUsername("ekyc_audit_consumer");
            dataSource.setPassword(APP_ROLE_PASSWORD);
            auditConsumerDataSource = dataSource;
        }
        return auditConsumerDataSource;
    }

    private static JdbcTemplate auditConsumerJdbcTemplate() {
        return new JdbcTemplate(auditConsumerDataSource());
    }

    private static TransactionTemplate transactionTemplate() {
        return new TransactionTemplate(new DataSourceTransactionManager(auditConsumerDataSource()));
    }

    private static AuditService auditService() {
        return new AuditService(auditConsumerJdbcTemplate(), new AuditHashChain(MAPPER));
    }

    @BeforeAll
    static void applyMigrations() {
        Flyway.configure()
                .dataSource(ownerDataSource())
                .locations("classpath:db/migration/audit")
                .schemas("audit")
                .defaultSchema("audit")
                .createSchemas(false)
                .load()
                .migrate();
    }

    @BeforeEach
    void clearTheTable() {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            statement.execute("TRUNCATE audit.audit_events");
        } catch (SQLException e) {
            throw new AssertionError(e);
        }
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
    // Case 2b — the payload hash column is INDEPENDENTLY load-bearing.
    // ---------------------------------------------------------------------

    @Test
    @DisplayName("CASE 2b: TAMPER with a payload AND recompute the event hash -> the payload "
            + "hash column is what catches it")
    void case2bThePayloadHashColumnCatchesAChangeThatTheEventHashDoesNot() {
        UUID clientId = UUID.randomUUID();
        appendTenEvents(clientId);

        // THE FORGERY THIS PROVES.
        //
        // Case 2 changes a payload and leaves the event hash alone. That is caught — but
        // it is caught by the EVENT HASH, because the payload is one of the eight fields
        // the D19 formula covers. A reader of case 2 alone could conclude that the
        // payload_hash column is decoration.
        //
        // It is not. This forgery changes the payload AND recomputes the event hash over
        // the new payload, so:
        //
        //   - the event hash now MATCHES the row's own contents  -> the event-hash check
        //     passes, and the row is internally consistent;
        //   - the payload hash still reflects the ORIGINAL payload -> the payload-hash
        //     check is the only thing left that fails.
        //
        // So this test is what actually proves the payload_hash column is load-bearing
        // rather than redundant. Without it, a design that dropped the payload-hash check
        // would still pass case 2, and the column would be doing no work at all.
        //
        // Note what this forgery does NOT fix: the chain link. Event 8 still points at
        // event 7's original hash. But the payload-hash check runs BEFORE the link check,
        // so the verification reports the payload at event 7 — which is the more precise
        // answer, because it names the row whose CONTENT was altered.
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
                .as("the break must be at the event whose payload was altered")
                .isEqualTo(7L);
        assertThat(result.reason())
                .as("the reason must name the PAYLOAD, not the event hash. The event hash "
                        + "was recomputed and matches — so if the reason mentions the event "
                        + "hash, the payload-hash column is not being checked and the "
                        + "column is redundant")
                .contains("payload");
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
                        + clientId + "' ORDER BY sequence_number ASC", Long.class);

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

        assertThat(verify(clientA, 1, 5).valid()).isTrue();
        assertThat(verify(clientB, 1, 5).valid()).isTrue();
    }

    // ---------------------------------------------------------------------
    // The grants are the other, independent defence.
    // ---------------------------------------------------------------------

    @Test
    @DisplayName("the application role can INSERT an audit row but can NOT UPDATE or DELETE one")
    void theApplicationRoleCannotModifyAnAuditRow() throws Exception {
        UUID clientId = UUID.randomUUID();
        appendTenEvents(clientId);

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

    // ---------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------

    /**
     * Appends ten events for one tenant, in one transaction.
     *
     * <p>One transaction, so the test does not depend on the writer's own transaction
     * boundaries — the appender here is the CALLER's transaction, exactly as the listener
     * does it.
     */
    private void appendTenEvents(UUID clientId) {
        transactionTemplate().executeWithoutResult(status -> {
            setTenantContext(clientId);
            for (int i = 0; i < 10; i++) {
                new AuditService(auditConsumerJdbcTemplate(), new AuditHashChain(MAPPER))
                        .append(event(clientId, i));
            }
        });
    }

    /**
     * Appends one event in its own transaction.
     */
    private void appendEvent(UUID clientId) {
        transactionTemplate().executeWithoutResult(status -> {
            setTenantContext(clientId);
            new AuditService(auditConsumerJdbcTemplate(), new AuditHashChain(MAPPER))
                    .append(event(clientId, 0));
        });
    }

    /**
     * Sets the tenant context on the transaction's own connection.
     *
     * <p><strong>This is not optional.</strong> The audit table has FORCE ROW LEVEL
     * SECURITY with the canonical tenant policy, so an INSERT without the tenant context
     * is DENIED by the database: "new row violates row-level security policy". The listener
     * sets the context before it writes (see {@link AuditEventListener#store}), and the
     * test must do the same — otherwise the test would be exercising a write that the
     * product is not allowed to make.
     */
    private void setTenantContext(UUID clientId) {
        new TenantContext(auditConsumerJdbcTemplate()).setClientId(clientId);
    }

    /**
     * Verifies a tenant's chain, with the tenant context set.
     *
     * <p><strong>The verification needs the tenant context too.</strong> The audit table's
     * policy is default-deny, so a verification that did not establish the tenant would
     * read NO rows — and would report "valid" over an empty chain. That is the worst
     * possible failure for a verification: a silent false pass. So the context is set
     * first, exactly as the writer sets it.
     */
    private AuditService.VerificationResult verify(UUID clientId, long from, long to) {
        return transactionTemplate().execute(status -> {
            status.setRollbackOnly();
            setTenantContext(clientId);
            return auditService().verify(clientId, from, to);
        });
    }

    /**
     * An event to write.
     *
     * <p>The payload's keys are inserted in a NON-sorted order on purpose, and in a
     * different order each time — so that a writer which hashed the payload's RAW key
     * order would produce a different hash than the canonical form, and the verification
     * would fail. The canonicalisation is what makes the hash stable.
     */
    private AuditEvent event(UUID clientId, int index) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("zeta", "last");
        payload.put("alpha", index);
        payload.put("middle", Map.of("nested", "value"));

        return new AuditEvent(
                UUID.randomUUID(),
                "DOCUMENT_UPLOADED",
                clientId,
                "USER",
                "user-42",
                "corr-" + UUID.randomUUID(),
                Instant.parse("2026-12-01T10:15:00Z").plusSeconds(index),
                payload);
    }

    /**
     * Runs a statement as the schema OWNER — the privileged path a tamperer would use.
     */
    private void tamper(String sql) {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            statement.executeUpdate(sql);
        } catch (SQLException e) {
            throw new AssertionError("the tamper statement failed: " + sql, e);
        }
    }

    /**
     * Recomputes one event's own hash over its (altered) contents.
     *
     * <p>This is the forgery of case 5: the row is made internally consistent. The
     * {@code previous_hash} is deliberately left alone — a tamperer who recomputed the
     * whole chain would be rewriting every subsequent event too, which is a different
     * (and much larger) operation than the one the chain is designed to catch.
     */
    private void recomputeEventHash(UUID clientId, long sequenceNumber) {
        AuditHashChain chain = new AuditHashChain(MAPPER);

        String[] row = ownerQueryForRow(
                "SELECT sequence_number, client_id, event_type, actor_type, actor_id, "
                        + "payload::text, to_char(occurred_at AT TIME ZONE 'UTC', "
                        + "'YYYY-MM-DD\"T\"HH24:MI:SS\"Z\"'), previous_hash "
                        + "FROM audit.audit_events "
                        + "WHERE client_id = '" + clientId + "' AND sequence_number = "
                        + sequenceNumber);

        // The timestamp must be read the way the VERIFIER reads it — as an Instant and
        // then rendered by Instant.toString().
        //
        // This matters, and it is not a detail. A timestamptz column's TEXT form is
        // Postgres's rendering ("2026-12-01 10:15:01+00"), which is a DIFFERENT string
        // from Instant.toString() ("2026-12-01T10:15:01Z"). A forger who computed the
        // hash over the column's text form would produce a hash that does not match what
        // the verifier computes — so the forgery would be detected as a broken OWN hash at
        // event 7 rather than as a broken LINK at event 8, and the test would be proving
        // something weaker than it claims.
        //
        // The forger is assumed to know the hash formula exactly. So it reads the
        // timestamp the same way the verifier does.
        Instant occurredAt = Instant.parse(row[6]);

        String recomputed = chain.eventHash(
                row[7],
                UUID.fromString(row[1]),
                Long.parseLong(row[0]),
                row[2],
                row[3],
                row[4],
                // The stored payload is re-canonicalised, exactly as the verifier does it.
                // The forger is assumed to know how the hash is computed — otherwise the
                // case proves nothing.
                chain.canonicaliseStoredPayload(row[5]),
                occurredAt.toString());

        tamper("UPDATE audit.audit_events SET event_hash = '" + recomputed
                + "' WHERE client_id = '" + clientId + "' AND sequence_number = " + sequenceNumber);
    }

    private List<Long> ownerQueryForList(String sql, Class<Long> type) {
        List<Long> values = new ArrayList<>();
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement();
                var rs = statement.executeQuery(sql)) {
            while (rs.next()) {
                values.add(rs.getLong(1));
            }
        } catch (SQLException e) {
            throw new AssertionError(e);
        }
        return values;
    }

    private String[] ownerQueryForRow(String sql) {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement();
                var rs = statement.executeQuery(sql)) {
            if (!rs.next()) {
                throw new AssertionError("no row for: " + sql);
            }
            String[] values = new String[8];
            for (int i = 0; i < 8; i++) {
                values[i] = rs.getString(i + 1);
            }
            return values;
        } catch (SQLException e) {
            throw new AssertionError(e);
        }
    }

    private static DataSource ownerDataSource() {
        var dataSource = new DriverManagerDataSource();
        dataSource.setDriverClassName("org.postgresql.Driver");
        dataSource.setUrl(POSTGRES.getJdbcUrl());
        dataSource.setUsername(POSTGRES.getUsername());
        dataSource.setPassword(POSTGRES.getPassword());
        return dataSource;
    }

    private static Connection ownerConnection() throws SQLException {
        return DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    private static Connection auditConsumerConnection() throws SQLException {
        return DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), "ekyc_audit_consumer", APP_ROLE_PASSWORD);
    }
}
