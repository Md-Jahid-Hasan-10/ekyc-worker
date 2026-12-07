# [9.10] The scenario tests, teeth-checked — and three suites that still said "this test is expected to fail"

Task 9.10, the worker half. Scenario #16's two halves were already green; this PR **proved
they can fail**, and corrected three test headers that had gone stale.

> "#16 tests BOTH the consumer dedup (a duplicate Kafka event is processed once) and the
> webhook delivery dedup (the same verdict is delivered once)." — MASTER.md task 9.10

---

## What lands

**No production code changes.** This is a PR about the tests being *believable*.

| | |
|---|---|
| `WebhookDeliveryIdempotencyIT` | the header corrected — the module it was waiting for has landed |
| `WebhookScenarioIT` | the header corrected — same |
| `NotificationScenarioIT` | the header corrected — same |

---

## The two halves of #16, and the injections that broke them

### The consumer dedup — `ConsumerDedupServiceIT` (6 tests)

The mechanism is one statement's outcome:

```java
INSERT INTO shared.consumer_dedup (consumer_name, event_id, client_id)
VALUES (?, ?, ?)
ON CONFLICT ON CONSTRAINT consumer_dedup_pkey DO NOTHING
```

**Injected:** `return inserted == 0;` → `return false;` — every event treated as new.

**Result: 4 failures, 0 errors.**

```
theSameEventDeliveredTwiceRunsTheHandlerOnce:161
  [the second delivery of the same event must not run the handler again — the outbox
   delivers at-least-once, so this WILL happen]
theServiceReportsNewAndDuplicate:178
  [the second sighting of the same event IS a duplicate]
twoConcurrentConsumersProduceOneWinner:313
  [the INSERT's outcome is the only decision point that cannot be raced: exactly one of
   the two concurrent deliveries must have decided it was a new event]
twoConsumersEachProcessTheSameEventOnce:201
  [but the FIRST consumer does see its own second delivery as a duplicate]
```

The concurrency one is the important one. The dedup is not a check-then-insert — it is the
**INSERT's** outcome, under the row lock the index takes. Two consumers racing the same
event must produce exactly one winner, and the assertion proves it rather than describing
it.

### The webhook delivery dedup — `WebhookDeliveryIdempotencyIT` (5 tests)

The mechanism has **two layers**, and the test caught the removal of either.

**Injected:** the absorb trigger's condition disabled — `IF false AND NEW.event_id IS NOT
NULL AND EXISTS (...)`.

**Result: 1 error.** The trigger stopped absorbing, and the **unique index caught it
instead**:

```
ERROR: duplicate key value violates unique constraint "webhook_deliveries_event_unique"
```

**That is the right answer.** The deduplication is inside the delivery — the
`webhook_deliveries` row is keyed by the event id and records the attempts — and the
unique index is the backstop beneath it. Two banks may legitimately use the same event id,
so the index is on `(client_id, event_id)`, not on `event_id` alone. A separate "have I
sent this?" table would be a second source of truth next to the deliveries table, and the
two would disagree the first time a delivery was retried.

---

## The three stale headers

Each of these suites was opened as a **failing acceptance test** before its module existed,
per the task 9.15 brief:

> "if the root cause is in the other person's repo, open a PR against it with a failing
> test that demonstrates the bug. Do NOT work around it."

**The modules have since landed** — 9.7 for the webhook, 9.6 for the notification — and
all three suites are **green**. But their headers still said *"THIS TEST IS EXPECTED TO
FAIL. IT IS NOT A BROKEN TEST."* and *"THE MECHANISM DOES NOT EXIST YET."*

A reviewer reading that header would reasonably close the PR as broken. The notes are
corrected, and the reasoning they carried is **kept** — because it is still the reason the
tests are written the way they are:

> **WHY THESE TESTS ASSERT THE CONTRACT RATHER THAN THE CLASSES.** A test written against
> `new WebhookSigner(secret)` would not compile, and a compile error fails the WHOLE
> `test-compile` phase — reporting every green test as failing and saying nothing about the
> webhook at all. **A broken build is not a demonstration of a missing feature; it is a
> broken build, and a reviewer would rightly close it.**

`NotificationScenarioIT`'s cross-reference was corrected too. It pointed at *"the module's
own suite, where the template exists"* for the rendered-body assertion — and that suite
does now exist, and does assert it:

```
TemplateServiceTest.aReasonCodePassedAsAParameterIsDroppedNotRendered
```

which is exactly what MASTER.md's #12 asks for: *"Assert on the rendered message body, not
on the object."*

---

## How to check it

```
cd ekyc-worker
./mvnw -B verify -Pintegration
```

Expect **252 integration + 424 unit tests, 0 failures**.

The three touched suites on their own:

```
./mvnw -B test -Dtest=WebhookDeliveryIdempotencyIT,WebhookScenarioIT,NotificationScenarioIT
```

Expect **16 tests, 0 failures**.

---

## The API half

Scenario #8, the audit read projection, and the corrections to the API's test init are in
the API repo:

[`feat/9.10-backend-scenario-tests`](https://github.com/Md-Jahid-Hasan-10/ekyc-api/pull/new/feat/9.10-backend-scenario-tests)
