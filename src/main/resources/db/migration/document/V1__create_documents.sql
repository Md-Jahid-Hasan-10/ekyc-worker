-- ---------------------------------------------------------------------------
-- document.documents — the encrypted customer document store.
--
-- The document schema belongs to the WORKER. The document module (task 8.7)
-- lives entirely in ekyc-worker: the schema, its migrations, the encryption
-- service and the storage implementations.
--
-- WHAT IS IN THIS TABLE
--
-- A customer's ID document, in two halves (FRONT and BACK), encrypted with a
-- PER-CLIENT data key before it is written. The row holds the ciphertext, the
-- wrapped data key that can decrypt it, the key version, the GCM tag, and the
-- IV. It does NOT hold the plaintext — not even briefly, not even in a
-- different column.
--
-- THE ENCRYPTION SHAPE (AES-256-GCM)
--
--   per-client data key  ──wrapped by──▶  KMS master key
--          │
--          │ encrypts
--          ▼
--   document bytes  ──▶  ciphertext || GCM tag
--                          │
--                          └── IV (per document, stored alongside)
--
-- Why a per-client data key rather than one platform key: the blast radius of
-- a leaked key is one tenant instead of every tenant. Why the tag is stored
-- SEPARATELY rather than appended to the ciphertext: GCM's authentication tag
-- is what proves the ciphertext was not tampered with, and a decryption that
-- omits it either fails outright or — worse, in a hand-rolled implementation —
-- silently skips the check. MASTER.md calls this out explicitly: "omitting the
-- tag means the ciphertext is not actually authenticated". The tag is a
-- NOT NULL column for that reason.
--
-- WHY THE WRAPPED KEY AND THE KEY VERSION LIVE ON THE ROW
--
-- Two reasons, and they are different:
--
--   * The wrapped key is on the row so that the document can be decrypted at
--     all. The KMS unwraps it; the KMS never stores it.
--   * The key version is on the row so that a KEY ROTATION is possible. When
--     the master key is rotated, the data key is re-wrapped under the new
--     master key and the version increments. A row that does not say which
--     key version it was wrapped under cannot be re-wrapped, and cannot be
--     decrypted after the old master key is retired.
--
-- WHY THE HASH IS OVER THE PLAINTEXT
--
-- sha256_hash is the hash of the ORIGINAL bytes, not of the ciphertext. It is
-- what proves the bytes that were decrypted are the bytes that were uploaded:
-- GCM already guarantees nobody altered the ciphertext, but the hash also
-- detects a document that was substituted wholesale — a valid ciphertext of a
-- different image — which GCM alone would not notice. The hash is over the
-- plaintext because that is the thing whose integrity the customer cares
-- about.
--
-- THE SIZE CAP
--
-- byte_size is the length of the ORIGINAL bytes. The 10 MB maximum is
-- enforced at the SERVICE boundary, before any bytes are buffered, so an
-- oversized upload is refused without ever being held in memory. The column
-- exists so the cap can be checked against what was actually stored, and so
-- the quota accounting has a number to sum.
--
-- WHY THE STATUS COLUMN
--
-- A document's lifecycle is not just "present". A row can be stored and then
-- rejected by the quality gate (task 8.13), quarantined, or marked for
-- deletion by the retention job. The status column carries that lifecycle so
-- a rejected document is not served to a reviewer.
-- ---------------------------------------------------------------------------

CREATE TABLE document.documents (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),

    -- The tenant. NOT NULL, and the column the RLS policy reads.
    client_id uuid NOT NULL,

    -- The KYC session the document belongs to. Nullable: a document may be
    -- uploaded before it is attached to a session.
    session_id uuid,

    -- FRONT or BACK. A CHECK constraint rather than an enum type, because the
    -- CHECK and the column live in one migration and cannot drift, and
    -- because adding a third side later is a migration either way.
    document_type text NOT NULL CHECK (document_type IN ('FRONT', 'BACK')),

    -- The ciphertext. BYTEA, and NOT NULL: a row with no ciphertext is not a
    -- document.
    encrypted_content bytea NOT NULL,

    -- The GCM authentication tag. NOT NULL, and it is a separate column
    -- rather than a suffix of the ciphertext so that the "was it actually
    -- authenticated?" question has an unambiguous answer in the schema.
    --
    -- 16 bytes, because GCM's tag is 128 bits.
    encryption_tag bytea NOT NULL,

    -- The GCM IV for this document. 12 bytes is the standard GCM IV length
    -- and the one that avoids the internal hash-based derivation. A random
    -- IV per document, never reused with the same key.
    encryption_iv bytea NOT NULL,

    -- The per-client data key, WRAPPED by the KMS master key. The KMS never
    -- stores it unwrapped; this column holds only the wrapped form.
    wrapped_data_key bytea NOT NULL,

    -- Which version of the master key the data key was wrapped under. It is
    -- what makes a rotation possible — see the header.
    encryption_key_version integer NOT NULL,

    mime_type text NOT NULL,
    byte_size bigint NOT NULL,
    sha256_hash text NOT NULL,

    -- The lifecycle status: STORED, QUALITY_REJECTED, QUARANTINED or DELETED.
    status text NOT NULL DEFAULT 'STORED'
        CHECK (status IN ('STORED', 'QUALITY_REJECTED', 'QUARANTINED', 'DELETED')),

    uploaded_at timestamptz NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now()
);

