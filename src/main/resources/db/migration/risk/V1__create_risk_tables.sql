-- ---------------------------------------------------------------------------
-- The risk module's tables — factors, weights, thresholds, results, overrides.
--
-- The risk schema belongs to the WORKER. The risk module (task 9.4) lives entirely
-- in ekyc-worker: the schema, its migrations, the engine and the services.
--
-- WHAT THESE TABLES ARE
--
--   risk_factors      WHAT is measured — the factor catalogue, per tenant
--   risk_weights      HOW MUCH it counts — versioned, per tenant
--   risk_thresholds   WHERE the bands start — versioned, per tenant
--   risk_results      WHAT THE ENGINE COMPUTED — one row per evaluation
--   risk_overrides    WHAT A HUMAN DECIDED INSTEAD — one row per override
--
-- The split between the catalogue and the weights is the point. A factor says what
-- it is; a weight says how much it counts; and the weight CHANGES while the factor
-- does not. Putting the weight on the factor row would mean that changing a weight
-- rewrites the factor, and a result computed six months ago could no longer be
-- reproduced.
--
-- WHY THE WEIGHTS AND THRESHOLDS ARE VERSIONED
--
-- "the weights and thresholds are PER TENANT and VERSIONED. A change creates a new
-- version; past results keep the version they were computed with. This is what makes
-- the risk decision auditable months later." — task 9.4
--
-- So a version is a PROMISE: "these are the weights that were in force". A weight or
-- a threshold row is therefore IMMUTABLE once written. There is no UPDATE path for
-- them, and the rows carry no "updated_at" — because "when was this last changed"
-- is not a question a versioned row can answer honestly. To change a weight, you
-- write a NEW version.
--
-- WHY THERE IS ONE VERSION NUMBER FOR BOTH THE WEIGHTS AND THE THRESHOLDS
--
-- A stored result must resolve to exactly ONE configuration. If the weights were
-- versioned separately from the thresholds, a result would have to carry two version
-- numbers and the pairing between them would be ambiguous. One version for the whole
-- risk policy means one number on the result row, and it identifies the pair.
--
-- WHY THE RESULTS ARE APPEND-ONLY
--
-- A result row is the record of what the engine computed, at a version, at a moment.
-- Rewriting one would let a result be re-derived to say something else, and the
-- `factors_snapshot` — which exists so the result can be reconstructed exactly —
-- would become a decoration. The tamper-evidence of the audit trail depends on the
-- same property: what was decided is what is recorded.
--
-- WHY THE OVERRIDES ARE A SEPARATE TABLE AND NOT A COLUMN ON THE RESULTS
--
-- Because a result is a record of what the ENGINE computed, and an override is a
-- record of what a HUMAN decided about it. Overwriting the result's grade would
-- destroy the first and leave only the second, and then nobody could tell whether
-- the engine had said HIGH and was overruled, or had never said anything at all.
--
-- So the override row carries the ORIGINAL score and grade alongside the override
-- value, plus the reason and who did it. Task 9.4 requires all four, and a silent
-- override is unacceptable in a regulated product.
--
-- WHY THE OVERRIDE CANNOT REMOVE A HUMAN-REVIEW REQUIREMENT
--
-- The engine's HIGH grade forced review. The override records what the Maker
-- decided, but it does not rewrite the result, so the result still says HIGH, and
-- the review requirement still stands. A Maker overriding a HIGH down to LOW is
-- exactly the act a regulator looks for, and it must not be able to erase the fact
-- that the engine said HIGH.
-- ---------------------------------------------------------------------------

