-- ---------------------------------------------------------------------------
-- The face module's tables — liveness_results and face_match_results.
--
-- The face schema belongs to the WORKER. The face module (task 10.3) lives entirely in
-- ekyc-worker: the schema, its migrations, the providers, and the service.
--
-- WHAT THESE TABLES ARE
--
--   liveness_results      ONE ROW PER LIVENESS ASSESSMENT — what the provider concluded
--                         about whether a person was really there
--   face_match_results    ONE ROW PER FACE COMPARISON — how similar two faces were
--
-- ---------------------------------------------------------------------------
-- WHY THE BIOMETRIC IMAGES ARE NOT STORED HERE
--
-- Because a hash says WHICH image was checked without keeping a second copy of a
-- customer's biometric data in a table a reader might query. The SHA-256 of the
-- captured frame and of the document image are recorded, and the images themselves
-- stay where they were captured.
--
-- So a row is auditable — you can say "this comparison was made between these two
-- images" — without the table becoming a biometric database.
--
-- WHY EVERY ROW CARRIES A PROVIDER NAME AND A MODEL VERSION
--
-- MASTER.md's risk R15: "an OSS or mock result must never be mistaken for a real
-- one". The only way to satisfy that is to record WHO answered and WHAT answered.
-- A row with a blank provider column is indistinguishable from a real one, which is
-- precisely the confusion R15 forbids. Hence the NOT NULL columns, and the CHECK
-- constraint that will not let them be blank.
--
-- WHY A PROVIDER FAILURE IS NOT A ROW AT ALL
--
-- Because a provider failure is a statement about the PLATFORM, not about the
-- customer. A liveness check that AWS throttled was never performed, and recording a
-- row saying "this customer failed a liveness test" would be a false statement about
-- a real person, produced by our vendor's bad day, in the bank's regulatory report.
--
-- A provider failure is retried and is written to the AUDIT trail as a failure, not
-- to these tables as a verdict. These tables hold VERDICTS only.
-- ---------------------------------------------------------------------------

CREATE TABLE face.liveness_results (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),

    -- The tenant. NOT NULL, and the column the RLS policy reads.
    client_id uuid NOT NULL,

    -- The KYC session the capture belongs to.
    session_id uuid NOT NULL,

    -- The case the capture belongs to, if it had one at the time.
    application_id uuid,

    -- The outcome: LIVE | NOT_LIVE | SPOOF_DETECTED.
    --
    -- The three values are different facts. 'NOT_LIVE' says presence was not
    -- established and the remedy is to ask again; 'SPOOF_DETECTED' says a
    -- presentation attack was found and the remedy is to review, not to ask again.
    outcome text NOT NULL,

    -- The reason code, or NULL for a live verdict.
    reason_code text,

    -- The provider's own confidence, 0..1.
    score double precision,

    -- The provider that ran, and its model version.
    provider_name text NOT NULL,
    model_version text NOT NULL,

    -- The SHA-256 of the captured frame that was assessed.
    image_sha256 text NOT NULL,

    -- What the CLIENT MEASURED, as JSON.
    --
    -- The browser measures the challenges and posts the measurements; the provider
    -- decides what they mean. Storing the measurements is what makes the verdict
    -- reconstructable — a liveness result with no evidence behind it is a number
    -- somebody typed.
    client_measurements jsonb,

    -- When the assessment happened.
    created_at timestamptz NOT NULL DEFAULT now(),

    -- THE OUTCOME IS ONE OF THE THREE.
    --
    -- A CHECK constraint is the last line of defence, and this is where it earns its
    -- keep: the rule "a liveness row is one of these three outcomes" is a RULE ABOUT
    -- THE DATA, and a rule about data belongs in the database.
    CONSTRAINT liveness_outcome_valid
        CHECK (outcome IN ('LIVE', 'NOT_LIVE', 'SPOOF_DETECTED')),

    -- THE OUTCOME AND THE REASON CODE MUST AGREE.
    --
    -- This is the correspondence the whole module is built around: a live verdict
    -- has no reason code, and each negative verdict has exactly one. If the mapping
    -- could drift, a row could say "LIVE" with LIVENESS_FAILED beside it, and nobody
    -- reading the table later could tell which one to believe.
    CONSTRAINT liveness_outcome_reason_code
        CHECK (
            (outcome = 'LIVE' AND reason_code IS NULL)
            OR (outcome = 'NOT_LIVE' AND reason_code = 'LIVENESS_FAILED')
            OR (outcome = 'SPOOF_DETECTED' AND reason_code = 'LIVENESS_SPOOF_DETECTED')
        ),

    -- THE SCORE IS A SCORE.
    CONSTRAINT liveness_score_valid
        CHECK (score IS NULL OR (score >= 0 AND score <= 1)),

    -- THE PROVENANCE IS NEVER BLANK.
    --
    -- A result with no provider cannot be told apart from a real one — which is
    -- exactly what R15 forbids. The columns are NOT NULL, and this constraint also
    -- rejects the empty string, which would defeat the NOT NULL alone.
    CONSTRAINT liveness_provider_provenance
        CHECK (provider_name <> '' AND model_version <> '')
);

