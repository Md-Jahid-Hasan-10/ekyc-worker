package com.ekyc.worker.audit;

import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Writes the audit read projection — task 5.13's writer half.
 *
 * <p><strong>WHAT THIS IS FOR.</strong> The API must serve a case's decision trail
 * synchronously on {@code GET /api/v1/kyc-records/{id}}. The audit trail itself lives in
 * the {@code audit} schema, which {@code ekyc-api} may not read, and cross-schema queries
 * are forbidden. So the worker writes a second row — a PROJECTION — into the
 * {@code workflow} schema, and the API reads it through {@code workflow.case_audit_view}.
 *
 * <p><strong>WHY THE PROJECTION IS A COPY AND NOT A VIEW.</strong> The requirement is that
 * the projection commits in the SAME TRANSACTION as the audit insert, so the two can never
 * diverge. A live view over {@code audit.audit_events} would have no second row to write,
 * and "the projection commits with the audit insert" would be vacuous. A copy is a row, and
 * a row can be committed atomically with the one it copies.
 *
 * <p><strong>WHY THE COPY IS MADE BY THE DATABASE AND NOT BY JAVA.</strong> The insert is
 * a single {@code INSERT ... SELECT} from {@code audit.audit_events}, so the projection row
 * is a faithful copy of the audit row BY CONSTRUCTION. There is no second statement, no
 * field-by-field copy, and therefore no field that could be forgotten, transposed, or
 * computed differently in two places. If a column is added to the audit table, the
 * projection either carries it or the migration says so explicitly — it cannot silently
 * drift, because there is no Java code doing the copying.
 *
 * <p><strong>WHY IT READS THE AUDIT ROW BACK RATHER THAN BEING TOLD ITS VALUES.</strong>
 * {@link AuditService#append(AuditEvent)} computes the chain's {@code sequence_number},
 * {@code previous_hash} and {@code event_hash} as local variables and returns {@code void}.
 * Changing that port to return them would touch the writer's interface, its
 * implementation, the listener and every test that implements the port — and the chain's
 * values are the ONE thing that must not be computed twice, because a projection whose
 * hash differed from the audit row's would be a divergence in the one field the whole
 * tamper-evidence design exists to protect.
 *
 * <p>So the projection reads the row the audit writer just wrote, on the SAME connection,
 * INSIDE the SAME TRANSACTION, with the advisory lock still held. There is exactly one
 * copy of the truth, and it is the database's.
 *
 * <p><strong>WHY THIS OPENS NO TRANSACTION.</strong> It joins the caller's. See
 * {@link AuditEventListener} for the full reasoning: the dedup insert, the audit insert and
 * this insert must all commit together, and a failure in any of them must roll back the
 * other two.
 *
 * <p><strong>WHY THIS IS THE WORKER'S ONLY WRITE OUTSIDE ITS OWN SCHEMA.</strong> The
 * worker writes to {@code audit} and {@code shared} — both of which it owns — and now to
 * exactly one table it does NOT own: {@code workflow.audit_projection}. The role holds
 * {@code INSERT} and nothing else: no {@code SELECT}, no {@code UPDATE}, no
 * {@code DELETE}, no DDL. The worker can append to the projection and can do nothing else
 * to it. That is a deliberate, documented exception to the "one schema, one role"
 * invariant, and it is the narrowest one the platform has.
 */
public class AuditProjectionWriter {

    /**
     * The projection insert.
     *
     * <p><strong>Schema-qualified on BOTH sides, deliberately.</strong> The search path is a
     * convenience, not a boundary — the role's grants are the boundary — and this statement
     * crosses two schemas, so the qualification is not optional. A statement that relied on
     * the search path would read from whatever {@code audit_projection} happened to resolve
     * to, and a schema that existed with the same name in the search path would be written
     * to instead.
     *
     * <p><strong>Why {@code INSERT ... SELECT} and not a computed INSERT.</strong> The
     * column list is written out so that a column added to the audit table later cannot
     * silently change the projection's shape, and so the correspondence between the two
     * tables is visible in one place.
     *
     * <p><strong>Why {@code recorded_at} is copied rather than defaulted.</strong> It is
     * the moment the event was written to the audit trail, and the projection's job is to
     * be a faithful copy. A projection row stamped with the moment the PROJECTION was
     * written would differ from the audit row by the length of one transaction, and the
     * two rows would no longer be the same fact.
     */
    private static final String INSERT_SQL = """
            INSERT INTO workflow.audit_projection (
                event_id, client_id, session_id, application_id,
                sequence_number, event_type, action,
                resource_type, resource_id,
                actor_type, actor_id,
                payload, payload_hash,
                occurred_at, recorded_at, correlation_id,
                event_hash, previous_hash
            )
            SELECT
                event_id, client_id, session_id, application_id,
                sequence_number, event_type, action,
                resource_type, resource_id,
                actor_type, actor_id,
                payload, payload_hash,
                occurred_at, recorded_at, correlation_id,
                event_hash, previous_hash
            FROM audit.audit_events
            WHERE event_id = ?
            """;

    private final JdbcTemplate jdbc;

    /**
     * Creates a projection writer.
     *
     * @param jdbc the audit consumer's {@link JdbcTemplate}. It MUST be built over the
     *             SAME DataSource instance the audit write uses — Spring binds a
     *             transaction's connection by DataSource instance, so a template over a
     *             different instance would put this insert on a different connection, and
     *             the two writes would commit separately. That is the exact failure this
     *             class exists to prevent.
     */
    public AuditProjectionWriter(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Writes the projection row for one audit event.
     *
     * <p><strong>MUST run inside the caller's transaction, after the audit insert.</strong>
     * The audit row must already exist — this statement reads it back — and both writes
     * must commit together.
     *
     * <p><strong>Why a missing audit row is an error and not a no-op.</strong> If the
     * {@code SELECT} matched nothing, the projection would be silently absent while the
     * audit row existed — which is exactly the divergence this task exists to prevent, and
     * it would be invisible to everything except a caller who happened to look. So the
     * count is checked, and a zero is a failure that rolls the whole transaction back.
     *
     * @param eventId the event whose audit row was just written
     */
    public void append(UUID eventId) {
        if (eventId == null) {
            throw new IllegalArgumentException("the event id must not be null");
        }

        int inserted = jdbc.update(INSERT_SQL, eventId);

        if (inserted != 1) {
            throw new IllegalStateException(
                    "the audit projection could not be written for event " + eventId
                            + ": the audit row was not found in the same transaction, so the "
                            + "projection and the audit trail would have diverged. The whole "
                            + "transaction is rolled back.");
        }
    }
}