-- ---------------------------------------------------------------------------
-- risk_factors — the factor catalogue, per tenant.
--
-- APPEND-ONLY in spirit: `active` retires a factor rather than deleting it, so a
-- stored snapshot that names a retired factor still resolves.
-- ---------------------------------------------------------------------------
CREATE TABLE risk.risk_factors (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),

    -- The tenant. NOT NULL, and the column the RLS policy reads.
    client_id uuid NOT NULL,

    -- The factor's code — the key the weights and the engine match on.
    -- NOT NULL and NOT BLANK: a factor without a code cannot be weighted, and an
    -- unweightable factor in the catalogue is a factor nobody can use.
    factor_code text NOT NULL CHECK (length(trim(factor_code)) > 0),

    -- What KIND of factor it is — whether the platform derives it or a Maker
    -- completes it. The engine does not branch on this, but the caller does, and
    -- the difference decides which factors are missing at a PROVISIONAL evaluation.
    factor_type text NOT NULL CHECK (length(trim(factor_type)) > 0),

    -- What the factor measures. Nullable — a factor with no description is still
    -- a factor.
    description text,

    -- Whether the platform derives the value, or a Maker must complete it.
    auto_calculated boolean NOT NULL DEFAULT TRUE,

    -- The catalogue version this factor belongs to.
    version integer NOT NULL DEFAULT 1 CHECK (version >= 1),

    -- Whether the factor is in use. Retiring a factor sets this to FALSE; it never
    -- deletes the row, because a stored snapshot may still name it.
    active boolean NOT NULL DEFAULT TRUE,

    created_at timestamptz NOT NULL DEFAULT now()
);

-- The catalogue's read: "this tenant's active factors".
CREATE INDEX idx_risk_factors_client_active
    ON risk.risk_factors (client_id, active);

-- The uniqueness that makes the catalogue a catalogue: one active definition of a
-- factor code per tenant. WITHOUT this, two rows could claim the same code with
-- different weights, and which one the engine used would depend on the query plan.
--
-- The partial form is what makes RETIRING work: the same code may appear again in a
-- later version, so the uniqueness is over the ACTIVE rows only.
CREATE UNIQUE INDEX uq_risk_factors_client_code_active
    ON risk.risk_factors (client_id, factor_code)
    WHERE active;

-- ---------------------------------------------------------------------------
-- risk_config_versions — WHICH VERSION IS IN FORCE, per tenant.
--
-- WHY THIS TABLE EXISTS AT ALL, AND WHY IT IS THE MOST IMPORTANT ONE HERE.
--
-- "The tenant's CURRENT weights are the active version" — and a version is not one
-- row. A version is a SET of weight rows and a SET of threshold rows, and a version
-- with three bands has three threshold rows in it.
--
-- So the "which version is in force" flag cannot live on the weight or threshold
-- rows without a false constraint. It was tried there first, and it is wrong twice
-- over:
--
--   - a partial unique index on (client_id) WHERE active would cap the tenant at ONE
--     active ROW, so a version with two factors could never be activated at all; and
--   - a partial unique index on (client_id, version) WHERE active would cap the
--     tenant at one active ROW PER VERSION, so a three-band version would still fail.
--
-- Both fail at activation time with a duplicate-key error, and both fail for the
-- same reason: the flag is a property of a VERSION, and it was being stored on the
-- version's ROWS.
--
-- So it is stored on a row that IS the version: one row per (client_id, version).
-- Now the invariant is expressible exactly —
--
--   CREATE UNIQUE INDEX ... ON risk.risk_config_versions (client_id) WHERE active
--
-- which says "at most one active VERSION per tenant", and says it correctly however
-- many rows that version has.
--
-- This table is also where the version's PROMISES live: the engine version that
-- computed against it, and when it was written. The weight and threshold rows stay
-- purely immutable — not one of them is ever updated, so "the rows a version
-- promised" cannot drift.
-- ---------------------------------------------------------------------------
CREATE TABLE risk.risk_config_versions (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),

    -- The tenant.
    client_id uuid NOT NULL,

    -- The version number. ONE number for the whole risk policy — the weights AND the
    -- bands — so a stored result resolves to exactly one configuration.
    version integer NOT NULL CHECK (version >= 1),

    -- Whether this version is the one in force.
    active boolean NOT NULL DEFAULT FALSE,

    -- The engine that computed against this version. Recorded ON THE VERSION, not
    -- only on the result, so a version names the engine that interpreted it.
    engine_version text NOT NULL,

    created_at timestamptz NOT NULL DEFAULT now(),

    -- One row per version. Without this, a version could be written twice and the
    -- "one active version" guarantee would be ambiguous.
    CONSTRAINT uq_risk_config_versions_client_version
        UNIQUE (client_id, version)
);

