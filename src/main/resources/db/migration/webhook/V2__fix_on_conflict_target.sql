-- ---------------------------------------------------------------------------
-- V2 — the idempotency key must be a CONSTRAINT, not a partial index.
--
-- THE DEFECT THIS FIXES, MEASURED.
--
-- `WebhookService.findOrCreateDelivery` inserts a delivery with:
--
--     INSERT INTO webhook.webhook_deliveries (...)
--     ON CONFLICT (client_id, event_id) DO NOTHING
--     RETURNING id
--
-- and V1 declared the uniqueness as a PARTIAL UNIQUE INDEX:
--
--     CREATE UNIQUE INDEX webhook_deliveries_event_unique
--         ON webhook.webhook_deliveries (client_id, event_id)
--         WHERE event_id IS NOT NULL;
--
-- **POSTGRES CANNOT INFER A PARTIAL INDEX FOR AN `ON CONFLICT` SPECIFICATION.** The
-- inference requires a plain unique CONSTRAINT (or a non-partial unique index), and a
-- partial one is not eligible. Every `WebhookService.deliver(...)` therefore failed with:
--
--     ERROR:  there is no unique or exclusion constraint matching the ON CONFLICT
--             specification
--
-- MEASURED AGAINST POSTGRES 16, with the production DDL and the production statement
-- verbatim:
--
--     CREATE TABLE d (id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
--                      client_id uuid NOT NULL, event_id uuid);
--     CREATE UNIQUE INDEX d_event_unique ON d (client_id, event_id)
--         WHERE event_id IS NOT NULL;
--     INSERT INTO d (client_id, event_id) VALUES (...)
--         ON CONFLICT (client_id, event_id) DO NOTHING RETURNING id;
--
--     ERROR:  there is no unique or exclusion constraint matching the ON CONFLICT
--             specification
--
-- and with the shape this migration installs:
--
--     CREATE TABLE d (..., CONSTRAINT d_event_unique UNIQUE (client_id, event_id));
--     INSERT ... ON CONFLICT (client_id, event_id) DO NOTHING RETURNING id;
--
--     (1 row)     -- the first delivery
--     (0 rows)    -- the redelivery, correctly absorbed
--
-- WHY THIS WAS NOT CAUGHT, AND WHY THAT MATTERS MORE THAN THE FIX.
--
-- **NOTHING IN THE REPOSITORY CALLS `WebhookService.deliver(...)`.** It is a Spring bean,
-- so it starts, so the application boots, so nothing looks broken. But the only caller of
-- the delivery path in the whole codebase is a TEST — and every test drives
-- `WebhookDispatcher.deliver(...)` instead, which is a DIFFERENT method with its own SQL.
-- The service's insert had never been executed by anything.
--
-- And the schema-level test could not have found it: `WebhookDeliveryIdempotencyIT` asserts
-- the INDEX exists and that the row count stays at one, and it inserts its rows with its
-- own SQL. Under either mechanism the row count is one — the index fires whether the
-- statement says `DO NOTHING` or `DO UPDATE` — so the contract test stayed GREEN while the
-- production statement was broken. **THE CONTRACT WAS PROVEN AND THE MECHANISM WAS NOT.**
--
-- THAT IS WHY THIS FIX IS NOT ENOUGH ON ITS OWN. `WebhookDeliveryIdempotencyProductionIT`
-- is the test that drives the production path, and it is the test that makes this
-- migration's effect observable. **A fix without a test that can see it is a fix that can
-- silently be undone.**
--
-- ---------------------------------------------------------------------------
-- WHY A FORWARD-ONLY MIGRATION, AND NOT AN EDIT TO V1.
--
-- V1 is APPLIED. An applied migration's checksum cannot change (D88) — Flyway computes it
-- over the parsed statements, and editing V1 changes the checksum and makes every deployed
-- database refuse to start with "Migration checksum mismatch". So the correction is a NEW
-- migration. (The same rule the API followed for `shared/V1__create_outbox.sql`.)
--
-- ---------------------------------------------------------------------------
-- WHY A UNIQUE CONSTRAINT, AND NOT "DROP THE ON CONFLICT".
--
-- The obvious cheap fix is to delete the `ON CONFLICT` clause and let the trigger do the
-- absorbing. That WOULD work — the trigger is `BEFORE INSERT`, and it returns NULL for a
-- duplicate, so the insert is skipped. But it would leave the statement relying on a
-- trigger's behaviour for its correctness, and the trigger's own `EXISTS` check is
-- check-then-insert in PL/pgSQL: it does not take the row lock the way a unique index does,
-- so two workers racing the same event can BOTH see no duplicate and BOTH proceed. The
-- unique index is what closes that race, and the `ON CONFLICT` clause is what lets the
-- application SEE the index's decision in one statement, under the index's own lock.
--
-- So the constraint is the mechanism, and it must be a constraint the statement can name.
--
-- ---------------------------------------------------------------------------
-- THE NULLABILITY ARGUMENT, WHICH THE PARTIAL INDEX WAS MAKING.
--
-- V1 made the index partial so that a row with a NULL event id would not collide with
-- another NULL event id — because a UNIQUE constraint treats NULLs as DISTINCT, so
-- (client_id, NULL) never collides anyway. **The partiality was defending against a
-- problem the constraint does not have.** A plain UNIQUE (client_id, event_id) permits any
-- number of rows whose event_id is NULL, and forbids two rows with the same non-NULL
-- event id for one tenant. That is exactly the intended semantics, and it is exactly what
-- the ON CONFLICT clause can name.
--
-- The NULLABLE event_id itself is kept — the acceptance tests for scenarios #13 and #16
-- insert a bare delivery row to assert the SCHEMA's shape rather than the module's
-- behaviour, and those rows must still be allowed.
-- ---------------------------------------------------------------------------

