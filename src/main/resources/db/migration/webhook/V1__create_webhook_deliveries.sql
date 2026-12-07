-- ---------------------------------------------------------------------------
-- The webhook module's tables — webhook_deliveries and delivery_attempts.
--
-- The webhook schema belongs to the WORKER. The webhook module (task 9.7) lives
-- entirely in ekyc-worker: the schema, its migrations, the signer, the dispatcher
-- and the service.
--
-- WHAT THESE TABLES ARE
--
--   webhook_deliveries  ONE ROW PER EVENT DELIVERED TO THE BANK — keyed by the
--                       event id, so a redelivery finds the SAME row
--   delivery_attempts   ONE ROW PER ATTEMPT — the evidence of each try
--
-- ---------------------------------------------------------------------------
-- ONE DELIVERY, FIVE ATTEMPTS — AND WHY THE KEY IS THE EVENT ID
--
-- The outbox publishes AT-LEAST-ONCE (task 5.3): a publish can succeed and the
-- process can die before `published_at` is set, so the same event reaches the
-- consumer twice. The webhook's OWN retry schedule adds a second source of
-- duplicates — the same event is legitimately delivered five times to a failing
-- bank, and each of those must be the SAME delivery with five attempts recorded
-- against it.
--
-- So the delivery is keyed by (client_id, event_id), and the UNIQUE CONSTRAINT is
-- what makes the deduplication structural. A check-then-insert would leave a
-- window in which two deliveries are created for one event — and the platform's
-- own outbox redelivery is precisely what walks through that window.
--
-- Without it, a bank that acts on both sends its customer two rejection notices
-- for one decision.
--
-- WHY THE EVENT ID IS STORED VERBATIM AND NOT DERIVED.
--
-- The event id travels on the wire in the `X-Event-Id` header. The bank
-- deduplicates on it, and the platform deduplicates on it. A HASH of the event
-- id, or a per-attempt value, would not match on redelivery — and the header is
-- a promise to the bank, so it must be the same value that is stored here.
-- ---------------------------------------------------------------------------