-- THE INVARIANT. At most ONE active version per tenant — expressible now, because
-- a version is one row here.
CREATE UNIQUE INDEX uq_risk_config_versions_one_active
    ON risk.risk_config_versions (client_id)
    WHERE active;

-- The read: "this tenant's active version".
CREATE INDEX idx_risk_config_versions_client_active
    ON risk.risk_config_versions (client_id, active);

-- ---------------------------------------------------------------------------
-- risk_weights — HOW MUCH each factor counts, at a version, per tenant.
--
-- IMMUTABLE once written. There is no UPDATE, and the role that writes them has no
-- UPDATE privilege. To change a weight, write a new version.
-- ---------------------------------------------------------------------------
CREATE TABLE risk.risk_weights (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),

    -- The tenant.
    client_id uuid NOT NULL,

    -- The version this weight belongs to. One version covers the weights AND the
    -- thresholds, so a result resolves to exactly one configuration.
    version integer NOT NULL CHECK (version >= 1),

    -- The factor this weight is for.
    factor_code text NOT NULL CHECK (length(trim(factor_code)) > 0),

    -- The weight itself, as a proportion of the score.
    --
    -- CHECK (weight >= 0 AND weight <= 1): the weights are proportions of a score
    -- that runs 0..100, so a weight above 1 would let one factor contribute more
    -- than the whole score, and the sum of the weights of a version would no longer
    -- be interpretable.
    weight numeric(6, 4) NOT NULL CHECK (weight >= 0 AND weight <= 1),

    created_at timestamptz NOT NULL DEFAULT now(),

    -- One weight per factor per version. Without this, a version could hold two
    -- weights for the same factor and the engine's result would depend on which
    -- row the query returned first.
    CONSTRAINT uq_risk_weights_client_version_code
        UNIQUE (client_id, version, factor_code)
);

-- The read: "this version's weights".
CREATE INDEX idx_risk_weights_client_version
    ON risk.risk_weights (client_id, version);

-- There is NO `active` flag here and NO partial unique index, and that is deliberate.
-- "Which version is in force" is a property of the VERSION, and it lives on
-- risk.risk_config_versions. Keeping it off the weight rows is what makes these rows
-- purely immutable — there is no column on them that anything is allowed to change.

-- ---------------------------------------------------------------------------
-- risk_thresholds — WHERE the bands start, at a version, per tenant.
--
-- IMMUTABLE once written, for the same reason as the weights.
-- ---------------------------------------------------------------------------
CREATE TABLE risk.risk_thresholds (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),

    -- The tenant.
    client_id uuid NOT NULL,

    -- The version. The SAME version number as the weights'.
    version integer NOT NULL CHECK (version >= 1),

    -- The band's name, as the tenant named it.
    band text NOT NULL CHECK (length(trim(band)) > 0),

    -- The grade a score in this band gets: LOW, MEDIUM or HIGH.
    --
    -- The CHECK is a LIST, not a foreign key to a lookup table: the platform has
    -- exactly three grades, they are named in the code, and a lookup table for three
    -- values would be a table that could be edited to contain a fourth.
    grade text NOT NULL CHECK (grade IN ('LOW', 'MEDIUM', 'HIGH')),

    -- The band's floor, on the 0..100 score scale.
    --
    -- CHECK (minimum_score >= 0 AND minimum_score <= 100): a floor outside the
    -- score's range would make some scores unreachable or every score reachable.
    minimum_score numeric(6, 2) NOT NULL CHECK (minimum_score >= 0 AND minimum_score <= 100),

    created_at timestamptz NOT NULL DEFAULT now(),

    -- One band per version. The band NAME is what the version promises to contain,
    -- so it cannot appear twice in the same version.
    CONSTRAINT uq_risk_thresholds_client_version_band
        UNIQUE (client_id, version, band)
);

