-- ---------------------------------------------------------------------------
-- ocr.ocr_results — the extracted fields, and the customer's corrections to them.
--
-- The OCR schema belongs to the WORKER. The OCR module (task 8.10) lives
-- entirely in ekyc-worker: the schema, its migrations, the engine and the
-- correction service.
--
-- WHAT IS IN THIS TABLE
--
-- One row per field the OCR engine extracted from one document: what the
-- engine READ (ocr_value), what the customer SAID it should be
-- (corrected_value), how confident the engine was (confidence), and how much
-- that field matters (criticality).
--
-- THE DUAL FIELD IS THE POINT, AND IT IS THE WHOLE TASK
--
-- ocr_value is what the document actually said.
-- corrected_value is what the customer claimed it said.
--
-- Both are preserved. A correction never overwrites the OCR value. MASTER.md's
-- scenario #15 says exactly this: "The original OCR value is preserved — a
-- correction is not an overwrite."
--
-- Why it matters, in the words of the requirement: "a bank auditor must be able
-- to see what the document actually said and what the customer claimed it said.
-- Overwriting loses the evidence that a customer altered a critical field."
--
-- So the OCR value is not merely "left alone by convention" — it is
-- IMMUTABLE AT THE DATABASE LEVEL. See the trigger below.
--
-- WHY THE CORRECTION FLAGS THE CASE HIGH RISK
--
-- A customer who corrects their name, date of birth, document number or
-- nationality is asserting that the document does not say what the platform
-- read. That is either an innocent OCR failure or a customer changing a
-- critical identity field, and the platform cannot tell which without a human
-- looking. So a correction to a CRITICAL field is a HIGH RISK flag, always —
-- not because every correction is fraud, but because the case needs a person
-- either way, and because the cost of a missed fraud is much higher than the
-- cost of a review.
--
-- THE CRITICALITY COLUMN
--
-- CRITICAL or NON_CRITICAL, and the four fields that are CRITICAL are named by
-- the requirement: name, date of birth, document number and nationality. The
-- column is on the ROW rather than looked up from a table of field types
-- because the criticality of a field is a property of the reading: the same
-- field name can be critical for one document type and not another, and a
-- value on the row is what the risk scorer reads without a join.
--
-- WHY confidence IS NUMERIC AND NULLABLE
--
-- Numeric because a confidence is a probability in [0,1] and it is compared
-- against thresholds, and a VARCHAR holding "0.95" is a comparison that has to
-- be done in a cast on every row. Nullable because a field the engine could
-- not read has no confidence at all, and 0.0 is a DIFFERENT claim — it says
-- "the engine read this and was certain it was wrong", which is not what a
-- field that was never read means. A CHECK constraint keeps the value inside
-- [0,1] and keeps it NULL-or-in-range.
--
-- WHY THE CONSTRAINT IS NOT A CHECK ON corrected_value
--
-- A CHECK constraint cannot see the OLD value of a row, so it cannot express
-- "ocr_value must not change". Only a trigger can, and the trigger is below.
-- ---------------------------------------------------------------------------

CREATE TABLE ocr.ocr_results (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),

    -- The tenant. NOT NULL, and the column the RLS policy reads.
    client_id uuid NOT NULL,

    -- The KYC session this reading belongs to.
    session_id uuid,

    -- The document the field was read from.
    document_id uuid,

    -- WHICH FIELD THIS IS. The engine's field name — 'full_name',
    -- 'date_of_birth', 'document_number', 'nationality', 'address'.
    field_name text NOT NULL CHECK (length(trim(field_name)) > 0),

    -- WHAT THE ENGINE READ. NULLABLE, because a field the engine could not
    -- find at all is a real outcome and is different from a field it read as
    -- the empty string.
    ocr_value text,

    -- WHAT THE CUSTOMER SAID IT SHOULD BE. NULLABLE, because it is null
    -- until someone corrects it. The null and the empty string are different:
    -- null is "not corrected", the empty string is "corrected to nothing",
    -- and only the second of those is worth a HIGH RISK flag.
    corrected_value text,

    -- The engine's confidence in the value it read, between 0 and 1, or NULL
    -- if it read nothing. See the header for why this is nullable.
    confidence numeric(5,4)
        CHECK (confidence IS NULL OR (confidence >= 0 AND confidence <= 1)),

    -- CRITICAL or NON_CRITICAL. NOT NULL, because a reading with no
    -- criticality cannot be risk-scored, and a reading whose criticality is
    -- unknown is more dangerous than one that is known.
    criticality text NOT NULL CHECK (criticality IN ('CRITICAL', 'NON_CRITICAL')),

    -- WHEN AND BY WHOM the correction was made. Both are NULL until a
    -- correction happens, and they are set together — the trigger below
    -- enforces that.
    corrected_at timestamptz,
    corrected_by uuid,

    created_at timestamptz NOT NULL DEFAULT now()
);

