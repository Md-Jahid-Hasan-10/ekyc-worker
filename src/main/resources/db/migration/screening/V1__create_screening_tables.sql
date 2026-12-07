-- ---------------------------------------------------------------------------
-- The screening module's tables — screening_requests and screening_matches.
--
-- The screening schema belongs to the WORKER. The screening module (task 9.5) lives
-- entirely in ekyc-worker: the schema, its migrations, the provider, and the service.
--
-- WHAT THESE TABLES ARE
--
--   screening_requests   ONE ROW PER SCREENING ATTEMPT — including the ones that were
--                         SKIPPED and never sent to a provider
--   screening_matches    ONE ROW PER MATCH — what was found, against which list entry
--
-- ---------------------------------------------------------------------------
-- WHY A SKIPPED SCREENING IS A ROW
--
-- MASTER.md task 9.5: "If an earlier step in the session already failed, screening is
-- SKIPPED and recorded as skipped rather than run. ... Skipped is a distinct status from
-- run-and-clear."
--
-- The word "distinct" is the whole requirement, and it is a reporting requirement as
-- much as a behavioural one. "We did not screen this customer" and "we screened this
-- customer and found nothing" are DIFFERENT FACTS. A bank reporting its screening
-- coverage to a regulator needs to be able to say how many customers were actually
-- screened and how many were not, and why.
--
-- So a skip leaves a row, with `status = 'SKIPPED'`. And that row has NO provider name
-- and NO model version, because no provider ran. A row claiming a provider produced a
-- screening that never happened would be a false provenance claim on precisely the
-- record that matters most: the record of a customer who was NOT screened.
--
-- WHY THE STATUS COLUMN CARRIES FOUR VALUES AND NOT THREE
--
-- The three OUTCOMES are CLEAR, HIT and POTENTIAL_MATCH — what the provider FOUND. The
-- status column adds SKIPPED, which is not an outcome at all: it says the provider was
-- never asked. Mixing them in one column is deliberate, because a report of "how many
-- screenings were there, and what did they find?" must be answerable from one place,
-- and splitting the skip into a separate table would make that question a UNION.
-- ---------------------------------------------------------------------------

CREATE TABLE screening.screening_requests (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),

    -- The tenant. NOT NULL, and the column the RLS policy reads.
    client_id uuid NOT NULL,

    -- The KYC session the screening belongs to.
    session_id uuid NOT NULL,

    -- The case the screening belongs to, if it had one at the time.
    application_id uuid,

    -- The name that was screened.
    --
    -- It is stored on the row EVEN WHEN THE SCREENING WAS SKIPPED, because the row is
    -- the record of what was about to happen and did not. A skip that stored no name
    -- would be a row about nothing.
    full_name text NOT NULL,

    -- The status: SKIPPED | CLEAR | HIT | POTENTIAL_MATCH.
    status text NOT NULL,

    -- The provider that ran, and its model version.
    --
    -- NULLABLE, and null on a skipped screening, because no provider ran. These two
    -- columns are what MASTER.md's R15 is about: "the provider records the provider
    -- name and model version on every result — an OSS or mock result must never be
    -- mistaken for a real one". A stored screening always says which engine produced
    -- it.
    provider_name text,

    -- The provider's model version.
    model_version text,

    -- The status the screening RECOMMENDS the case goes to.
    --
    -- 'PENDING_MAKER' for a hit or a potential match, and NEVER 'REJECTED'. That is
    -- MASTER.md's core product rule: "a HIT NEVER auto-rejects. It routes to a human
    -- review with the match attached."
    --
    -- It is a RECOMMENDATION and not the case's status, because the case's status
    -- belongs to the workflow module (task 9.1/9.2), which does not exist yet. The
    -- screening module says "this case needs a human"; the workflow module acts.
    recommended_status text,

    -- Why the screening was skipped, when it was.
    --
    -- 'PRIOR_STEP_FAILURE' — an earlier step in the session failed, so the customer's
    -- name was never sent to a provider.
    -- 'POLICY' — the tenant's screening policy did not call for screening this case.
    skip_reason text,

    -- The provider's result, as JSON, in the provider's own shape.
    provider_result jsonb,

    -- When the screening happened, or was skipped.
    created_at timestamptz NOT NULL DEFAULT now(),

    -- WHY THE STATUS IS CHECKED AGAINST FOUR VALUES.
    --
    -- A CHECK constraint is the last line of defence, and this is where it earns its
    -- keep: the rule "a screening row is never REJECTED" is a RULE ABOUT THE DATA, and
    -- a rule about data belongs in the database. The service cannot write a REJECTED
    -- status, and the database refuses one even if something else tries.
    CONSTRAINT screening_status_valid
        CHECK (status IN ('SKIPPED', 'CLEAR', 'HIT', 'POTENTIAL_MATCH')),

    -- A SCREENING IS NEVER A REJECTION.
    --
    -- The rule that a screening hit must never auto-reject, expressed as a constraint
    -- on the row rather than as a rule in a Java method. The Java method is where the
    -- rule is APPLIED; this is where it is GUARANTEED.
    --
    -- A skipped screening carries the case's existing status, which is why the check
    -- is written against the SCREENING statuses and not against 'REJECTED' outright: a
    -- case that was already rejected for another reason keeps that status, and this
    -- table does not say otherwise.
    CONSTRAINT screening_never_rejects
        CHECK (recommended_status IS NULL OR recommended_status <> 'REJECTED'),

    -- A SKIPPED SCREENING HAS NO PROVIDER, AND A COMPLETED ONE HAS ONE.
    --
    -- This makes the two states impossible to confuse at the storage layer. A row that
    -- says it was skipped but names a provider is claiming a provenance it does not
    -- have, and a row that says it was screened but names no provider cannot be
    -- attributed to anything — including, importantly, to a MOCK provider.
    CONSTRAINT screening_provider_provenance
        CHECK (
            (status = 'SKIPPED' AND provider_name IS NULL AND model_version IS NULL)
            OR (status <> 'SKIPPED' AND provider_name IS NOT NULL AND model_version IS NOT NULL)
        )
);