-- The read: "this version's thresholds, lowest band first".
CREATE INDEX idx_risk_thresholds_client_version
    ON risk.risk_thresholds (client_id, version, minimum_score);

-- No `active` flag here either — see risk.risk_config_versions for why the "in force"
-- flag lives on the version, not on the version's rows.

-- ---------------------------------------------------------------------------
-- risk_results — WHAT THE ENGINE COMPUTED.
--
-- APPEND-ONLY. A PROVISIONAL result and a FINAL result for the same case are two
-- rows, and neither replaces the other.
-- ---------------------------------------------------------------------------
CREATE TABLE risk.risk_results (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),

    -- The tenant.
    client_id uuid NOT NULL,

    -- The case, if it has one.
    application_id uuid,

    -- The KYC SESSION the case belongs to, if it has one.
    --
    -- WHY THIS IS HERE AND NOT JUST THE APPLICATION. The APPLICATION and the SESSION
    -- are different identifiers: the application is the case as the reviewer sees it,
    -- and the session is the document-reading journey it came from. The risk module
    -- needs the SESSION, because the correction signal — scenario #15's
    -- CRITICAL_FIELD_CORRECTED factor — is raised against the session: the OCR
    -- module's flag table carries session_id and no application_id.
    --
    -- WHY IT IS RECORDED AND NOT JUST USED. The result's promise is that it can be
    -- reconstructed months later. A factor snapshot says WHAT the engine saw; this
    -- says WHICH reading it was a reading OF. Without it, a stored result cannot be
    -- traced back to the document reading that produced it, and the question "which
    -- original OCR value was this score computed against?" — scenario #15's
    -- "the OCR value is what the risk scoring sees" — has no answer.
    session_id uuid,

    -- PROVISIONAL (at submission) or FINAL (at Maker completion).
    --
    -- NOT NULL, and CHECKed against the two values, because a result whose
    -- evaluation type is missing cannot be told from a final result by anything
    -- else — and telling a provisional score from a final one is the whole reason
    -- this column exists.
    evaluation_type text NOT NULL CHECK (evaluation_type IN ('PROVISIONAL', 'FINAL')),

    -- The score, on 0..100.
    score numeric(6, 2) NOT NULL CHECK (score >= 0 AND score <= 100),

    -- The grade: LOW, MEDIUM or HIGH.
    grade text NOT NULL CHECK (grade IN ('LOW', 'MEDIUM', 'HIGH')),

    -- WHAT THE ENGINE SAW: the factor codes and their values, the factors that were
    -- missing, and the total weight it divided by.
    --
    -- NOT NULL, and NOT NULL-able to empty — the snapshot is what makes the result
    -- reconstructible. A result with no snapshot is a number nobody can explain.
    factors_snapshot jsonb NOT NULL,

    -- Which engine computed it. The tenant can bump its risk version; the engine
    -- version says which CODE did the arithmetic.
    engine_version text NOT NULL CHECK (length(trim(engine_version)) > 0),

    -- The risk configuration version in force when it was computed.
    --
    -- NOT NULL, and CHECKed to be at least 1, because a result computed against no
    -- versioned configuration cannot be reconstructed: there is no configuration to
    -- go back to. A result with version 0 is a defect, and the constraint says so.
    risk_config_version integer NOT NULL CHECK (risk_config_version >= 1),

    -- WHEN the engine computed it.
    evaluated_at timestamptz NOT NULL DEFAULT now(),

    created_at timestamptz NOT NULL DEFAULT now()
);

