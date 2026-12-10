package com.ekyc.worker.audit;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Writes the audit trail, and verifies it.
 *
 * <p><strong>This is the implementation behind task 5.8's {@link AuditEventWriter} port.</strong>
 * The listener talks to the port; the port is what let the chain's rules live here, where
 * they can be tested against a real database.
 *
 * <p><strong>What the class is for.</strong> Two things, and they are the same thing seen
 * from two ends:
 *
 * <ul>
 *   <li>{@link #append(AuditEvent)} — write one event onto the tenant's chain;
 *   <li>{@link #verify(UUID, long, long)} — walk that chain and prove it is intact.
 * </ul>
 *
 * <p><strong>The chain is per tenant.</strong> Each client has its own sequence, starting at
 * 1, and each event's hash incorporates the previous event's hash. A single global chain
 * would force a global lock and would not survive a tenant's deletion — so the chain is
 * keyed by client.
 *
 * <p><strong>Why the sequence number is allocated under a lock.</strong> MASTER.md is
 * explicit: "Do NOT use max(sequence_number) + 1 without locking — two concurrent writers
 * will collide." And the obvious lock — {@code SELECT ... FOR UPDATE} on the chain's tail
 * row — is not sufficient, for a reason that is easy to miss:
 *
 * <p><strong>{@code SELECT ... FOR UPDATE} locks NOTHING when the query matches no rows.</strong>
 * For the FIRST event of a tenant's chain there is no tail row, so there is nothing to lock,
 * and two concurrent writers for a brand-new tenant both read "no tail", both allocate
 * sequence 1, and one of them loses the unique index. This was verified against a real
 * Postgres 16: the statement returns zero rows and takes no lock.
 *
 * <p>So the allocation is guarded by a <strong>Postgres transaction-scoped advisory lock
 * keyed on the tenant's id</strong> ({@code pg_advisory_xact_lock}). That lock:
 *
 * <ul>
 *   <li><strong>exists even when the chain is empty.</strong> The lock is a lock on a KEY,
 *       not on a row, so it is held whether or not the tenant has any events yet. The
 *       first-event case is covered by the same mechanism as every other.
 *   <li><strong>is released automatically.</strong> {@code pg_advisory_xact_lock} is
 *       transaction-scoped: it is released by COMMIT and by ROLLBACK alike. There is no
 *       lock to leak if a writer crashes, and no {@code finally} block whose own failure
 *       could leave a lock held.
 *   <li><strong>is per tenant.</strong> A writer for tenant A does not block a writer for
 *       tenant B. Verified by measurement: two writers for the same tenant — the second
 *       blocked for 2057 ms waiting for the holder; two writers for different tenants —
 *       the second took 54 ms. A coarse lock would serialise every tenant in the platform
 *       behind one tenant's slowest write.
 *   <li><strong>needs no grant.</strong> The advisory lock functions are {@code EXECUTE}-
 *       granted to {@code PUBLIC} by default, so the worker's deliberately narrow role can
 *       use them without a grant. Verified against a fresh non-superuser role.
 * </ul>
 *
 * <p><strong>Why a database lock and not a Redis lock.</strong> MASTER.md requires it, and
 * the reason is that the database IS the source of truth here. A Redis lock is advisory: it
 * can expire, it can be lost on a failover, and — critically — a process that lost the lock
 * would still hold its database transaction. If the lock is advisory but the data is not,
 * then the lock's failure mode is a duplicated sequence number, and a duplicated sequence
 * number is a broken chain. The database's own lock cannot be lost independently of the
 * transaction it guards.
 *
 * <p><strong>Why the whole append runs in the caller's transaction.</strong> The dedup
 * insert and this insert must commit TOGETHER. If the dedup row committed first and the
 * audit write then failed, the event would be marked as processed while its audit row did
 * not exist — the retry would arrive, the dedup service would report "already seen", and
 * the audit row would never be written. The event would be lost, and nothing would report
 * it. So this class opens no transaction of its own; it joins the caller's. See
 * {@link AuditEventWriter} for the full reasoning.
 *
 * <p><strong>Why the advisory lock must be taken in the caller's transaction too.</strong>
 * It is taken by a statement on the caller's connection, so it is scoped to the caller's
 * transaction and released when the caller's transaction ends. A lock taken on a different
 * connection would be released at the end of the lock's own (autocommit) statement, and
 * would protect nothing.
 *
 * <p><strong>Why verification recomputes rather than compares to itself.</strong>
 * {@link #verify} reads each row and recomputes its hash FROM THE ROW'S OWN COLUMNS. It
 * does not ask "does this row's stored hash match what we would have written?" — it asks
 * "does this row's stored hash match what its own contents imply?" A tamperer who changed
 * a row and left the hash alone fails the second question. A tamperer who changed the row
 * AND recomputed that row's hash still fails it at the NEXT link, because the next row's
 * previous_hash no longer matches the recomputed hash. That is what makes the chain
 * tamper-evident rather than merely self-consistent.
 */
public class AuditService implements AuditEventWriter {

    /**
     * The namespace in the advisory lock key.
     *
     * <p>Advisory locks share one global namespace with everything else in the database, so
     * the key is namespaced: the lock is taken on a key derived from this constant AND the
     * tenant's id. Without the namespace, an unrelated part of the platform that happened
     * to lock the same number would block the audit chain — or, worse, the audit chain would
     * block it.
     */
    public static final String LOCK_NAMESPACE = "audit-chain";

    /**
     * The insert.
     *
     * <p>Schema-qualified, because the search path is a convenience and not a boundary —
     * the role's grants are the boundary.
     */
    private static final String INSERT_SQL = """
            INSERT INTO audit.audit_events (
                event_id, client_id, sequence_number, event_type,
                action, resource_type, resource_id,
                actor_type, actor_id,
                payload, payload_hash,
                occurred_at, correlation_id,
                previous_hash, event_hash
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?, ?, ?, ?, ?)
            """;

    /**
     * The chain's tail: the highest sequence number and its hash, for one client.
     *
     * <p>Read under the advisory lock, so the two values come from a consistent state.
     */
    private static final String TAIL_SQL = """
            SELECT sequence_number, event_hash
            FROM audit.audit_events
            WHERE client_id = ?
            ORDER BY sequence_number DESC
            LIMIT 1
            """;

    /**
     * The chain's links, in order, for one client and a sequence range.
     *
     * <p>This is what {@link #verify} walks. Every column the hash covers is selected, so
     * the hash can be recomputed from the row's own contents.
     */
    private static final String CHAIN_SQL = """
            SELECT sequence_number, client_id, event_type, actor_type, actor_id,
                   payload::text, occurred_at, previous_hash, event_hash, payload_hash
            FROM audit.audit_events
            WHERE client_id = ?
              AND sequence_number BETWEEN ? AND ?
            ORDER BY sequence_number ASC
            """;

    /**
     * Takes the tenant's chain lock.
     *
     * <p>{@code pg_advisory_xact_lock} is transaction-scoped, so this must run on the
     * caller's connection inside the caller's transaction. It is a SELECT — it returns a
     * void value — so it must be run as a query, not as an update.
     */
    private static final String LOCK_SQL = """
            SELECT pg_advisory_xact_lock(
                hashtext(?)::bigint * 1000003 + hashtext(?)::bigint)
            """;

    private final JdbcTemplate jdbc;

    private final AuditHashChain hashChain;

    /**
     * The platform's meters. Optional, because this class is constructed directly in
     * tests with no Spring context.
     *
     * <p>When it is absent no metrics are recorded, and nothing else changes. A missing
     * metrics object must never stop an audit event being written — losing an audit row
     * is far worse than losing a number.
     */
    private final com.ekyc.worker.observability.WorkerMetrics metrics;

    /**
     * Creates an audit service.
     *
     * @param jdbc      the audit consumer's {@link JdbcTemplate}; the caller's transaction
     *                  runs on it
     * @param hashChain the hash computation
     */
    public AuditService(JdbcTemplate jdbc, AuditHashChain hashChain) {
        this(jdbc, hashChain, null);
    }

    /**
     * Creates an audit service that records what it does.
     *
     * @param jdbc      the audit consumer's {@link JdbcTemplate}; the caller's transaction
     *                  runs on it
     * @param hashChain the hash computation
     * @param metrics   the platform's meters; may be null in tests
     */
    public AuditService(
            JdbcTemplate jdbc,
            AuditHashChain hashChain,
            com.ekyc.worker.observability.WorkerMetrics metrics) {
        this.jdbc = jdbc;
        this.hashChain = hashChain;
        this.metrics = metrics;
    }

    @Override
    public void append(AuditEvent event) {
        if (event == null) {
            throw new IllegalArgumentException("the audit event must not be null");
        }

        // THE LOCK. Taken before the tail is read and held until the caller's transaction
        // ends — so the sequence number allocated and the previous hash read below are
        // both consistent with what the next writer will see.
        lockChain(event.clientId());

        String canonicalPayload = hashChain.canonicalPayloadJson(event.payload());
        String payloadHash = hashChain.payloadHash(canonicalPayload);

        // THE TIMESTAMP THE HASH COVERS IS THE TIMESTAMP THAT IS STORED.
        //
        // The chain's contract is "the hash is recomputable from the row's own columns",
        // and the verifier re-reads `occurred_at` to recompute it. So the two values must
        // be THE SAME VALUE — not merely close, and not merely the same instant.
        //
        // `timestamptz` holds microseconds, and the event arrives from Kafka with
        // nanoseconds. Hashing the nanosecond instant and storing the microsecond one
        // made EVERY chain fail to verify, and the failure reported itself as tamper
        // evidence on an untouched chain.
        //
        // See AuditHashChain.storedPrecision for the measurement and for why this is
        // truncation rather than a copy of Postgres's rounding rule.
        java.time.Instant occurredAt = hashChain.storedPrecision(event.occurredAt());

        // The tail, read under the lock. Both values come from the same row.
        ChainTail tail = readTail(event.clientId());

        long sequenceNumber = tail == null ? 1L : tail.sequenceNumber() + 1;
        String previousHash = tail == null ? AuditHashChain.GENESIS_HASH : tail.eventHash();

        String eventHash = hashChain.eventHash(
                event,
                sequenceNumber,
                previousHash,
                canonicalPayload,
                occurredAt);

        jdbc.update(
                INSERT_SQL,
                event.eventId(),
                event.clientId(),
                sequenceNumber,
                event.eventType(),
                // The action is the domain verb — the same word as the event type. The
                // column exists so a query can filter on the verb without parsing the
                // event type's namespace.
                event.eventType(),
                null,
                null,
                event.actorTypeOrSystem(),
                event.actorId(),
                canonicalPayload,
                payloadHash,
                Timestamp.from(occurredAt),
                event.correlationId(),
                previousHash,
                eventHash);

        // The counter is incremented AFTER the insert, not before.
        //
        // This method runs inside the CALLER's transaction — it does not open one — so an
        // increment here is not tied to the insert's commit. If the caller's transaction
        // later rolls back, the counter would overstate the number of audit events
        // written.
        //
        // That is a real limitation, and it is the right trade: the alternative is to
        // increment before the insert, which has the same problem in the other
        // direction (a rolled-back transaction would still have counted). The
        // alternative that would actually be correct — incrementing from a transaction
        // synchronisation callback — is more machinery than a monitoring counter
        // justifies, and the error it introduces is a counter that is off by the number
        // of rolled-back audit writes, which in a healthy system is zero.
        if (metrics != null) {
            metrics.recordAuditEventWritten(event.clientId().toString());
        }
    }

    /**
     * Verifies a tenant's chain over a sequence range, and records the result in the
     * gauge.
     *
     * <p><strong>WHY THIS RECORDS THE GAUGE AND {@link #verifyQuietly} DOES NOT.</strong>
     * There are two callers with two different answers to give. A caller that verifies
     * ONE tenant and owns the verdict — the gauge is that verdict, and the value is the
     * answer — uses this method. A caller that verifies MANY tenants and must reduce
     * them to one platform-wide answer uses {@link #verifyQuietly}, because a per-tenant
     * write would let the LAST tenant decide the platform's verdict: tenant A broken
     * and tenant B healthy would leave the gauge reading 1, and the alert would not
     * fire.
     *
     * <p>See {@link com.ekyc.worker.audit.AuditChainVerificationJob} for the multi-tenant
     * caller.
     *
     * <p><strong>This recomputes every hash from the row's own columns.</strong> It does
     * not compare the stored hash against a hash it computed from the same in-memory
     * object it wrote from — that would be circular, and would report "valid" for a chain
     * that had been altered in the database.
     *
     * <p>Three things are checked, per row, in order:
     *
     * <ol>
     *   <li><strong>The payload hash.</strong> {@code SHA-256(canonical_payload_json)} must
     *       equal the stored {@code payload_hash}. This detects a changed payload on its
     *       own, independently of the chain.
     *   <li><strong>The row's own hash.</strong> Recomputing the D19 formula over the row's
     *       own columns must produce the stored {@code event_hash}. This detects a changed
     *       field, and it detects a recomputed-but-wrong hash.
     *   <li><strong>The link.</strong> The row's {@code previous_hash} must equal the
     *       previous row's {@code event_hash}, and the first row in the range must link to
     *       the genesis value. This detects a REMOVED or REORDERED row, which neither of
     *       the first two checks could see — a row that was deleted leaves its neighbours
     *       individually intact but unlinked.
     * </ol>
     *
     * <p><strong>Why a verification that always returns "valid" is worse than none.</strong>
     * A false "valid" is a compliance report that says the record is intact when it is
     * not. That is the specific failure this method exists to make impossible, and it is why
     * the test tampers with a row and proves this returns a failure.
     *
     * @param clientId     the tenant whose chain to verify
     * @param fromSequence the first sequence number to check, inclusive
     * @param toSequence   the last sequence number to check, inclusive
     * @return the verification result — valid, or the reason it is not
     */
    public VerificationResult verify(UUID clientId, long fromSequence, long toSequence) {
        VerificationResult result = verifyQuietly(clientId, fromSequence, toSequence);

        if (metrics != null) {
            metrics.setAuditChainVerified(result.valid());
        }

        return result;
    }

    /**
     * Verifies a tenant's chain over a sequence range, WITHOUT recording the result.
     *
     * <p>The same verification {@link #verify} performs. The difference is only whether
     * the gauge is written — and that difference is the whole point of the method, so it
     * is in the name rather than left to the caller to remember.
     *
     * <p><strong>WHY A MULTI-TENANT CALLER MUST USE THIS.</strong> The gauge is one
     * platform-wide number. A caller that verified every tenant and wrote the gauge per
     * tenant would leave the LAST tenant's verdict standing: with tenant A broken and
     * tenant B healthy, the gauge would read 1 and the alert would not fire — a broken
     * audit trail reported as intact. The reduction from many verdicts to one is the
     * caller's job, and it can only be done correctly if the per-tenant writes do not
     * happen underneath it.
     *
     * @param clientId     the tenant whose chain to verify
     * @param fromSequence the first sequence number to check, inclusive
     * @param toSequence   the last sequence number to check, inclusive
     * @return the verification result — valid, or the reason it is not
     */
    public VerificationResult verifyQuietly(UUID clientId, long fromSequence, long toSequence) {
        return verifyChain(clientId, fromSequence, toSequence);
    }

    /**
     * Verifies a tenant's chain over a sequence range, without recording the result.
     *
     * <p><strong>WHY THE METRIC IS RECORDED IN A WRAPPER.</strong> The verification has
     * five return points — an empty chain, a gap, a changed payload, a changed row, a
     * broken link, and the success case. Recording the gauge at each of them would mean
     * six edits, and a sixth one added later would be the one that forgets. Wrapping the
     * method makes it impossible to return a result without recording it.
     *
     * <p>The gauge is a single value for the whole platform, not one per tenant. A
     * per-tenant gauge would be more precise, but the platform's rule is that a broken
     * chain is the worst state it can be in — it means either tampering or a bug, and
     * both need a human — so the alarm is raised the moment ANY tenant's chain fails.
     * The tenant is in the log line that accompanies the failure.
     *
     * @param clientId     the tenant whose chain to verify
     * @param fromSequence the first sequence number to check, inclusive
     * @param toSequence   the last sequence number to check, inclusive
     * @return the verification result — valid, or the reason it is not
     */
    private VerificationResult verifyChain(UUID clientId, long fromSequence, long toSequence) {
        if (clientId == null) {
            throw new IllegalArgumentException("the tenant id must not be null");
        }

        List<ChainLink> links = jdbc.query(
                CHAIN_SQL,
                (rs, rowNum) -> new ChainLink(
                        rs.getLong("sequence_number"),
                        rs.getObject("client_id", UUID.class),
                        rs.getString("event_type"),
                        rs.getString("actor_type"),
                        rs.getString("actor_id"),
                        rs.getString("payload"),
                        rs.getTimestamp("occurred_at") == null
                                ? null
                                : rs.getTimestamp("occurred_at").toInstant(),
                        rs.getString("previous_hash"),
                        rs.getString("event_hash"),
                        rs.getString("payload_hash")),
                clientId,
                fromSequence,
                toSequence);

        if (links.isEmpty()) {
            return VerificationResult.valid(0);
        }

        // The hash of the row BEFORE the range, if there is one. The first row in the
        // range links to it — so a range that starts in the middle of a chain is verified
        // against its real predecessor rather than against the genesis value.
        ChainLink predecessor = links.get(0).sequenceNumber() > 1
                ? readLink(clientId, links.get(0).sequenceNumber() - 1)
                : null;

        String expectedPreviousHash = predecessor == null
                ? AuditHashChain.GENESIS_HASH
                : predecessor.eventHash();

        long expectedSequence = links.get(0).sequenceNumber();

        for (ChainLink link : links) {
            // The sequence numbers must be contiguous. A GAP means a row was removed, and
            // it is checked before the hashes so that the report names the actual cause.
            if (link.sequenceNumber() != expectedSequence) {
                return VerificationResult.broken(
                        "the chain has a gap: expected sequence " + expectedSequence
                                + " but found " + link.sequenceNumber(),
                        link.sequenceNumber());
            }

            // 1. The payload hash, independent of the chain.
            //
            // The stored payload is RE-CANONICALISED before it is hashed, because Postgres
            // does not store the bytes it was given: `jsonb` re-serialises the value on
            // the way out, with a different key order and different whitespace. Hashing
            // the raw stored text would make every chain fail to verify — including the
            // untampered ones — and it would make the hash depend on Postgres's JSON
            // formatting, which is an implementation detail of one database version.
            // See AuditHashChain.canonicaliseStoredPayload.
            String canonicalStoredPayload = hashChain.canonicaliseStoredPayload(link.payloadJson());

            String expectedPayloadHash = hashChain.payloadHash(canonicalStoredPayload);
            if (!expectedPayloadHash.equals(link.payloadHash())) {
                return VerificationResult.broken(
                        "the payload hash does not match the payload: the payload of event at "
                                + "sequence " + link.sequenceNumber() + " was altered",
                        link.sequenceNumber());
            }

            // 2. The row's own hash, recomputed from its own columns.
            //
            // The timestamp is normalised to the column's precision before it is hashed,
            // so the verifier's input is the stored precision even if the JDBC driver
            // hands back a finer one. The writer hashed the stored precision — see
            // AuditHashChain.storedPrecision — and the two sides must agree exactly.
            String expectedEventHash = hashChain.eventHash(
                    link.previousHash() == null ? AuditHashChain.GENESIS_HASH : link.previousHash(),
                    link.clientId(),
                    link.sequenceNumber(),
                    link.eventType(),
                    link.actorType(),
                    link.actorId(),
                    canonicalStoredPayload,
                    link.occurredAt() == null
                            ? ""
                            : hashChain.storedPrecision(link.occurredAt()).toString());
            if (!expectedEventHash.equals(link.eventHash())) {
                return VerificationResult.broken(
                        "the event hash does not match the event's contents: the event at "
                                + "sequence " + link.sequenceNumber() + " was altered",
                        link.sequenceNumber());
            }

            // 3. The link to the previous event.
            if (!expectedPreviousHash.equals(
                    link.previousHash() == null ? AuditHashChain.GENESIS_HASH : link.previousHash())) {
                return VerificationResult.broken(
                        "the chain is broken: the event at sequence " + link.sequenceNumber()
                                + " does not link to the event before it. A row was removed, "
                                + "reordered, or replaced",
                        link.sequenceNumber());
            }

            expectedPreviousHash = link.eventHash();
            expectedSequence++;
        }

        return VerificationResult.valid(links.size());
    }

    /**
     * Takes the tenant's chain lock, for the duration of the current transaction.
     *
     * @param clientId the tenant whose chain is being written
     */
    private void lockChain(UUID clientId) {
        jdbc.queryForObject(LOCK_SQL, String.class, LOCK_NAMESPACE, clientId.toString());
    }

    /**
     * Reads the chain's tail — the highest sequence number and its hash.
     *
     * @param clientId the tenant
     * @return the tail, or {@code null} if the tenant has no events yet
     */
    private ChainTail readTail(UUID clientId) {
        List<ChainTail> tails = jdbc.query(
                TAIL_SQL,
                (rs, rowNum) -> new ChainTail(
                        rs.getLong("sequence_number"),
                        rs.getString("event_hash")),
                clientId);
        return tails.isEmpty() ? null : tails.get(0);
    }

    /**
     * Reads one link of the chain.
     *
     * @param clientId  the tenant
     * @param sequence  the sequence number
     * @return the link, or {@code null} if there is no such event
     */
    private ChainLink readLink(UUID clientId, long sequence) {
        List<ChainLink> links = jdbc.query(
                CHAIN_SQL,
                (rs, rowNum) -> new ChainLink(
                        rs.getLong("sequence_number"),
                        rs.getObject("client_id", UUID.class),
                        rs.getString("event_type"),
                        rs.getString("actor_type"),
                        rs.getString("actor_id"),
                        rs.getString("payload"),
                        rs.getTimestamp("occurred_at") == null
                                ? null
                                : rs.getTimestamp("occurred_at").toInstant(),
                        rs.getString("previous_hash"),
                        rs.getString("event_hash"),
                        rs.getString("payload_hash")),
                clientId,
                sequence,
                sequence);
        return links.isEmpty() ? null : links.get(0);
    }

    /**
     * The chain's tail: the last event's sequence number and hash.
     */
    private record ChainTail(long sequenceNumber, String eventHash) {
    }

    /**
     * One link of the chain, read back from the database.
     *
     * <p>This is the shape verification works on: the row's OWN columns, read from storage,
     * never the object that was written. That is the difference between verifying a chain
     * and comparing a chain with itself.
     */
    private record ChainLink(
            long sequenceNumber,
            UUID clientId,
            String eventType,
            String actorType,
            String actorId,
            String payloadJson,
            Instant occurredAt,
            String previousHash,
            String eventHash,
            String payloadHash) {
    }

    /**
     * The result of a verification.
     *
     * @param valid            whether the chain is intact
     * @param reason           why it is not, or {@code null} when it is valid
     * @param brokenAtSequence the sequence number of the first broken link, or {@code null}
     * @param verifiedCount    how many links were verified
     */
    public record VerificationResult(
            boolean valid,
            String reason,
            Long brokenAtSequence,
            int verifiedCount) {

        static VerificationResult valid(int verifiedCount) {
            return new VerificationResult(true, null, null, verifiedCount);
        }

        static VerificationResult broken(String reason, long sequenceNumber) {
            return new VerificationResult(false, reason, sequenceNumber, 0);
        }
    }
}