-- ---------------------------------------------------------------------------
-- THE FIX — drop the partial index, install the constraint.
--
-- The index is dropped FIRST, because the constraint cannot be added while a unique index
-- already covers the same columns: Postgres would reject the ADD CONSTRAINT with
-- "relation ... already has a unique index" (or the constraint would simply duplicate it).
--
-- Dropping and re-adding is safe here because the index and the constraint enforce the
-- SAME rule on the same columns. The window between the two statements is a window in
-- which a duplicate COULD be inserted — and it is closed by the fact that this migration
-- runs inside Flyway's transaction, with the DDL transactional, so no other session can
-- see the table without the constraint. The alternative — adding the constraint first and
-- dropping the index after — is not possible, because Postgres will not add a constraint
-- that a unique index already implies.
--
-- The existing rows are checked first, because ADD CONSTRAINT validates every existing
-- row and FAILS if any of them violates the rule. A table that already holds duplicates
-- would refuse the migration — which is the right behaviour: the migration refuses rather
-- than silently deleting a delivery the bank may have received.
-- ---------------------------------------------------------------------------

-- The duplicates that would make the constraint un-addable. If this returns any row, the
-- migration must not proceed, and an operator must look at it — a duplicate delivery for
-- one event means the bank may have been told twice.
DO $$
DECLARE
    duplicate_count integer;
BEGIN
    SELECT count(*) INTO duplicate_count
      FROM (
            SELECT client_id, event_id
              FROM webhook.webhook_deliveries
             WHERE event_id IS NOT NULL
             GROUP BY client_id, event_id
            HAVING count(*) > 1
           ) AS duplicates;

    IF duplicate_count > 0 THEN
        RAISE EXCEPTION
            'webhook.webhook_deliveries holds % duplicate (client_id, event_id) pair(s). '
            'The uniqueness constraint cannot be installed until they are resolved, '
            'because each of them is a delivery the bank may have received twice.',
            duplicate_count;
    END IF;
END $$;

-- The partial index goes, and the constraint takes its place.
DROP INDEX IF EXISTS webhook.webhook_deliveries_event_unique;

ALTER TABLE webhook.webhook_deliveries
    ADD CONSTRAINT webhook_deliveries_event_unique UNIQUE (client_id, event_id);

-- The trigger is left exactly as it was. It remains the layer that turns a duplicate into
-- "inserted 0 rows" for the paths that do not go through `ON CONFLICT`, and the constraint
-- is the layer that closes the race it cannot.
