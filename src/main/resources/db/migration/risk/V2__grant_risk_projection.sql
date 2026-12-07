-- ---------------------------------------------------------------------------
--  db/migration/risk/V2__grant_risk_projection.sql
--
--  THE RISK-SIDE RIGHTS OF THE RISK-GRADE WRITER.
--
--  THE ROLE. `ekyc_risk_projection` is the role the worker connects as to
--  write a computed risk grade onto the case. It is created by the API's
--  `db/migration/roles/V1__create_session_roles.sql` — the roles location
--  exists precisely so that a cluster-wide object like a role is created by
--  a migration and not by a one-shot `init/` script — and its `workflow`
--  rights are granted by the API's `workflow/V12__grant_risk_projection.sql`,
--  because that is the migration that OWNS `workflow.kyc_applications`.
--
--  THIS migration grants its RISK-side rights, because the `risk` schema
--  belongs to the WORKER and this is the worker's series. The arrangement
--  is the house one: a schema grants on its own tables, and the cross-schema
--  half is granted by the schema that owns the other table.
--
--  ---------------------------------------------------------------------------
--  WHY THIS ROLE EXISTS AT ALL, WHEN `ekyc_risk_service` ALREADY EVALUATES
--
--  `ekyc_risk_service` evaluates a case and stores the result. It cannot
--  write the grade onto the case, and it must not be able to:
--
--    * it holds NO privilege on `workflow` at all, and widening it would
--      give the risk module a cross-schema write into the workflow's
--      authority — the module that COMPUTES a grade would then also DECIDE
--      what the case says about it;
--
--    * and the write it needs is NOT a table-level UPDATE. A whole-row
--      UPDATE on `kyc_applications` would let the worker change `status`,
--      and `status` is the workflow's authority. A worker that can move a
--      case from `PENDING_MAKER` to `APPROVED` is not a worker writing a
--      risk grade.
--
--  So the writer gets its OWN role, with a COLUMN-SCOPED UPDATE on exactly
--  two columns, and nothing else on `workflow`.
--
--  ---------------------------------------------------------------------------
--  WHY THIS ROLE ALSO HOLDS THE RISK-SIDE RIGHTS, RATHER THAN THE WRITE
--  BEINGING A SECOND TRANSACTION
--
--  **BECAUSE A SPLIT WOULD BE A DUAL WRITE.** Spring binds a transaction's
--  connection by DataSource INSTANCE, so a write-back on a second pool
--  would mean a second connection and a second commit:
--
--    * the evaluation commits and the case's grade does not -> the case
--      carries no grade, and a case the reviewer sees with no risk grade
--      looks like a case that was never scored;
--
--    * the case's grade commits and the evaluation does not -> the case
--      carries a grade that NO risk result supports. **That is the
--      dangerous one.** In a regulated product a HIGH grade is the thing
--      that STOPS an auto-reject, so a case with an unsupported HIGH grade
--      forces a review for no reason, and a case with an unsupported LOW
--      grade auto-rejects a customer the engine never looked at.
--
--  **A WRITER THAT CANNOT SEE ITS OWN INPUT CANNOT BE TRUSTED WITH THE
--  OUTPUT.** So the role holds the risk-side rights as well, ONE pool
--  serves `risk` + `audit` + `workflow`, and the evaluation, its audit
--  event and the case's grade are ONE transaction that commits together or
--  not at all.
--
--  **AND THAT MEANS THE ROLE'S RISK-SIDE RIGHTS ARE THE SAME AS
--  `ekyc_risk_service`'S** — with one addition, which is on the `workflow`
--  side and lives in the API's migration. This migration therefore grants
--  exactly what `risk/V1__create_risk_tables.sql` grants to
--  `ekyc_risk_service`, so the two roles can evaluate identically.
--
--  ---------------------------------------------------------------------------
--  WHY THE OVERRIDE'S POWERS ARE NOT REPLICATED HERE
--
--  `ekyc_risk_service` may INSERT an override, because recording a human's
--  decision is part of evaluating a case. The projection role is not a
--  second Maker and must not be able to record one: a machine-written
--  override stamped MAKER would be a lie, and the override record exists
--  precisely so that a human decision is attributable.
--
--  So the projection role gets the EVALUATION rights and NOT the override
--  rights. It computes nothing — it writes what the engine computed — and
--  it records no human decision of its own.
-- ---------------------------------------------------------------------------

