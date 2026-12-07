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
-- THE AUDIT READ PROJECTION (task 5.13).
--
-- The table the worker writes its projection rows into, and the one the
-- API reads through `workflow.case_audit_view`.
--
-- It lives in the `workflow` schema because the API owns that schema and may
-- not read the `audit` one — so the decision trail is projected INTO the
-- API's own schema, where the API can serve it synchronously.
--
-- WHY IT IS CREATED HERE, IN THE WORKER'S FIXTURE.
--
-- In production this table is created by ekyc-api's
-- `workflow/V7__create_audit_projection.sql`. That migration is not applied
-- in the worker's test container — the worker's Flyway instance migrates the
-- `audit` and `document` schemas, and `workflow` belongs to the API.
--
-- But the worker's own migration `audit/V3__grant_audit_projection.sql`
-- GRANTS on this table, and a GRANT on a table that does not exist FAILS.
-- So the fixture creates the table, exactly as the API's V7 would, and the
-- worker's migration then grants on it.
--
-- The columns and the policy are the API's V7's, copied here verbatim. If
-- the two drift, the worker's projection insert would fail against the real
-- table — loudly, and at the first event — so a drift cannot go unnoticed.
-- ---------------------------------------------------------------------------
CREATE TABLE workflow.audit_projection (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    event_id uuid NOT NULL,
    client_id uuid NOT NULL,
    session_id uuid,
    application_id uuid,
    sequence_number bigint NOT NULL,
    event_type text NOT NULL,
    action text NOT NULL,
    resource_type text,
    resource_id text,
    actor_type text NOT NULL,
    actor_id text,
    payload jsonb NOT NULL,
    payload_hash text NOT NULL,
    occurred_at timestamptz NOT NULL,
    recorded_at timestamptz NOT NULL DEFAULT now(),
    correlation_id text,
    event_hash text NOT NULL,
    previous_hash text,
    CONSTRAINT uq_audit_projection_event_id UNIQUE (event_id)
);

ALTER TABLE workflow.audit_projection ENABLE ROW LEVEL SECURITY;
ALTER TABLE workflow.audit_projection FORCE ROW LEVEL SECURITY;

CREATE POLICY tenant_isolation ON workflow.audit_projection
    USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid);

GRANT SELECT ON workflow.audit_projection TO ekyc_workflow_app;

-- ---------------------------------------------------------------------------
-- THE CASE ITSELF (worker task 9.4's risk-grade write-back; scenarios #8, #15).
--
-- `workflow.kyc_applications` is the API's table — it is created by
-- ekyc-api's `workflow/V1__create_kyc_applications.sql`, and the API owns the
-- `workflow` schema. But the worker's risk-grade write-back writes the
-- COMPUTED GRADE onto it, and the worker's own migration
-- `risk/V2__grant_risk_projection.sql` (plus the API's
-- `workflow/V12__grant_risk_projection.sql`) grants on it.
--
-- So the fixture creates the table, exactly as the API's V1 would, and the
-- worker's migration then grants on it. The columns, the constraints and the
-- policy are the API's V1's, copied here. If they drift, the worker's
-- projection update would fail against the real table — loudly, at the first
-- evaluation — so a drift cannot go unnoticed.
--
-- THE TWO COLUMNS THE PROJECTION WRITES. `risk_score` and `risk_grade` are
-- the two the risk module computed. They are the two the case carries.
--
-- THE STATUS COLUMN IS HERE AND THE PROJECTION CANNOT TOUCH IT. That is the
-- whole security property, and it is asserted by the scenario test: the
-- projection role holds a COLUMN-SCOPED UPDATE on exactly these two columns,
-- so `status` is unreachable. A worker that could move a case from
-- PENDING_MAKER to APPROVED is not a worker writing a risk grade.
-- ---------------------------------------------------------------------------
CREATE TABLE workflow.kyc_applications (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    client_id uuid NOT NULL,
    session_id uuid NOT NULL,
    customer_reference text,
    status text NOT NULL CHECK (status IN (
            'IN_PROGRESS', 'PENDING_MAKER', 'PENDING_CHECKER',
            'ACCEPTED', 'REJECTED', 'FAILED', 'ABANDONED')),
    review_model text NOT NULL CHECK (review_model IN (
            'SINGLE', 'FOUR_EYES', 'RISK_BASED')),
    risk_score numeric,
    risk_grade text,
    branch_code text,
    completed_steps jsonb NOT NULL DEFAULT '[]'::jsonb,
    failed_at_step text,
    submitted_at timestamptz,
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT ck_kyc_applications_submitted_at
        CHECK (submitted_at IS NOT NULL OR status = 'IN_PROGRESS'),
    CONSTRAINT ck_kyc_applications_not_failed_under_review
        CHECK (failed_at_step IS NULL OR status IN ('FAILED', 'ABANDONED'))
);

CREATE UNIQUE INDEX idx_kyc_applications_session
    ON workflow.kyc_applications (session_id);

ALTER TABLE workflow.kyc_applications ENABLE ROW LEVEL SECURITY;
ALTER TABLE workflow.kyc_applications FORCE ROW LEVEL SECURITY;

CREATE POLICY tenant_isolation ON workflow.kyc_applications
    USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid);

