-- ---------------------------------------------------------------------------
-- ocr.ocr_risk_flags — the HIGH RISK flag raised by a correction to a CRITICAL field.
--
-- The ocr schema belongs to the WORKER. The OCR module (task 8.12) lives
-- entirely in ekyc-worker: the schema, its migrations, the engine and the
-- correction service.
--
-- WHAT THIS TABLE IS
--
-- One row per correction to a CRITICAL field. MASTER.md's task 8.12:
--
--   "a correction to a CRITICAL field (name, date of birth, document number,
--    nationality) flags the case as HIGH RISK automatically (scenario #15)"
--
-- So this table records that a case was flagged, WHY it was flagged, WHICH
-- field caused it, and WHAT the customer claimed the document said instead.
--
-- WHY THE FLAG IS A TABLE AND NOT A COLUMN ON ocr_results
--
-- Because the flag is a property of the CASE, and a case has many fields.
-- A column on ocr_results would say "this field is critical", which
-- ocr_results already says in its criticality column. The flag is the
-- CASE-level consequence: "somewhere in this session, somebody changed what a
-- critical identity field says". That is one fact about a session, not one
-- fact about a row.
--
-- It could be derived — "SELECT 1 FROM ocr_results WHERE corrected_value IS
-- NOT NULL AND criticality = 'CRITICAL'" — and the derivation is not
-- WRONG. But it is a derivation that has to be repeated, correctly, by every
-- consumer: the reviewer queue, the decision engine, the notification
-- service. A consumer that forgets the criticality clause shows a customer who
-- corrected their ADDRESS as HIGH RISK, and a consumer that forgets the
-- corrected_value clause flags every session the moment the OCR reads a
-- critical field at all.
--
-- So the flag is written ONCE, at the moment the correction happens, by the
-- code that already knows the criticality, and the consumers read a row.
--
-- WHY IT IS APPEND-ONLY
--
-- The evidence a bank needs is "this critical field was changed". A flag that
-- could be updated or deleted is a flag that can be removed, and a case that
-- was flagged HIGH RISK and is no longer flagged is a case that was waved
-- through. The correction itself cannot be undone either — the trigger in
-- ocr/V1 refuses to clear corrected_value — and a flag that could be undone
-- while the correction it describes cannot would be a hole in the middle of
-- the very guarantee the dual field exists to provide.
--
-- So there is no UPDATE and no DELETE for any role, and the correction
-- service's own role holds INSERT only.
--
-- WHY THE FROM_VALUE AND TO_VALUE ARE BOTH HERE
--
-- "every correction is AUDITED — who corrected, when, from what, to what"
-- (task 8.12). The "from what" and "to what" are also in the audit event,
-- but the audit event is in the audit schema and this table is in the ocr
-- schema, and the risk scorer reads the ocr schema. A risk-scoring query that
-- has to reach into the audit schema for the before-and-after values is a
-- cross-schema query, which the platform forbids.
--
-- So the values are here as well. They are duplicated deliberately: the audit
-- event is the tamper-evident record, and this row is the operational one.
-- If they ever disagree, the audit event is right — and a test asserts that
-- they agree.
--
-- WHY corrected_by IS NOT NULL
--
-- An uncorrected flag is not a flag. Every row in this table was created by
-- somebody correcting a critical field, and "somebody" has to be a nameable
-- person or service. A row with a null actor says "this was flagged at some
-- point", which is not evidence of anything.
--
-- WHY session_id IS NULLABLE
--
-- A correction to a document that is not part of a session — a document
-- uploaded and reviewed out of band — still produces a flag. The flag is
-- about the field, not about a session. It is null when there is no session.
-- ---------------------------------------------------------------------------

CREATE TABLE ocr.ocr_risk_flags (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),

    -- The tenant. NOT NULL, and the column the RLS policy reads.
    client_id uuid NOT NULL,

    -- The KYC session, when the corrected document belongs to one.
    session_id uuid,

    -- The reading that was corrected. NOT NULL — a flag without the reading it
    -- describes cannot be acted on.
    ocr_result_id uuid NOT NULL,

    -- The document the reading came from.
    document_id uuid,

    -- WHICH FIELD. The engine's field name.
    field_name text NOT NULL CHECK (length(trim(field_name)) > 0),

    -- WHAT THE ENGINE READ, and WHAT THE CUSTOMER SAID INSTEAD. Both are
    -- nullable, because the engine may have read nothing (the field's
    -- position was found but the text was not) and a customer may have
    -- corrected it to the empty string.
    --
    -- The empty string and the null are different: null is "the engine read
    -- nothing", the empty string is "the customer says the field says
    -- nothing". Both are recorded as they are, because the difference is the
    -- evidence.
    from_value text,
    to_value text,

    -- WHO CORRECTED IT. NOT NULL — see the header.
    corrected_by uuid NOT NULL,

    -- WHEN.
    corrected_at timestamptz NOT NULL DEFAULT now(),

    created_at timestamptz NOT NULL DEFAULT now()
);