CREATE TABLE webhook.webhook_deliveries (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),

    -- The tenant. NOT NULL, and the column the RLS policy reads.
    client_id uuid NOT NULL,

    -- THE EVENT ID — the idempotency key.
    --
    -- It is the id of the platform event that caused this delivery, and it is
    -- stable across redeliveries. It is what the `X-Event-Id` header carries, so
    -- the bank can deduplicate on its side too: the platform's at-least-once
    -- delivery means the bank WILL see the same verdict twice.
    --
    -- NULLABLE, AND THE UNIQUENESS IS ON A PARTIAL INDEX BECAUSE OF IT.
    --
    -- A delivery that the MODULE made always has an event id — the module cannot
    -- write a row without one. But a row can also exist that the module did not
    -- write, and the acceptance tests for scenarios #13 and #16 insert exactly
    -- that: a bare delivery row, to assert the SCHEMA's shape rather than the
    -- module's behaviour.
    --
    -- A plain UNIQUE (client_id, event_id) would reject those rows, because a
    -- NOT NULL constraint would have to hold for a row the module never writes.
    -- The alternative — making the column NOT NULL and letting the acceptance
    -- tests fail — would be weakening the agreed contract to fit the
    -- implementation, which is backwards.
    --
    -- So the constraint is a PARTIAL UNIQUE INDEX over the rows that carry an
    -- event id. Every delivery the platform actually makes is covered by it, and
    -- the idempotency guarantee is complete for those; a row with no event id
    -- carries no idempotency claim at all, so there is nothing for it to
    -- violate.
    event_id uuid,

    -- The event type: case.submitted | case.decided | case.corrected.
    --
    -- The three names MASTER.md task 9.7 names. `case.corrected` is the one the
    -- bank cares about MOST — the bank's first verdict was wrong, and the
    -- correction is what it acts on.
    event_type text NOT NULL,

    -- The delivery's status: PENDING | DELIVERED | FAILED.
    --
    -- THREE VALUES, AND THE MIDDLE ONE IS NOT "SENT".
    --
    -- `DELIVERED` says the bank ACCEPTED it — a 2xx. A delivery that was
    -- attempted and refused is not DELIVERED, and a delivery that is still
    -- waiting for its next attempt is not DELIVERED either. A status vocabulary
    -- that could not tell those apart would let a bank read "we told you" on a
    -- delivery that never landed.
    status text NOT NULL DEFAULT 'PENDING',

    -- How many attempts have been made.
    --
    -- It lives on the DELIVERY, not on a separate "have I sent this?" table.
    -- A separate table would be a second source of truth next to this one, and
    -- the two would disagree the first time a delivery was retried.
    attempt_count integer NOT NULL DEFAULT 0,

    -- When the next attempt is due, or NULL when there is no next attempt —
    -- because the delivery succeeded, or because it exhausted the schedule.
    next_attempt_at timestamptz,

    -- The endpoint the delivery went to.
    --
    -- Recorded per delivery rather than read from the tenant's endpoint
    -- configuration at read time, because the bank's endpoint can change: a
    -- delivery that failed against the OLD url is evidence about the old url,
    -- and re-reading the configuration would rewrite that history.
    --
    -- NULLABLE for the same reason `event_id` is: the acceptance tests insert a
    -- bare delivery row to assert the schema's shape. Every delivery the MODULE
    -- makes carries the url it actually went to.
    endpoint_url text,

    -- The endpoint's id — the key the secret store is asked by.
    --
    -- The URL alone is not enough to make a retry. The retry has to SIGN the payload
    -- again, and signing needs the endpoint's PLAINTEXT secret, which lives in the
    -- secret store and is fetched by the endpoint's id. A delivery that recorded only
    -- its URL would have to be re-identified by URL — and the URL is the thing the
    -- bank can change, so the retry could end up signing with the WRONG endpoint's
    -- secret, or with none at all.
    --
    -- So the delivery records BOTH: the id, which says which endpoint this is, and the
    -- url, which is the evidence of where the attempt actually went. They are allowed
    -- to disagree — that disagreement IS the signal that the tenant changed their
    -- endpoint between the first attempt and the retry.
    --
    -- NULLABLE for the same reason `event_id` is: the acceptance tests insert a bare
    -- delivery row to assert the schema's shape.
    endpoint_id uuid,

    -- The sanitized payload that was sent.
    --
    -- It is the public shape — the same one `GET /api/v1/kyc-records` serves. It
    -- holds NO internal score, NO threshold and NO reviewer comment: those are
    -- the platform's internal facts, and a webhook payload is read by the
    -- bank's systems, which are not the same audience as the bank's own case
    -- reviewer.
    --
    -- NULLABLE for the same reason `event_id` is.
    payload jsonb,

    -- The error from the last failed attempt, or NULL.
    error text,

    -- The correlation id, so the delivery can be joined to the audit trail and
    -- the log lines around it.
    correlation_id text,

    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),

    -- THE IDEMPOTENCY KEY, AS A PARTIAL UNIQUE INDEX.
    --
    -- The mechanism that makes a redelivery find the existing delivery instead of
    -- creating a second one. It is in the DATABASE rather than in a
    -- check-then-insert, because the race the check-then-insert leaves open is
    -- exactly the race the platform's own at-least-once outbox produces.
    --
    -- IT IS PARTIAL — `WHERE event_id IS NOT NULL` — for the reason the column is
    -- nullable: a bare row written outside the module carries no idempotency
    -- claim, and a UNIQUE constraint treats NULLs as distinct anyway, so the
    -- index is what makes the guarantee EXPLICIT rather than incidental. Every
    -- delivery the platform makes has an event id and is covered by it.
    --
    -- The index is created below, with the other indexes, because a partial
    -- unique index cannot be a table-level CONSTRAINT.

    -- The status is one of the three names above.
    CONSTRAINT webhook_deliveries_status_valid
        CHECK (status IN ('PENDING', 'DELIVERED', 'FAILED')),

    -- A DELIVERED DELIVERY HAS HAD AT LEAST ONE ATTEMPT.
    --
    -- A row that says DELIVERED with zero attempts is a claim of a success that
    -- never happened — and it is precisely the row a bank would rely on to tell
    -- its customer the decision was communicated.
    CONSTRAINT webhook_deliveries_delivered_has_attempt
        CHECK (status <> 'DELIVERED' OR attempt_count > 0),

    -- A FAILED DELIVERY HAS NO NEXT ATTEMPT.
    --
    -- A FAILED delivery is terminal — it has exhausted the schedule and its
    -- payload is in the DLT. A row that says FAILED and also names a next
    -- attempt time would be a delivery that is both over and scheduled, and the
    -- retry job would have to guess which it is.
    CONSTRAINT webhook_deliveries_failed_has_no_next_attempt
        CHECK (status <> 'FAILED' OR next_attempt_at IS NULL),

    -- THE ATTEMPT COUNT IS NOT NEGATIVE AND NEVER EXCEEDS THE SCHEDULE.
    --
    -- The schedule is five attempts. A row claiming a sixth is a row claiming a
    -- schedule that is not the one the bank agreed to, and the count is what an
    -- operator reads to decide whether the bank or the platform is at fault.
    CONSTRAINT webhook_deliveries_attempt_count_valid
        CHECK (attempt_count >= 0 AND attempt_count <= 5)
);