-- The name is screened against, so an index on it answers "who was screened under this
-- name" — which is what a bank asks when a sanctions list entry is added tomorrow and
-- the bank wants to know who it would have caught.
CREATE INDEX screening_requests_full_name_idx
    ON screening.screening_requests (full_name);

-- The case's own screenings, newest first.
CREATE INDEX screening_requests_session_idx
    ON screening.screening_requests (client_id, session_id, created_at DESC);

-- ---------------------------------------------------------------------------
-- screening_matches — what was found.
--
-- ONE ROW PER MATCH, because a name can be on more than one list. A reviewer needs to
-- see all of it, and a report that counted only the first match would understate how
-- many lists the name appears on.
-- ---------------------------------------------------------------------------
CREATE TABLE screening.screening_matches (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),

    -- The tenant. NOT NULL, and the column the RLS policy reads.
    client_id uuid NOT NULL,

    -- The screening request the match belongs to.
    request_id uuid NOT NULL REFERENCES screening.screening_requests (id) ON DELETE CASCADE,

    -- Which list the match came from: PEP | SANCTIONS | ADVERSE_MEDIA.
    category text NOT NULL,

    -- The name on the list entry, which may differ from the name that was screened.
    matched_name text NOT NULL,

    -- The provider's own detail about the match, if it gave one.
    details text,

    -- The provider's confidence in the match, on whatever scale the provider uses.
    strength double precision,

    created_at timestamptz NOT NULL DEFAULT now(),

    -- The category is one of the three MASTER.md names.
    CONSTRAINT screening_match_category_valid
        CHECK (category IN ('PEP', 'SANCTIONS', 'ADVERSE_MEDIA')),

    -- The strength is a score, so it is between 0 and 1.
    CONSTRAINT screening_match_strength_valid
        CHECK (strength IS NULL OR (strength >= 0 AND strength <= 1))
);

-- The matches of one screening.
CREATE INDEX screening_matches_request_idx
    ON screening.screening_matches (client_id, request_id);

-- ---------------------------------------------------------------------------
-- Grants.
--
-- TWO ROLES, AND WHY.
--
-- `ekyc_screening_app` is the schema's OWNER and already exists in the infra repo
-- (init/01-schemas.sql). It holds the rights the module needs on its own tables, and
-- it is also the role the migrations run as.
--
-- `ekyc_screening_service` is a SEPARATE, LESSER role, for the same reason the risk
-- module has two: the role that administers the tables is not the role the running
-- service uses. Splitting them means a compromise of the service role does not hand
-- over the ability to re-grant or re-own the schema.
--
-- The service role gets SELECT and INSERT and NOTHING ELSE. It cannot UPDATE a
-- screening row and it cannot DELETE one, because a screening result is a record of
-- what a provider found about a named person — and a record that can be quietly
-- altered is not a record.
-- ---------------------------------------------------------------------------
GRANT USAGE ON SCHEMA screening TO ekyc_screening_app;
GRANT SELECT, INSERT ON screening.screening_requests TO ekyc_screening_app;
GRANT SELECT, INSERT ON screening.screening_matches TO ekyc_screening_app;