GRANT USAGE ON SCHEMA risk TO ekyc_risk_projection;

-- The configuration the evaluation reads: the factor catalogue, the
-- weights, the thresholds and the versions.
--
-- **AND IT MAY WRITE IT, FOR THE SAME REASON `ekyc_risk_service` MAY.**
-- Defining a tenant's weights and thresholds is part of EVALUATING — a
-- tenant's first evaluation has to define its configuration first, and the
-- projection role is the role that evaluates. The configuration is
-- VERSIONED, so a change is a new version and the old rows are never
-- rewritten; that is what keeps the "no UPDATE on the content columns"
-- property true below.
GRANT SELECT, INSERT ON risk.risk_factors TO ekyc_risk_projection;
GRANT SELECT, INSERT ON risk.risk_weights TO ekyc_risk_projection;
GRANT SELECT, INSERT ON risk.risk_thresholds TO ekyc_risk_projection;
GRANT SELECT, INSERT ON risk.risk_config_versions TO ekyc_risk_projection;

-- The result. SELECT to read it back inside the transaction, INSERT to
-- store it — the same two verbs `ekyc_risk_service` holds.
--
-- **NO UPDATE, NO DELETE.** A stored result that could be rewritten would
-- make the stored `factors_snapshot` a decoration, and would let a HIGH
-- result be quietly turned into a LOW one. The result is the record of
-- what the engine computed, and it is append-only.
GRANT SELECT, INSERT ON risk.risk_results TO ekyc_risk_projection;

-- The retirement flag, and ONLY it — the same single column
-- `ekyc_risk_service` may flip. Activating a version is an UPDATE, so a
-- blanket "no UPDATE anywhere" would make activation impossible; but the
-- flag retires a version without rewriting what that version said.
GRANT UPDATE (active) ON risk.risk_config_versions TO ekyc_risk_projection;
GRANT UPDATE (active) ON risk.risk_factors TO ekyc_risk_projection;

-- ---------------------------------------------------------------------------
--  AND THE WORKFLOW SIDE — THE HALF THAT PUTS THE GRADE ONTO THE CASE.
--
--  `workflow.kyc_applications` is the API's table, in the API's schema. The
--  worker does not create it and does not own it. **So WHY DOES THE GRANT
--  LIVE HERE AND NOT ONLY IN THE API's MIGRATION?**
--
--  Because of WHO NEEDS IT AND WHEN. The API's
--  `workflow/V12__grant_risk_projection.sql` makes the same grant, and it is
--  the right place for it — the API owns the table (decision D43). But the
--  API's Flyway instance migrates the API's schemas, and the WORKER's Flyway
--  instance migrates the worker's. **A deployment where the worker's schema
--  is migrated but the API's is not yet — or where the worker is brought up
--  first — would have the role with no `workflow` rights at all**, and every
--  risk evaluation would fail with "permission denied for table
--  kyc_applications".
--
--  This is the same arrangement the audit projection uses, and for the same
--  reason: `audit/V3__grant_audit_projection.sql` grants on
--  `workflow.audit_projection`, a table the worker does not own, because the
--  worker is the one that connects as the role and needs the grant to be
--  there when IT starts.
--
--  **THE TWO GRANTS MUST AGREE, AND BOTH ASSERT THE SAME FACTS.** The API's
--  V12 asserts the column scope; this file asserts it too, and the two
--  assertions are the same. They are idempotent, so whichever runs first
--  wins and the other is a no-op — and if they ever DISAGREE, one of them
--  fails loudly rather than the platform quietly carrying a wider grant.
-- ---------------------------------------------------------------------------
GRANT USAGE ON SCHEMA workflow TO ekyc_risk_projection;

