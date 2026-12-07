-- ---------------------------------------------------------------------------
-- V6 — the SCREENING SERVICE's privilege to write an audit event (task 9.5).
--
-- WHY THIS IS IN THE AUDIT SCHEMA'S MIGRATIONS AND NOT THE SCREENING SCHEMA'S
--
-- For the same reason V5 is: a GRANT ON A TABLE THAT DOES NOT EXIST YET FAILS,
-- and the worker's Flyway instances run in the order of
-- SchemaDataSourceProperties.WORKER_SCHEMAS:
--
--   document, ocr, face, screening, risk, notification, webhook, audit, ...
--
-- "screening" comes BEFORE "audit". So a migration in the screening schema that
-- granted on audit.audit_events would fail on every fresh deployment with
-- "relation audit.audit_events does not exist".
--
-- The rule: a grant on a table lives in the migration of the schema that OWNS the
-- table.
--
-- WHY THE SCREENING SERVICE NEEDS IT AT ALL
--
-- Two writes have to commit TOGETHER:
--
--   1. the screening request row (screening.screening_requests), and
--   2. the audit event saying the customer was screened — or, just as importantly,
--      that the screening was SKIPPED and the customer's name was never sent.
--
-- If the request committed and the audit write then failed, the platform would hold
-- a screening record with no record of how it came about. For a SKIPPED screening
-- that is the sharper edge: the one fact the bank most needs to be able to prove
-- is "this customer was not screened", and an un-audited skip is a skip nobody can
-- demonstrate happened.
--
-- Two DataSources would mean two connections and two commits, because Spring binds
-- a transaction's connection by DataSource INSTANCE. So the screening path uses ONE
-- pool whose role holds rights on BOTH schemas — the same shape as the risk path
-- (audit/V5) and the OCR correction path (audit/V4).
--
-- WHY SELECT IS NEEDED, AND WHY IT IS NOT A LEAK
--
-- An audit event is appended to a HASH CHAIN. Each event's hash covers the
-- PREVIOUS event's hash, so appending one requires reading the chain's tail — the
-- highest sequence number and its event hash for this tenant. Without that read
-- there is no chain, only a pile of rows. The same reasoning, and the same grant
-- shape, as V4 and V5.
--
-- The SELECT is not a cross-tenant leak: audit.audit_events has Row Level
-- Security ENABLED and FORCED, so the role can only read the audit rows of the
-- tenant whose context the transaction has established.
--
-- WHY THIS IS AS NARROW AS THE OTHERS
--
--   ekyc_screening_service   screening + audit   SELECT, INSERT (screening.screening_*)
--                                                    SELECT, INSERT (audit.audit_events)
--
--   * no UPDATE on audit.audit_events — a row that can be rewritten after the
--     fact defeats the hash chain.
--   * no DELETE on audit.audit_events — the audit trail is append-only.
--
-- The same shape as the consumer's, the OCR service's and the risk service's, so
-- there is one thing to understand: a role that appends to the audit chain gets
-- SELECT and INSERT, and never UPDATE and never DELETE.
-- ---------------------------------------------------------------------------

-- The table-level privilege. SELECT and INSERT — the two halves of appending to
-- a hash chain.
GRANT SELECT, INSERT ON audit.audit_events TO ekyc_screening_service;

-- ---------------------------------------------------------------------------
-- Verify. Do not report success without re-reading the database.
--
-- The checks that matter most are the NEGATIVE ones: the screening service must not
-- be able to erase or rewrite the audit trail. A screening service that could DELETE
-- an audit event could hide the very screening it ran — and the very skip.
-- ---------------------------------------------------------------------------
DO $$
DECLARE
  service_has_insert boolean;
  service_has_delete boolean;
  service_has_update boolean;
  service_has_select boolean;
BEGIN
  SELECT has_table_privilege('ekyc_screening_service', 'audit.audit_events', 'INSERT')
    INTO service_has_insert;

  IF NOT service_has_insert THEN
    RAISE EXCEPTION
      'ekyc_screening_service must have INSERT on audit.audit_events — the screening '
      'request and its audit event commit in ONE transaction, and without this grant the '
      'request would commit while the audit write failed, leaving a screening record with '
      'no record of how it came about';
  END IF;

  SELECT has_table_privilege('ekyc_screening_service', 'audit.audit_events', 'SELECT')
    INTO service_has_select;

  IF NOT service_has_select THEN
    RAISE EXCEPTION
      'ekyc_screening_service must have SELECT on audit.audit_events — an audit event is '
      'appended to a HASH CHAIN, so appending one requires reading the chain''s tail '
      '(the highest sequence number and its hash for this tenant). Without this grant the '
      'screening service''s audit write fails with "permission denied for table '
      'audit_events" and every screening goes unaudited';
  END IF;

  SELECT has_table_privilege('ekyc_screening_service', 'audit.audit_events', 'DELETE')
    INTO service_has_delete;

  IF service_has_delete THEN
    RAISE EXCEPTION
      'ekyc_screening_service must NOT have DELETE on audit.audit_events — the audit trail '
      'is append-only (decision D20), and the role that writes audit rows must not be '
      'able to erase them. A screening service that could delete an audit event could hide '
      'the very screening it made, or the very skip it recorded';
  END IF;

  SELECT has_table_privilege('ekyc_screening_service', 'audit.audit_events', 'UPDATE')
    INTO service_has_update;

  IF service_has_update THEN
    RAISE EXCEPTION
      'ekyc_screening_service must NOT have UPDATE on audit.audit_events — a row that can '
      'be rewritten after the fact defeats the hash chain, and a screening service that '
      'could rewrite an audit row could hide its own screening';
  END IF;
END $$;
