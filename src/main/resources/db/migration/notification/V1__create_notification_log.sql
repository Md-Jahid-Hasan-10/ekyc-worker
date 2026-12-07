-- ---------------------------------------------------------------------------
-- The notification module's table — notification_log.
--
-- The notification schema belongs to the WORKER. The notification module (task 9.6)
-- lives entirely in ekyc-worker: the schema, its migrations, the providers, the
-- templates and the service.
--
-- WHAT THIS TABLE IS
--
--   ONE ROW PER NOTIFICATION ATTEMPT — including the ones that were deliberately NOT
--   sent, and the ones that could not be sent.
--
-- ---------------------------------------------------------------------------
-- WHY A SKIPPED NOTIFICATION IS A ROW
--
-- MASTER.md task 9.6 lists FOUR statuses, and the two SKIPPED ones are the point:
--
--   SENT               the provider accepted the message
--   FAILED             the provider was called and the send did not succeed
--   SKIPPED_NO_ADDRESS the channel was enabled, but there was no deliverable address
--   SKIPPED_DISABLED   the bank's toggle turned this channel off
--
-- "We deliberately did not notify this customer" and "we could not notify this customer"
-- are DIFFERENT FACTS, and a bank asking why its customer heard nothing needs to tell
-- them apart. So a skip leaves a row, with the status that says which kind of skip it
-- was.
--
-- AND NEITHER MAY BE COLLAPSED INTO FAILED. A FAILED row says a provider was called and
-- the send did not succeed — which means a THIRD PARTY'S SYSTEM may hold a copy of the
-- message. A SKIPPED row says no provider was called at all. Those are different answers
-- to the question a data-protection review actually asks, and collapsing them would
-- destroy the answer.
--
-- ---------------------------------------------------------------------------
-- WHY THE RECIPIENT IS MASKED, AND WHY THE DATABASE ENFORCES IT
--
-- MASTER.md task 9.6: "the phone number in the log is MASKED — last 4 digits only".
--
-- The service masks it, but a service that masks it is a CONVENTION, and a convention
-- drifts: a future refactor that passes the raw phone number to the log compiles, passes
-- every test that does not look at the recipient column, and starts writing customers'
-- phone numbers into a table that is read by support staff and exported to the bank.
--
-- So the rule is a CHECK CONSTRAINT as well. `notification_log_no_recipient_secret`
-- refuses a row whose recipient looks like a full email address. A phone number cannot
-- be checked as precisely as an email — the last four digits are all we keep — so the
-- constraint covers the case that can be checked exactly.
--
-- THE CONSTRAINT IS NOT A SUBSTITUTE FOR MASKING. It is the thing that tells you the
-- masking has been removed.
-- ---------------------------------------------------------------------------

