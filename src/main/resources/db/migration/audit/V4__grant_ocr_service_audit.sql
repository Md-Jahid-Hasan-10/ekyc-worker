-- ---------------------------------------------------------------------------
-- V4 — the OCR correction service's privilege to write an audit event (task 8.12).
--
-- WHY THIS IS IN THE AUDIT SCHEMA'S MIGRATIONS AND NOT THE OCR SCHEMA'S
--
-- Because of a GRANT ON A TABLE THAT DOES NOT EXIST YET FAILS, and the
-- worker's Flyway instances run in the order of
-- SchemaDataSourceProperties.WORKER_SCHEMAS:
--
--   document, ocr, face, screening, risk, notification, webhook, audit, ...
--
-- "ocr" comes BEFORE "audit". So a migration in the ocr schema that granted on
-- audit.audit_events would fail on every fresh deployment with "relation
-- audit.audit_events does not exist" — because at the moment the ocr
-- migration runs, the audit schema's own migration has not run yet.
--
-- The rule this follows is the one the platform already applies: a grant on a
-- table lives in the migration of the schema that OWNS the table. See V3 in
-- this same directory, which grants on `workflow.audit_projection` — a table
-- in a schema the worker does not even own — for exactly the same reason.
--
-- WHY THE OCR SERVICE NEEDS IT AT ALL
--
-- MASTER.md's task 8.12: "every correction is AUDITED — who corrected, when,
-- from what, to what".
--
-- And the correction and its audit event must commit TOGETHER. If the
-- correction committed and the audit write then failed, the platform would
-- hold a critical identity field that was changed, with no record of who
-- changed it or what they changed it to — which is the exact state the
-- requirement forbids.
--
-- Two DataSources would mean two connections and two commits, because Spring
-- binds a transaction's connection by DataSource INSTANCE. So the correction
-- path uses ONE pool whose role holds rights on BOTH schemas — exactly as the
-- audit consumer already does for audit + shared. See AuditConsumerConfig and
-- SchemaDataSourceConfig for that wiring, and the class javadoc of
-- OcrCorrectionService for why the three writes (the correction, the risk
-- flag and this audit event) are one transaction.
--
-- WHY THIS IS AS NARROW AS THE CONSUMER'S
--
--   ekyc_ocr_service   ocr + audit     SELECT, INSERT (ocr.ocr_results)
--                                          SELECT, INSERT (ocr.ocr_risk_flags)
--                                          SELECT, INSERT (audit.audit_events)
--
--   * no UPDATE on audit.audit_events — the hash chain's whole value is that
--     a row cannot be rewritten after the fact (decision D20). A correction
--     service that could rewrite an audit row could hide its own correction.
--   * no DELETE on audit.audit_events — the audit trail is append-only, and
--     the role that writes audit rows must not be able to erase them.
--
-- WHY SELECT IS NEEDED, AND WHY IT IS NOT A LEAK
--
-- An audit event is appended to a HASH CHAIN. Each event's hash covers the
-- PREVIOUS event's hash, so appending one requires reading the chain's tail —
-- the highest sequence number and its event hash for this tenant. That read is
-- AuditService.readTail, and it is not optional: without it there is no chain,
-- only a pile of rows.
--
-- So the correction service needs SELECT, exactly as ekyc_audit_consumer has.
-- An earlier draft of this file granted INSERT only, on the reasoning that "the
-- correction path only WRITES an audit event; it never reads the trail back".
-- That reasoning was wrong — the read is not of the trail for its own sake, it
-- is of the chain's tail, and it is what makes the write a chain append rather
-- than a disconnected row. With INSERT only, the correction service's audit
-- write fails outright with "permission denied for table audit_events".
--
-- Why the SELECT is not a cross-tenant leak: audit.audit_events has Row Level
-- Security ENABLED and FORCED, with the canonical policy
--
--   USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid)
--
-- So the role can only read the audit rows of the tenant whose context the
-- transaction has established — the same tenant whose correction it is
-- recording. It cannot read another tenant's trail, and it cannot read the
-- trail at all without a tenant context, because an unset setting denies.
--
-- The grant is also the same as the consumer's, so there is one shape to
-- understand: a role that appends to the audit chain gets SELECT and INSERT,
-- and never UPDATE and never DELETE.
-- ---------------------------------------------------------------------------

-- The table-level privilege. SELECT and INSERT — the two halves of appending
-- to a hash chain.
GRANT SELECT, INSERT ON audit.audit_events TO ekyc_ocr_service;

-- ---------------------------------------------------------------------------
-- Verify. Do not report success without re-reading the database.
--
-- The check that matters most is the NEGATIVE one: the correction service
-- must NOT be able to erase or rewrite the audit trail. A correction service
-- that could DELETE an audit event could hide the very correction it made.
-- ---------------------------------------------------------------------------
DO $$
DECLARE
  service_has_insert boolean;
  service_has_delete boolean;
  service_has_update boolean;
  service_has_select boolean;
BEGIN
  SELECT has_table_privilege('ekyc_ocr_service', 'audit.audit_events', 'INSERT')
    INTO service_has_insert;

  IF NOT service_has_insert THEN
    RAISE EXCEPTION
      'ekyc_ocr_service must have INSERT on audit.audit_events — the correction and '
      'its audit event commit in ONE transaction, and without this grant the '
      'correction would commit while the audit write failed, leaving a changed '
      'critical field with no record of who changed it';
  END IF;

  SELECT has_table_privilege('ekyc_ocr_service', 'audit.audit_events', 'SELECT')
    INTO service_has_select;

  IF NOT service_has_select THEN
    RAISE EXCEPTION
      'ekyc_ocr_service must have SELECT on audit.audit_events — an audit event is '
      'appended to a HASH CHAIN, so appending one requires reading the chain''s tail '
      '(the highest sequence number and its hash for this tenant). Without this '
      'grant the correction service''s audit write fails with "permission denied for '
      'table audit_events" and every correction goes unaudited';
  END IF;

  SELECT has_table_privilege('ekyc_ocr_service', 'audit.audit_events', 'DELETE')
    INTO service_has_delete;

  IF service_has_delete THEN
    RAISE EXCEPTION
      'ekyc_ocr_service must NOT have DELETE on audit.audit_events — the audit trail '
      'is append-only (decision D20), and the role that writes audit rows must not be '
      'able to erase them. A correction service that could delete an audit event '
      'could hide its own correction';
  END IF;

  SELECT has_table_privilege('ekyc_ocr_service', 'audit.audit_events', 'UPDATE')
    INTO service_has_update;

  IF service_has_update THEN
    RAISE EXCEPTION
      'ekyc_ocr_service must NOT have UPDATE on audit.audit_events — a row that can '
      'be rewritten after the fact defeats the hash chain, and a correction service '
      'that could rewrite an audit row could hide its own correction';
  END IF;
END $$;