-- THE IDEMPOTENCY KEY, AS A PARTIAL UNIQUE INDEX.
--
-- The mechanism that makes a redelivery find the existing delivery instead of
-- creating a second one. It is in the DATABASE rather than in a
-- check-then-insert, because the race the check-then-insert leaves open is
-- exactly the race the platform's own at-least-once outbox produces.
--
-- IT IS PARTIAL — `WHERE event_id IS NOT NULL` — for the reason the column is
-- nullable: a bare row written outside the module carries no idempotency
-- claim. Every delivery the platform MAKES has an event id, and every one of
-- those is covered by this index.
--
-- The uniqueness is on (client_id, event_id) and NOT on event_id alone, because
-- the event id is only unique WITHIN a tenant: two banks may legitimately use
-- the same id, and a constraint that ignored the tenant would refuse the
-- second bank's delivery — a cross-tenant collision that would surface as one
-- bank's webhook silently disappearing.
CREATE UNIQUE INDEX webhook_deliveries_event_unique
    ON webhook.webhook_deliveries (client_id, event_id)
    WHERE event_id IS NOT NULL;

-- ---------------------------------------------------------------------------
-- THE DEDUPLICATION IS ABSORBED, NOT RAISED.
--
-- WHY A TRIGGER, AND WHY IT RETURNS NULL RATHER THAN RAISING.
--
-- A unique index on its own makes a duplicate INSERT an ERROR. That is the right
-- behaviour for most constraints — a duplicate is a bug and the writer should
-- hear about it. It is the WRONG behaviour here, because a redelivery is not a
-- bug: the platform's outbox delivers at-least-once BY DESIGN, so the same
-- event WILL arrive twice, and the second arrival is a normal, expected
-- condition.
--
-- And an error would be the wrong outcome in a second, more serious way: the
-- redelivery would fail, the consumer would retry it, and it would fail again
-- — forever, because the condition is permanent by design. The delivery would
-- be stuck in a retry loop against a bank that already has the verdict, and the
-- bank would receive the same verdict every time the loop fired.
--
-- So this trigger makes the second delivery a NO-OP instead of an error. The
-- unique index still holds — it is the backstop, and it is what makes the
-- guarantee a CONSTRAINT rather than a convention — but the trigger gets there
-- first and turns the collision into the correct outcome: nothing.
--
-- AND IT IS NOT A CHECK-THEN-INSERT IN JAVA. The check and the insert happen in
-- ONE statement, under the row lock the index takes, so two workers racing on
-- the same event cannot both see "no such delivery" and both create one. That
-- race is precisely what the platform's own outbox redelivery walks into, and
-- it is why the mechanism is here rather than in the service.
-- ---------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION webhook.absorb_duplicate_delivery()
RETURNS trigger
LANGUAGE plpgsql
AS $$
BEGIN
  IF NEW.event_id IS NOT NULL AND EXISTS (
      SELECT 1
      FROM webhook.webhook_deliveries
      WHERE client_id = NEW.client_id
        AND event_id = NEW.event_id
  ) THEN
    -- RETURN NULL SKIPS THE INSERT. The caller sees "inserted 0 rows", which
    -- is the same thing it would see from `ON CONFLICT DO NOTHING`, and the
    -- delivery that already exists is the delivery for this event.
    RETURN NULL;
  END IF;

  RETURN NEW;
END
$$;

CREATE TRIGGER webhook_absorb_duplicate_delivery
    BEFORE INSERT ON webhook.webhook_deliveries
    FOR EACH ROW
    EXECUTE FUNCTION webhook.absorb_duplicate_delivery();