-- The read: "this tenant's results for a case, newest first" — the reviewer page's
-- query, and the one that shows a provisional score next to a final one.
CREATE INDEX idx_risk_results_client_application
    ON risk.risk_results (client_id, application_id, evaluated_at DESC);

-- The read: "this tenant's results of a given evaluation type".
CREATE INDEX idx_risk_results_client_type
    ON risk.risk_results (client_id, evaluation_type);

-- The read: "this tenant's results for a session" — the journey's decision trail,
-- asked by SESSION because that is how the correction flag is keyed, and asked by
-- the risk module when it wants to know what was scored against which reading.
CREATE INDEX idx_risk_results_client_session
    ON risk.risk_results (client_id, session_id, evaluated_at DESC);

-- ---------------------------------------------------------------------------
-- risk_overrides — WHAT A HUMAN DECIDED INSTEAD.
--
-- The original score and grade are here, alongside the override value, the reason
-- and the actor. Task 9.4 requires all four.
-- ---------------------------------------------------------------------------
CREATE TABLE risk.risk_overrides (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),

    -- The tenant.
    client_id uuid NOT NULL,

    -- The result being overridden. NOT NULL — an override with no result is an
    -- override of nothing.
    result_id uuid NOT NULL,

    -- The score the ENGINE computed. NOT NULL, because "the engine said something
    -- else and we overrode it" is only meaningful if the engine's number is kept.
    original_score numeric(6, 2) NOT NULL CHECK (original_score >= 0 AND original_score <= 100),

    -- The grade the ENGINE computed.
    original_grade text NOT NULL CHECK (original_grade IN ('LOW', 'MEDIUM', 'HIGH')),

    -- The grade the Maker decided instead.
    override_grade text NOT NULL CHECK (override_grade IN ('LOW', 'MEDIUM', 'HIGH')),

    -- WHY. NOT NULL and NOT BLANK.
    --
    -- The CHECK is what makes this column load-bearing: the reason is not optional
    -- at the database level, so a caller that forgets to supply one gets an error
    -- rather than an unattributable decision sitting in the table.
    reason text NOT NULL CHECK (length(trim(reason)) > 0),

    -- WHO. NOT NULL — an unattributable override cannot be audited.
    overridden_by uuid NOT NULL,

    -- WHEN.
    overridden_at timestamptz NOT NULL DEFAULT now(),

    created_at timestamptz NOT NULL DEFAULT now()
);

-- The read: "this result's overrides, oldest first".
CREATE INDEX idx_risk_overrides_client_result
    ON risk.risk_overrides (client_id, result_id, overridden_at);