GRANT SELECT, INSERT, UPDATE ON workflow.kyc_applications TO ekyc_workflow_app;

-- ---------------------------------------------------------------------------
-- The worker's nine capability schemas.
-- ---------------------------------------------------------------------------
CREATE ROLE ekyc_document_app LOGIN PASSWORD 'ekyc_local_dev' NOSUPERUSER NOCREATEDB
  NOCREATEROLE NOBYPASSRLS;
CREATE SCHEMA document AUTHORIZATION ekyc_document_app;
GRANT USAGE ON SCHEMA document TO ekyc_document_app;

-- The document module's WRITER role (worker task 8.7).
--
-- The document role above can read a document and upload one. It cannot CHANGE
-- one. A document's status changes — the quality gate rejects a bad capture
-- (task 8.13), a review quarantines one — and that is a different power from
-- "read it" and "upload it".
--
-- So the update power lives here, in its own role. A role that could both
-- upload a document and then mark its own upload rejected could hide a
-- document it should not have accepted, and a document nobody can find is a
-- document a bank cannot verify and a customer cannot dispute.
--
-- NO DELETE. Removing a document's ciphertext is a compliance action, and it
-- belongs to a named retention role when that requirement lands — not to a
-- general service capability.
--
-- The table-level grant is in the worker's document/V1__create_documents.sql,
-- because a GRANT on a table that does not exist yet fails, and this script
-- runs BEFORE Flyway creates the table.
CREATE ROLE ekyc_document_service LOGIN PASSWORD 'ekyc_local_dev' NOSUPERUSER NOCREATEDB
  NOCREATEROLE NOBYPASSRLS;
GRANT USAGE ON SCHEMA document TO ekyc_document_service;

CREATE ROLE ekyc_ocr_app LOGIN PASSWORD 'ekyc_local_dev' NOSUPERUSER NOCREATEDB
  NOCREATEROLE NOBYPASSRLS;
CREATE SCHEMA ocr AUTHORIZATION ekyc_ocr_app;
GRANT USAGE ON SCHEMA ocr TO ekyc_ocr_app;

-- The OCR module's writer (worker task 8.12). Recording what the engine READ is
-- an INSERT and belongs to ekyc_ocr_app; recording what the CUSTOMER claimed it
-- should be is an UPDATE of a critical identity field, and it is a different
-- power — see the role's full explanation in the platform's 02-worker-roles.sql.
--
-- The table-level grant is in the worker's ocr/V1__create_ocr_results.sql,
-- because a GRANT on a table that does not exist yet fails, and this script
-- runs BEFORE Flyway creates the table.
CREATE ROLE ekyc_ocr_service LOGIN PASSWORD 'ekyc_local_dev' NOSUPERUSER NOCREATEDB
  NOCREATEROLE NOBYPASSRLS;
GRANT USAGE ON SCHEMA ocr TO ekyc_ocr_service;

