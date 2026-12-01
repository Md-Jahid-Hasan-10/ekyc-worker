-- ---------------------------------------------------------------------------
-- A probe table in the document schema, for the worker's integration tests only.
--
-- WHY THIS IS A TEST FIXTURE AND NOT A PRODUCTION MIGRATION
--
-- Task 5.1's integration test needs to prove two things:
--   1. a table in the document schema does NOT appear in the audit schema
--   2. the per-schema Flyway instances keep the schemas apart
--
-- To prove (1) it needs a table in the document schema that is not the audit
-- table. The REAL document table belongs to task 8.7 and has a specific shape
-- — document_type FRONT|BACK, encrypted_content BYTEA, encryption_key_version,
-- a 10 MB size limit enforced at the service boundary, signed download URLs.
-- Writing a different-shaped document table here would collide with 8.7 when
-- it lands, and two migrations cannot both create a table in the same schema
-- with the same version number.
--
-- So this is a fixture, in the test resources, applied by the test. It is
-- named `document_probe` rather than `documents` so it can never be mistaken
-- for the real table and can never collide with task 8.7's migration.
--
-- It lives in db/migration/document/ so the FlywayFactory's per-schema
-- locations pattern (classpath:db/migration/<schema>) finds it — which is
-- itself part of what the test proves.
-- ---------------------------------------------------------------------------

CREATE TABLE document.document_probe (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    client_id uuid NOT NULL,
    label text NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now()
);

GRANT USAGE ON SCHEMA document TO ekyc_document_app;
GRANT SELECT, INSERT ON document.document_probe TO ekyc_document_app;

ALTER TABLE document.document_probe ENABLE ROW LEVEL SECURITY;
ALTER TABLE document.document_probe FORCE ROW LEVEL SECURITY;

CREATE POLICY tenant_isolation ON document.document_probe
    USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid);