CREATE TABLE notification.notification_log (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),

    -- The tenant. NOT NULL, and the column the RLS policy reads.
    client_id uuid NOT NULL,

    -- The KYC session the notification is about.
    session_id uuid NOT NULL,

    -- The case the notification is about, when there was one.
    application_id uuid,

    -- The channel: EMAIL | SMS | BRANCH.
    channel text NOT NULL,

    -- The recipient, MASKED.
    --
    -- A phone: the last four digits only, e.g. '...5678'.
    -- An email: the masked form, e.g. 'a***@example.com'.
    -- NULL when there was no address at all — which is what a SKIPPED_NO_ADDRESS row
    -- says.
    recipient text,

    -- The template that was rendered.
    template_key text NOT NULL,

    -- The parameters that went into the body, as JSON.
    --
    -- NOT THE RAW PARAMETER MAP. It is what was RENDERED, and the renderer's allow-list
    -- has already dropped every parameter the template did not declare. So there is no
    -- reason code in it, no risk score and no threshold — because there is none in any
    -- template's allow-list.
    --
    -- AND NO OTP. The spec says "it stores NO secrets and NO OTPs. Log the OTP hash or
    -- nothing at all." This module logs NOTHING AT ALL: there is no OTP template, and a
    -- customer's decision message never contains a code.
    template_params jsonb,

    -- The provider that ran, and its message id.
    --
    -- NULLABLE, and null on a skipped notification, because no provider ran. These two
    -- columns are what MASTER.md's R15 is about: "the provider records the provider name
    -- and model version on every result — an OSS or mock result must never be mistaken
    -- for a real one". A notification the provider refused still names the provider,
    -- because the provider WAS reached.
    provider_name text,
    provider_message_id text,

    -- The status: SENT | FAILED | SKIPPED_NO_ADDRESS | SKIPPED_DISABLED.
    status text NOT NULL,

    -- Why it failed, or why it was skipped.
    --
    -- NULL on a sent notification. Free text, and it must never contain the body — a
    -- provider's error message sometimes quotes what it was trying to send, which would
    -- put a customer's message into this row.
    error text,

    -- The correlation id of the case that caused this notification.
    --
    -- REQUIRED. MASTER.md task 9.6: "every notification_log row carries the correlation_id
    -- of the case that caused it, so an operator can trace one case from its session
    -- through its decision to every message sent". Without it, the log is a pile of
    -- messages and the case's trail has a hole in it.
    correlation_id text NOT NULL,

    created_at timestamptz NOT NULL DEFAULT now(),

    -- THE STATUS IS CHECKED AGAINST FOUR VALUES.
    --
    -- A CHECK constraint is the last line of defence, and this is where it earns its
    -- keep: the rule "a notification row is never REJECTED" — here, "a notification row
    -- is never something else" — is a RULE ABOUT THE DATA, and a rule about data belongs
    -- in the database.
    CONSTRAINT notification_log_status_valid
        CHECK (status IN ('SENT', 'FAILED', 'SKIPPED_NO_ADDRESS', 'SKIPPED_DISABLED')),

    -- A SENT OR FAILED ROW NAMES A PROVIDER, AND A SKIPPED ROW NAMES NONE.
    --
    -- This makes the two states impossible to confuse at the storage layer, and it is the
    -- same rule as task 9.5's `screening_provider_provenance`. A row that says it was
    -- skipped but names a provider is claiming a provenance it does not have, and a row
    -- that says it was sent but names no provider cannot be attributed to anything —
    -- including, importantly, to a MOCK provider.
    CONSTRAINT notification_log_provider_provenance
        CHECK (
            (status IN ('SENT', 'FAILED') AND provider_name IS NOT NULL)
            OR (status IN ('SKIPPED_NO_ADDRESS', 'SKIPPED_DISABLED') AND provider_name IS NULL)
        ),

    -- THE RECIPIENT CANNOT BE A FULL EMAIL ADDRESS.
    --
    -- The masking rule, enforced by the database. A recipient containing '@' must
    -- contain '***', which is what a masked address looks like — 'a***@example.com'.
    --
    -- A phone number cannot be checked as precisely, because the last four digits are all
    -- we keep and a full phone number has no marker in it. So the constraint covers the
    -- case that can be checked exactly, and the service does the rest.
    CONSTRAINT notification_log_no_recipient_secret
        CHECK (recipient IS NULL OR recipient NOT LIKE '%@%' OR recipient LIKE '%***%')
);

-- The case's notifications, newest first.
--
-- The index answers "what did we tell this customer?" — which is the question an
-- operator asks when a customer says they never heard anything.
CREATE INDEX notification_log_session_idx
    ON notification.notification_log (client_id, session_id, created_at DESC);

-- The correlation id answers "what messages did this case cause?" — which is the
-- question the correlation id is there for.
CREATE INDEX notification_log_correlation_idx
    ON notification.notification_log (client_id, correlation_id);

-- ---------------------------------------------------------------------------
-- Grants.
--
-- TWO ROLES, AND WHY.
--
-- `ekyc_notification_app` is the schema's OWNER and already exists in the infra repo
-- (init/01-schemas.sql). It holds the rights the module needs on its own tables, and it
-- is also the role the migrations run as.
--
-- `ekyc_notification_service` is a SEPARATE, LESSER role, for the same reason the risk,
-- screening, OCR and document modules have one: the role that administers the tables is
-- not the role the running service uses. Splitting them means a compromise of the service
-- role does not hand over the ability to re-grant or re-own the schema.
--
-- The service role gets SELECT and INSERT and NOTHING ELSE. It cannot UPDATE a
-- notification row and it cannot DELETE one, because a notification log is the EVIDENCE
-- that a customer was told — and evidence that can be quietly altered or removed is not
-- evidence.
-- ---------------------------------------------------------------------------
GRANT USAGE ON SCHEMA notification TO ekyc_notification_app;
GRANT SELECT, INSERT ON notification.notification_log TO ekyc_notification_app;

GRANT USAGE ON SCHEMA notification TO ekyc_notification_service;
GRANT SELECT, INSERT ON notification.notification_log TO ekyc_notification_service;