-- ---------------------------------------------------------------------------
-- Indexes.
--
-- The download path looks a document up by its id, and the id is the primary
-- key, so no index is needed for that.
--
-- The session path — "which documents did this session upload?" — is the query
-- the review screen makes, and it is per tenant. The index leads with
-- client_id so it serves the tenant filter as well as the session filter.
-- ---------------------------------------------------------------------------
CREATE INDEX idx_documents_client_session
    ON document.documents (client_id, session_id);

-- The retention job's work list — "this tenant's documents past their
-- retention period" — is per tenant and by age, so the same shape.
CREATE INDEX idx_documents_client_created_at
    ON document.documents (client_id, created_at);

-- ---------------------------------------------------------------------------
-- Grants.
--
-- The document role gets SELECT and INSERT ONLY. NO UPDATE, NO DELETE.
--
-- The asymmetry with the audit table is deliberate and worth stating: the
-- audit table is append-only because tamper evidence depends on nobody being
-- able to rewrite history. The document table is not append-only for the same
-- reason — a document's status legitimately changes (task 8.13 rejects a bad
-- capture, the retention job eventually removes it) — but the role that
-- READS documents still should not be the role that can rewrite them, and the
-- status change belongs to a separate, narrower power.
--
-- So there are two roles here:
--
--   ekyc_document_app          SELECT, INSERT   -- read and upload
--   ekyc_document_service      SELECT, INSERT, UPDATE   -- the service that
--                                                     -- changes a document's
--                                                     -- status
--
-- The service role still gets NO DELETE: removing a document's ciphertext is
-- not something a service that uploads documents should be able to do on its
-- own, and the retention job will get its own role when the retention
-- requirement lands. A document that must be deleted is a compliance
-- obligation, and compliance obligations are met by a named role with a
-- named, auditable grant — not by a general capability.
-- ---------------------------------------------------------------------------
GRANT USAGE ON SCHEMA document TO ekyc_document_app;
GRANT SELECT, INSERT ON document.documents TO ekyc_document_app;

GRANT USAGE ON SCHEMA document TO ekyc_document_service;
GRANT SELECT, INSERT, UPDATE ON document.documents TO ekyc_document_service;

-- ---------------------------------------------------------------------------
-- Row Level Security.
--
-- Every row has client_id, so RLS applies with the canonical policy — IN THIS
-- SAME FILE, so the table and its policy cannot drift apart (decision D43).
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
ALTER TABLE document.documents ENABLE ROW LEVEL SECURITY;
ALTER TABLE document.documents FORCE ROW LEVEL SECURITY;

CREATE POLICY tenant_isolation ON document.documents
    USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid);

-- ---------------------------------------------------------------------------
-- Verify. Do not report success without re-reading the database.
--
-- The check that matters most is that the RLS policy is actually IN FORCE. A
-- table with the policy created but the FORCE missing lets the table OWNER
-- read every tenant's documents, and the owner is the role the migrations run
-- as — so the escape hatch would be open to the very code that administers
-- the table.
-- ---------------------------------------------------------------------------
DO $$
DECLARE
  rls_enabled boolean;
  rls_forced boolean;
  policy_exists boolean;
  app_has_delete boolean;
  service_has_delete boolean;
BEGIN
  SELECT c.relrowsecurity INTO rls_enabled
    FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
    WHERE c.relname = 'documents' AND n.nspname = 'document';

  SELECT c.relforcerowsecurity INTO rls_forced
    FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
    WHERE c.relname = 'documents' AND n.nspname = 'document';

  IF NOT rls_enabled THEN
    RAISE EXCEPTION
      'document.documents must have Row Level Security ENABLED — without it every '
      'tenant reads every other tenant''s documents';
  END IF;

  IF NOT rls_forced THEN
    RAISE EXCEPTION
      'document.documents must have Row Level Security FORCED — without FORCE the '
      'table owner bypasses the policy, and the owner is the role the migrations run as';
  END IF;

  SELECT count(*) > 0 INTO policy_exists
    FROM pg_policies
    WHERE schemaname = 'document' AND tablename = 'documents' AND policyname = 'tenant_isolation';

  IF NOT policy_exists THEN
    RAISE EXCEPTION
      'document.documents must have the tenant_isolation policy — a table with RLS '
      'enabled but no policy denies EVERY row, which looks like a working default-deny '
      'but reads as "the documents have gone missing"';
  END IF;

  -- The reader role must not be able to DELETE. The service role must not
  -- either: deleting a document's ciphertext is a compliance action, and it
  -- belongs to a named role with its own grant when the retention requirement
  -- lands — not to a general capability.
  SELECT has_table_privilege('ekyc_document_app', 'document.documents', 'DELETE')
    INTO app_has_delete;

  IF app_has_delete THEN
    RAISE EXCEPTION
      'ekyc_document_app must NOT have DELETE on document.documents — the role that '
      'reads and uploads documents must not be able to destroy them';
  END IF;

  SELECT has_table_privilege('ekyc_document_service', 'document.documents', 'DELETE')
    INTO service_has_delete;

  IF service_has_delete THEN
    RAISE EXCEPTION
      'ekyc_document_service must NOT have DELETE on document.documents — deleting a '
      'document''s ciphertext is a compliance action and belongs to a named retention '
      'role, not to the service that uploads documents';
  END IF;
END $$;