-- The assessments of one session, newest first.
CREATE INDEX liveness_results_session_idx
    ON face.liveness_results (client_id, session_id, created_at DESC);

-- ---------------------------------------------------------------------------
-- face_match_results — how similar two faces were.
-- ---------------------------------------------------------------------------
CREATE TABLE face.face_match_results (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),

    -- The tenant. NOT NULL, and the column the RLS policy reads.
    client_id uuid NOT NULL,

    -- The KYC session the comparison belongs to.
    session_id uuid NOT NULL,

    -- The case the comparison belongs to, if it had one at the time.
    application_id uuid,

    -- Whether the faces met the threshold.
    matched boolean NOT NULL,

    -- The similarity the provider measured, 0..1.
    similarity double precision NOT NULL,

    -- The threshold the comparison was made against.
    --
    -- Stored WITH the score, because the score alone cannot be re-read later: a
    -- threshold that was right at the time may not be right after a model change,
    -- and a "0.9, below threshold" claim is meaningless without the threshold it was
    -- measured against.
    threshold double precision NOT NULL,

    -- The reason code, or NULL when the faces matched.
    reason_code text,

    -- The provider that ran, and its model version.
    provider_name text NOT NULL,
    model_version text NOT NULL,

    -- The SHA-256 of each of the two images that were compared.
    selfie_sha256 text NOT NULL,
    document_sha256 text NOT NULL,

    -- When the comparison happened.
    created_at timestamptz NOT NULL DEFAULT now(),

    -- THE SIMILARITY AND THE THRESHOLD ARE SCORES.
    CONSTRAINT face_match_similarity_valid
        CHECK (similarity >= 0 AND similarity <= 1),

    CONSTRAINT face_match_threshold_valid
        CHECK (threshold >= 0 AND threshold <= 1),

    -- THE VERDICT AND THE REASON CODE MUST AGREE.
    --
    -- The same correspondence as the liveness table: a match has no reason code and
    -- a non-match has exactly one.
    CONSTRAINT face_match_matched_reason_code
        CHECK (
            (matched AND reason_code IS NULL)
            OR (NOT matched AND reason_code = 'FACE_MATCH_BELOW_THRESHOLD')
        ),

    -- THE VERDICT AND THE SCORE MUST AGREE.
    --
    -- A row saying "did not match" with a similarity of 0.99, or "matched" with a
    -- similarity of 0.10, is a contradiction sitting in the bank's evidence. The
    -- comparison is re-done here from the two numbers that are actually stored, so
    -- the stored verdict is always the verdict the stored score implies.
    CONSTRAINT face_match_score_agrees_with_verdict
        CHECK (
            (matched AND similarity >= threshold)
            OR (NOT matched AND similarity < threshold)
        ),

    -- THE PROVENANCE IS NEVER BLANK.
    CONSTRAINT face_match_provider_provenance
        CHECK (provider_name <> '' AND model_version <> ''),

    -- THE TWO IMAGES ARE DISTINCT.
    --
    -- A face match compares a selfie with a document photograph. If the two hashes
    -- are the same, the same image was compared with itself, and a similarity of 1.0
    -- says nothing about whether the customer is the document's holder.
    CONSTRAINT face_match_distinct_images
        CHECK (selfie_sha256 <> document_sha256)
);