-- ---------------------------------------------------------------------------
-- Grants.
--
-- TWO ROLES, BECAUSE EVALUATING A CASE AND OVERRIDING A HUMAN DECISION ABOUT IT ARE
-- DIFFERENT POWERS.
--
--   ekyc_risk_app       the READER — the factor catalogue, the weights, the
--                       thresholds. SELECT only. It may NOT insert a result and it
--                       may NOT insert an override.
--
--   ekyc_risk_service   the EVALUATOR — SELECT on the configuration, plus INSERT on
--                       the results and the overrides.
--
-- WHY THE READER MAY NOT EVALUATE. A role that could compute a score AND record an
-- override on its own initiative could change a customer's risk grade without anybody
-- having decided anything — and the override record exists precisely so that a human
-- decision is attributable, so a machine-written override stamped MAKER would be a
-- lie.
--
-- NEITHER ROLE MAY UPDATE OR DELETE THE CONTENT OF ANY OF THESE TABLES:
--
--   - a weight that could be edited would break the promise a version makes;
--   - a threshold that could be edited would do the same;
--   - a result that could be rewritten would make the stored factors_snapshot a
--     decoration, and would let a HIGH result be quietly turned into a LOW one; and
--   - an override that could be deleted is an override nobody made.
--
-- So the module appends and reads, and it never edits or erases.
--
-- ---------------------------------------------------------------------------
-- THE ONE EXCEPTION, AND WHY IT IS SAFE: THE `active` FLAG.
--
-- Activating a version means flipping `active` — one version's rows become the rows
-- in force, and the previous version's rows are retired. That IS an UPDATE, so a
-- blanket "no UPDATE anywhere" would make activation impossible.
--
-- So the grant is COLUMN-LEVEL, and only on `active`. The evaluator may set a row's
-- `active` flag and nothing else. It cannot rewrite a weight's value, a threshold's
-- floor, a result's score or grade, or an override's reason — because it holds no
-- UPDATE privilege on those columns at all.
--
-- This is the distinction the design already draws, and the distinction that matters:
-- the PROMISE a version makes is about its CONTENT ("these are the weights that were
-- in force"). Retiring a version is not rewriting it — the rows stay exactly as they
-- were written, and the stored result still resolves to them. The `active` flag says
-- which version is in force NOW; it does not change what any version said.
--
-- `risk_factors` gets the same grant, because a retired factor is retired the same
-- way. `risk_results` and `risk_overrides` do NOT get it at all: a stored decision
-- and the record of a human overriding it are both permanently true, and neither has
-- an "in force" notion.
--
-- `ekyc_risk_app`, the READER, gets no UPDATE on anything. Reading a configuration is
-- not administering it.
-- ---------------------------------------------------------------------------
GRANT USAGE ON SCHEMA risk TO ekyc_risk_app;
GRANT SELECT ON risk.risk_factors TO ekyc_risk_app;
GRANT SELECT ON risk.risk_weights TO ekyc_risk_app;
GRANT SELECT ON risk.risk_thresholds TO ekyc_risk_app;
GRANT SELECT ON risk.risk_config_versions TO ekyc_risk_app;

GRANT USAGE ON SCHEMA risk TO ekyc_risk_service;
GRANT SELECT, INSERT ON risk.risk_factors TO ekyc_risk_service;
GRANT SELECT, INSERT ON risk.risk_weights TO ekyc_risk_service;
GRANT SELECT, INSERT ON risk.risk_thresholds TO ekyc_risk_service;
GRANT SELECT, INSERT ON risk.risk_config_versions TO ekyc_risk_service;
GRANT SELECT, INSERT ON risk.risk_results TO ekyc_risk_service;
GRANT SELECT, INSERT ON risk.risk_overrides TO ekyc_risk_service;

-- The retirement flag, and ONLY it.
GRANT UPDATE (active) ON risk.risk_factors TO ekyc_risk_service;
GRANT UPDATE (active) ON risk.risk_config_versions TO ekyc_risk_service;

-- ---------------------------------------------------------------------------
-- Row Level Security.
--
-- In this same file, so the tables and their policies cannot drift apart. The
-- canonical policy, verbatim from MASTER.md §5 Rule 4.
--
-- The FORCE matters: without it the table OWNER bypasses the policy, and the owner
-- is the role the migrations run as — so the escape hatch would be open to the very
-- code that administers the tables.
-- ---------------------------------------------------------------------------
ALTER TABLE risk.risk_factors ENABLE ROW LEVEL SECURITY;
ALTER TABLE risk.risk_factors FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON risk.risk_factors
    USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid);

ALTER TABLE risk.risk_config_versions ENABLE ROW LEVEL SECURITY;
ALTER TABLE risk.risk_config_versions FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON risk.risk_config_versions
    USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid);

ALTER TABLE risk.risk_weights ENABLE ROW LEVEL SECURITY;
ALTER TABLE risk.risk_weights FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON risk.risk_weights
    USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid);