-- ---------------------------------------------------------------------------
-- Indexes.
--
-- The review queue's query is "this tenant's flagged sessions, newest first" —
-- that is the queue a human works through, so it leads with the tenant and
-- then the time.
--
-- The "is this session flagged?" query is the one every downstream consumer
-- makes, and it is the hottest: the decision engine asks it for every case.
-- A partial index on the session is small — only the flagged sessions are in
-- it — and it is the one that matters.
-- ---------------------------------------------------------------------------
CREATE INDEX idx_ocr_risk_flags_client_session
    ON ocr.ocr_risk_flags (client_id, session_id);

CREATE INDEX idx_ocr_risk_flags_session
    ON ocr.ocr_risk_flags (session_id)
    WHERE session_id IS NOT NULL;

CREATE INDEX idx_ocr_risk_flags_corrected_at
    ON ocr.ocr_risk_flags (client_id, corrected_at DESC);

-- ---------------------------------------------------------------------------
-- Grants.
--
-- The OCR SERVICE role — the one that records corrections — may INSERT the
-- flag. It may not UPDATE it and it may not DELETE it: the flag is
-- append-only, for the reason in the header.
--
-- The OCR APP role — the one that records readings — has NO rights here at
-- all. Recording a reading is not flagging a case, and a role that could do
-- both could flag a case on its own initiative.
--
-- And neither role may UPDATE or DELETE ocr_results' rows in a way that
-- undoes the correction: the trigger in ocr/V1 already refuses to clear
-- corrected_value, and it refuses to change ocr_value. So the correction
-- cannot be undone and the flag cannot be removed.
-- ---------------------------------------------------------------------------
GRANT USAGE ON SCHEMA ocr TO ekyc_ocr_service;
GRANT SELECT, INSERT ON ocr.ocr_risk_flags TO ekyc_ocr_service;

-- ---------------------------------------------------------------------------
-- Row Level Security.
--
-- In this same file, so the table and its policy cannot drift apart
-- (decision D43). The canonical policy, verbatim from MASTER.md §5 Rule 4.
--
-- The FORCE matters: without it the table OWNER bypasses the policy, and the
-- owner is the role the migrations run as — so the escape hatch would be
-- open to the very code that administers the table.
-- ---------------------------------------------------------------------------
ALTER TABLE ocr.ocr_risk_flags ENABLE ROW LEVEL SECURITY;
ALTER TABLE ocr.ocr_risk_flags FORCE ROW LEVEL SECURITY;

CREATE POLICY tenant_isolation ON ocr.ocr_risk_flags
    USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid);

-- ---------------------------------------------------------------------------
-- THE AUDIT SCHEMA GRANT IS NOT HERE.
--
-- The correction service needs INSERT on audit.audit_events, so that the
-- correction and its audit event commit together. That grant lives in the
-- AUDIT schema's own migration — audit/V4__grant_ocr_service_audit.sql —
-- and NOT here, for a reason that is not tidiness:
--
--   A GRANT on a table that does not exist yet FAILS. The worker's Flyway
--   instances run in the order of SchemaDataSourceProperties.WORKER_SCHEMAS,
--   and "ocr" comes BEFORE "audit". So a migration in the ocr schema that
--   granted on audit.audit_events would fail on every fresh deployment, with
--   "relation audit.audit_events does not exist" — because at that moment the
--   audit schema's own migration has not run yet.
--
-- The rule this follows is the one the platform already applies: a grant on a
-- table lives in the migration of the schema that OWNS the table. See
-- audit/V3__grant_audit_projection.sql, which grants on workflow's table from
-- the audit schema for the same reason.
--
-- The SCHEMA-level USAGE grant (USAGE ON SCHEMA audit) is in the platform's
-- init/02-worker-roles.sql and in the test fixture, because a schema's USAGE
-- grant has to be in place before any table in it can be granted.
-- ---------------------------------------------------------------------------