-- The OCR SERVICE role also needs USAGE on the AUDIT schema, because the
-- correction and its audit event must commit in ONE transaction. Two
-- DataSources would mean two connections and two commits — Spring binds a
-- transaction's connection by DataSource INSTANCE — and a correction that
-- committed without its audit event would leave a changed critical identity
-- field with no record of who changed it.
--
-- The GRANT cannot be here: the audit schema does not exist yet at this point
-- in the script, and a GRANT on a schema that does not exist fails. It is
-- below, immediately after the audit schema is created.

CREATE ROLE ekyc_face_app LOGIN PASSWORD 'ekyc_local_dev' NOSUPERUSER NOCREATEDB
  NOCREATEROLE NOBYPASSRLS;
CREATE SCHEMA face AUTHORIZATION ekyc_face_app;
GRANT USAGE ON SCHEMA face TO ekyc_face_app;

-- The FACE SERVICE role (worker task 10.3). It assesses liveness, compares faces and
-- records the results.
--
-- WHY A SEPARATE ROLE FROM ekyc_face_app. The role that administers the tables is not
-- the role the running service uses. Splitting them means a compromise of the service
-- role does not hand over the ability to re-grant or re-own the schema.
--
-- AND WHY IT IS SHARPER THAN THE OTHER MODULES. A screening result is a regulatory
-- statement about a named person's NAME. A liveness or face-match result is a
-- regulatory statement about a named person's FACE. A role that could rewrite a
-- biometric result could make the bank's evidence of its own identity verification say
-- something else — so the rows are APPEND-ONLY: SELECT and INSERT, never UPDATE,
-- never DELETE.
--
-- TWO SCHEMAS, BECAUSE THE RESULT AND ITS AUDIT EVENT MUST COMMIT TOGETHER. The face
-- service writes to face.liveness_results and face.face_match_results AND to
-- audit.audit_events, and a stored liveness verdict with no audit event is a verdict
-- nobody can show was made. Two DataSources would mean two connections and two
-- commits, because Spring binds a transaction's connection by DataSource INSTANCE.
--
-- The table-level grants are in the worker's face/V1__create_face_tables.sql and in
-- the audit schema's own migration (audit/V9), because a GRANT on a table that does not
-- exist yet fails and this script runs BEFORE Flyway creates the tables.
CREATE ROLE ekyc_face_service LOGIN PASSWORD 'ekyc_local_dev' NOSUPERUSER NOCREATEDB
  NOCREATEROLE NOBYPASSRLS;
GRANT USAGE ON SCHEMA face TO ekyc_face_service;

-- AND ON THE AUDIT SCHEMA — for the same reason the risk service and the screening
-- service have it: the face result and its audit event must commit together. That
-- grant is BELOW, immediately after the audit schema is created, because a GRANT on a
-- schema that does not exist yet fails.

CREATE ROLE ekyc_screening_app LOGIN PASSWORD 'ekyc_local_dev' NOSUPERUSER NOCREATEDB
  NOCREATEROLE NOBYPASSRLS;
CREATE SCHEMA screening AUTHORIZATION ekyc_screening_app;
GRANT USAGE ON SCHEMA screening TO ekyc_screening_app;

-- The SCREENING SERVICE role (worker task 9.5). It runs the screening and records the
-- result.
--
-- WHY A SEPARATE ROLE FROM ekyc_screening_app. The role that administers the tables is
-- not the role the running service uses. Splitting them means a compromise of the
-- service role does not hand over the ability to re-grant or re-own the schema.
--
-- TWO SCHEMAS, BECAUSE THE SCREENING AND ITS AUDIT EVENT MUST COMMIT TOGETHER. The
-- screening service writes to screening.screening_requests AND to audit.audit_events,
-- and a stored screening with no audit event is a decision nobody can see was made —
-- and for a SKIPPED screening, which is the row that records that a customer's name was
-- never sent to a provider, an un-audited skip is a skip nobody can demonstrate
-- happened. Two DataSources would mean two connections and two commits, because
-- Spring binds a transaction's connection by DataSource INSTANCE.
--
-- The table-level grants are in the worker's screening/V1__create_screening_tables.sql
-- and in the audit schema's own migration (audit/V6), because a GRANT on a table that
-- does not exist yet fails and this script runs BEFORE Flyway creates the tables.
--
-- NO UPDATE, NO DELETE, NO DDL. The screening rows stay append-only, and the audit
-- trail stays append-only.
CREATE ROLE ekyc_screening_service LOGIN PASSWORD 'ekyc_local_dev' NOSUPERUSER NOCREATEDB
  NOCREATEROLE NOBYPASSRLS;