ALTER TABLE risk.risk_thresholds ENABLE ROW LEVEL SECURITY;
ALTER TABLE risk.risk_thresholds FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON risk.risk_thresholds
    USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid);

ALTER TABLE risk.risk_results ENABLE ROW LEVEL SECURITY;
ALTER TABLE risk.risk_results FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON risk.risk_results
    USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid);

ALTER TABLE risk.risk_overrides ENABLE ROW LEVEL SECURITY;
ALTER TABLE risk.risk_overrides FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON risk.risk_overrides
    USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid);

-- ---------------------------------------------------------------------------
-- Verify. Do not report success without re-reading the database.
--
-- The checks that matter most are the ones that can fail SILENTLY. An RLS table with
-- the policy created but the FORCE missing lets the table OWNER read every tenant's
-- risk results — and the owner is the role the migrations run as. A missing grant
-- fails loudly at runtime; a missing FORCE fails quietly, at the wrong time, for the
-- wrong tenant.
-- ---------------------------------------------------------------------------
DO $$
DECLARE
  rls_enabled boolean;
  rls_forced boolean;
  policy_exists boolean;
  role_has_update boolean;
  role_has_active_update boolean;
  role_has_delete boolean;
  reader_has_insert boolean;
  table_name text;
  content_column text;
  content_columns text[];
  tables text[] := ARRAY[
      'risk_factors', 'risk_weights', 'risk_thresholds', 'risk_config_versions',
      'risk_results', 'risk_overrides'];