-- The comparisons of one session, newest first.
CREATE INDEX face_match_results_session_idx
    ON face.face_match_results (client_id, session_id, created_at DESC);

-- ---------------------------------------------------------------------------
-- Grants.
--
-- TWO ROLES, AND WHY.
--
-- `ekyc_face_app` is the schema's OWNER and already exists in the infra repo
-- (init/01-schemas.sql). It holds the rights the module needs on its own tables, and
-- it is also the role the migrations run as.
--
-- `ekyc_face_service` is a SEPARATE, LESSER role, for the same reason the screening
-- module has two: the role that administers the tables is not the role the running
-- service uses. Splitting them means a compromise of the service role does not hand
-- over the ability to re-grant or re-own the schema.
--
-- The service role gets SELECT and INSERT and NOTHING ELSE. It cannot UPDATE a
-- liveness row and it cannot DELETE one, because a liveness result is a record of
-- what a provider found about a NAMED PERSON — and a record that can be quietly
-- altered is not a record.
-- ---------------------------------------------------------------------------
GRANT USAGE ON SCHEMA face TO ekyc_face_app;
GRANT SELECT, INSERT ON face.liveness_results TO ekyc_face_app;
GRANT SELECT, INSERT ON face.face_match_results TO ekyc_face_app;

GRANT USAGE ON SCHEMA face TO ekyc_face_service;
GRANT SELECT, INSERT ON face.liveness_results TO ekyc_face_service;
GRANT SELECT, INSERT ON face.face_match_results TO ekyc_face_service;

-- ---------------------------------------------------------------------------
-- Row Level Security.
--
-- In this same file, so the tables and their policies cannot drift apart. The
-- canonical policy, verbatim from MASTER.md §5 Rule 4.
--
-- The FORCE matters: without it the table OWNER bypasses the policy, and the owner
-- is the role the migrations run as — so the escape hatch would be open to the very
-- code that administers the tables.
--
-- The WITH CHECK clause matters too, and it is here for a reason the read-only policy
-- does not cover: a write must not be able to plant a row with SOMEONE ELSE'S
-- client_id. Without WITH CHECK, a role could insert a row naming another tenant and
-- the RLS filter would hide it from its own tenant — a row that exists, cannot be
-- seen, and cannot be deleted by anyone who owns it.
--
-- AND ON THIS TABLE THE LEAK WOULD BE BIOMETRIC DATA, not a screening result. A
-- face-match row across tenants is a statement about a named person's face, and it
-- is the kind of leak that is reported to a regulator rather than merely patched.
-- ---------------------------------------------------------------------------
ALTER TABLE face.liveness_results ENABLE ROW LEVEL SECURITY;
ALTER TABLE face.liveness_results FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON face.liveness_results
    USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid)
    WITH CHECK (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid);

ALTER TABLE face.face_match_results ENABLE ROW LEVEL SECURITY;
ALTER TABLE face.face_match_results FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON face.face_match_results
    USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid)
    WITH CHECK (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid);

-- ---------------------------------------------------------------------------
-- Verify. Do not report success without re-reading the database.
--
-- The checks that matter most are the ones that can fail SILENTLY. An RLS table with
-- the policy created but the FORCE missing lets the table OWNER read every tenant's
-- biometric results — and the owner is the role the migrations run as. A missing
-- grant fails loudly at runtime; a missing FORCE fails quietly, at the wrong time, for
-- the wrong tenant.
-- ---------------------------------------------------------------------------
DO $$
DECLARE
  rls_enabled boolean;
  rls_forced boolean;
  policy_exists boolean;
  check_exists boolean;
  service_has_update boolean;
  service_has_delete boolean;
  table_name text;
  tables text[] := ARRAY['liveness_results', 'face_match_results'];
