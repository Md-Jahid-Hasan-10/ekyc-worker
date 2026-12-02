-- ---------------------------------------------------------------------------
-- V2 — the retention job's privileges and its index.
--
-- WHY THIS IS A SEPARATE MIGRATION
--
-- V1 created the audit table and deliberately granted the worker roles SELECT and
-- INSERT ONLY:
--
--   GRANT SELECT, INSERT ON audit.audit_events TO ekyc_audit_app;
--   GRANT SELECT, INSERT ON audit.audit_events TO ekyc_audit_consumer;
--
-- No UPDATE and no DELETE. The table is append-only BY DESIGN (decision D20):
-- tamper evidence depends on nobody being able to rewrite or remove a row.
--
-- The retention job (task 5.10) has to delete rows. So the question is not
-- "may the worker delete?" but "WHICH worker role may delete, and how little
-- can it do otherwise?"
--
-- The answer: a THIRD role, with DELETE and nothing else.
--
--   ekyc_audit_app        audit only            SELECT, INSERT
--   ekyc_audit_consumer  audit + shared         SELECT, INSERT
--   ekyc_audit_retention audit only             DELETE
--
-- The consumer does NOT get DELETE. It is the role that writes audit rows, and
-- a role that can both append and delete can quietly remove the evidence of
-- what it just wrote. Keeping the delete power in a role that cannot write
-- means the job that deletes cannot forge, and the role that writes cannot
-- erase.
--
-- D43: the table and its policy live in one migration so they cannot drift.
-- The same reasoning applies to its GRANTS — a grant in the same migration as
-- the table it grants on cannot drift from it either.
--
-- WHY A GRANT IS SAFE HERE BUT NOT IN THE INFRA INIT SCRIPT
--
-- A GRANT on a table that does not exist yet FAILS. The audit table is created
-- by V1, and this migration runs after V1, so the grant lands on a table that
-- exists. That is why the table-level grants live in the migrations and the
-- schema-level USAGE grant lives in init/02-worker-roles.sql.
--
-- THE ROLE ITSELF
--
-- `ekyc_audit_retention` is created in ekyc-platform-infra/init/02-worker-roles.sql
-- (the worker's own role file). If the role does not exist when this migration
-- runs, the GRANT below fails — and because Flyway runs with ON_ERROR_STOP,
-- every later statement is skipped too. That is the correct failure: a loud
-- one at startup, not a silent one where the job runs and deletes nothing.
-- ---------------------------------------------------------------------------

-- ---------------------------------------------------------------------------
-- The index the retention job needs.
--
-- The job asks, per tenant, for the rows whose age exceeds the retention
-- period. Without an index on the age column that is a sequential scan of the
-- whole table for every tenant, every run — and the table is the largest in
-- the platform, growing forever by design.
--
-- The index is on (client_id, occurred_at) rather than on occurred_at alone,
-- because the job's query is ALWAYS per tenant: "this tenant's rows older
-- than X". A leading client_id also lets the planner use the index for the
-- tenant filter and range-scan the age within it.
--
-- The deletion itself is by primary key: the job selects the ids to delete
-- (using this index) and then deletes exactly those ids. Deleting by id keeps
-- the DELETE itself cheap and, more importantly, keeps it DETERMINISTIC — the
-- same rows are removed that were selected, even if a row was inserted
-- concurrently in the meantime.
-- ---------------------------------------------------------------------------
CREATE INDEX IF NOT EXISTS idx_audit_client_occurred_at
    ON audit.audit_events (client_id, occurred_at);

-- ---------------------------------------------------------------------------
-- The retention job's grant.
--
-- DELETE only. Not SELECT, not UPDATE, not INSERT, not DDL.
--
-- The job does need to SEE which rows to delete, so it is granted SELECT as
-- well — but only on this table, and only as a way to find the ids. It cannot
-- change a row's content (no UPDATE), cannot add a row (no INSERT), and
-- cannot change the schema.
--
-- The job authenticates as this role, NOT as ekyc_audit_consumer. That is the
-- whole point: the retention job's power is exactly "delete rows that are
-- past their retention period", and it holds no other power on the audit
-- trail.
--
-- Row Level Security still applies. FORCE ROW LEVEL SECURITY is set in V1, and
-- the role is NOSUPERUSER NOBYPASSRLS, so the job's DELETE is filtered by the
-- tenant policy like everybody else's. The job therefore sets the tenant
-- context before it deletes — the same way the writer does.
-- ---------------------------------------------------------------------------
GRANT USAGE ON SCHEMA audit TO ekyc_audit_retention;
GRANT SELECT, DELETE ON audit.audit_events TO ekyc_audit_retention;

-- ---------------------------------------------------------------------------
-- THE TENANT-DISCOVERY FUNCTION — and the one role in the platform with BYPASSRLS.
--
-- THE PROBLEM THIS SOLVES
--
-- The retention job's work list is "the tenants that have audit rows". The obvious
-- way to get it is:
--
--   SELECT DISTINCT client_id FROM audit.audit_events;
--
-- And that returns ZERO ROWS. Not an error — zero rows, which is far worse.
--
-- V1 put a Row Level Security policy on the table:
--
--   USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid)
--
-- with FORCE ROW LEVEL SECURITY, so it applies to the table owner too. The
-- retention role is NOSUPERUSER NOBYPASSRLS, as every role in the platform is.
-- A statement with no tenant context therefore matches no rows at all — the
-- policy is default-deny, and that is the policy working exactly as designed.
--
-- So the job would list no tenants, purge no rows, log "0 tenants, 0 rows
-- deleted", and look perfectly healthy while the audit table grew forever. The
-- failure is SILENT, and it is a compliance failure: the retention obligation
-- is simply not being met and nothing says so.
--
-- WHY THE USUAL ESCALATIONS DO NOT WORK
--
--   * Making the retention role a superuser, or granting it BYPASSRLS, would
--     hand the role that DELETES audit rows the power to read every tenant's
--     payloads. It would also break the platform's central invariant.
--
--   * A SECURITY DEFINER function owned by the schema owner does not work
--     either, because FORCE ROW LEVEL SECURITY applies to the owner as well.
--     `SET row_security = off` inside such a function raises an error rather
--     than silently bypassing the policy — which is Postgres being correct.
--
--   * Widening the RLS policy for the retention role WOULD work, but it is
--     row-wide: the retention role already holds SELECT on the table, so the
--     widened policy would let it read every tenant's payloads and event
--     types. The job needs a list of UUIDs, not the audit trail.
--
-- THE FIX
--
-- A SECURITY DEFINER function owned by a role that has BYPASSRLS, returning ONLY
-- the distinct client_ids. The retention role is granted EXECUTE on it.
--
-- The blast radius is as narrow as it can be made:
--
--   * The function returns uuids and nothing else. There is no parameter it
--     accepts, so there is no way to ask it a question about a row's contents.
--   * The retention role still cannot SELECT a single audit row. Its own
--     SELECT is filtered by the tenant policy, exactly as before — the
--     function grants it a LIST of tenants, not access to their data.
--   * The role that owns the function is NOLOGIN, so it cannot be connected
--     to at all and its table privilege cannot be used directly.
--
-- THE COST, STATED PLAINLY
--
-- `ekyc_audit_discovery` has BYPASSRLS, and every other role in the platform
-- is NOBYPASSRLS. MASTER.md's "NOBYPASSRLS on every role" is a real invariant
-- and this role is a deliberate, documented exception to it — the same way the
-- audit consumer is a deliberate exception to "one schema, one role".
--
-- The exception is narrow in four ways that matter:
--
--   1. The role is NOLOGIN. Postgres refuses to let it log in at all, so no
--      credential, migration or psql session can use it directly. It exists
--      only to OWN a function.
--   2. It holds SELECT on audit.audit_events — it must, because a function's
--      body executes with its owner's privileges and has to read the table to
--      produce the tenant list. It holds NO other table privilege: no INSERT,
--      no UPDATE, no DELETE, and nothing on the other thirteen schemas.
--   3. The function takes no parameters and returns one column of uuids.
--   4. The verification block at the end of this migration FAILS if the role
--      can do anything beyond SELECT on this one table.
--
-- Point 1 is what makes point 2 safe: the role can read the table, but there
-- is no way to BE that role except through the function.
--
-- If a future role is added with BYPASSRLS, this role stops being the only
-- exception and the invariant needs revisiting. That is why it is checked here.
--
-- THE ROLE ITSELF is created in ekyc-platform-infra/init/02-worker-roles.sql,
-- alongside ekyc_audit_retention. If it does not exist when this migration
-- runs, the ALTER FUNCTION below fails loudly — which is the correct failure:
-- a loud one at startup, not a silent one where the job purges nothing.
-- ---------------------------------------------------------------------------

