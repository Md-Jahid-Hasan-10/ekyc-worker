-- ---------------------------------------------------------------------------
-- The schema and role bootstrap for the worker's integration tests.
--
-- This mirrors ekyc-platform-infra/init/01-schemas.sql (Jahid's task 1.2) for the
-- schemas the worker owns plus the API-side schemas the worker must NOT reach.
--
-- It exists HERE, in the worker's test resources, because the integration test needs a
-- database with the roles already in place before the Flyway migrations run. The
-- production file is the single source of truth; this one is the test fixture that
-- stands in for it until the two are reconciled.
--
-- The point of the fixture is the FOUR API-side schemas — auth, client, session and
-- workflow. They exist so the test can prove the worker's role CANNOT read them.
-- A schema that does not exist would produce "relation does not exist", which is a
-- different failure from "permission denied for schema", and only the second one
-- proves the boundary.
--
-- ORDER MATTERS: the roles come FIRST. `CREATE SCHEMA ... AUTHORIZATION <role>`
-- fails with "role does not exist" if the role has not been created yet. This is
-- the same ordering the production init script uses.
-- ---------------------------------------------------------------------------

-- ---------------------------------------------------------------------------
-- The API's four schemas. The worker has no grant on any of them.
-- ---------------------------------------------------------------------------
CREATE ROLE ekyc_auth_app LOGIN PASSWORD 'ekyc_local_dev' NOSUPERUSER NOCREATEDB
  NOCREATEROLE NOBYPASSRLS;
CREATE SCHEMA auth AUTHORIZATION ekyc_auth_app;
GRANT USAGE ON SCHEMA auth TO ekyc_auth_app;

CREATE ROLE ekyc_client_app LOGIN PASSWORD 'ekyc_local_dev' NOSUPERUSER NOCREATEDB
  NOCREATEROLE NOBYPASSRLS;
CREATE SCHEMA client AUTHORIZATION ekyc_client_app;
GRANT USAGE ON SCHEMA client TO ekyc_client_app;

CREATE ROLE ekyc_session_app LOGIN PASSWORD 'ekyc_local_dev' NOSUPERUSER NOCREATEDB
  NOCREATEROLE NOBYPASSRLS;
CREATE SCHEMA session AUTHORIZATION ekyc_session_app;
GRANT USAGE ON SCHEMA session TO ekyc_session_app;

CREATE ROLE ekyc_workflow_app LOGIN PASSWORD 'ekyc_local_dev' NOSUPERUSER NOCREATEDB
  NOCREATEROLE NOBYPASSRLS;
CREATE SCHEMA workflow AUTHORIZATION ekyc_workflow_app;
GRANT USAGE ON SCHEMA workflow TO ekyc_workflow_app;

-- ---------------------------------------------------------------------------
-- The worker's nine capability schemas.
-- ---------------------------------------------------------------------------
CREATE ROLE ekyc_document_app LOGIN PASSWORD 'ekyc_local_dev' NOSUPERUSER NOCREATEDB
  NOCREATEROLE NOBYPASSRLS;
CREATE SCHEMA document AUTHORIZATION ekyc_document_app;
GRANT USAGE ON SCHEMA document TO ekyc_document_app;

CREATE ROLE ekyc_ocr_app LOGIN PASSWORD 'ekyc_local_dev' NOSUPERUSER NOCREATEDB
  NOCREATEROLE NOBYPASSRLS;
CREATE SCHEMA ocr AUTHORIZATION ekyc_ocr_app;
GRANT USAGE ON SCHEMA ocr TO ekyc_ocr_app;

CREATE ROLE ekyc_face_app LOGIN PASSWORD 'ekyc_local_dev' NOSUPERUSER NOCREATEDB
  NOCREATEROLE NOBYPASSRLS;
CREATE SCHEMA face AUTHORIZATION ekyc_face_app;
GRANT USAGE ON SCHEMA face TO ekyc_face_app;

CREATE ROLE ekyc_screening_app LOGIN PASSWORD 'ekyc_local_dev' NOSUPERUSER NOCREATEDB
  NOCREATEROLE NOBYPASSRLS;
CREATE SCHEMA screening AUTHORIZATION ekyc_screening_app;
GRANT USAGE ON SCHEMA screening TO ekyc_screening_app;

CREATE ROLE ekyc_risk_app LOGIN PASSWORD 'ekyc_local_dev' NOSUPERUSER NOCREATEDB
  NOCREATEROLE NOBYPASSRLS;
CREATE SCHEMA risk AUTHORIZATION ekyc_risk_app;
GRANT USAGE ON SCHEMA risk TO ekyc_risk_app;

CREATE ROLE ekyc_notification_app LOGIN PASSWORD 'ekyc_local_dev' NOSUPERUSER NOCREATEDB
  NOCREATEROLE NOBYPASSRLS;
CREATE SCHEMA notification AUTHORIZATION ekyc_notification_app;
GRANT USAGE ON SCHEMA notification TO ekyc_notification_app;

CREATE ROLE ekyc_webhook_app LOGIN PASSWORD 'ekyc_local_dev' NOSUPERUSER NOCREATEDB
  NOCREATEROLE NOBYPASSRLS;
CREATE SCHEMA webhook AUTHORIZATION ekyc_webhook_app;
GRANT USAGE ON SCHEMA webhook TO ekyc_webhook_app;

CREATE ROLE ekyc_audit_app LOGIN PASSWORD 'ekyc_local_dev' NOSUPERUSER NOCREATEDB
  NOCREATEROLE NOBYPASSRLS;
CREATE SCHEMA audit AUTHORIZATION ekyc_audit_app;
GRANT USAGE ON SCHEMA audit TO ekyc_audit_app;

CREATE ROLE ekyc_branch_app LOGIN PASSWORD 'ekyc_local_dev' NOSUPERUSER NOCREATEDB
  NOCREATEROLE NOBYPASSRLS;
CREATE SCHEMA branch AUTHORIZATION ekyc_branch_app;
GRANT USAGE ON SCHEMA branch TO ekyc_branch_app;

-- ---------------------------------------------------------------------------
-- The shared schema. Both deployables use it: the API owns the DDL (task 5.4),
-- the worker gets INSERT and SELECT only.
-- ---------------------------------------------------------------------------
CREATE ROLE ekyc_shared_app LOGIN PASSWORD 'ekyc_local_dev' NOSUPERUSER NOCREATEDB
  NOCREATEROLE NOBYPASSRLS;
CREATE SCHEMA shared AUTHORIZATION ekyc_shared_app;
GRANT USAGE ON SCHEMA shared TO ekyc_shared_app;

-- ---------------------------------------------------------------------------
-- The outbox PUBLISHER's role.
--
-- The shared schema has two writers with DIFFERENT powers:
--
--   ekyc_shared_app       INSERT, SELECT  -- the OutboxWriter (task 5.2)
--   ekyc_shared_publisher SELECT, UPDATE  -- the poller and publisher (task 5.3)
--
-- The publisher needs UPDATE because it stamps published_at, sets locked_until,
-- counts attempts and records last_error. The writer must NOT have that power:
-- a role that could UPDATE or DELETE outbox rows could rewrite or erase the
-- record of an event that was pending — and a deleted outbox row is a deleted
-- event with no trace that it was ever queued.
--
-- NO DELETE and NO DDL for either role. The publisher does not own the schema.
-- ---------------------------------------------------------------------------
CREATE ROLE ekyc_shared_publisher LOGIN PASSWORD 'ekyc_local_dev' NOSUPERUSER NOCREATEDB
  NOCREATEROLE NOBYPASSRLS;
GRANT USAGE ON SCHEMA shared TO ekyc_shared_publisher;

-- ---------------------------------------------------------------------------
-- The AUDIT CONSUMER's role.
--
-- It is a SEPARATE role from ekyc_audit_app, and the reason is a pairing requirement.
--
-- The audit consumer writes to TWO schemas: `audit` (the audit rows) and `shared` (the
-- dedup table). Those two writes must commit TOGETHER. If the dedup row committed first
-- and the audit row then failed, the event would be marked as processed while its audit
-- row did not exist — the retry would arrive, be recognised as a duplicate, and skipped,
-- and the audit row would never be written. The event would be lost, silently.
--
-- One Postgres connection CAN span both schemas: a transaction is per-connection, and
-- schemas are separated by grants rather than by connections. But one Spring transaction
-- CANNOT span two DataSources — each transaction manager commits its own connection
-- independently. So the two writes must share ONE pool, and that pool authenticates as ONE
-- role holding rights on both schemas.
--
-- The rights are narrow:
--
--   ekyc_audit_app        audit only                 SELECT, INSERT on audit_events
--   ekyc_shared_app      shared only                INSERT, SELECT on outbox + consumer_dedup
--   ekyc_audit_consumer  BOTH audit and shared      SELECT, INSERT on both tables
--
-- NO UPDATE, NO DELETE and no DDL for the consumer role. It owns neither schema. The
-- audit table stays append-only, so nobody who can reach it through this pool can rewrite
-- history — which is the whole point of the tamper-evidence design (decision D20).
--
-- This role is created by Jahid in ekyc-api's task 5.4 (hand-off H4a, alongside
-- ekyc_shared_publisher). The grants on shared.consumer_dedup below are part of that
-- hand-off: the `shared` schema's DDL is Jahid's, not the worker's (decision D8).
--
-- NOTE: the grants on the TABLES are in the migrations, not here. This script runs BEFORE
-- Flyway creates the tables, and a GRANT on a table that does not exist yet fails. The
-- schema-level USAGE grants belong here; the table-level grants belong in the migration
-- that creates the table — which is where the existing ones already are.
-- ---------------------------------------------------------------------------
CREATE ROLE ekyc_audit_consumer LOGIN PASSWORD 'ekyc_local_dev' NOSUPERUSER NOCREATEDB
  NOCREATEROLE NOBYPASSRLS;
GRANT USAGE ON SCHEMA audit TO ekyc_audit_consumer;
GRANT USAGE ON SCHEMA shared TO ekyc_audit_consumer;