GRANT USAGE ON SCHEMA screening TO ekyc_screening_service;

-- AND ON THE AUDIT SCHEMA — for the same reason the risk service has it: the
-- screening request and its audit event must commit together. That grant is BELOW,
-- immediately after the audit schema is created, because a GRANT on a schema that does
-- not exist yet fails.

CREATE ROLE ekyc_risk_app LOGIN PASSWORD 'ekyc_local_dev' NOSUPERUSER NOCREATEDB
  NOCREATEROLE NOBYPASSRLS;
CREATE SCHEMA risk AUTHORIZATION ekyc_risk_app;
GRANT USAGE ON SCHEMA risk TO ekyc_risk_app;

-- The RISK SERVICE role (worker task 9.4). It evaluates cases and records a
-- Maker's override of a grade.
--
-- WHY A SEPARATE ROLE FROM ekyc_risk_app. Evaluating a case and OVERRIDING a
-- human decision about it are different powers. A role that could do both on its
-- own initiative could compute a score and then change it without anybody having
-- decided anything, and the override record — which exists precisely so that a
-- human decision is attributable — would say "MAKER" for something no Maker did.
--
-- So ekyc_risk_service may INSERT results and overrides and READ the
-- configuration; ekyc_risk_app has no rights on results or overrides at all.
--
-- ONE POOL, THREE SCHEMAS. The risk service writes to risk.risk_results AND to
-- audit.audit_events, and those two writes must commit TOGETHER: a stored risk
-- result with no audit event is a decision nobody can see was made, and an audit
-- event for a result that does not exist is an event about nothing. Two
-- DataSources would mean two connections and two commits — Spring binds a
-- transaction's connection by DataSource INSTANCE.
--
-- The third schema is ocr, and it is READ-ONLY, and the reason is scenario #15:
-- a correction to a CRITICAL field flags the case as HIGH RISK, and the risk
-- module is the module that grades the case. The flag lives in the OCR module's
-- table because only the OCR module knows which fields are CRITICAL.
--
-- The table-level grants are in the worker's risk/V1__create_risk_tables.sql, in
-- the audit schema's own migration, and in the ocr schema's own migration
-- (ocr/V3), because a GRANT on a table that does not exist yet fails and this
-- script runs BEFORE Flyway creates the tables.
CREATE ROLE ekyc_risk_service LOGIN PASSWORD 'ekyc_local_dev' NOSUPERUSER NOCREATEDB
  NOCREATEROLE NOBYPASSRLS;
GRANT USAGE ON SCHEMA risk TO ekyc_risk_service;