BEGIN
  FOREACH table_name IN ARRAY tables LOOP
    SELECT c.relrowsecurity INTO rls_enabled
      FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
      WHERE c.relname = table_name AND n.nspname = 'face';

    IF NOT rls_enabled THEN
      RAISE EXCEPTION
        'face.% must have Row Level Security ENABLED — without it every tenant reads '
        'every other tenant''s biometric results', table_name;
    END IF;

    SELECT c.relforcerowsecurity INTO rls_forced
      FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
      WHERE c.relname = table_name AND n.nspname = 'face';

    IF NOT rls_forced THEN
      RAISE EXCEPTION
        'face.% must have Row Level Security FORCED — without FORCE the table owner '
        'bypasses the policy, and the owner is the role the migrations run as',
        table_name;
    END IF;

    SELECT count(*) > 0 INTO policy_exists
      FROM pg_policies
      WHERE schemaname = 'face' AND tablename = table_name
        AND policyname = 'tenant_isolation';

    IF NOT policy_exists THEN
      RAISE EXCEPTION
        'face.% must have the tenant_isolation policy — a table with RLS enabled but no '
        'policy denies EVERY row, which reads as "the biometric data has gone missing"',
        table_name;
    END IF;
  END LOOP;

  -- THE PRODUCT RULES, AS CONSTRAINTS.
  --
  -- Checked here as well as in the table definitions, because the constraints are the
  -- rules and this check is the proof that the rules are in force.
  SELECT count(*) > 0 INTO check_exists
    FROM pg_constraint
    WHERE conname = 'liveness_outcome_reason_code'
      AND conrelid = 'face.liveness_results'::regclass;

  IF NOT check_exists THEN
    RAISE EXCEPTION
      'face.liveness_results must carry the liveness_outcome_reason_code constraint — '
      'a liveness verdict and its reason code must never contradict each other, and the '
      'constraint is where that is guaranteed rather than merely applied';
  END IF;

  SELECT count(*) > 0 INTO check_exists
    FROM pg_constraint
    WHERE conname = 'face_match_score_agrees_with_verdict'
      AND conrelid = 'face.face_match_results'::regclass;

  IF NOT check_exists THEN
    RAISE EXCEPTION
      'face.face_match_results must carry the face_match_score_agrees_with_verdict '
      'constraint — a stored verdict that disagrees with the stored score is a '
      'contradiction in the bank''s own evidence';
  END IF;

  SELECT count(*) > 0 INTO check_exists
    FROM pg_constraint
    WHERE conname = 'face_match_distinct_images'
      AND conrelid = 'face.face_match_results'::regclass;

  IF NOT check_exists THEN
    RAISE EXCEPTION
      'face.face_match_results must carry the face_match_distinct_images constraint — '
      'comparing an image with itself says nothing about whether the customer is the '
      'document''s holder';
  END IF;

  -- THE BIOMETRIC DATA IS APPEND-ONLY.
  --
  -- The service role may INSERT and SELECT and NOTHING ELSE. A liveness result is a
  -- record of what a provider found about a named person, and a record that can be
  -- quietly altered or removed is not a record.
  SELECT has_table_privilege('ekyc_face_service', 'face.liveness_results',
                              'UPDATE') INTO service_has_update;
  IF service_has_update THEN
    RAISE EXCEPTION
      'ekyc_face_service must not hold UPDATE on face.liveness_results — a liveness '
      'result is a record of what a provider found about a named person, and a record '
      'that can be altered is not a record';
  END IF;

  SELECT has_table_privilege('ekyc_face_service', 'face.liveness_results',
                              'DELETE') INTO service_has_delete;
  IF service_has_delete THEN
    RAISE EXCEPTION
      'ekyc_face_service must not hold DELETE on face.liveness_results — a liveness '
      'result must not be removable';
  END IF;

  SELECT has_table_privilege('ekyc_face_service', 'face.face_match_results',
                              'UPDATE') INTO service_has_update;
  IF service_has_update THEN
    RAISE EXCEPTION
      'ekyc_face_service must not hold UPDATE on face.face_match_results — a face-match '
      'result is a record of what a provider found about a named person, and a record '
      'that can be altered is not a record';
  END IF;

  SELECT has_table_privilege('ekyc_face_service', 'face.face_match_results',
                              'DELETE') INTO service_has_delete;
  IF service_has_delete THEN
    RAISE EXCEPTION
      'ekyc_face_service must not hold DELETE on face.face_match_results — a '
      'face-match result must not be removable';
  END IF;
END
$$;
