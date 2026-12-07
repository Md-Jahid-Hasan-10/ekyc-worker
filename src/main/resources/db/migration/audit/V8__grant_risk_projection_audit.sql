-- ---------------------------------------------------------------------------
--  db/migration/audit/V8__grant_risk_projection_audit.sql
--
--  THE AUDIT-SIDE RIGHTS OF THE RISK-GRADE WRITER.
--
--  The role is `ekyc_risk_projection` — the worker connects as it to write a
--  computed risk grade onto the case. Its `risk` rights are granted by the
--  worker's `risk/V2__grant_risk_projection.sql` and its `workflow` rights
--  by the API's `workflow/V12__grant_risk_projection.sql` (because the API
--  owns `workflow.kyc_applications`). This file grants its `audit` rights,
--  because the `audit` schema is the WORKER's and this is the worker's
--  series.
--
--  ---------------------------------------------------------------------------
--  WHY IT NEEDS THE AUDIT SCHEMA AT ALL
--
--  **BECAUSE THE EVALUATION, ITS AUDIT EVENT AND THE CASE'S GRADE MUST
--  COMMIT TOGETHER.** The risk evaluation writes to `risk.risk_results`, to
--  `audit.audit_events` and to `workflow.kyc_applications`. Spring binds a
--  transaction's connection by DataSource INSTANCE, so ONE pool serves all
--  three schemas, and this role holds rights on all three.
--
--  A stored risk result with no audit event is a decision nobody can see
--  was made. And an audit event for a result that does not exist is an
--  event about nothing. The three writes are one transaction.
--
--  **THE GRANTS ARE EXACTLY `ekyc_risk_service`'s** — INSERT and SELECT,
--  and no UPDATE and no DELETE. The audit trail is append-only (decision
--  D20), and the role that writes audit rows must not be able to erase
--  them: a projection role that could DELETE an audit event could hide the
--  very evaluation it projected.
--
--  **AND THE TAMPER-EVIDENCE PROPERTY SURVIVES.** The chain's
--  `sequence_number`, `previous_hash` and `event_hash` are read back from
--  the chain's tail before a new event is appended, so the projection role
--  needs SELECT on `audit.audit_events` — and needs it for the same reason
--  `ekyc_risk_service` does. What it must NOT have is the ability to rewrite
--  or remove a row that is already in the chain.
-- ---------------------------------------------------------------------------

GRANT USAGE ON SCHEMA audit TO ekyc_risk_projection;

GRANT SELECT, INSERT ON audit.audit_events TO ekyc_risk_projection;

-- ---------------------------------------------------------------------------
--  AND THE PROPERTIES ARE ASSERTED, NOT ASSUMED.
--
--  A role that could UPDATE or DELETE an audit row could rewrite the trail
--  it is supposed to be extending. So the guard refuses if it does.
-- ---------------------------------------------------------------------------
DO $$
DECLARE
    can_update boolean;
    can_delete boolean;
BEGIN
    IF NOT has_table_privilege('ekyc_risk_projection', 'audit.audit_events', 'INSERT')
       OR NOT has_table_privilege('ekyc_risk_projection', 'audit.audit_events', 'SELECT') THEN
        RAISE EXCEPTION
            'ekyc_risk_projection must have INSERT and SELECT on audit.audit_events — the '
            'risk evaluation, its audit event and the case''s risk grade are ONE '
            'transaction, and the audit event is appended to a hash chain, so appending '
            'one requires reading the chain''s tail.';
    END IF;

    SELECT has_table_privilege('ekyc_risk_projection', 'audit.audit_events', 'UPDATE')
      INTO can_update;
    SELECT has_table_privilege('ekyc_risk_projection', 'audit.audit_events', 'DELETE')
      INTO can_delete;

    IF can_update OR can_delete THEN
        RAISE EXCEPTION
            'ekyc_risk_projection must NOT hold UPDATE or DELETE on audit.audit_events — '
            'the audit trail is append-only (decision D20), and a role that writes audit '
            'rows must not be able to erase them. A projection role that could delete an '
            'audit event could hide the very evaluation it projected.';
    END IF;
END $$;