-- ---------------------------------------------------------------------------
-- ekyc_risk_projection — the RISK-GRADE WRITER (worker task 9.4's write-back;
-- scenarios #8 and #15).
--
-- A separate role from `ekyc_risk_service` above, and the separation is the
-- point: the risk service's role evaluates a case and stores the result, and it
-- holds NO privilege on `workflow` at all. Widening it would give the module
-- that COMPUTES a grade the ability to DECIDE what the case says about it.
--
-- And the write it needs is NOT a table-level UPDATE. A whole-row UPDATE on
-- workflow.kyc_applications would let the worker change `status`, and `status`
-- is the workflow's authority. So this role holds a COLUMN-SCOPED UPDATE on
-- exactly two columns — `risk_grade` and `risk_score` — and NOTHING else on
-- that table. That grant is made by the API's
-- workflow/V12__grant_risk_projection.sql, because the API owns that table.
--
-- ONE POOL, THREE SCHEMAS. The evaluation writes to risk.risk_results, to
-- audit.audit_events and to workflow.kyc_applications, and those three writes
-- must commit TOGETHER — a case carrying a grade that no risk result supports is
-- exactly the case a regulator looks at. Two DataSources would mean two
-- connections and two commits.
--
-- The table-level grants are NOT here — a GRANT on a table that does not exist
-- yet FAILS, and this script runs BEFORE Flyway creates the tables. They live in
-- the worker's risk/V2__grant_risk_projection.sql, in audit/V8, and in the API's
-- workflow/V12__grant_risk_projection.sql.
--
-- IT ALSO DOES NOT BYPASS RLS. It is an ordinary application role the worker
-- connects as; a BYPASSRLS version could write any tenant's risk grade with no
-- tenant context at all.
-- ---------------------------------------------------------------------------
CREATE ROLE ekyc_risk_projection LOGIN PASSWORD 'ekyc_local_dev' NOSUPERUSER NOCREATEDB
  NOCREATEROLE NOBYPASSRLS;
GRANT USAGE ON SCHEMA risk TO ekyc_risk_projection;
-- THE AUDIT SCHEMA USAGE IS GRANTED BELOW, where the `audit` schema exists —
-- a GRANT on a schema that does not exist yet FAILS, and the schemas are created
-- further down this script.

CREATE ROLE ekyc_notification_app LOGIN PASSWORD 'ekyc_local_dev' NOSUPERUSER NOCREATEDB
  NOCREATEROLE NOBYPASSRLS;
CREATE SCHEMA notification AUTHORIZATION ekyc_notification_app;
GRANT USAGE ON SCHEMA notification TO ekyc_notification_app;

-- The NOTIFICATION SERVICE role (worker task 9.6). It sends the customer's message and
-- records that it did.
--
-- WHY A SEPARATE ROLE FROM ekyc_notification_app. Administering a table and sending a
-- customer's message are different powers. A role that could both on its own initiative
-- could send a customer's KYC decision AND rewrite the record that it was sent — and a
-- notification log that can be quietly altered is not evidence that the customer was
-- told.
--
-- TWO SCHEMAS, BECAUSE THE NOTIFICATION AND ITS AUDIT EVENT MUST COMMIT TOGETHER. The
-- notification service writes to notification.notification_log AND to audit.audit_events,
-- and a recorded notification with no audit event is a record nobody can see was made.
-- Two DataSources would mean two connections and two commits, because Spring binds a
-- transaction's connection by DataSource INSTANCE.
--
-- The table-level grants are in the worker's notification/V1__create_notification_log.sql
-- and in the audit schema's own migration (audit/V7), because a GRANT on a table that
-- does not exist yet fails and this script runs BEFORE Flyway creates the tables.
--
-- NO UPDATE, NO DELETE, NO DDL. The notification log stays append-only, and so does the
-- audit trail.
CREATE ROLE ekyc_notification_service LOGIN PASSWORD 'ekyc_local_dev' NOSUPERUSER NOCREATEDB
  NOCREATEROLE NOBYPASSRLS;
GRANT USAGE ON SCHEMA notification TO ekyc_notification_service;

-- AND ON THE AUDIT SCHEMA — that grant is BELOW, immediately after the audit schema is
-- created, because a GRANT on a schema that does not exist yet fails.

CREATE ROLE ekyc_webhook_app LOGIN PASSWORD 'ekyc_local_dev' NOSUPERUSER NOCREATEDB
  NOCREATEROLE NOBYPASSRLS;
CREATE SCHEMA webhook AUTHORIZATION ekyc_webhook_app;
GRANT USAGE ON SCHEMA webhook TO ekyc_webhook_app;

-- The WEBHOOK SERVICE role (worker task 9.7). It delivers a verdict to the bank
-- and records what happened.
--
-- WHY A SEPARATE ROLE FROM ekyc_webhook_app. Administering a table and delivering
-- a bank's verdict are different powers. A role that could both on its own
-- initiative could deliver a verdict AND rewrite the record that it was
-- delivered — and a delivery log that can be quietly altered is not evidence
-- that the bank was told.
--
-- AND IT MAY UPDATE, WHICH NO OTHER SERVICE ROLE IN THE WORKER MAY. The retry
-- schedule needs it: a delivery's attempt count and next attempt time change as
-- the delivery progresses, and there is no way to run a schedule that only ever
-- appends. A delivery that could never be marked DELIVERED would retry five
-- times at a bank that had already accepted the first.
--
-- NO DELETE, ON EITHER TABLE. The bank's evidence of what it was told must not
-- be erasable by the platform.
--
-- The table-level grants are in the worker's
-- webhook/V1__create_webhook_deliveries.sql, because a GRANT on a table that
-- does not exist yet fails and this script runs BEFORE Flyway creates it.
CREATE ROLE ekyc_webhook_service LOGIN PASSWORD 'ekyc_local_dev' NOSUPERUSER NOCREATEDB
  NOCREATEROLE NOBYPASSRLS;
GRANT USAGE ON SCHEMA webhook TO ekyc_webhook_service;

-- AND ON `shared` — FOR THE DEAD LETTER (worker task 9.7).
--
-- MASTER.md task 9.7: "five attempts, then the delivery is marked FAILED and the payload
-- goes to the DLT". The payload must survive the failure, and it must survive it TOGETHER
-- with the FAILED mark — a delivery marked FAILED whose payload was never parked is a
-- payload that is gone.
--
-- So the dead letter is written to shared.outbox in the SAME TRANSACTION as the FAILED
-- update. A transaction's connection is bound by DataSource INSTANCE, so the webhook
-- service's pool spans BOTH `webhook` and `shared`, and the role holds rights on both.
--
-- The table-level grant on shared.outbox is the API's (`shared`'s DDL is the API's,
-- decision D8) and lands in the API's shared/V1__create_outbox.sql.
--
-- The SCHEMA-level grant itself is DOWN BELOW, next to `CREATE SCHEMA shared` — a GRANT
-- ON SCHEMA fails when the schema does not exist yet, and `shared` is created after
-- `webhook` in this script.

