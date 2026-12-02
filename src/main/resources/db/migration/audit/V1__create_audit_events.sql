-- ---------------------------------------------------------------------------
-- audit.audit_events — the tamper-evident record of everything that happened.
--
-- The audit schema belongs to the WORKER. The audit module lives entirely in
-- ekyc-worker: the schema, its role, its migrations and its writer (task 5.9).
-- Only the READ projection (task 5.13) crosses into ekyc-api, and that is a
-- separate, paired task.
--
-- THREE concerns live in this ONE table (decision D20). They are written in the
-- same transaction and must stay consistent, so they are NOT split into three
-- tables:
--
--   * the CHAIN            needs sequence_number, previous_hash, event_hash
--   * the RECONCILIATION   needs event_id (the join key to the envelope and to
--                          the read projection)
--   * the TAMPER CHECK     needs payload_hash, which is independent of the chain
--
-- The chain is PER CLIENT. sequence_number is unique and monotonic per client_id,
-- and each event_hash incorporates the previous event's hash. A single global
-- chain would force a global lock and would not survive a tenant deletion.
--
-- The hash formula is canonical — decision D19:
--
--   event_hash = SHA-256( previous_hash || client_id || sequence_number ||
--                          event_type || actor_type || actor_id ||
--                          canonical_payload_json || occurred_at )
--
-- Do not change the field order and do not drop a field. Previously written
-- chains stop verifying.
-- ---------------------------------------------------------------------------

CREATE TABLE audit.audit_events (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),

    -- The envelope's eventId. The idempotency key, and the join key to the
    -- envelope and to the read projection (task 5.13).
    event_id uuid NOT NULL UNIQUE,

    client_id uuid NOT NULL,
    session_id uuid,
    application_id uuid,

    -- Monotonic per client. The unique index below is what makes the chain
    -- walkable per tenant.
    sequence_number bigint NOT NULL,

    event_type text NOT NULL,
    -- The domain verb, e.g. DOCUMENT_UPLOADED.
    action text NOT NULL,
    resource_type text,
    resource_id text,

    actor_type text NOT NULL,
    actor_id text,

    payload jsonb NOT NULL,
    -- SHA-256 over the canonical payload JSON ALONE. Independent of the chain:
    -- it detects a changed payload even if the chain itself were bypassed.
    payload_hash text NOT NULL,

    occurred_at timestamptz NOT NULL,
    recorded_at timestamptz NOT NULL DEFAULT now(),

    correlation_id text,

    -- NULL only for the first event in a client's chain. The genesis value is
    -- 64 zeros.
    previous_hash text,
    event_hash text NOT NULL
);

-- The hash chain: sequence_number is unique and monotonic per client, and each
-- event_hash incorporates the previous event's hash.
CREATE UNIQUE INDEX idx_audit_chain ON audit.audit_events (client_id, sequence_number);

-- A supporting index for the per-client chain walk. verify() reads the chain in
-- sequence order for one client.
CREATE INDEX idx_audit_client_sequence ON audit.audit_events (client_id, sequence_number);

-- ---------------------------------------------------------------------------
-- Grants.
--
-- The worker role gets SELECT and INSERT ONLY. NO UPDATE, NO DELETE.
--
-- The table is append-only BY DESIGN: tamper evidence depends on nobody being
-- able to UPDATE or DELETE a row. Enforced with grants, not just convention —
-- a convention is a comment, and a comment does not survive a tired engineer
-- at 2am.
-- ---------------------------------------------------------------------------
GRANT USAGE ON SCHEMA audit TO ekyc_audit_app;
GRANT SELECT, INSERT ON audit.audit_events TO ekyc_audit_app;

-- ---------------------------------------------------------------------------
-- The AUDIT CONSUMER's grant.
--
-- The audit consumer writes to `audit` AND to `shared` (the dedup table), and those two
-- writes must commit together — so it needs rights on both schemas, which means it needs
-- its own role rather than borrowing `ekyc_audit_app`.
--
-- The grants on `shared.consumer_dedup` that complete this picture are Jahid's (the
-- `shared` schema's DDL is his — decision D8, hand-off H4a). The schema-level USAGE and the
-- grant on THIS table are the worker's, because the audit schema is the worker's.
--
-- The same narrow rights as `ekyc_audit_app`: SELECT and INSERT only. NO UPDATE, NO
-- DELETE. The role owns neither schema and has no DDL rights.
-- ---------------------------------------------------------------------------
GRANT USAGE ON SCHEMA audit TO ekyc_audit_consumer;
GRANT SELECT, INSERT ON audit.audit_events TO ekyc_audit_consumer;

-- ---------------------------------------------------------------------------
-- Row Level Security.
--
-- Every row has client_id, so RLS applies with the canonical policy — IN THIS
-- SAME FILE, so the table and its policy cannot drift apart.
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
ALTER TABLE audit.audit_events ENABLE ROW LEVEL SECURITY;
ALTER TABLE audit.audit_events FORCE ROW LEVEL SECURITY;

CREATE POLICY tenant_isolation ON audit.audit_events
    USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid);