-- ---------------------------------------------------------------------------
-- Verify. Do not report success without re-reading the database.
--
-- The check that matters most is that the RLS policy is actually IN FORCE. A
-- table with the policy created but the FORCE missing lets the table OWNER
-- read every tenant's flags, and the owner is the role the migrations run
-- as — so the escape hatch would be open to the very code that administers
-- the table.
-- ---------------------------------------------------------------------------
DO $$
DECLARE
  rls_enabled boolean;
  rls_forced boolean;
  policy_exists boolean;
  service_has_delete boolean;
  service_has_update boolean;
  app_has_any boolean;
BEGIN
  SELECT c.relrowsecurity INTO rls_enabled
    FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
    WHERE c.relname = 'ocr_risk_flags' AND n.nspname = 'ocr';

  SELECT c.relforcerowsecurity INTO rls_forced
    FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
    WHERE c.relname = 'ocr_risk_flags' AND n.nspname = 'ocr';

  IF NOT rls_enabled THEN
    RAISE EXCEPTION
      'ocr.ocr_risk_flags must have Row Level Security ENABLED — without it every '
      'tenant reads every other tenant''s risk flags';
  END IF;

  IF NOT rls_forced THEN
    RAISE EXCEPTION
      'ocr.ocr_risk_flags must have Row Level Security FORCED — without FORCE the '
      'table owner bypasses the policy, and the owner is the role the migrations run as';
  END IF;

  SELECT count(*) > 0 INTO policy_exists
    FROM pg_policies
    WHERE schemaname = 'ocr' AND tablename = 'ocr_risk_flags' AND policyname = 'tenant_isolation';

  IF NOT policy_exists THEN
    RAISE EXCEPTION
      'ocr.ocr_risk_flags must have the tenant_isolation policy — a table with RLS '
      'enabled but no policy denies EVERY row, which looks like a working default-deny '
      'but reads as "the risk flags have gone missing"';
  END IF;

  -- The flag must be append-only. A flag that can be removed is a case that
  -- was waved through.
  SELECT has_table_privilege('ekyc_ocr_service', 'ocr.ocr_risk_flags', 'DELETE')
    INTO service_has_delete;

  IF service_has_delete THEN
    RAISE EXCEPTION
      'ekyc_ocr_service must NOT have DELETE on ocr.ocr_risk_flags — the HIGH RISK '
      'flag is the evidence that a critical field was changed, and a flag that can be '
      'deleted is a case that can be waved through';
  END IF;

  SELECT has_table_privilege('ekyc_ocr_service', 'ocr.ocr_risk_flags', 'UPDATE')
    INTO service_has_update;

  IF service_has_update THEN
    RAISE EXCEPTION
      'ekyc_ocr_service must NOT have UPDATE on ocr.ocr_risk_flags — the flag is '
      'append-only, and the correction it describes cannot be undone either, because '
      'the trigger on ocr_results refuses to clear corrected_value';
  END IF;

  -- The role that records READINGS must not be able to flag a case. Flagging
  -- is a consequence of a correction, and only a correction service may
  -- correct.
  SELECT has_table_privilege('ekyc_ocr_app', 'ocr.ocr_risk_flags', 'SELECT')
       OR has_table_privilege('ekyc_ocr_app', 'ocr.ocr_risk_flags', 'INSERT')
       OR has_table_privilege('ekyc_ocr_app', 'ocr.ocr_risk_flags', 'UPDATE')
       OR has_table_privilege('ekyc_ocr_app', 'ocr.ocr_risk_flags', 'DELETE')
    INTO app_has_any;

  IF app_has_any THEN
    RAISE EXCEPTION
      'ekyc_ocr_app must have NO rights at all on ocr.ocr_risk_flags — recording a '
      'reading is not flagging a case, and a role that could do both could raise a '
      'HIGH RISK flag on its own initiative';
  END IF;

  -- The audit-schema grants are NOT checked here. They are in the audit
  -- schema's own migration (audit/V4), because the audit schema's
  -- migrations run AFTER the ocr schema's — the worker's Flyway instances
  -- follow SchemaDataSourceProperties.WORKER_SCHEMAS, and "ocr" precedes
  -- "audit". So at the moment this migration runs, audit.audit_events does
  -- not exist yet, and a check against it would fail on every fresh
  -- deployment.
END $$;
