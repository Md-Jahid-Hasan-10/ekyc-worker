-- ---------------------------------------------------------------------------
-- A TEST FIXTURE for shared.consumer_dedup.
--
-- WHY THIS IS NOT A PRODUCTION MIGRATION
--
-- The `shared` schema has exactly one owner: Jahid, in task 5.4. The real DDL lives in
-- ekyc-api at src/main/resources/db/migration/shared/V3__create_consumer_dedup.sql, and it
-- is NOT copied here. Decision D8 and hand-off H4 are explicit: if the worker needs a
-- change to that schema, it is a PR to Jahid, not a migration in the worker.
--
-- This file exists because the worker's integration test needs a database where the dedup
-- table already has the agreed columns before the ConsumerDedupService can write to it.
-- The fixture stands in for Jahid's migration until the two are reconciled.
--
-- THE COLUMN SET MUST MATCH ekyc-api's V3__create_consumer_dedup.sql EXACTLY.
--
-- This matters for the same reason the outbox's column set matters (see
-- V1__create_outbox.sql in this directory): if the API has applied the shared migrations
-- with a different column set than the worker expects, the worker does not fail at
-- startup — it fails AT THE FIRST EVENT, and the event is silently dropped.
--
-- THE DEDUP TABLE'S PRIMARY KEY IS LOAD-BEARING
--
-- The whole of ConsumerDedupService (task 5.5) rests on `PRIMARY KEY (consumer_name,
-- event_id)`. The service's decision is the OUTCOME OF THE INSERT: if the insert
-- succeeds the event is new, and if it violates the primary key the event is a duplicate.
-- That means the primary key is not a data-integrity nicety — it IS the deduplication
-- mechanism.
--
-- So if the API's migration defines a different key (say, on event_id alone, or with
-- client_id in it), the worker's INSERT would either never conflict — every duplicate
-- would be processed again, silently, forever — or would conflict for the wrong reason.
-- Neither failure announces itself.
--
-- Transcribed from MASTER.md task 5.4's DDL, not from memory.
-- ---------------------------------------------------------------------------

CREATE TABLE shared.consumer_dedup (
    consumer_name text NOT NULL,
    event_id uuid NOT NULL,
    client_id uuid NOT NULL,
    processed_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (consumer_name, event_id)
);

-- The worker's role gets INSERT and SELECT only.
--
-- INSERT is the deduplication mechanism — the service's decision IS the insert's outcome.
-- SELECT is there so a consumer can look up what it has already processed.
--
-- NEVER UPDATE, NEVER DELETE, and no DDL rights. The worker does not own this schema.
--
-- (The retention job in task 5.10 deletes rows older than the retention period. That job
--  needs DELETE. That is a separate grant, and it is a change to ekyc-api's migration —
--  a PR to Jahid, not a change here. Until it lands, the table grows forever. This is a
--  known, accepted gap, not an oversight: an over-large table is a smaller problem than a
--  consumer role that can erase the record of which events it has processed.)
GRANT INSERT, SELECT ON shared.consumer_dedup TO ekyc_shared_app;

-- The AUDIT CONSUMER's grant on this table.
--
-- The audit consumer writes to `audit` AND to `shared` (this table), and those two writes
-- must commit together — so it holds rights on both schemas, which means it needs its own
-- role rather than borrowing `ekyc_shared_app`.
--
-- INSERT is the deduplication mechanism. SELECT is there so the consumer can look up what
-- it has already processed. NEVER UPDATE, NEVER DELETE, and no DDL rights.
--
-- In PRODUCTION this grant belongs in ekyc-api's V3__create_consumer_dedup.sql, because
-- the `shared` schema's DDL is Jahid's (decision D8, hand-off H4a). It is here in the test
-- fixture because the fixture stands in for that migration until the two are reconciled.
GRANT INSERT, SELECT ON shared.consumer_dedup TO ekyc_audit_consumer;