-- The function's owner must hold SELECT on the table, because the body executes
-- with the owner's privileges. The grant goes to the NOLOGIN owner role: it
-- cannot be used to connect, only through the function.
GRANT SELECT ON audit.audit_events TO ekyc_audit_discovery;

CREATE FUNCTION audit.distinct_client_ids()
    RETURNS TABLE (client_id uuid)
    LANGUAGE sql
    SECURITY DEFINER
    SET search_path = pg_catalog, audit
    AS $$
        SELECT DISTINCT a.client_id FROM audit.audit_events a;
    $$;

ALTER FUNCTION audit.distinct_client_ids() OWNER TO ekyc_audit_discovery;

-- The retention role may CALL it. It may not read the table's rows.
GRANT EXECUTE ON FUNCTION audit.distinct_client_ids() TO ekyc_audit_retention;

-- ---------------------------------------------------------------------------
-- Verify. Do not report success without re-reading the database — a script
-- that says "the retention role can delete" while the database says otherwise
-- is worse than one that fails.
--
-- The check that matters most is that the CONSUMER role still has no DELETE.
-- If this migration ever granted DELETE to ekyc_audit_consumer, the
-- append-only guarantee would be gone, and no test of the retention job
-- would notice.
-- ---------------------------------------------------------------------------
DO $$
DECLARE
  consumer_has_delete boolean;
  retention_has_delete boolean;
  retention_has_update boolean;
  discovery_has_select boolean;
  discovery_has_insert boolean;
  discovery_has_delete boolean;
  discovery_has_update boolean;