-- ---------------------------------------------------------------------------
-- The webhook RETRY JOB's tenant discovery (worker task 9.7).
--
-- The same pattern as ekyc_audit_discovery, and for the same reason. The retry job
-- asks "which deliveries are due?" with no tenant context set, and under default-deny
-- RLS with FORCE that returns ZERO ROWS — not an error, zero rows. The job would
-- report "nothing is due", every time, forever.
--
-- NOLOGIN is the load-bearing part: the role cannot be connected to, so its BYPASSRLS
-- is usable only through the SECURITY DEFINER function it owns. The job's own role
-- still cannot read a single row; the function gives it a tenant LIST, and the job
-- then reads each tenant's due deliveries under that tenant's own context.
-- ---------------------------------------------------------------------------
CREATE ROLE ekyc_webhook_discovery NOLOGIN NOSUPERUSER NOCREATEDB
  NOCREATEROLE BYPASSRLS;
-- USAGE is REQUIRED: the function's body executes with its OWNER's privileges, and
-- the body's `webhook.webhook_deliveries` reference must resolve against the `webhook`
-- schema by that owner. Without it the function fails at runtime for every caller.
GRANT USAGE ON SCHEMA webhook TO ekyc_webhook_discovery;

CREATE ROLE ekyc_audit_app LOGIN PASSWORD 'ekyc_local_dev' NOSUPERUSER NOCREATEDB
  NOCREATEROLE NOBYPASSRLS;
CREATE SCHEMA audit AUTHORIZATION ekyc_audit_app;
GRANT USAGE ON SCHEMA audit TO ekyc_audit_app;