GRANT UPDATE (risk_grade, risk_score) ON workflow.kyc_applications
    TO ekyc_risk_projection;

-- ---------------------------------------------------------------------------
--  AND THE OCR SCHEMA — READ-ONLY, AND FOR SCENARIO #15.
--
--  The correction to a CRITICAL field is a risk signal, and the fact of the
--  correction lives in the OCR module's flag table — because only the OCR
--  module knows which fields are CRITICAL. The risk module reads the FLAG;
--  it never reads the OCR module's working data.
--
--  **AND IT IS READ-ONLY, AND THAT IS THE POINT.** A role that could RAISE
--  its own flag could invent a HIGH RISK case out of nothing. A role that
--  could EDIT a flag could erase the evidence that a critical field was
--  corrected. A role that could DELETE one could make any HIGH RISK case
--  vanish. So the grant names ONE TABLE and one verb.
--
--  The table-level grant is in the OCR schema's own migration —
--  `ocr/V4__grant_risk_projection_ocr_flags.sql` — because a GRANT on a
--  table that does not exist yet FAILS and this script runs BEFORE Flyway
--  creates it. The SCHEMA-level grant is here, because a schema grant is
--  what lets the role resolve the table's name at all.
-- ---------------------------------------------------------------------------
GRANT USAGE ON SCHEMA ocr TO ekyc_risk_projection;

-- ---------------------------------------------------------------------------
--  AND THE SELECT THAT THE UPDATE REQUIRES — MEASURED, NOT ASSUMED.
--
--  **POSTGRES NEEDS SELECT ON A TABLE TO UPDATE IT.** Measured on
--  postgres:16-alpine, against `workflow.kyc_applications` with the column
--  grant in place and no SELECT:
--
--    UPDATE workflow.kyc_applications
--       SET risk_grade = ?, risk_score = ?
--     WHERE id = ? AND client_id = ?
--    -> ERROR: permission denied for table kyc_applications
--       (LOCATION: aclcheck_error, aclchk.c:2812)
--
--  An UPDATE reads the row it changes — the WHERE clause evaluates against
--  it — so the row-level SELECT is part of the UPDATE's own privilege check.
--  The column grant narrows WHICH COLUMNS may be written; it does not
--  substitute for the privilege to read the row.
--
--  **AND THIS IS NOT THE WIDENING IT LOOKS LIKE, BECAUSE RLS STILL HOLDS.**
--  `workflow.kyc_applications` has Row Level Security ENABLED and FORCED.
--  Measured, as `ekyc_risk_projection`:
--
--    * SELECT with NO tenant context    -> ZERO rows;
--    * SELECT with a FOREIGN tenant      -> ZERO rows;
--    * SELECT with its OWN tenant        -> ONLY that tenant's rows;
--    * UPDATE aimed at another tenant    -> "UPDATE 0", the row untouched.
--
--  So the SELECT the UPDATE requires is a TENANT-SCOPED SELECT. The quiet
--  failure is the platform's: no tenant context means no rows, not an error.
-- ---------------------------------------------------------------------------
GRANT SELECT ON workflow.kyc_applications TO ekyc_risk_projection;

-- ---------------------------------------------------------------------------
--  AND THE PROPERTIES ARE ASSERTED, NOT ASSUMED.
--
--  The grants above are idempotent and do NOT repair a role that exists
--  with the WRONG properties. A role that could UPDATE or DELETE a stored
--  result could rewrite history. So the load-bearing facts are checked
--  explicitly, and the migration REFUSES if they do not hold.
-- ---------------------------------------------------------------------------
DO $$
DECLARE
    can_update_result boolean;
    can_delete_result boolean;
    can_update_snapshot boolean;
    can_update_score boolean;
    can_update_grade boolean;
    can_insert_override boolean;
    can_update_status boolean;
    can_update_whole_row boolean;
    can_select boolean;
    can_insert boolean;
    can_delete boolean;