GRANT USAGE ON SCHEMA screening TO ekyc_screening_service;
GRANT SELECT, INSERT ON screening.screening_requests TO ekyc_screening_service;
GRANT SELECT, INSERT ON screening.screening_matches TO ekyc_screening_service;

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
-- ---------------------------------------------------------------------------
ALTER TABLE screening.screening_requests ENABLE ROW LEVEL SECURITY;
ALTER TABLE screening.screening_requests FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON screening.screening_requests
    USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid)
    WITH CHECK (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid);

ALTER TABLE screening.screening_matches ENABLE ROW LEVEL SECURITY;
ALTER TABLE screening.screening_matches FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON screening.screening_matches
    USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid)
    WITH CHECK (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid);

-- ---------------------------------------------------------------------------
-- Verify. Do not report success without re-reading the database.
--
-- The checks that matter most are the ones that can fail SILENTLY. An RLS table with
-- the policy created but the FORCE missing lets the table OWNER read every tenant's
-- screening results — and the owner is the role the migrations run as. A missing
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
  tables text[] := ARRAY['screening_requests', 'screening_matches'];
BEGIN
  FOREACH table_name IN ARRAY tables LOOP
    SELECT c.relrowsecurity INTO rls_enabled
      FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
      WHERE c.relname = table_name AND n.nspname = 'screening';

    IF NOT rls_enabled THEN
      RAISE EXCEPTION
        'screening.% must have Row Level Security ENABLED — without it every tenant reads '
        'every other tenant''s screening data', table_name;
    END IF;

    SELECT c.relforcerowsecurity INTO rls_forced
      FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
      WHERE c.relname = table_name AND n.nspname = 'screening';

    IF NOT rls_forced THEN
      RAISE EXCEPTION
        'screening.% must have Row Level Security FORCED — without FORCE the table owner '
        'bypasses the policy, and the owner is the role the migrations run as',
        table_name;
    END IF;

    SELECT count(*) > 0 INTO policy_exists
      FROM pg_policies
      WHERE schemaname = 'screening' AND tablename = table_name
        AND policyname = 'tenant_isolation';

    IF NOT policy_exists THEN
      RAISE EXCEPTION
        'screening.% must have the tenant_isolation policy — a table with RLS enabled but no '
        'policy denies EVERY row, which reads as "the screening data has gone missing"',
        table_name;
    END IF;
  END LOOP;

  -- THE PRODUCT RULE, AS A CONSTRAINT.
  --
  -- Checked here as well as in the table definition, because the constraint is the rule
  -- and this check is the proof that the rule is in force. A screening row must never
  -- carry a REJECTED recommendation.
  SELECT count(*) > 0 INTO check_exists
    FROM pg_constraint
    WHERE conname = 'screening_never_rejects'
      AND conrelid = 'screening.screening_requests'::regclass;

  IF NOT check_exists THEN
    RAISE EXCEPTION
      'screening.screening_requests must carry the screening_never_rejects constraint — '
      'a screening hit must never auto-reject, and the constraint is where that rule is '
      'guaranteed rather than merely applied';
  END IF;

  -- THE SCREENING DATA IS APPEND-ONLY.
  --
  -- The service role may INSERT and SELECT and NOTHING ELSE. A screening result is a
  -- record of what a provider found about a named person, and a record that can be
  -- quietly altered or removed is not a record.
  SELECT has_table_privilege('ekyc_screening_service', 'screening.screening_requests',
                              'UPDATE') INTO service_has_update;
  IF service_has_update THEN
    RAISE EXCEPTION
      'ekyc_screening_service must not hold UPDATE on screening.screening_requests — a '
      'screening result is a record of what a provider found about a named person, and '
      'a record that can be altered is not a record';
  END IF;

  SELECT has_table_privilege('ekyc_screening_service', 'screening.screening_requests',
                              'DELETE') INTO service_has_delete;
  IF service_has_delete THEN
    RAISE EXCEPTION
      'ekyc_screening_service must not hold DELETE on screening.screening_requests — a '
      'screening result must not be removable';
  END IF;
END
$$;