-- ---------------------------------------------------------------------------
-- Row Level Security.
--
-- In this same file, so the tables and their policies cannot drift apart. The canonical
-- policy, verbatim from MASTER.md §5 Rule 4.
--
-- The FORCE matters: without it the table OWNER bypasses the policy, and the owner is
-- the role the migrations run as — so the escape hatch would be open to the very code
-- that administers the tables.
--
-- The WITH CHECK clause matters too: a write must not be able to plant a row with SOMEONE
-- ELSE'S client_id. Without it, a role could insert a row naming another tenant and the
-- RLS filter would hide it from its own tenant — a row that exists, cannot be seen, and
-- cannot be deleted by anyone who owns it.
-- ---------------------------------------------------------------------------
ALTER TABLE notification.notification_log ENABLE ROW LEVEL SECURITY;
ALTER TABLE notification.notification_log FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON notification.notification_log
    USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid)
    WITH CHECK (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid);

-- ---------------------------------------------------------------------------
-- Verify. Do not report success without re-reading the database.
--
-- The checks that matter most are the ones that can fail SILENTLY. An RLS table with the
-- policy created but the FORCE missing lets the table OWNER read every tenant's
-- notification log — and the owner is the role the migrations run as. A missing grant
-- fails loudly at runtime; a missing FORCE fails quietly, at the wrong time, for the
-- wrong tenant.
-- ---------------------------------------------------------------------------
DO $$
DECLARE
  rls_enabled boolean;
  rls_forced boolean;
  policy_exists boolean;
  check_exists boolean;
  service_has_update boolean;
  service_has_delete boolean;
BEGIN
  SELECT c.relrowsecurity INTO rls_enabled
    FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
    WHERE c.relname = 'notification_log' AND n.nspname = 'notification';

  IF NOT rls_enabled THEN
    RAISE EXCEPTION
      'notification.notification_log must have Row Level Security ENABLED — without it every '
      'tenant reads every other tenant''s notification log, which is every other tenant''s '
      'customers'' phone numbers and email addresses';
  END IF;

  SELECT c.relforcerowsecurity INTO rls_forced
    FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
    WHERE c.relname = 'notification_log' AND n.nspname = 'notification';

  IF NOT rls_forced THEN
    RAISE EXCEPTION
      'notification.notification_log must have Row Level Security FORCED — without FORCE the '
      'table owner bypasses the policy, and the owner is the role the migrations run as';
  END IF;

  SELECT count(*) > 0 INTO policy_exists
    FROM pg_policies
    WHERE schemaname = 'notification' AND tablename = 'notification_log'
      AND policyname = 'tenant_isolation';

  IF NOT policy_exists THEN
    RAISE EXCEPTION
      'notification.notification_log must have the tenant_isolation policy — a table with RLS '
      'enabled but no policy denies EVERY row, which reads as "the notification log has gone '
      'missing"';
  END IF;

  -- THE PROVENANCE RULE.
  --
  -- Checked here as well as in the table definition, because the constraint is the rule
  -- and this check is the proof that the rule is in force. A skipped notification must
  -- not name a provider, because no provider ran.
  SELECT count(*) > 0 INTO check_exists
    FROM pg_constraint
    WHERE conname = 'notification_log_provider_provenance'
      AND conrelid = 'notification.notification_log'::regclass;

  IF NOT check_exists THEN
    RAISE EXCEPTION
      'notification.notification_log must carry the notification_log_provider_provenance '
      'constraint — a row claiming a provider produced a send that never happened is a '
      'false provenance claim on precisely the record that matters most: the record of a '
      'customer who was NOT notified';
  END IF;

  -- THE MASKING RULE.
  SELECT count(*) > 0 INTO check_exists
    FROM pg_constraint
    WHERE conname = 'notification_log_no_recipient_secret'
      AND conrelid = 'notification.notification_log'::regclass;

  IF NOT check_exists THEN
    RAISE EXCEPTION
      'notification.notification_log must carry the notification_log_no_recipient_secret '
      'constraint — the masking rule must be enforced by the database, not only by the '
      'service that happens to mask it today';
  END IF;

  -- THE NOTIFICATION LOG IS APPEND-ONLY.
  --
  -- The service role may INSERT and SELECT and NOTHING ELSE. A notification log is the
  -- evidence that a customer was told, and a record that can be quietly altered or
  -- removed is not a record.
  SELECT has_table_privilege('ekyc_notification_service', 'notification.notification_log',
                              'UPDATE') INTO service_has_update;
  IF service_has_update THEN
    RAISE EXCEPTION
      'ekyc_notification_service must not hold UPDATE on notification.notification_log — a '
      'notification log is the evidence that a customer was told, and a record that can be '
      'altered is not a record';
  END IF;

  SELECT has_table_privilege('ekyc_notification_service', 'notification.notification_log',
                              'DELETE') INTO service_has_delete;
  IF service_has_delete THEN
    RAISE EXCEPTION
      'ekyc_notification_service must not hold DELETE on notification.notification_log — the '
      'evidence that a customer was told must not be removable';
  END IF;
END
$$;