BEGIN
    -- The role must be able to READ the configuration it evaluates against,
    -- and to STORE the result.
    IF NOT has_table_privilege('ekyc_risk_projection', 'risk.risk_results', 'SELECT')
       OR NOT has_table_privilege('ekyc_risk_projection', 'risk.risk_results', 'INSERT')
       OR NOT has_table_privilege('ekyc_risk_projection', 'risk.risk_factors', 'SELECT')
       OR NOT has_table_privilege('ekyc_risk_projection', 'risk.risk_weights', 'SELECT')
       OR NOT has_table_privilege('ekyc_risk_projection', 'risk.risk_thresholds', 'SELECT')
       OR NOT has_table_privilege('ekyc_risk_projection',
                                  'risk.risk_config_versions', 'SELECT') THEN
        RAISE EXCEPTION
            'ekyc_risk_projection must be able to READ the risk configuration and INSERT a '
            'result — the projection role evaluates the case and writes the grade the engine '
            'computed, so it must see the inputs it is projecting.';
    END IF;

    -- The stored result is append-only.
    SELECT has_table_privilege('ekyc_risk_projection', 'risk.risk_results', 'UPDATE')
      INTO can_update_result;
    SELECT has_table_privilege('ekyc_risk_projection', 'risk.risk_results', 'DELETE')
      INTO can_delete_result;

    IF can_update_result OR can_delete_result THEN
        RAISE EXCEPTION
            'ekyc_risk_projection must NOT hold UPDATE or DELETE on risk.risk_results — a '
            'stored result is the record of what the engine computed, and a result that '
            'could be rewritten would let a HIGH result be quietly turned into a LOW one.';
    END IF;

    -- The CONTENT columns, checked individually. `has_table_privilege(...,
    -- 'UPDATE')` is TRUE for a COLUMN-level grant too — so the check that
    -- matters is the one on the CONTENT columns, and the one that must not
    -- fire is the one on `active`.
    SELECT has_column_privilege('ekyc_risk_projection', 'risk.risk_results',
                                'score', 'UPDATE')
      INTO can_update_score;
    SELECT has_column_privilege('ekyc_risk_projection', 'risk.risk_results',
                                'grade', 'UPDATE')
      INTO can_update_grade;
    SELECT has_column_privilege('ekyc_risk_projection', 'risk.risk_results',
                                'factors_snapshot', 'UPDATE')
      INTO can_update_snapshot;

    IF can_update_score OR can_update_grade OR can_update_snapshot THEN
        RAISE EXCEPTION
            'ekyc_risk_projection must NOT hold UPDATE on the content columns of '
            'risk.risk_results — a result whose score, grade or factor snapshot could be '
            'rewritten could not be reconstructed, which is the promise the stored row '
            'makes.';
    END IF;

    -- The override is a HUMAN's decision. The projection role computes
    -- nothing, so it records no human decision of its own.
    SELECT has_table_privilege('ekyc_risk_projection', 'risk.risk_overrides', 'INSERT')
      INTO can_insert_override;

    IF can_insert_override THEN
        RAISE EXCEPTION
            'ekyc_risk_projection must NOT hold INSERT on risk.risk_overrides — an '
            'override records what a MAKER decided, and a machine-written override stamped '
            'MAKER would be a lie. The projection role writes what the engine computed, '
            'and nothing else.';
    END IF;

    -- -------------------------------------------------------------------
    --  THE WORKFLOW SIDE — THE COLUMN SCOPE, WHICH IS THE WHOLE POINT.
    --
    --  `has_column_privilege` answers the column question and
    --  `has_table_privilege` answers the row question, and Postgres
    --  distinguishes them: a role with a TABLE-level UPDATE has
    --  `has_table_privilege(...) = true` for every column too. So both
    --  are checked — the column check says the grant is there, and the
    --  table check says it is not wider than it looks.
    -- -------------------------------------------------------------------
    SELECT has_column_privilege('ekyc_risk_projection',
                                'workflow.kyc_applications', 'risk_grade', 'UPDATE')
      INTO can_update_grade;
    SELECT has_column_privilege('ekyc_risk_projection',
                                'workflow.kyc_applications', 'risk_score', 'UPDATE')
      INTO can_update_score;

    IF NOT can_update_grade OR NOT can_update_score THEN
        RAISE EXCEPTION
            'ekyc_risk_projection must hold UPDATE on workflow.kyc_applications(risk_grade, '
            'risk_score) — the risk grade cannot reach the case without it.';
    END IF;

    SELECT has_column_privilege('ekyc_risk_projection',
                                'workflow.kyc_applications', 'status', 'UPDATE')
      INTO can_update_status;

    IF can_update_status THEN
        RAISE EXCEPTION
            'ekyc_risk_projection must NOT hold UPDATE on workflow.kyc_applications.status '
            '— a role that can move a case between states is not a role that writes a risk '
            'grade, and the status is the workflow''s authority.';
    END IF;

    SELECT has_table_privilege('ekyc_risk_projection',
                                'workflow.kyc_applications', 'UPDATE')
      INTO can_update_whole_row;

    IF can_update_whole_row THEN
        RAISE EXCEPTION
            'ekyc_risk_projection must NOT hold table-level UPDATE on '
            'workflow.kyc_applications — the grant must be COLUMN-SCOPED to '
            '(risk_grade, risk_score).';
    END IF;

    -- And the other verbs, none of which a writer needs.
    SELECT has_table_privilege('ekyc_risk_projection',
                                'workflow.kyc_applications', 'INSERT')
      INTO can_insert;
    SELECT has_table_privilege('ekyc_risk_projection',
                                'workflow.kyc_applications', 'DELETE')
      INTO can_delete;

    IF can_insert OR can_delete THEN
        RAISE EXCEPTION
            'ekyc_risk_projection must hold UPDATE on risk_grade and risk_score and '
            'NOTHING ELSE on workflow.kyc_applications — no INSERT, no DELETE.';
    END IF;

    -- -------------------------------------------------------------------
    --  AND THE SELECT, WHICH IS REQUIRED — NOT OPTIONAL, NOT A WIDENING.
    --
    --  **THIS IS THE ASSERTION THAT WOULD HAVE CAUGHT THE DEFECT.** A grant
    --  without it is not a narrower grant — it is a grant that CANNOT BE
    --  EXERCISED, and every risk evaluation that tried to write a grade
    --  would fail with "permission denied for table kyc_applications".
    --
    --  Postgres reads the row it updates, so the row-level SELECT is part of
    --  the UPDATE's own privilege check. The SELECT is tenant-scoped by the
    --  table's FORCED RLS: measured, with no tenant context it reads ZERO
    --  rows, and with a foreign tenant's context it reads ZERO rows.
    -- -------------------------------------------------------------------
    SELECT has_table_privilege('ekyc_risk_projection',
                                'workflow.kyc_applications', 'SELECT')
      INTO can_select;

    IF NOT can_select THEN
        RAISE EXCEPTION
            'ekyc_risk_projection must hold SELECT on workflow.kyc_applications — Postgres '
            'reads the row it updates, so a column-scoped UPDATE without the row-level '
            'SELECT is unexercisable, and every risk evaluation would fail with '
            '"permission denied for table kyc_applications". The SELECT is tenant-scoped by '
            'the table''s FORCED RLS: with no tenant context it reads ZERO rows.';
    END IF;
END $$;