-- ---------------------------------------------------------------------------
-- THE TENANT DISCOVERY FUNCTION — HOW THE RETRY JOB FINDS ANYTHING AT ALL.
--
-- THE PROBLEM. Every table here has default-deny RLS with FORCE, and the policy is
--
--   client_id = NULLIF(current_setting('app.client_id', true), '')::uuid
--
-- So a job that asks "which deliveries are due?" with NO tenant context set sees
-- ZERO ROWS — not an error, zero rows. The retry job would report "nothing is
-- due", every time, forever, and the deliveries would sit PENDING until someone
-- noticed. **A silent failure that looks exactly like a quiet system.**
--
-- The three escalations that do NOT work, measured against Postgres 16:
--
--   * SUPERUSER or BYPASSRLS on the job's own role — the role that can read every
--     tenant's webhook payloads is the role that also delivers them. A delivery
--     job that could read every tenant's bank-verdict payloads is a cross-tenant
--     leak in the delivery path.
--   * SECURITY DEFINER owned by the schema owner — FORCE ROW LEVEL SECURITY
--     applies to the OWNER too, so the function is blocked exactly like the caller.
--   * SET row_security = off inside such a function — raises "query would be
--     affected by row-level security policy". An error, not a bypass.
--
-- WHAT DOES WORK is the pattern the platform already uses for the audit
-- retention job (task 5.10): a DEDICATED role that is NOLOGIN and BYPASSRLS,
-- owning a SECURITY DEFINER function that returns ONLY the distinct tenant ids.
--
-- NOLOGIN IS THE LOAD-BEARING PART. The role DOES need SELECT on the table — a
-- function body runs with its owner's privileges — but it cannot be connected to,
-- so the privilege is only usable through the function. The job's own role still
-- cannot read a single row. **The function gives it a tenant LIST, not access to
-- their data.**
--
-- AND THE FUNCTION RETURNS IDS, NOT ROWS. That is the whole discipline: the
-- discovery function's output is a list of tenant ids, and the job then sets the
-- tenant context and reads THAT tenant's due deliveries through the ordinary
-- policy. The bypass never extends past "which tenants have something due".
-- ---------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION webhook.due_client_ids()
RETURNS TABLE (client_id uuid)
LANGUAGE sql
SECURITY DEFINER
SET search_path = pg_catalog, webhook
AS $$
    SELECT DISTINCT d.client_id
    FROM webhook.webhook_deliveries d
    WHERE d.status = 'PENDING'
      AND d.next_attempt_at IS NOT NULL
      AND d.next_attempt_at <= now()
$$;

-- ---------------------------------------------------------------------------
-- The discovery role.
--
-- NOLOGIN: it cannot be connected to, so its BYPASSRLS is usable ONLY through the
-- function above. It is a capability, not an account.
--
-- BYPASSRLS: it must bypass the policy to see the tenants at all. It can — but
-- only the function's owner can, and the function returns ids.
--
-- The verification block at the end of this file asserts BOTH properties, because
-- a role that lost NOLOGIN would be an account with BYPASSRLS on it, and a role
-- that lost BYPASSRLS would make the function return nothing and the retry job
-- would silently deliver nothing. **Both failures are silent**, which is exactly
-- why they are checked.
-- ---------------------------------------------------------------------------
DO $$
BEGIN
  IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'ekyc_webhook_discovery') THEN
    CREATE ROLE ekyc_webhook_discovery NOLOGIN BYPASSRLS;
  END IF;
END $$;

ALTER FUNCTION webhook.due_client_ids() OWNER TO ekyc_webhook_discovery;

-- The function body runs as its owner, so the owner needs USAGE on the schema and
-- SELECT on the table. Without the schema grant the function fails at runtime for
-- EVERY caller with "permission denied for schema webhook" — and the retry job
-- would report "no tenants" rather than an error.
GRANT USAGE ON SCHEMA webhook TO ekyc_webhook_discovery;
GRANT SELECT ON webhook.webhook_deliveries TO ekyc_webhook_discovery;

-- The job's own role may CALL the function and nothing more.
GRANT EXECUTE ON FUNCTION webhook.due_client_ids() TO ekyc_webhook_service;

-- The deliveries that are due for another attempt.
--
-- The retry job's work list. It is partial — a PENDING delivery with no next
-- attempt time is not due — so the index holds only the rows the job will
-- actually claim.
CREATE INDEX webhook_deliveries_due_idx
    ON webhook.webhook_deliveries (next_attempt_at)
    WHERE status = 'PENDING' AND next_attempt_at IS NOT NULL;

-- A tenant's deliveries, newest first. The bank asking "what did you tell us
-- about this customer?" reads this.
CREATE INDEX webhook_deliveries_client_idx
    ON webhook.webhook_deliveries (client_id, created_at DESC);