-- The OCR CORRECTION SERVICE's right on the audit schema (worker task 8.12).
--
-- The correction path writes to ocr.ocr_results, to ocr.ocr_risk_flags AND to
-- audit.audit_events, and those three writes must commit TOGETHER. Two
-- DataSources would mean two connections and two commits, because Spring binds
-- a transaction's connection by DataSource INSTANCE — and a correction that
-- committed without its audit event would leave a changed critical identity
-- field with no record of who changed it, which is the exact state the
-- requirement forbids ("every correction is AUDITED — who corrected, when, from
-- what, to what").
--
-- So the correction service uses ONE pool whose role holds rights on both
-- schemas, exactly as the audit consumer already does for audit + shared.
--
-- The table-level grant (INSERT on audit.audit_events, and no DELETE) is in the
-- worker's ocr/V2__flag_high_risk_corrections.sql, because a GRANT on a table
-- that does not exist yet fails and this script runs BEFORE Flyway creates it.
GRANT USAGE ON SCHEMA audit TO ekyc_ocr_service;

-- The RISK SERVICE's right on the audit schema (worker task 9.4).
--
-- The risk service writes to risk.risk_results AND to audit.audit_events, and
-- those two writes must commit in ONE transaction — for the same reason the
-- correction path does. See the role's explanation above.
--
-- The table-level grant (INSERT on audit.audit_events, and no DELETE) is in the
-- AUDIT schema's own migration, because a GRANT on a table that does not exist yet
-- fails and this script runs BEFORE Flyway creates it.
GRANT USAGE ON SCHEMA audit TO ekyc_risk_service;

-- The RISK PROJECTION's right on the AUDIT schema (worker task 9.4's write-back).
--
-- The projection role writes the evaluation's audit event alongside the result and
-- the case's grade, so all three are ONE transaction. The table-level grants
-- (SELECT, INSERT on audit.audit_events, and no UPDATE and no DELETE) are in the
-- AUDIT schema's own migration — audit/V8__grant_risk_projection_audit.sql —
-- because a GRANT on a table that does not exist yet fails and this script runs
-- BEFORE Flyway creates it.
GRANT USAGE ON SCHEMA audit TO ekyc_risk_projection;

-- The RISK SERVICE's right on the OCR schema (worker task 9.4, scenario #15).
--
-- The risk module must READ the HIGH RISK flag, because a correction to a
-- CRITICAL field is itself a risk signal. The flag lives in the OCR module's
-- table because only the OCR module knows which fields are CRITICAL.
--
-- The table-level grant is SELECT only, and lives in the OCR schema's own
-- migration (ocr/V3), because a GRANT on a table that does not exist yet fails
-- and this script runs BEFORE Flyway creates it.
GRANT USAGE ON SCHEMA ocr TO ekyc_risk_service;

-- The SCREENING SERVICE's right on the audit schema (worker task 9.5).
--
-- The screening service writes to screening.screening_requests AND to
-- audit.audit_events, and those two writes must commit in ONE transaction — for the
-- same reason the correction path and the risk path do. See the role's explanation
-- above.
--
-- AND THE SKIP IS THE ROW THAT MOST NEEDS IT. A skipped screening is the record that a
-- customer's name was never sent to a screening provider, and an un-audited skip is a
-- skip nobody can demonstrate happened.
--
-- The table-level grant (INSERT on audit.audit_events, and no DELETE) is in the AUDIT
-- schema's own migration (audit/V6), because a GRANT on a table that does not exist yet
-- fails and this script runs BEFORE Flyway creates it.
GRANT USAGE ON SCHEMA audit TO ekyc_screening_service;

-- The FACE SERVICE's right on the audit schema (worker task 10.3).
--
-- The face service writes to face.liveness_results and face.face_match_results AND to
-- audit.audit_events, and those two writes must commit in ONE transaction — for the
-- same reason the correction path, the risk path and the screening path do. See the
-- role's explanation above.
--
-- AND HERE THE MISSING AUDIT EVENT IS WORST. A liveness verdict with no audit event is
-- a verdict the bank cannot demonstrate was ever made, and the bank's regulator will
-- ask exactly that question about the one record that says "we checked this customer
-- was really there".
--
-- The table-level grant (INSERT on audit.audit_events, and no DELETE) is in the AUDIT
-- schema's own migration (audit/V9), because a GRANT on a table that does not exist yet
-- fails and this script runs BEFORE Flyway creates it.
GRANT USAGE ON SCHEMA audit TO ekyc_face_service;