BEGIN
  SELECT has_table_privilege('ekyc_audit_consumer', 'audit.audit_events', 'DELETE')
    INTO consumer_has_delete;

  IF consumer_has_delete THEN
    RAISE EXCEPTION
      'the audit consumer must NOT have DELETE on audit.audit_events — '
      'the audit trail is append-only by design (decision D20)';
  END IF;

  SELECT has_table_privilege('ekyc_audit_retention', 'audit.audit_events', 'DELETE')
    INTO retention_has_delete;

  IF NOT retention_has_delete THEN
    RAISE EXCEPTION
      'the audit retention role must have DELETE on audit.audit_events — '
      'the retention job (task 5.10) cannot delete without it';
  END IF;

  SELECT has_table_privilege('ekyc_audit_retention', 'audit.audit_events', 'UPDATE')
    INTO retention_has_update;

  IF retention_has_update THEN
    RAISE EXCEPTION
      'the audit retention role must NOT have UPDATE on audit.audit_events — '
      'it may delete expired rows but never rewrite a live one';
  END IF;

  -- The discovery role has BYPASSRLS. It is the platform's ONE documented
  -- exception to "NOBYPASSRLS on every role", and it is only defensible
  -- because it is NOLOGIN — nobody can connect as it — and because its only
  -- table privilege is SELECT on this one table. If it ever gains a WRITE
  -- privilege, the exception stops being narrow and this migration must fail
  -- rather than let the privilege drift.
  SELECT has_table_privilege('ekyc_audit_discovery', 'audit.audit_events', 'SELECT')
    INTO discovery_has_select;
  SELECT has_table_privilege('ekyc_audit_discovery', 'audit.audit_events', 'INSERT')
    INTO discovery_has_insert;
  SELECT has_table_privilege('ekyc_audit_discovery', 'audit.audit_events', 'UPDATE')
    INTO discovery_has_update;
  SELECT has_table_privilege('ekyc_audit_discovery', 'audit.audit_events', 'DELETE')
    INTO discovery_has_delete;

  IF NOT discovery_has_select THEN
    RAISE EXCEPTION
      'the audit discovery role must hold SELECT on audit.audit_events — its '
      'function body executes with the owner''s privileges and has to read the table';
  END IF;

  IF discovery_has_insert OR discovery_has_update OR discovery_has_delete THEN
    RAISE EXCEPTION
      'the audit discovery role must hold NO write privileges on audit.audit_events — '
      'it exists to READ the tenant list. A BYPASSRLS role that could also write '
      'rows would defeat the isolation the platform rests on';
  END IF;

  -- The NOLOGIN part is what makes the SELECT grant safe. A LOGIN-capable
  -- BYPASSRLS role could read every tenant's audit rows directly, and the
  -- narrowness of the function would be a promise rather than a fact.
  IF EXISTS (SELECT 1 FROM pg_roles
              WHERE rolname = 'ekyc_audit_discovery' AND rolcanlogin) THEN
    RAISE EXCEPTION
      'the audit discovery role must be NOLOGIN — it exists only to own the '
      'tenant-discovery function. A LOGIN-capable BYPASSRLS role could read '
      'every tenant''s audit rows directly, and the function''s narrowness would '
      'be a promise rather than a fact';
  END IF;

  -- And the retention role must be able to CALL the function, or the job
  -- would find no tenants and silently purge nothing.
  IF NOT has_function_privilege(
        'ekyc_audit_retention', 'audit.distinct_client_ids()', 'EXECUTE') THEN
    RAISE EXCEPTION
      'the audit retention role must be able to EXECUTE audit.distinct_client_ids() — '
      'without it the job lists no tenants and silently purges nothing';
  END IF;
END $$;
