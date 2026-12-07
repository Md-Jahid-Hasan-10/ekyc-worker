# Scenario #13 — the webhook's acceptance test, and the sample receiver it needs

> **This PR is expected to FAIL its integration test.** It is task 9.15's instruction applied
> to task 9.7: *"if the root cause is in the other person's repo, open a PR against it with a
> failing test that demonstrates the bug. Do NOT work around it."*
>
> **What is missing:** the webhook module — `WebhookService`, `WebhookSigner`,
> `WebhookDispatcher`, the `webhook.webhook_deliveries` and `webhook.delivery_attempts` tables.
> The `webhook` schema and the `ekyc_webhook_app` role already exist; the module that uses them
> does not.
>
> **What this PR adds:** the acceptance test for scenario #13, and the sample receiver that
> test needs — which task 9.7 itself asks for.

---

## The failure, exactly

```
[ERROR] Tests run: 5, Failures: 0, Errors: 3, Skipped: 0 -- in com.ekyc.worker.webhook.WebhookScenarioIT
[ERROR] com.ekyc.worker.webhook.WebhookScenarioIT.everyAttemptIsRecorded
Caused by: org.postgresql.util.PSQLException: ERROR: relation "webhook.webhook_deliveries" does not exist
[ERROR] com.ekyc.worker.webhook.WebhookScenarioIT.aFailedAttemptRecordsTheResponse
Caused by: org.postgresql.util.PSQLException: ERROR: relation "webhook.webhook_deliveries" does not exist
[ERROR] com.ekyc.worker.webhook.WebhookScenarioIT.theRetryScheduleIsExact
Caused by: org.postgresql.util.PSQLException: ERROR: relation "webhook.webhook_deliveries" does not exist
```

**Two of the five tests PASS today** — the signature test and the replay test. They pass
because they exercise the *sample receiver*, which this PR adds. That is deliberate: it means a
reader can see that the **fixture works** and that **only the module is missing**. A PR where
every single test fails for the same reason tells you nothing about how many things are broken.

The other **328 unit tests remain green**. The build is not broken.

---

## Why the test compiles and fails at RUNTIME, rather than failing to COMPILE

A test written against `new WebhookSigner(secret)` or `new WebhookDispatcher(...)` would not
compile. A compile error fails the entire `test-compile` phase, which reports **all 328 green
unit tests as failing** and says nothing about the webhook at all. I verified this on this
repo before writing anything:

```
[ERROR] COMPILATION ERROR :
[ERROR] .../ProbeIT.java:[2,31] package com.ekyc.worker.webhook does not exist
[INFO] BUILD FAILURE
```

**A broken build is not a demonstration of a missing feature — it is a broken build**, and it
would be closed for the wrong reason. So these tests are written against **what must be TRUE**
(the database contract and the observable behaviour), and they fail on a *missing relation*,
with a message that names exactly what 9.7 has to build.

---

## What the test asserts, and what each assertion catches

### 1. `aTamperedBodyIsRejected` — **PASSES today**

The bank's receiver accepts a genuine delivery and rejects one whose body was changed by a
single byte. This is scenario #13's done-when: *"a bad signature is rejected."*

The break that catches it: verifying a **field** instead of the body. Then a changed amount
goes unnoticed — the delivery is "verified" while carrying something the sender never signed.

### 2. `aReplayedDeliveryIsRejected` — **PASSES today**

An authentic signature, outside the five-minute window, is refused. **A signature proves a
message is authentic; only the timestamp proves it is now.** Without the timestamp check, a
captured delivery replays forever — the signature is valid, and it is hours old.

### 3. `everyAttemptIsRecorded` — **FAILS: the table does not exist**

Task 9.7: *"every attempt is recorded with its status code, response snippet, duration and
error."* The test asserts `webhook.webhook_deliveries` exists and carries the columns that
requirement names.

### 4. `aFailedAttemptRecordsTheResponse` — **FAILS: the table does not exist**

`webhook.delivery_attempts` must be able to hold what a failed attempt produced: the status
code the bank returned, a snippet of its response, how long the call took, and the error.

### 5. `theRetryScheduleIsExact` — **FAILS: the table does not exist**

The schedule is **1m, 5m, 30m, 2h, 12h** — five attempts, then the delivery is marked FAILED
and the payload goes to the DLT. **A schedule that is "roughly right" is not a schedule**: an
attempt at 4m instead of 5m is a different contract with the bank.

