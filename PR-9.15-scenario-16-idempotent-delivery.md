# Scenario #16 — the webhook delivery's idempotency

> **This PR is expected to FAIL its integration test.** It is task 9.15's instruction applied
> to task 9.7: *"if the root cause is in the other person's repo, open a PR against it with a
> failing test that demonstrates the bug. Do NOT work around it."*
>
> **What is missing:** the webhook module — no dispatcher, no `webhook.webhook_deliveries`
> table, no `delivery_attempts` table, and no event id on the wire.

---

## Scenario #16 has TWO halves, and one of them is already done

MASTER.md is explicit that #16 tests both:

> *"#16 tests BOTH the consumer dedup (a duplicate Kafka event is processed once) **and** the
> webhook delivery dedup** (the same verdict is delivered once)."*

| Half | State |
|---|---|
| **The consumer dedup** — a duplicate Kafka event is processed once | ✅ **ALREADY GREEN. This PR does not touch it.** |
| **The webhook delivery dedup** — the same verdict is delivered once | ❌ **RED — needs task 9.7** |

### The consumer half, and why it is genuinely done

`ConsumerDedupServiceIT` already asserts *"the same event delivered twice runs the handler
exactly once"*. Two details make it a real proof rather than a hopeful one:

- **It uses a barrier, not just a start gate.** With only a start gate, the SELECT-then-INSERT
  bug went **undetected** — thread A ran its whole transaction and committed before thread B
  began, so B's SELECT saw A's committed row and the race never happened. The test passed
  while the code was broken. The barrier holds both threads at the point where they have read
  the table and written nothing, so only the database can separate them.
- **It has a rollback test.** The dedup insert and the business work must commit together. If
  they did not, a business failure would leave the dedup row committed, the retry would be
  swallowed as a duplicate, and the work would never happen — silently, with nothing reporting
  it. That failure is invisible to the "processed exactly once" test, which never rolls back.

The table itself is production, not a fixture: `ekyc-api`'s
`shared/V3__create_consumer_dedup.sql` creates `shared.consumer_dedup` with RLS enabled and
forced, a tenant-isolation policy, and `INSERT, SELECT` granted to `ekyc_shared_app` — the
role the worker uses.

---

## The failure, exactly

```
[ERROR] Tests run: 5, Failures: 2, Errors: 2, Skipped: 0 -- in com.ekyc.worker.webhook.WebhookDeliveryIdempotencyIT
[ERROR] WebhookDeliveryIdempotencyIT.theDeliveryIsKeyedByTheEventId:130
        [webhook.webhook_deliveries must carry the event id — it is the key that makes a
         redelivery find the SAME delivery instead of creating a second one]
[ERROR] WebhookDeliveryIdempotencyIT.aRedeliveredEventRecordsAnAttempt:174
        [webhook.delivery_attempts must exist and carry the delivery it belongs to — a
         redelivery adds an ATTEMPT to the existing delivery, it does not create a second
         delivery]
[ERROR] WebhookDeliveryIdempotencyIT.theSameEventIdCannotProduceTwoDeliveries:142->insertDelivery:228
        » BadSqlGrammar ... INSERT INTO webhook.webhook_deliveries (...)
[ERROR] WebhookDeliveryIdempotencyIT.theEventIdIsStableAcrossDeliveries:199->insertDelivery:228
        » BadSqlGrammar ... INSERT INTO webhook.webhook_deliveries (...)
```

**The other 328 unit tests remain green.** The build is not broken. The test compiles and fails
at RUNTIME on an assertion, because a compile error would fail the whole `test-compile` phase
and report every green test as failing — which says nothing about the webhook and is not a
demonstration of a missing feature.

---

## The mechanism, and why each part of it is load-bearing

### The event id must be on the wire, in a header, and stable

That is the whole mechanism. Without it the receiver cannot tell a redelivery from a second,
genuinely different, verdict — **and a bank that acts on both sends the customer two rejection
notices for one decision.**

A header rather than a body field: the body is the bank's to parse, and the header is the
platform's to promise. **A stable value, not a derived one** — a hash, or a per-attempt value,
would not match on redelivery.

### The delivery must be keyed by the event id — not the attempt

The outbox publishes at-least-once (task 5.3): a publish can succeed and the process can die
before `published_at` is set, so the same event reaches the consumer twice. The webhook's own
retry schedule adds a **second** source of duplicates: the same event is legitimately delivered
five times to a failing bank, and each of those must be the **same delivery**, with five
attempts recorded against it.

**One DELIVERY, five ATTEMPTS.** A redelivery adds an attempt to the existing delivery; it does
not create a second delivery.

### The deduplication must live INSIDE the delivery, not around it

The platform must not send the same verdict twice even if the outbox redelivers it. So the
`webhook_deliveries` row is the thing that is idempotent, keyed by the event id, and it records
the attempts against itself.

**A separate "have I sent this?" table would be a second source of truth next to the
deliveries table**, and the two would disagree the first time a delivery was retried. This is
the same shape as the rule the module's own retries follow: the attempt count and the next
attempt time live on the delivery.

---

## What 9.7 has to build to turn this green

1. `src/main/resources/db/migration/webhook/V1__create_webhook_deliveries.sql` — the two
   tables, with `event_id` on `webhook_deliveries` and `delivery_id` on `delivery_attempts`,
   RLS enabled and forced, tenant-isolated, and grants for `ekyc_webhook_app`.
2. **A uniqueness constraint on `(client_id, event_id)`** — the mechanism that makes a
   redelivery find the existing delivery instead of creating a second one. This is the
   constraint the test's second assertion depends on, and it is the constraint that has to be
   *in the database* rather than in a check-then-insert.
3. The `X-Event-Id` header on the wire, carrying the same event id that is stored on the
   delivery.
4. The dispatcher, the signer and the retry schedule — as in the scenario #13 PR.

---

## A note on how this interacts with the scenario #13 PR

This PR and `PR-9.15-scenario-13-webhook.md` are **two views of one missing module**. They are
separate PRs because they assert different things — #13 is about the *signature and the retry
schedule*, #16 is about the *idempotency* — and a reviewer can accept one without the other.
But **both need the same `webhook/V1__create_webhook_deliveries.sql`**, so only one of them can
land first without a conflict, and whichever lands second will need its migration amended or
extended.

**This is worth flagging to whoever picks up 9.7**: the two migrations should be written
together, or the second one should extend the first's table rather than re-create it. And per
the platform's own rule — an applied migration is immutable — the second one has to be a new
V-number, not an amendment.

---

*Filed under task 9.15 (the 22-scenario acceptance run), Jahid's half. The scenario ledger is
in `MASTER.md`; scenario #16 is red because 9.7 does not exist — its consumer half is already
green.*
