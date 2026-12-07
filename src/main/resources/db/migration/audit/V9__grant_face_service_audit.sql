-- ---------------------------------------------------------------------------
-- V8 — the FACE SERVICE's privilege to write an audit event (task 10.3).
--
-- WHY THIS IS IN THE AUDIT SCHEMA'S MIGRATIONS AND NOT THE FACE SCHEMA'S
--
-- For the same reason V4, V5 and V6 are: a GRANT ON A TABLE THAT DOES NOT EXIST YET
-- FAILS, and the worker's Flyway instances run in the order of
-- SchemaDataSourceProperties.WORKER_SCHEMAS:
--
--   document, ocr, face, screening, risk, notification, webhook, audit, ...
--
-- "face" comes BEFORE "audit". So a migration in the face schema that granted on
-- audit.audit_events would fail on every fresh deployment with "relation
-- audit.audit_events does not exist".
--
-- The rule: a grant on a table lives in the migration of the schema that OWNS the
-- table.
--
-- WHY THE FACE SERVICE NEEDS IT AT ALL
--
-- Two writes have to commit TOGETHER:
--
--   1. the liveness or face-match result row (face.liveness_results /
--      face.face_match_results), and
--   2. the audit event saying the check was performed and what it concluded.
--
-- If the result committed and the audit write then failed, the platform would hold a
-- biometric result with no record of how it came about. For a liveness check that is
-- the sharper edge: the bank needs to be able to show that a customer's presence was
-- verified, by which provider, on which model, and when — and an un-audited verdict is
-- a verdict nobody can demonstrate happened.
--
-- Two DataSources would mean two connections and two commits, because Spring binds
-- a transaction's connection by DataSource INSTANCE. So the face path uses ONE pool
-- whose role holds rights on BOTH schemas — the same shape as the risk path
-- (audit/V5), the OCR correction path (audit/V4) and the screening path (audit/V6).
--
-- WHY SELECT IS NEEDED, AND WHY IT IS NOT A LEAK
--
-- An audit event is appended to a HASH CHAIN. Each event's hash covers the PREVIOUS
-- event's hash, so appending one requires reading the chain's tail — the highest
-- sequence number and its event hash for this tenant. Without that read there is no
-- chain, only a pile of rows. The same reasoning, and the same grant shape, as V4, V5
-- and V6.
--
-- The SELECT is not a cross-tenant leak: audit.audit_events has Row Level Security
-- ENABLED and FORCED, so the role can only read the audit rows of the tenant whose
-- context the transaction has established.
--
-- WHY THIS IS AS NARROW AS THE OTHERS
--
--   ekyc_face_service   face + audit   SELECT, INSERT (face.liveness_results,
--                                               face.face_match_results)
--                                       SELECT, INSERT (audit.audit_events)
--
--   * no UPDATE on audit.audit_events — a row that can be rewritten after the fact
--     defeats the hash chain.
--   * no DELETE on audit.audit_events — the audit trail is append-only.
--
-- The same shape as the consumer's, the OCR service's, the risk service's and the
-- screening service's, so there is one thing to understand: a role that appends to
-- the audit chain gets SELECT and INSERT, and never UPDATE and never DELETE.
-- ---------------------------------------------------------------------------

-- The table-level privilege. SELECT and INSERT — the two halves of appending to
-- a hash chain.
GRANT SELECT, INSERT ON audit.audit_events TO ekyc_face_service;

-- ---------------------------------------------------------------------------
-- Verify. Do not report success without re-reading the database.
--
-- The checks that matter most are the NEGATIVE ones: the face service must not be able
-- to erase or rewrite the audit trail. A face service that could DELETE an audit
-- event could hide the very liveness verdict it made — and a verdict the bank has
-- reported to its regulator is not something the platform may quietly remove.
-- ---------------------------------------------------------------------------
DO $$
DECLARE
  service_has_insert boolean;
  service_has_delete boolean;
  service_has_update boolean;
  service_has_select boolean;
BEGIN
  SELECT has_table_privilege('ekyc_face_service', 'audit.audit_events', 'INSERT')
    INTO service_has_insert;

  IF NOT service_has_insert THEN
    RAISE EXCEPTION
      'ekyc_face_service must have INSERT on audit.audit_events — the face result and its '
      'audit event commit in ONE transaction, and without this grant the result would '
      'commit while the audit write failed, leaving a liveness verdict with no record of '
      'how it came about';
  END IF;

  SELECT has_table_privilege('ekyc_face_service', 'audit.audit_events', 'SELECT')
    INTO service_has_select;

  IF NOT service_has_select THEN
    RAISE EXCEPTION
      'ekyc_face_service must have SELECT on audit.audit_events — an audit event is '
      'appended to a HASH CHAIN, so appending one requires reading the chain''s tail '
      '(the highest sequence number and its hash for this tenant). Without this grant the '
      'face service''s audit write fails with "permission denied for table audit_events" '
      'and every liveness check goes unaudited';
  END IF;

  SELECT has_table_privilege('ekyc_face_service', 'audit.audit_events', 'DELETE')
    INTO service_has_delete;

  IF service_has_delete THEN
    RAISE EXCEPTION
      'ekyc_face_service must NOT have DELETE on audit.audit_events — the audit trail is '
      'append-only (decision D20), and the role that writes audit rows must not be able '
      'to erase them. A face service that could delete an audit event could hide the very '
      'liveness verdict it made';
  END IF;

  SELECT has_table_privilege('ekyc_face_service', 'audit.audit_events', 'UPDATE')
    INTO service_has_update;

  IF service_has_update THEN
    RAISE EXCEPTION
      'ekyc_face_service must NOT have UPDATE on audit.audit_events — a row that can be '
      'rewritten after the fact defeats the hash chain, and a face service that could '
      'rewrite an audit row could hide its own liveness verdict';
  END IF;
END $$;