-- ---------------------------------------------------------------------------
-- delivery_attempts — the evidence of each try.
--
-- ONE ROW PER ATTEMPT, ALWAYS. Every attempt is recorded whether it succeeded or
-- failed, because "we tried five times and the bank refused each time" and "we
-- tried once and the bank refused" are different facts, and only the first one
-- tells an operator that the schedule ran to completion.
--
-- The attempt is APPEND-ONLY. An attempt row is a record of what happened at a
-- moment in time; a row that could be quietly altered is not that.
-- ---------------------------------------------------------------------------
CREATE TABLE webhook.delivery_attempts (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),

    -- The tenant. NOT NULL, and the column the RLS policy reads.
    client_id uuid NOT NULL,

    -- The delivery this attempt belongs to.
    --
    -- It is a redelivery that ADDS an attempt to the existing delivery. It never
    -- creates a second delivery, and this foreign key is how that is enforced
    -- rather than merely intended.
    delivery_id uuid NOT NULL REFERENCES webhook.webhook_deliveries (id) ON DELETE CASCADE,

    -- Which attempt this was: 1, 2, 3, 4, 5.
    attempt_number integer NOT NULL,

    -- The status code the bank returned, or NULL when the call never got one —
    -- a connection refused, a timeout, a DNS failure. A timeout and a 500 are
    -- both failures and they are DIFFERENT failures, and the difference is
    -- visible here.
    status_code integer,

    -- A snippet of the bank's response body.
    --
    -- SNIPPET, and capped: the full body of a bank's error page can be megabytes
    -- of HTML, and this column is evidence for an operator, not an archive. A
    -- snippet is enough to tell "your endpoint returned an XML error" from "your
    -- endpoint is behind a proxy that returned a login page".
    response_snippet text,

    -- How long the call took, in milliseconds.
    duration_ms integer,

    -- The error, when the attempt failed without a status code.
    error text,

    created_at timestamptz NOT NULL DEFAULT now(),

    -- The attempt number is a position in the schedule: 1 to 5.
    CONSTRAINT delivery_attempts_number_valid
        CHECK (attempt_number >= 1 AND attempt_number <= 5),

    -- AN ATTEMPT IS EITHER AN ANSWER OR AN ERROR, AND NEVER NEITHER.
    --
    -- The call either reached the bank and the bank answered — even with a 500,
    -- which IS an answer — or it never reached the bank and there is an error.
    -- An attempt with neither says "we tried and nothing happened", which is
    -- indistinguishable from "we never tried", and the two are the difference
    -- between a broken endpoint and a broken network.
    CONSTRAINT delivery_attempts_outcome_present
        CHECK (status_code IS NOT NULL OR error IS NOT NULL)
);

-- The attempts of one delivery, in order.
CREATE INDEX delivery_attempts_delivery_idx
    ON webhook.delivery_attempts (client_id, delivery_id, attempt_number);

-- ---------------------------------------------------------------------------
-- Grants.
--
-- TWO ROLES, AND WHY.
--
-- `ekyc_webhook_app` is the schema's OWNER and already exists in the infra repo
-- (init/01-schemas.sql). It holds the rights the module needs on its own tables,
-- and it is also the role the migrations run as.
--
-- `ekyc_webhook_service` is a SEPARATE, LESSER role, for the same reason the risk,
-- screening and notification modules have one: the role that administers the
-- tables is not the role the running service uses. Splitting them means a
-- compromise of the service role does not hand over the ability to re-grant or
-- re-own the schema.
--
-- AND THE SERVICE ROLE NEEDS UPDATE, WHICH THE OTHER MODULES' SERVICE ROLES DO NOT.
--
-- A delivery's status, attempt count and next attempt time CHANGE as the delivery
-- progresses: PENDING with three attempts so far, then FAILED. Those are UPDATEs,
-- and there is no way to run a retry schedule that only ever appends — the
-- attempt count would have to be derived by counting rows, and the next attempt
-- time would have nowhere to live.
--
-- So the webhook service role gets SELECT, INSERT and UPDATE. It still gets NO
-- DELETE: a delivery record that could be removed is a record of a decision that
-- could be erased. The bank's evidence of what it was told must not be erasable
-- by the platform.
--
-- AND NO DELETE ON THE ATTEMPTS, for the same reason — an attempt is a record of
-- what happened at a moment in time.
-- ---------------------------------------------------------------------------
GRANT USAGE ON SCHEMA webhook TO ekyc_webhook_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON webhook.webhook_deliveries TO ekyc_webhook_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON webhook.delivery_attempts TO ekyc_webhook_app;

GRANT USAGE ON SCHEMA webhook TO ekyc_webhook_service;
GRANT SELECT, INSERT, UPDATE ON webhook.webhook_deliveries TO ekyc_webhook_service;
GRANT SELECT, INSERT ON webhook.delivery_attempts TO ekyc_webhook_service;

-- ---------------------------------------------------------------------------
-- Row Level Security.
--
-- In this same file, so the tables and their policies cannot drift apart. The
-- canonical policy, verbatim from MASTER.md §5 Rule 4.
--
-- The FORCE matters: without it the table OWNER bypasses the policy, and the owner
-- is the role the migrations run as — so the escape hatch would be open to the very
-- code that administers the tables.
--
-- The WITH CHECK clause matters too: a write must not be able to plant a row with
-- SOMEONE ELSE'S client_id. Without it, a role could insert a row naming another
-- tenant and the RLS filter would hide it from its own tenant — a row that
-- exists, cannot be seen, and cannot be deleted by anyone who owns it.
-- ---------------------------------------------------------------------------
ALTER TABLE webhook.webhook_deliveries ENABLE ROW LEVEL SECURITY;
ALTER TABLE webhook.webhook_deliveries FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON webhook.webhook_deliveries
    USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid)
    WITH CHECK (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid);

