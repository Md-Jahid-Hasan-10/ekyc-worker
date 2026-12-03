-- ---------------------------------------------------------------------------
-- V3 — the RISK SERVICE's privilege to READ the OCR module's HIGH RISK flags
-- (task 9.4, scenario #15).
--
-- WHY THIS IS IN THE OCR SCHEMA'S MIGRATIONS AND NOT THE RISK SCHEMA'S
--
-- The rule, the same one that put audit/V5 where it is: a GRANT ON A TABLE
-- THAT DOES NOT EXIST YET FAILS, and the worker's Flyway instances run in the
-- order of SchemaDataSourceProperties.WORKER_SCHEMAS:
--
--   document, ocr, face, screening, risk, notification, webhook, audit, ...
--
-- "ocr" comes BEFORE "risk", so a migration in the risk schema that granted on
-- ocr.ocr_risk_flags would work — but the rule is that a grant on a table
-- lives in the migration of the schema that OWNS the table. ocr owns
-- ocr.ocr_risk_flags. So the grant lives here, next to the table it grants on,
-- and the two cannot drift apart.
--
-- WHY THE RISK SERVICE NEEDS IT AT ALL
--
-- Scenario #15 (MASTER.md §4656) says two things at once:
--
--   1. "a correction to a CRITICAL field (name, date of birth, document
--       number, nationality) flags the case as HIGH RISK automatically", and
--   2. "the corrected value is what the rest of the pipeline uses; the OCR
--       value is what the audit trail and the risk scoring see".
--
-- (2) is the subtler half, and it is why the RISK MODULE — and not the OCR
-- module — is the consumer of this table.
--
-- The risk score must be computed from the ORIGINAL read, not from the
-- customer's corrected value. If the score were computed from the corrected
-- value, a customer could edit their way out of a risk signal: correct a
-- mismatched name to the document's name, and the NAME_MISMATCH factor would
-- be zero.
--
-- So the risk module needs to know TWO facts about a case, and neither is
-- derivable from the risk module's own tables:
--
--   * the ORIGINAL read (what the engine read off the document), and
--   * the FACT that a critical field was corrected (which is itself a risk
--     signal, and the only part of the correction the score may use).
--
-- The fact lives here — in the OCR module's flag table — because the OCR
-- module is the code that knows which fields are CRITICAL. Re-deriving
-- criticality inside the risk module would duplicate that rule, and the two
-- copies could disagree.
--
-- WHY ONLY SELECT, AND WHY ONLY ON THIS TABLE
--
--   ekyc_risk_service   ocr + risk + audit
--                        SELECT (ocr.ocr_risk_flags)   <-- this migration
--                        SELECT, INSERT (risk.risk_*)
--                        SELECT, INSERT (audit.audit_events)
--
--   * no INSERT — the risk module never raises a flag. Only the OCR module
--     does, at the moment the correction happens, because only it knows the
--     criticality. A risk module that could raise its own flags could invent
--     a HIGH RISK case out of nothing.
--
--   * no UPDATE, no DELETE — the flag is append-only (ocr/V2's header says
--     why: the flag is the evidence that a correction happened, and evidence
--     that can be edited is not evidence). A risk module that could delete a
--     flag could erase the very signal it is supposed to be scoring.
--
--   * no SELECT on any other ocr table — ocr.ocr_results is the OCR module's
--     own working data, and the risk module has no business reading it. The
--     risk module reads the FLAG, not the corrections.
--
-- WHY THIS IS NOT A CROSS-TENANT LEAK
--
-- ocr.ocr_risk_flags has Row Level Security ENABLED and FORCED, so the risk
-- service can only read the flags of the tenant whose context the transaction
-- has established. The same quiet failure as everywhere else: a read with no
-- tenant context matches ZERO rows rather than raising an error.
--
-- One pool serves this, exactly as it already serves risk + audit. A Spring
-- transaction binds its connection by DataSource INSTANCE, so the risk
-- service's ONE pool — whose role now holds rights on three schemas — is
-- what lets the risk result, its audit event and this read share a single
-- transaction and a single commit.
-- ---------------------------------------------------------------------------

GRANT USAGE ON SCHEMA ocr TO ekyc_risk_service;
GRANT SELECT ON ocr.ocr_risk_flags TO ekyc_risk_service;

-- ---------------------------------------------------------------------------
-- Verify. Do not report success without re-reading the database.
--
-- The negative checks are the ones that matter: the risk service may READ the
-- flags and nothing more. A risk service that could write them could invent a
-- HIGH RISK case; a risk service that could delete them could erase one.
-- ---------------------------------------------------------------------------
DO $$
DECLARE
  service_has_select boolean;
  service_has_insert boolean;
  service_has_update boolean;
  service_has_delete boolean;
  app_has_select boolean;
BEGIN
  SELECT has_table_privilege('ekyc_risk_service', 'ocr.ocr_risk_flags', 'SELECT')
    INTO service_has_select;

  IF NOT service_has_select THEN
    RAISE EXCEPTION
      'ekyc_risk_service must have SELECT on ocr.ocr_risk_flags — scenario #15 says '
      'a correction to a CRITICAL field flags the case as HIGH RISK, and the risk '
      'module learns that from the OCR module''s flag table. Without this grant the '
      'risk scoring would never see the correction, and the flag would be raised '
      'and then ignored by the very module that grades the case';
  END IF;

  SELECT has_table_privilege('ekyc_risk_service', 'ocr.ocr_risk_flags', 'INSERT')
    INTO service_has_insert;

  IF service_has_insert THEN
    RAISE EXCEPTION
      'ekyc_risk_service must NOT have INSERT on ocr.ocr_risk_flags — only the OCR '
      'module raises the flag, because only the OCR module knows which fields are '
      'CRITICAL. A risk module that could raise its own flags could invent a HIGH '
      'RISK case out of nothing';
  END IF;

  SELECT has_table_privilege('ekyc_risk_service', 'ocr.ocr_risk_flags', 'UPDATE')
    INTO service_has_update;

  IF service_has_update THEN
    RAISE EXCEPTION
      'ekyc_risk_service must NOT have UPDATE on ocr.ocr_risk_flags — the flag is the '
      'evidence that a critical field was corrected, and evidence that can be edited '
      'after the fact is not evidence';
  END IF;

  SELECT has_table_privilege('ekyc_risk_service', 'ocr.ocr_risk_flags', 'DELETE')
    INTO service_has_delete;

  IF service_has_delete THEN
    RAISE EXCEPTION
      'ekyc_risk_service must NOT have DELETE on ocr.ocr_risk_flags — the flag is '
      'append-only. A risk module that could delete a flag could erase the very '
      'signal it is supposed to be scoring';
  END IF;

  SELECT has_table_privilege('ekyc_ocr_app', 'ocr.ocr_risk_flags', 'SELECT')
       OR has_table_privilege('ekyc_ocr_app', 'ocr.ocr_risk_flags', 'INSERT')
       OR has_table_privilege('ekyc_ocr_app', 'ocr.ocr_risk_flags', 'UPDATE')
       OR has_table_privilege('ekyc_ocr_app', 'ocr.ocr_risk_flags', 'DELETE')
    INTO app_has_select;

  IF app_has_select THEN
    RAISE EXCEPTION
      'ekyc_ocr_app must have NO rights on ocr.ocr_risk_flags — recording a reading '
      'is not flagging a case, and a role that could do both could flag a case on its '
      'own initiative';
  END IF;
END $$;