-- ---------------------------------------------------------------------------
-- Indexes.
--
-- The review screen's query is "this session's fields", per tenant, so the
-- index leads with client_id and then session_id.
--
-- The correction path's query is "which critical fields were corrected in
-- this session", which is the same query narrowed by criticality and by
-- whether a correction exists. A partial index on the corrected rows serves
-- it, and it is small: a session has a handful of fields, and only a few are
-- ever corrected.
-- ---------------------------------------------------------------------------
CREATE INDEX idx_ocr_results_client_session
    ON ocr.ocr_results (client_id, session_id);

CREATE INDEX idx_ocr_results_corrected
    ON ocr.ocr_results (client_id, session_id)
    WHERE corrected_value IS NOT NULL;

-- ---------------------------------------------------------------------------
-- THE IMMUTABILITY TRIGGER ON ocr_value.
--
-- THE REQUIREMENT IS "a correction is not an overwrite", and a trigger is the
-- only way to ENFORCE it rather than merely observe it.
--
-- WHY NOT A RULE, AND WHY NOT A CHECK. A CHECK constraint is evaluated
-- against the NEW row only; it cannot see what the row used to say. A RULE is
-- the same in that respect. So neither can express "this column must not
-- change", and a table where the guarantee lives only in the application's
-- code has a guarantee that one `UPDATE` statement, one migration, or one
-- manual fix in psql can step outside.
--
-- The trigger raises on ANY attempt to change ocr_value. The correction path
-- writes corrected_value and the trigger does not fire for it, so a
-- correction works exactly as intended.
--
-- AND THE COMPARISON IS "IS DISTINCT FROM", NOT "<>". The ordinary equality
-- operator returns NULL when either side is NULL, and a trigger that used it
-- would let a change from a value TO NULL through silently — because the
-- condition would evaluate to NULL rather than to TRUE, and a WHEN clause
-- that is NULL does not fire. Setting ocr_value to NULL is exactly the
-- erasure the trigger exists to prevent, so the comparison has to be the one
-- that treats NULL as a value.
-- ---------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION ocr.ocr_results_ocr_value_is_immutable()
RETURNS trigger
LANGUAGE plpgsql
AS $$
BEGIN
    IF NEW.ocr_value IS DISTINCT FROM OLD.ocr_value THEN
        RAISE EXCEPTION
            'ocr_results.ocr_value is immutable — the value the engine read is the '
            'evidence that the document said what it said, and a correction is '
            'written to corrected_value instead (scenario #15).';
    END IF;

    -- The correction metadata moves with the correction. A row where
    -- corrected_value is set but corrected_at is not says "somebody corrected
    -- this at some point", which is exactly the unauditable statement the
    -- requirement forbids: "every correction is AUDITED — who corrected, when,
    -- from what, to what".
    IF NEW.corrected_value IS DISTINCT FROM OLD.corrected_value THEN
        IF NEW.corrected_value IS NULL THEN
            RAISE EXCEPTION
                'ocr_results.corrected_value cannot be cleared — un-correction is not '
                'an operation the platform offers, because the audit trail must show '
                'that a correction happened';
        END IF;

        IF NEW.corrected_at IS NULL OR NEW.corrected_by IS NULL THEN
            RAISE EXCEPTION
                'a correction to ocr_results must record both corrected_at and '
                'corrected_by — a correction without an actor and a timestamp is not '
                'audited, which is the failure the dual field exists to prevent';
        END IF;
    END IF;

    RETURN NEW;
END;
$$;

CREATE TRIGGER trg_ocr_results_ocr_value_is_immutable
    BEFORE UPDATE ON ocr.ocr_results
    FOR EACH ROW
    EXECUTE FUNCTION ocr.ocr_results_ocr_value_is_immutable();

-- ---------------------------------------------------------------------------
-- Grants.
--
-- There are two roles here, and the split is the same one the document
-- module makes:
--
--   ekyc_ocr_app          SELECT, INSERT   -- read and write readings
--   ekyc_ocr_service      SELECT, INSERT, UPDATE   -- the service that
--                                                  -- records corrections
--
-- The split exists because recording a reading and recording a CORRECTION
-- are different powers. A role that can insert readings can manufacture a
-- reading that looks like it came from the engine; a role that can correct
-- can change a critical field. Separating them means the correction power is
-- a named, auditable grant rather than a side effect of "the role that
-- writes OCR".
--
-- NEITHER ROLE GETS DELETE. A reading that is deleted is evidence that is
-- gone, and the requirement is that the evidence is preserved. Deleting a
-- reading belongs to a named retention role when that requirement lands.
--
-- AND NEITHER ROLE GETS DELETE ON THE TABLE for a second reason: the trigger
-- above protects ocr_value from being CHANGED, and a DELETE would defeat it
-- entirely. The trigger and the grant enforce the same rule from two
-- directions.
-- ---------------------------------------------------------------------------
GRANT USAGE ON SCHEMA ocr TO ekyc_ocr_app;
GRANT SELECT, INSERT ON ocr.ocr_results TO ekyc_ocr_app;