---

## The sample receiver

Task 9.7 says: *"ALSO BUILD: a tiny in-repo sample receiver (e.g. `ekyc-worker/src/test/.../SampleReceiver`
or a standalone script) that verifies the HMAC signature. It is the fixture scenario #13 needs
— without it there is nothing to test against."*

`SampleWebhookReceiver` is that fixture. It is proved by **7 unit tests, green**, because a
fixture that is itself broken would fail the module it is testing for the wrong reason — and
the module would be blamed for the test equipment.

Three properties, and what breaks each:

| Property | What breaks it |
|---|---|
| Verifies the **bytes it received** | Re-serialising the parsed JSON — a valid payload is rejected whenever key order or whitespace differs, and the failure looks like a security bug but is a formatting difference |
| Rejects a **tampered body** | Verifying a field value instead of the body — a changed amount goes unnoticed while the delivery reads as "verified" |
| Rejects a **stale delivery** | Not checking the timestamp — a captured delivery replays for hours |

The signature comparison is **constant-time** (`MessageDigest.isEqual`): a signature is
secret-derived, and an early-exit byte comparison leaks, through timing, how many leading bytes
were correct.

---

## One cross-repo seam this PR does NOT assert — and why

The webhook module must read the tenant's endpoints from **`client.webhook_endpoints`**, which
lives in the **API's** `client` schema. The worker has **no grant** on `client` — deliberately;
`src/test/resources/db/test-schema-init.sql` creates the API-side schemas precisely so the
worker's tests can prove the worker cannot reach them.

**This test does not assert that grant, and cannot.** Asserting it would fail on the *grant*,
not on the webhook, and the failure would point at the wrong piece of work. So it is raised
here instead:

> **The grant 9.7 needs, and where it has to live.** The worker needs `SELECT` on
> `client.webhook_endpoints` (and on `client.client_compliance_policies` for
> `notify_bank_on_decision`). The `client` schema is owned by `ekyc-api`, and its role is
> `ekyc_client_app` — so **the grant is an `ekyc-api` change, plus a matching role in
> `ekyc-platform-infra`**. It is not a worker-only change, and it is not something the worker
> can grant itself.
>
> **A column-scoped grant is the right shape, and the reason is the same as the risk-grade
> write-back.** `client.webhook_endpoints` holds `url`, `secret_hash`, `events` and `status`.
> The webhook module needs to *read* the endpoint and to *know which events it subscribes to*;
> it has no business changing the tenant's endpoint configuration. A `SELECT` grant on the
> table achieves that, and `INSERT`/`UPDATE` must not be granted to the worker at all.

**One thing that matters and is worth stating plainly:** `client.webhook_endpoints` stores
`secret_hash`, not the secret. The webhook module must sign with the **plaintext secret from
the secret store**, and the hash is only ever used to check what the caller presented. So the
module needs a secret-store lookup, and the test will need a way to seed one. The receiver in
this PR takes its secret as a constructor argument, which is the seam for that.

---

## What this PR does NOT do

- **It does not implement the webhook module.** That is task 9.7, and it is not mine to build.
- **It does not work around the missing module.** The tests fail; they are not weakened,
  skipped, or made to pass by asserting something weaker than the requirement.
- **It does not assert a mechanism that does not exist.** Every assertion is about a table or a
  behaviour the specification names — so when 9.7 lands, these tests are the acceptance
  criterion, not a rewrite.
- **It does not touch CI.**

---

## What 9.7 has to build to turn this green

1. `src/main/resources/db/migration/webhook/V1__create_webhook_deliveries.sql` — the two
   tables, with the columns named above, RLS enabled and forced, tenant-isolated, and grants
   for `ekyc_webhook_app`.
2. `WebhookSigner` — HMAC-SHA256 over the **raw body**, hex-encoded, with a timestamp
   alongside it.
3. `WebhookDispatcher` — the HTTP call, the retry schedule, the attempt recording, and the DLT
   hop after five failures.
4. The **grant on `client.webhook_endpoints`** — in `ekyc-api` and `ekyc-platform-infra`, as
   described above.

---

*Filed under task 9.15 (the 22-scenario acceptance run), Jahid's half. The scenario ledger is
in `MASTER.md`; scenario #13 is red because 9.7 does not exist.*