BEGIN
  FOREACH table_name IN ARRAY tables LOOP
    SELECT c.relrowsecurity INTO rls_enabled
      FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
      WHERE c.relname = table_name AND n.nspname = 'risk';

    IF NOT rls_enabled THEN
      RAISE EXCEPTION
        'risk.% must have Row Level Security ENABLED — without it every tenant reads '
        'every other tenant''s risk data', table_name;
    END IF;

    SELECT c.relforcerowsecurity INTO rls_forced
      FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
      WHERE c.relname = table_name AND n.nspname = 'risk';

    IF NOT rls_forced THEN
      RAISE EXCEPTION
        'risk.% must have Row Level Security FORCED — without FORCE the table owner '
        'bypasses the policy, and the owner is the role the migrations run as',
        table_name;
    END IF;

    SELECT count(*) > 0 INTO policy_exists
      FROM pg_policies
      WHERE schemaname = 'risk' AND tablename = table_name
        AND policyname = 'tenant_isolation';

    IF NOT policy_exists THEN
      RAISE EXCEPTION
        'risk.% must have the tenant_isolation policy — a table with RLS enabled but no '
        'policy denies EVERY row, which reads as "the risk data has gone missing"',
        table_name;
    END IF;

    -- The risk data is append-only. A weight that can be edited breaks the promise a
    -- version makes; a result that can be rewritten lets a HIGH result be quietly
    -- turned into a LOW one. NEITHER role may do either.
    --
    -- THE CHECK IS COLUMN-AWARE, AND THAT IS THE POINT. `has_table_privilege(...,
    -- 'UPDATE')` is TRUE for a COLUMN-level grant too — so a check written the naive
    -- way would either fail on the legitimate `active` grant, or (worse, and the trap
    -- this replaces) would be "fixed" by dropping the `active` grant and leaving
    -- activation broken.
    --
    -- What must be forbidden is UPDATE on the COLUMNS THAT CARRY THE CONTENT:
    -- `weight`, `minimum_score`, `score`, `grade`, `factors_snapshot`, `reason`,
    -- `factor_code`, `factor_type`. The `active` flag is deliberately updatable — it
    -- is the retirement mechanism, and retiring a version does not rewrite it.
    -- The `active` flag may be updatable ONLY on the tables that HAVE one — and
    -- `has_column_privilege` ERRORS on a column that does not exist, so the check is
    -- skipped for the tables that have no `active` column at all. Only two tables
    -- have one: the factor catalogue (retiring a factor) and the version table
    -- (retiring a version). The weight and threshold rows have none at all, which is
    -- what makes them purely immutable.
    IF table_name IN ('risk_factors', 'risk_config_versions') THEN
      -- The READER may not flip the flag either. Reading a configuration is not
      -- administering it — a reader that could activate a version could put a
      -- half-configured policy into force.
      SELECT has_column_privilege('ekyc_risk_app', 'risk.' || table_name,
                                  'active', 'UPDATE')
        INTO role_has_active_update;

      IF role_has_active_update THEN
        RAISE EXCEPTION
          'ekyc_risk_app must NOT have UPDATE on risk.% — reading a configuration is '
          'not administering it, and a reader that could activate a version could put '
          'a half-configured policy into force', table_name;
      END IF;
    END IF;

    -- The CONTENT columns, on the tables that carry them. These are what the promise
    -- is about, and they must be unreadable-to-edit for both roles.
    --
    -- PER-TABLE, because `has_column_privilege` ERRORS when the named column does not
    -- exist on the named relation — it does not return false. So one flat list of
    -- columns across all five tables would fail the migration on the first table that
    -- lacks the first column. The column list is therefore per-table.
    content_columns := CASE table_name
        WHEN 'risk_factors'    THEN ARRAY['factor_code', 'factor_type', 'description',
                                          'auto_calculated', 'version']
        WHEN 'risk_weights'    THEN ARRAY['factor_code', 'weight', 'version']
        WHEN 'risk_thresholds' THEN ARRAY['band', 'grade', 'minimum_score', 'version']
        WHEN 'risk_config_versions' THEN ARRAY['version', 'engine_version']
        WHEN 'risk_results'    THEN ARRAY['score', 'grade', 'factors_snapshot',
                                          'evaluation_type', 'risk_config_version',
                                          'engine_version']
        WHEN 'risk_overrides'  THEN ARRAY['original_score', 'original_grade',
                                          'override_grade', 'reason', 'overridden_by',
                                          'overridden_at']
        ELSE ARRAY[]::text[]
    END;

    FOREACH content_column IN ARRAY content_columns LOOP
      SELECT has_column_privilege('ekyc_risk_app', 'risk.' || table_name,
                                  content_column, 'UPDATE')
         OR has_column_privilege('ekyc_risk_service', 'risk.' || table_name,
                                  content_column, 'UPDATE')
        INTO role_has_update;

      IF role_has_update THEN
        RAISE EXCEPTION
          'no risk role may have UPDATE on risk.%.% — the risk configuration is '
          'versioned and a version is a promise about what was in force; an editable '
          'row breaks that promise retroactively', table_name, content_column;
      END IF;
    END LOOP;

    SELECT has_table_privilege('ekyc_risk_app', 'risk.' || table_name, 'DELETE')
       OR has_table_privilege('ekyc_risk_service', 'risk.' || table_name, 'DELETE')
      INTO role_has_delete;

    IF role_has_delete THEN
      RAISE EXCEPTION
        'no risk role may have DELETE on risk.% — a deleted result is a decision '
        'that never happened, and a deleted override is an override nobody made',
        table_name;
    END IF;

    -- The READER may not evaluate. A role that could compute a score AND record an
    -- override on its own initiative could change a customer's risk grade without
    -- anybody having decided anything.
    SELECT has_table_privilege('ekyc_risk_app', 'risk.' || table_name, 'INSERT')
      INTO reader_has_insert;

    IF reader_has_insert THEN
      RAISE EXCEPTION
        'ekyc_risk_app must NOT have INSERT on risk.% — evaluating a case and '
        'overriding a human decision about it are DIFFERENT POWERS, and a role that '
        'could do both on its own initiative could stamp an override MAKER without '
        'any Maker having decided anything', table_name;
    END IF;
  END LOOP;
END $$;