-- The NOTIFICATION SERVICE's right on the audit schema (worker task 9.6).
--
-- The notification service writes to notification.notification_log AND to
-- audit.audit_events, and those two writes must commit in ONE transaction — for the
-- same reason the correction path, the risk path and the screening path do. See the
-- role's explanation above.
--
-- The table-level grant (INSERT on audit.audit_events, and no DELETE) is in the AUDIT
-- schema's own migration (audit/V7), because a GRANT on a table that does not exist yet
-- fails and this script runs BEFORE Flyway creates it.
GRANT USAGE ON SCHEMA audit TO ekyc_notification_service;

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

-- AND the WEBHOOK SERVICE, for the dead letter (worker task 9.7).
--
-- The webhook service's pool spans BOTH `webhook` and `shared`, because the dead letter
-- and the delivery's FAILED mark must commit TOGETHER — and a transaction's connection is
-- bound by DataSource INSTANCE, so one role spanning both schemas is what makes the two
-- writes atomic. The grant is HERE, next to the schema's creation, because a GRANT ON
-- SCHEMA fails when the schema does not exist yet.
--
-- The table-level grant on shared.outbox is the API's (`shared`'s DDL is the API's,
-- decision D8) and lands in the API's shared/V1__create_outbox.sql.
GRANT USAGE ON SCHEMA shared TO ekyc_webhook_service;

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
-- AND A THIRD SCHEMA, FOR TASK 5.13.
--
-- The consumer also writes the audit READ PROJECTION into `workflow.audit_projection`,
-- so the API can serve a case's decision trail from its own schema. That write must
-- commit with the audit write, so it goes through the same pool, on the same connection,
-- in the same transaction.
--
-- The privilege is the narrowest in the platform: INSERT on that one table and NOTHING
-- ELSE. No SELECT (the worker appends and never reads back — and a role that could read
-- every tenant's projection could read every tenant's audit trail through it), no
-- UPDATE, no DELETE, no DDL, and no rights on any other table in `workflow`.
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

-- ---------------------------------------------------------------------------
-- The AUDIT RETENTION role (worker task 5.10).
--
-- The ONLY role that may DELETE an audit row. The consumer deliberately does
-- NOT have DELETE: the audit trail is append-only by design (decision D20), and
-- a role that writes audit rows must not be able to erase them.
--
-- The table-level grants are in the migration that creates the table
-- (audit/V2__create_audit_retention.sql), because a GRANT on a table that does
-- not exist yet fails — and this script runs BEFORE Flyway creates it.
-- ---------------------------------------------------------------------------
CREATE ROLE ekyc_audit_retention LOGIN PASSWORD 'ekyc_local_dev' NOSUPERUSER NOCREATEDB
  NOCREATEROLE NOBYPASSRLS;
GRANT USAGE ON SCHEMA audit TO ekyc_audit_retention;

-- ---------------------------------------------------------------------------
-- The AUDIT DISCOVERY role — the platform's ONE BYPASSRLS exception.
--
-- It exists so the retention job can list the tenants that have audit rows. The
-- obvious SELECT returns zero rows (the audit table's RLS policy is default-deny
-- and this role is NOBYPASSRLS), so the job would silently purge nothing.
--
-- It owns audit.distinct_client_ids(), a SECURITY DEFINER function that returns
-- the distinct client_ids and nothing else. It holds NO table privileges, and
-- nothing logs in as it except the function's own execution.
--
-- BYPASSRLS, and NOT superuser: it needs to read past the policy, nothing more.
-- ---------------------------------------------------------------------------
CREATE ROLE ekyc_audit_discovery NOLOGIN NOSUPERUSER NOCREATEDB
  NOCREATEROLE BYPASSRLS;
-- USAGE is REQUIRED: the function's body executes with its OWNER's privileges, and
-- the body's `audit.audit_events` reference must resolve against the `audit` schema
-- by that owner. Without it the function fails at runtime for every caller.
-- Schema USAGE is only the right to RESOLVE names — it is not table access.
GRANT USAGE ON SCHEMA audit TO ekyc_audit_discovery;
