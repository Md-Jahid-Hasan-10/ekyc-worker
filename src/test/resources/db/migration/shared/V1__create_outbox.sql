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
-- The column list, the types, the UNIQUE on (event_id, topic), the grants — all of it.
--
-- THE UNIQUENESS IS NOW PER-TOPIC, and the constraint on event_id alone is GONE. The
-- API's shared/V11__outbox_event_id_per_topic.sql made that change, for the reason
-- stated in full there: one event is published on two topics — its own and
-- `audit.event` — and a global uniqueness on event_id rejects the second publication
-- from inside the customer's submission transaction.
-- ---------------------------------------------------------------------------

CREATE TABLE shared.outbox (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    event_id uuid NOT NULL,               -- the idempotency key (see decision D16)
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

-- The UNIQUENESS IS PER-TOPIC, NOT GLOBAL. See ekyc-api's
-- shared/V11__outbox_event_id_per_topic.sql for the full reasoning.
--
-- One event can be published on TWO topics — its own, and `audit.event` — because the
-- audit consumer subscribes to `audit.event` and nothing else, and the webhook consumer
-- subscribes to `session.submitted` and nothing else. A global UNIQUE on event_id alone
-- rejects the second publication, and the failure lands inside the customer's submission
-- transaction.
--
-- So the key is (event_id, topic): the same event on the same topic is still rejected —
-- which is the idempotency D16 asked for — and the same event on a different topic is a
-- different publication of the same fact.
--
-- THE EVENT ID ITSELF IS NOT CHANGED. It stays the same on every topic, because
-- `shared.consumer_dedup` is keyed on (consumer_name, event_id) and the audit consumer
-- must recognise the same event the webhook consumer saw. A per-topic event id would turn
-- one event into two facts.
--
-- This fixture is transcribed from the API's DDL and MUST match it exactly. Hand-off H4
-- says so: if the two sides' schemas drift, the worker does not fail at startup — it
-- fails at the FIRST EVENT, and the events are silently lost.
ALTER TABLE shared.outbox
    ADD CONSTRAINT outbox_event_id_topic_key UNIQUE (event_id, topic);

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
