-- ---------------------------------------------------------------------------
-- A TEST FIXTURE for shared.outbox.
--
-- WHY THIS IS NOT A PRODUCTION MIGRATION
--
-- The `shared` schema has exactly one owner: Jahid, in task 5.4. The real DDL lives in
-- ekyc-api at src/main/resources/db/migration/shared/V1__create_outbox.sql, and it is
-- NOT copied here. Decision D8 and hand-off H4 are explicit: if the worker needs a change
-- to that schema, it is a PR to Jahid, not a migration in the worker.
--
-- This file exists because the worker's integration test needs a database where the
-- outbox table already has the agreed columns before the OutboxWriter can write to it.
-- The fixture stands in for Jahid's migration until the two are reconciled.
--
-- THE COLUMN SET MUST MATCH ekyc-api's V1__create_outbox.sql EXACTLY.
--
-- This matters more than it looks. MASTER.md §5 warns about it directly: if the API has
-- applied the shared migrations with a different column set than the worker expects, the
-- worker does not fail at startup — it fails AT THE FIRST EVENT, with
-- `column "event_id" does not exist`, and the event is never published. The API looks
-- healthy. The worker looks healthy. The product silently loses events.
--
-- So this fixture is transcribed from MASTER.md task 5.4's DDL, not from memory.
-- The column list, the types, the UNIQUE on event_id, the grants — all of it.
-- ---------------------------------------------------------------------------

CREATE TABLE shared.outbox (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    event_id uuid NOT NULL UNIQUE,        -- the idempotency key (see decision D16)
    aggregate_type text NOT NULL,
    aggregate_id uuid NOT NULL,           -- the per-entity ordering key (see decision D17)
    topic text NOT NULL,
    event_type text NOT NULL,
    payload jsonb NOT NULL,
    correlation_id uuid NOT NULL,
    client_id uuid NOT NULL,
    environment text NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    published_at timestamptz,
    attempts int NOT NULL DEFAULT 0,
    locked_until timestamptz,
    last_error text
);

-- The poller only ever scans unpublished rows, so the index is partial.
CREATE INDEX idx_outbox_unpublished ON shared.outbox (created_at)
    WHERE published_at IS NULL;

-- The worker's WRITER role gets INSERT and SELECT only. NEVER UPDATE, NEVER DELETE, and no
-- DDL rights: the writer does not own this schema.
GRANT USAGE ON SCHEMA shared TO ekyc_shared_app;
GRANT INSERT, SELECT ON shared.outbox TO ekyc_shared_app;

-- The PUBLISHER's role gets SELECT and UPDATE. It stamps published_at, sets locked_until,
-- counts attempts and records last_error. It does NOT get DELETE: a publisher that could
-- delete an outbox row could erase the record of an event it had failed to publish, and a
-- deleted outbox row is a deleted event with no trace that it was ever queued.
--
-- NO DDL rights for the publisher either. It does not own this schema.
GRANT SELECT, UPDATE ON shared.outbox TO ekyc_shared_publisher;