GRANT USAGE ON SCHEMA ocr TO ekyc_ocr_service;
GRANT SELECT, INSERT, UPDATE ON ocr.ocr_results TO ekyc_ocr_service;

-- ---------------------------------------------------------------------------
-- Row Level Security.
--
-- Every row has client_id, so RLS applies with the canonical policy — IN THIS
-- SAME FILE, so the table and its policy cannot drift apart (decision D43).
--
-- The canonical policy, verbatim from MASTER.md §5 Rule 4:
--
--   ALTER TABLE <table> ENABLE ROW LEVEL SECURITY;
--   ALTER TABLE <table> FORCE ROW LEVEL SECURITY;
--   CREATE POLICY tenant_isolation ON <table>
--     USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid);
--
-- The FORCE matters: without it the table OWNER bypasses the policy.
-- ---------------------------------------------------------------------------
ALTER TABLE ocr.ocr_results ENABLE ROW LEVEL SECURITY;
ALTER TABLE ocr.ocr_results FORCE ROW LEVEL SECURITY;

CREATE POLICY tenant_isolation ON ocr.ocr_results
    USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid);

-- ---------------------------------------------------------------------------
-- Verify. Do not report success without re-reading the database.
--
-- The check that matters most is that the RLS policy is actually IN FORCE. A
-- table with the policy created but the FORCE missing lets the table OWNER
-- read every tenant's readings, and the owner is the role the migrations run
-- as — so the escape hatch would be open to the very code that administers
-- the table.
-- ---------------------------------------------------------------------------
DO $$
DECLARE
  rls_enabled boolean;
  rls_forced boolean;
  policy_exists boolean;
  app_has_delete boolean;
  service_has_delete boolean;
  trigger_exists boolean;
BEGIN
  SELECT c.relrowsecurity INTO rls_enabled
    FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
    WHERE c.relname = 'ocr_results' AND n.nspname = 'ocr';

  SELECT c.relforcerowsecurity INTO rls_forced
    FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
    WHERE c.relname = 'ocr_results' AND n.nspname = 'ocr';

  IF NOT rls_enabled THEN
    RAISE EXCEPTION
      'ocr.ocr_results must have Row Level Security ENABLED — without it every '
      'tenant reads every other tenant''s readings';
  END IF;

  IF NOT rls_forced THEN
    RAISE EXCEPTION
      'ocr.ocr_results must have Row Level Security FORCED — without FORCE the '
      'table owner bypasses the policy, and the owner is the role the migrations run as';
  END IF;

  SELECT count(*) > 0 INTO policy_exists
    FROM pg_policies
    WHERE schemaname = 'ocr' AND tablename = 'ocr_results' AND policyname = 'tenant_isolation';

  IF NOT policy_exists THEN
    RAISE EXCEPTION
      'ocr.ocr_results must have the tenant_isolation policy — a table with RLS '
      'enabled but no policy denies EVERY row, which looks like a working default-deny '
      'but reads as "the readings have gone missing"';
  END IF;

  -- The immutability trigger must exist. A table without it still works, and
  -- still preserves the OCR value — as long as every writer remembers not to
  -- overwrite it. The trigger is what makes the guarantee a property of the
  -- DATABASE rather than a property of the code that happens to write here
  -- today.
  SELECT count(*) > 0 INTO trigger_exists
    FROM pg_trigger t
    JOIN pg_class c ON c.oid = t.tgrelid
    JOIN pg_namespace n ON n.oid = c.relnamespace
    WHERE n.nspname = 'ocr' AND c.relname = 'ocr_results'
      AND t.tgname = 'trg_ocr_results_ocr_value_is_immutable'
      AND NOT t.tgisinternal;

  IF NOT trigger_exists THEN
    RAISE EXCEPTION
      'ocr.ocr_results must have the trg_ocr_results_ocr_value_is_immutable trigger — '
      'without it, the OCR value is only protected by convention, and one UPDATE '
      'statement can destroy the evidence that the document said what it said';
  END IF;

  SELECT has_table_privilege('ekyc_ocr_app', 'ocr.ocr_results', 'DELETE')
    INTO app_has_delete;

  IF app_has_delete THEN
    RAISE EXCEPTION
      'ekyc_ocr_app must NOT have DELETE on ocr.ocr_results — a deleted reading is '
      'evidence that no longer exists, and the whole point of the dual field is that '
      'the evidence survives';
  END IF;

  SELECT has_table_privilege('ekyc_ocr_service', 'ocr.ocr_results', 'DELETE')
    INTO service_has_delete;

  IF service_has_delete THEN
    RAISE EXCEPTION
      'ekyc_ocr_service must NOT have DELETE on ocr.ocr_results — the role that '
      'records corrections must not be able to erase the readings it corrects';
  END IF;
END $$;