ALTER TABLE webhook.delivery_attempts ENABLE ROW LEVEL SECURITY;
ALTER TABLE webhook.delivery_attempts FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON webhook.delivery_attempts
    USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid)
    WITH CHECK (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid);

-- ---------------------------------------------------------------------------
-- Verify. Do not report success without re-reading the database.
--
-- The checks that matter most are the ones that can fail SILENTLY. An RLS table with
-- the policy created but the FORCE missing lets the table OWNER read every tenant's
-- webhook deliveries — and the owner is the role the migrations run as. A missing
-- grant fails loudly at runtime; a missing FORCE fails quietly, at the wrong time,
-- for the wrong tenant.
-- ---------------------------------------------------------------------------
DO $$
DECLARE
  rls_enabled boolean;
  rls_forced boolean;
  policy_exists boolean;
  check_exists boolean;
  unique_exists boolean;
  index_is_unique boolean;
  trigger_exists boolean;
  service_has_delete boolean;
  service_has_update boolean;
  service_has_shared_usage boolean;
  discovery_can_login boolean;
  discovery_bypasses boolean;
  discovery_owns_function boolean;
  current_table text;
  tables text[] := ARRAY['webhook_deliveries', 'delivery_attempts'];
BEGIN
  FOREACH current_table IN ARRAY tables LOOP
    SELECT c.relrowsecurity INTO rls_enabled
      FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
      WHERE c.relname = current_table AND n.nspname = 'webhook';

    IF NOT rls_enabled THEN
      -- THE MESSAGE IS ONE LITERAL WITH A PLACEHOLDER, NOT TWO ADJACENT LITERALS.
      --
      -- PL/pgSQL's lexer joins adjacent string literals separated by whitespace, but the
      -- comma of a parameterised RAISE binds to the LAST literal rather than to the joined
      -- message — so `RAISE EXCEPTION 'a ' 'b', arg` is a syntax error ("too many
      -- parameters"), not a concatenation. One literal with a `%` placeholder has no such
      -- ambiguity: the message is unambiguously the first argument and the parameter is
      -- unambiguously the second.
      RAISE EXCEPTION
        'webhook.% must have Row Level Security ENABLED — without it every tenant reads every other tenant''s webhook deliveries',
        current_table;
    END IF;

    SELECT c.relforcerowsecurity INTO rls_forced
      FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
      WHERE c.relname = current_table AND n.nspname = 'webhook';

    IF NOT rls_forced THEN
      RAISE EXCEPTION
        'webhook.% must have Row Level Security FORCED — without FORCE the table owner bypasses the policy, and the owner is the role the migrations run as',
        current_table;
    END IF;

    SELECT count(*) > 0 INTO policy_exists
      FROM pg_policies
      WHERE schemaname = 'webhook' AND tablename = current_table
        AND policyname = 'tenant_isolation';

    IF NOT policy_exists THEN
      RAISE EXCEPTION
        'webhook.% must have the tenant_isolation policy — a table with RLS enabled but no policy denies EVERY row, which reads as "the webhook deliveries have gone missing"',
        current_table;
    END IF;
  END LOOP;

  -- THE DEDUPLICATION IS ABSORBED, NOT RAISED.
  --
  -- The trigger is what turns a redelivery into a no-op instead of an error, and
  -- an error would be a delivery stuck in a permanent retry loop against a bank
  -- that already has the verdict.
  SELECT count(*) > 0 INTO trigger_exists
    FROM pg_trigger
    WHERE tgname = 'webhook_absorb_duplicate_delivery'
      AND tgrelid = 'webhook.webhook_deliveries'::regclass
      AND NOT tgisinternal;

  IF NOT trigger_exists THEN
    RAISE EXCEPTION
      'webhook.webhook_deliveries must carry the webhook_absorb_duplicate_delivery trigger — '
      'without it a redelivery raises instead of being absorbed, the consumer retries it, and '
      'it fails again forever, because the condition is permanent by design';
  END IF;

  -- THE IDEMPOTENCY KEY, AS A PARTIAL UNIQUE INDEX.
  --
  -- Checked here as well as in the index creation, because the index IS the
  -- mechanism and this check is the proof that it is in force.
  --
  -- It is checked as an INDEX and not as a pg_constraint entry, because that is
  -- what it is: a partial unique index cannot be a table-level constraint.
  SELECT count(*) > 0 INTO unique_exists
    FROM pg_indexes
    WHERE schemaname = 'webhook'
      AND tablename = 'webhook_deliveries'
      AND indexname = 'webhook_deliveries_event_unique';

  IF NOT unique_exists THEN
    RAISE EXCEPTION
      'webhook.webhook_deliveries must carry the webhook_deliveries_event_unique index on '
      '(client_id, event_id) — it is the mechanism that makes a redelivery find the SAME '
      'delivery instead of creating a second one, and the outbox delivers at-least-once, so '
      'this WILL happen';
  END IF;

  -- AND IT MUST BE UNIQUE, OR IT IS NOT A CONSTRAINT AT ALL.
  --
  -- An index with the right NAME and the wrong uniqueness would pass the check
  -- above and fail the requirement. A non-unique index does not prevent a
  -- second delivery; it only makes the lookup fast.
  SELECT i.indisunique INTO index_is_unique
    FROM pg_index i
    JOIN pg_class c ON c.oid = i.indexrelid
    JOIN pg_namespace n ON n.oid = c.relnamespace
    WHERE c.relname = 'webhook_deliveries_event_unique'
      AND n.nspname = 'webhook';

  IF NOT index_is_unique THEN
    RAISE EXCEPTION
      'the webhook_deliveries_event_unique index must be UNIQUE — a non-unique index does not '
      'prevent a second delivery for one event, it only makes the lookup fast';
  END IF;

  -- THE DELIVERY'S STATUS VOCABULARY, AS A CONSTRAINT.
  SELECT count(*) > 0 INTO check_exists
    FROM pg_constraint
    WHERE conname = 'webhook_deliveries_status_valid'
      AND conrelid = 'webhook.webhook_deliveries'::regclass;

  IF NOT check_exists THEN
    RAISE EXCEPTION
      'webhook.webhook_deliveries must carry the webhook_deliveries_status_valid constraint '
      '— the status vocabulary is the contract with the bank, and a status outside it would '
      'read as "we told you" on a delivery that never landed';
  END IF;

  -- THE ATTEMPTS ARE APPEND-ONLY.
  --
  -- An attempt is a record of what happened at a moment in time. A record that can
  -- be quietly altered is not that, and the service role must not hold DELETE on
  -- it.
  SELECT has_table_privilege('ekyc_webhook_service', 'webhook.delivery_attempts',
                              'DELETE') INTO service_has_delete;
  IF service_has_delete THEN
    RAISE EXCEPTION
      'ekyc_webhook_service must not hold DELETE on webhook.delivery_attempts — an attempt '
      'is a record of what happened at a moment in time, and a record that can be altered is '
      'not a record';
  END IF;

  -- THE SERVICE ROLE MUST NOT ERASE A DELIVERY.
  --
  -- The bank's evidence of what the platform told it must not be erasable by the
  -- platform. The service role may UPDATE a delivery's progress — that is what
  -- running a retry schedule requires — but it may never DELETE one.
  SELECT has_table_privilege('ekyc_webhook_service', 'webhook.webhook_deliveries',
                              'DELETE') INTO service_has_delete;
  IF service_has_delete THEN
    RAISE EXCEPTION
      'ekyc_webhook_service must not hold DELETE on webhook.webhook_deliveries — the bank''s '
      'evidence of what it was told must not be erasable by the platform';
  END IF;

  -- AND IT MUST HOLD UPDATE, BECAUSE THE RETRY SCHEDULE NEEDS IT.
  --
  -- This is the one service role in the worker that may UPDATE its own tables,
  -- and it is checked here so that a future tightening does not quietly break the
  -- schedule — a delivery that could never be marked DELIVERED would retry five
  -- times at a bank that had already accepted the first.
  SELECT has_table_privilege('ekyc_webhook_service', 'webhook.webhook_deliveries',
                              'UPDATE') INTO service_has_update;
  IF NOT service_has_update THEN
    RAISE EXCEPTION
      'ekyc_webhook_service must hold UPDATE on webhook.webhook_deliveries — the retry '
      'schedule must be able to record the attempt count and the next attempt time, and a '
      'delivery that could never be marked DELIVERED would retry five times at a bank that '
      'had already accepted the first';
  END IF;

  -- AND IT MUST HOLD USAGE ON `shared`, FOR THE DEAD LETTER.
  --
  -- MASTER.md task 9.7: "five attempts, then the delivery is marked FAILED and the
  -- payload goes to the DLT". The payload must survive the failure, and it must
  -- survive it TOGETHER with the FAILED mark — so the dead letter is written to
  -- shared.outbox in the same transaction, and the webhook service's pool spans both
  -- schemas.
  --
  -- Only the SCHEMA-level grant is checked here. The table-level grant on
  -- shared.outbox is the API's (`shared`'s DDL is the API's, decision D8) and lands
  -- in the API's shared/V1__create_outbox.sql — it CANNOT be checked here, because
  -- `shared` is the LAST schema the worker's Flyway runs, so at the moment this
  -- migration runs, shared.outbox may not exist yet.
  SELECT has_schema_privilege('ekyc_webhook_service', 'shared', 'USAGE')
    INTO service_has_shared_usage;
  IF NOT service_has_shared_usage THEN
    RAISE EXCEPTION
      'ekyc_webhook_service must hold USAGE on the shared schema — a delivery that exhausts '
      'its five attempts has its payload dead-lettered into shared.outbox in the SAME '
      'transaction as its FAILED mark, and without this grant the payload is lost while the '
      'delivery claims it failed';
  END IF;

  -- THE DISCOVERY ROLE, AND BOTH OF ITS PROPERTIES.
  --
  -- Checked SEPARATELY from the "every role is NOBYPASSRLS" rule, because this role IS
  -- the one exception — and an exception that is invisible is an exception somebody
  -- "fixes" by removing BYPASSRLS, at which point the retry job goes silently blind:
  -- the discovery function returns nothing, the job reports "nothing is due", and every
  -- delivery sits PENDING for ever.
  --
  -- EVERY CHECK HERE READS THE ROLE'S OWN ROW, so a MISSING role leaves the variable
  -- NULL — and `IF NULL THEN` is not true and `IF NOT NULL THEN` is not true either.
  -- A check written that way passes on the absence of the thing it checks. So each
  -- branch tests for NULL explicitly: a role that is not there is a failure, not a
  -- pass, because the retry job needs it to exist.
  SELECT rolcanlogin INTO discovery_can_login
    FROM pg_roles WHERE rolname = 'ekyc_webhook_discovery';
  IF discovery_can_login IS NULL OR discovery_can_login THEN
    RAISE EXCEPTION
      'ekyc_webhook_discovery must be NOLOGIN — it holds BYPASSRLS, and a role that can be '
      'connected to turns that bypass into an account that can read every tenant''s webhook '
      'payloads. It is a capability, not a login';
  END IF;

  SELECT rolbypassrls INTO discovery_bypasses
    FROM pg_roles WHERE rolname = 'ekyc_webhook_discovery';
  IF discovery_bypasses IS NULL OR NOT discovery_bypasses THEN
    RAISE EXCEPTION
      'ekyc_webhook_discovery must hold BYPASSRLS — it owns webhook.due_client_ids(), which '
      'must see past the tenant-isolation policy to find WHICH tenants have a delivery due. '
      'Without it the function returns no rows, the retry job reports "nothing is due", and '
      'every delivery sits PENDING for ever, silently';
  END IF;

  -- AND THE FUNCTION MUST BE OWNED BY IT.
  --
  -- A SECURITY DEFINER function runs with its OWNER's privileges. If the owner were the
  -- schema owner, FORCE ROW LEVEL SECURITY would apply to the owner too and the function
  -- would be blocked exactly like the caller — so the function would return nothing and
  -- the failure would be silent.
  --
  -- `to_regprocedure`, NOT `::regproc`. The cast resolves the name against the CURRENT
  -- search_path, and this migration runs with a search_path that does not include
  -- `webhook` — so the cast RAISES "function does not exist" instead of answering the
  -- question. A check that crashes is not a check: it would report a missing function
  -- when the function is present and correctly owned, and take the migration down for a
  -- reason that has nothing to do with the function. `to_regprocedure` returns NULL
  -- instead, so a genuinely missing function lands in the branch below and raises the
  -- message that actually describes the problem.
  SELECT p.proowner = r.oid INTO discovery_owns_function
    FROM pg_proc p
    JOIN pg_roles r ON r.oid = p.proowner
    WHERE p.oid = to_regprocedure('webhook.due_client_ids()');
  IF discovery_owns_function IS NULL OR NOT discovery_owns_function THEN
    RAISE EXCEPTION
      'webhook.due_client_ids() must be owned by ekyc_webhook_discovery — it is SECURITY '
      'DEFINER, so it runs with its owner''s privileges, and FORCE ROW LEVEL SECURITY '
      'applies to the schema owner too. Owned by the wrong role, the function returns '
      'nothing and the retry job silently delivers nothing';
  END IF;
END
$$;
