-- ---------------------------------------------------------------------------
-- V4 — the RISK PROJECTION's privilege to READ the OCR module's HIGH RISK flags
-- (task 9.4's write-back, scenario #15).
--
-- WHY THIS IS IN THE OCR SCHEMA'S MIGRATIONS AND NOT THE RISK SCHEMA'S
--
-- The rule, the same one that put V3 where it is: a GRANT ON A TABLE THAT
-- DOES NOT EXIST YET FAILS, and a grant on a table lives in the migration of
-- the schema that OWNS the table. The OCR schema owns `ocr.ocr_risk_flags`.
-- So the grant lives here, next to the table it grants on, and the two cannot
-- drift apart.
--
-- WHY THE PROJECTION ROLE NEEDS IT AT ALL
--
-- Because the projection role is the role that EVALUATES the case — it holds
-- the risk-side rights so that the evaluation, its audit event and the case's
-- grade are one transaction. And the evaluation needs to know whether a
-- CRITICAL field was corrected, because that correction is itself a risk
-- signal. The fact of the correction lives here, because only the OCR module
-- knows which fields are CRITICAL.
--
-- **AND IT IS READ-ONLY, AND THAT IS THE POINT.**
--
--   * no INSERT — the risk module never raises a flag. Only the OCR module
--     does, at the moment the correction happens, because only it knows the
--     criticality. A role that could raise its own flags could invent a HIGH
--     RISK case out of nothing.
--
--   * no UPDATE, no DELETE — the flag is append-only, and it is the evidence
--     that a correction happened. A role that could edit or erase it could
--     hide the very signal it is supposed to be scoring.
--
--   * no SELECT on any other ocr table — `ocr.ocr_results` is the OCR
--     module's own working data, and the risk module has no business reading
--     it. The risk module reads the FLAG, not the corrections.
--
-- WHY THIS IS NOT A CROSS-TENANT LEAK
--
-- `ocr.ocr_risk_flags` has Row Level Security ENABLED and FORCED, so the
-- projection role can only read the flags of the tenant whose context the
-- transaction has established. The same quiet failure as everywhere else: a
-- read with no tenant context matches ZERO rows rather than raising an error.
--
-- One pool serves this, exactly as it already serves risk + audit + workflow
-- + ocr. A Spring transaction binds its connection by DataSource INSTANCE, so
-- the projection's ONE pool — whose role holds rights on all four schemas —
-- is what lets the OCR flag read, the result, the audit event and the case's
-- grade share a single transaction and a single commit.
-- ---------------------------------------------------------------------------

GRANT SELECT ON ocr.ocr_risk_flags TO ekyc_risk_projection;

-- ---------------------------------------------------------------------------
-- Verify. Do not report success without re-reading the database.
--
-- The negative checks are the ones that matter: the projection role may READ
-- the flags and nothing more. A projection role that could write them could
-- invent a HIGH RISK case; one that could delete them could erase one.
-- ---------------------------------------------------------------------------
DO $$
DECLARE
  projection_has_select boolean;
  projection_has_insert boolean;
  projection_has_update boolean;
  projection_has_delete boolean;
  projection_has_working_data boolean;
BEGIN
  SELECT has_table_privilege('ekyc_risk_projection', 'ocr.ocr_risk_flags', 'SELECT')
    INTO projection_has_select;

  IF NOT projection_has_select THEN
    RAISE EXCEPTION
      'ekyc_risk_projection must have SELECT on ocr.ocr_risk_flags — scenario #15 says '
      'a correction to a CRITICAL field flags the case as HIGH RISK, and the risk '
      'evaluation learns that from the OCR module''s flag table. Without this grant the '
      'risk scoring would never see the correction, and the flag would be raised and '
      'then ignored by the very module that grades the case';
  END IF;

  SELECT has_table_privilege('ekyc_risk_projection', 'ocr.ocr_risk_flags', 'INSERT')
    INTO projection_has_insert;

  IF projection_has_insert THEN
    RAISE EXCEPTION
      'ekyc_risk_projection must NOT have INSERT on ocr.ocr_risk_flags — only the OCR '
      'module raises the flag, because only the OCR module knows which fields are '
      'CRITICAL. A role that could raise its own flags could invent a HIGH RISK case '
      'out of nothing';
  END IF;

  SELECT has_table_privilege('ekyc_risk_projection', 'ocr.ocr_risk_flags', 'UPDATE')
    INTO projection_has_update;

  IF projection_has_update THEN
    RAISE EXCEPTION
      'ekyc_risk_projection must NOT have UPDATE on ocr.ocr_risk_flags — the flag is '
      'the evidence that a critical field was corrected, and evidence that can be '
      'edited after the fact is not evidence';
  END IF;

  SELECT has_table_privilege('ekyc_risk_projection', 'ocr.ocr_risk_flags', 'DELETE')
    INTO projection_has_delete;

  IF projection_has_delete THEN
    RAISE EXCEPTION
      'ekyc_risk_projection must NOT have DELETE on ocr.ocr_risk_flags — the flag is '
      'append-only. A role that could delete a flag could erase the very signal it is '
      'supposed to be scoring';
  END IF;

  SELECT has_table_privilege('ekyc_risk_projection', 'ocr.ocr_results', 'SELECT')
    INTO projection_has_working_data;

  IF projection_has_working_data THEN
    RAISE EXCEPTION
      'ekyc_risk_projection must NOT have SELECT on ocr.ocr_results — the risk module '
      'reads the FLAG, not the OCR module''s working data. ocr.ocr_results holds the '
      'original reads, and the risk module has no business reading them directly';
  END IF;
END $$;
