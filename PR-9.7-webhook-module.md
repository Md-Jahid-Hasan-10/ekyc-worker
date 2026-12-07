# [9.7] The webhook module — a verdict the bank can verify, and a failure the platform cannot swallow

Task 9.7. The platform tells the bank what it decided — **signed, retried on a schedule the
bank configured, and dead-lettered when the bank will not answer.**

> "a bad signature is rejected and the retry schedule is exact" — MASTER.md task 9.7
> "a receiver that verifies the signature rejects a tampered body; the retry schedule fires at the right intervals; after five failures the delivery is FAILED and lands in the DLT."

**This PR is one of three.** The other two are the roles this module connects as, and the
`shared.outbox` grant the dead letter needs:

| | |
|---|---|
| the worker (this PR) | [`feat/9.7-webhook-module`](https://github.com/Md-Jahid-Hasan-10/ekyc-worker/pull/new/feat/9.7-webhook-module) |
| the infra roles | [`feat/9.7-webhook-service-grant`](https://github.com/Md-Jahid-Hasan-10/ekyc-platform-infra/pull/new/feat/9.7-webhook-service-grant) |
| the API's `shared.outbox` grant | [`feat/9.7-webhook-dead-letter-grant`](https://github.com/Md-Jahid-Hasan-10/ekyc-api/pull/new/feat/9.7-webhook-dead-letter-grant) |

---

## What lands

| | |
|---|---|
| `WebhookSigner` | HMAC-SHA256 over the raw body bytes, hex-encoded, with a timestamp and a constant-time comparison |
| `WebhookDispatcher` | signs, calls, records the attempt, updates the delivery — and **dead-letters the exhausted delivery in the same transaction** |
| `WebhookService` | the entry point: find the tenant's endpoints, create the delivery idempotently, dispatch |
| `WebhookRetryJob` / `WebhookRetryScheduleJob` | the poller that attempts the deliveries whose turn has come |
| `WebhookRetrySchedule` | the five intervals, in one place, with the arithmetic named |
| `WebhookDeadLetterPublisher` / `OutboxWebhookDeadLetterPublisher` | **the DLT hop** — the port and its outbox-backed implementation |
| `WebhookEndpointSource` | the port for the tenant's endpoints and their secrets |
| `webhook.webhook_deliveries` / `webhook.delivery_attempts` | the tables, with RLS and the duplicate-absorbing trigger |
| `ekyc_webhook_service` / `ekyc_webhook_discovery` | the narrow database roles (the second one is in the infra repo) |
| `SampleWebhookReceiver` | the in-repo fixture that verifies the signature — the thing scenario #13 needs |

---

## The four rules, and why they are different kinds of thing

### Rule 1 — the signature is over the BYTES, not over the object

The payload is serialised **once**, and the resulting byte array is both signed and POSTed.

A signer that hashed a re-serialisation and a transport that sent a different one would
produce deliveries the bank rejects — with nothing in the platform's logs to explain why.
The receiver computes the HMAC over the bytes it actually received, and the signer's own
verifier is written the way the receiver is written, so a test using it exercises the same
checks the bank will.

**The comparison is constant-time.** `MessageDigest.isEqual`, not a byte-by-byte loop that
returns early: the signature is a secret-derived value, and an early return leaks through
timing how many leading bytes were correct.

**The timestamp is a two-sided window.** A signature proves the message is authentic; only
the timestamp proves it is *now*. The check is `abs(now - delivered) <= tolerance`, so a
timestamp six minutes in the future is as impossible as one six minutes in the past.

### Rule 2 — the schedule is EXACT, and each interval is the backoff BEFORE one attempt

```
1m → attempt 1     5m → attempt 2     30m → attempt 3     2h → attempt 4     12h → attempt 5
                                                    then: FAILED, and the payload goes to the DLT
```

**This reading was a judgement call, and it is documented in the class so it is visible
rather than accidental.** The alternative reading — five backoffs *after* five attempts —
would abandon the delivery twelve hours after the fifth failure rather than giving the bank
a fifth chance. HLD.md §9.5 ("Backoff 1m / 5m / 30m / 2h / 12h — 5 attempts, then `FAILED`
+ a DLT event") and the acceptance test's constant `{60, 300, 1800, 7200, 43200}` both
agree with the reading above.

**"Roughly right" is not a schedule.** An attempt at 4m instead of 5m is a different
contract with the bank, and it is the kind of difference nobody notices until the bank's own
dashboard disagrees with the platform's. So the schedule is asserted **exactly** — the list,
the boundaries, the exhaustion point — and the delay is measured **from the moment of the
failure**, not from the delivery's creation. A failure that happened four hours after the
creation still waits the full interval; measuring from the creation would make the wait
depend on how long the attempts took.

### Rule 3 — the dead letter and the FAILED mark commit TOGETHER

**A delivery marked FAILED whose payload was never parked is a payload that is gone.** The
bank never received the verdict, the platform cannot replay it, and the FAILED row is all
that is left to say so.

So the dead letter is written **inside the delivery's transaction**, on the same connection:

```java
if (status == WebhookDeliveryStatus.FAILED) {
    deadLetterPublisher.publish(clientId, deliveryId, eventId, eventType,
            payload, error, attemptNumber, correlationId);
}
```

**ONE POOL, TWO SCHEMAS, ONE ROLE.** The dead letter lands in `shared.outbox` and the
FAILED mark is in `webhook.webhook_deliveries`, and they must commit together — and Spring
binds a transaction's connection by DataSource **INSTANCE**. So the webhook service's pool
spans both schemas, and `ekyc_webhook_service` holds rights on both.

**The DLT is Kafka-level, and the dead letter rides the platform's outbox.** The platform's
convention is a `<domain>.<event>` topic plus a `<domain>.dlt` dead-letter topic each
(MASTER.md §"DLT"), and the outbox is the only way to write an event that is published
later without the dual-write failure. So the dead letter goes to `webhook.delivery_failed`
through `OutboxWriter` — **reused, not hand-copied**, per H1's "never hand-write a second
copy of the outbox write in the worker".

**The dead letter's event id is DERIVED from the delivery's**, not equal to it. The outbox's
`event_id` column is UNIQUE (decision D16), and the delivery's event id is already in the
outbox as the original event — so a dead letter that reused it would collide, and one of
the two would be lost.

### Rule 4 — the bank path is INDEPENDENT of the customer path (D25)

MASTER.md task 9.7: *"Do NOT read `notify_customer_on_decision` anywhere in this module."*

**This is asserted MECHANICALLY, and the assertion is on CODE:**

```java
code.forEach((path, source) -> assertThat(source)
        .doesNotContain("notify_customer_on_decision")
        .doesNotContain("notify_bank_on_decision"));
```

**A behavioural test cannot prove this.** A behavioural test can only prove that the flag
was not consulted *on this path, with this data* — and a module that read the flag would
satisfy that, because the flag's value happened to be right. The rule is about a
**dependency**, and a dependency is visible in the source.

**THE COMMENTS ARE STRIPPED FIRST, AND THAT IS THE POINT.** This module's own prose
legitimately names `notify_customer_on_decision` — the sentence that explains *why* the
paths are independent is the whole job of the comments here. A check that read the raw
text would forbid the module from explaining itself, and the first person to hit that
would delete the explanation rather than the rule. What the rule forbids is a **code**
dependency.

**AND THE STRING LITERALS ARE KEPT, BECAUSE THE VIOLATION LIVES IN ONE.** The forbidden
thing is a *column name*, and a column name lives in a string literal:
`SELECT notify_customer_on_decision FROM client.tenant_settings`. A check that strips the
strings strips the violation with it — see §"the teeth checks found real gaps", gap 6,
where that mistake produced a check that could not see the bug it existed to catch.

The mirror of 9.6's own assertion: between the two modules, **neither path consults the
other's switch**, and neither imports the other.

---

## The retry job, and the discovery problem it creates

**The schedule spans twelve hours, and the job runs every five seconds.** That is not a
contradiction: the schedule is a COLUMN (`next_attempt_at`) and the job's only job is to ASK
which deliveries are due. A thread that slept between attempts would hold a connection for
twelve hours to deliver one message.

**And the job does not know which tenant to ask about.** Every webhook table carries
default-deny RLS with FORCE, so a query with no tenant context returns **ZERO ROWS — not an
error, zero rows.** A job that asked "which deliveries are due?" that way would report
"nothing is due", every tick, for ever.

So the tenant list comes from a **SECURITY DEFINER function owned by a NOLOGIN BYPASSRLS
role**, and the function returns **ids, not rows**. The bypass reaches exactly as far as
"which tenants" and no further; the job then reads each tenant's deliveries under that
tenant's OWN context, through the ordinary policy.

**Both role properties are asserted, because both failures are silent.** A role that lost
NOLOGIN is an account with BYPASSRLS — it can read every tenant's payloads. A role that
lost BYPASSRLS makes the function return nothing, and every delivery sits PENDING for ever.
The migration's verification block checks both, and so does the integration test — because
the migration can only check the role it *creates*, and in a deployment where the role
already exists, it does not create it.

---

## The delivery is idempotent on the EVENT id, and the payload never changes

The platform's outbox delivers at-least-once, so the same event reaches the consumer twice.
The `webhook_deliveries` row is the thing that is idempotent, keyed by
`(client_id, event_id)`, and it records the attempts against itself.

**A separate "have I sent this?" table would be a second source of truth next to the
deliveries table, and the two would disagree the first time a delivery was retried.**

**And the payload is what the delivery WAS.** The retry sends the stored bytes — a retry
that recomputed the payload could send the bank a different verdict on the fifth attempt
than on the first, and a bank that compares them sees two decisions.

---

## The payload is sanitized, and the filter is structural

The payload is the same public shape as `GET /api/v1/kyc-records`. It must NOT contain
internal scores, thresholds or reviewer comments — those are the platform's internal facts,
and a threshold in a payload is an invitation to build a policy against it.

The filter is an **allow-list checked against a forbidden set**, and the forbidden set is
normalised (casing and separators cannot hide a name: `riskScore` and `risk_score` are the
same leak).

---

## The payload filter and the ports answer in the SAFE direction

| Port | Default | Why |
|---|---|---|
| `WebhookEndpointSource` | **no endpoints** | "Delivered nothing" is a visible, recoverable fact. Delivering a verdict somewhere it does not belong is not recoverable. |
| `WebhookDeadLetterPublisher` (the default) | **refuses** | A delivery that exhausts its five attempts MUST have its payload parked. A warning is not a failure, so the default throws rather than dropping the payload. |

**AND THE `prod` PROFILE REFUSES THE DEVELOPMENT SECRET.** A bank whose webhook signature
can be forged with a secret that is published in the source repository has no webhook at all
— and it has the bank's CONFIDENCE that it has one, which is worse. The guard reads the
**CONFIGURED SECRET** rather than a provider OBJECT, because there is no mock signer to
confuse with a real one: the secret is either the development default or it is not.

---

## Verification

```
./mvnw -B verify        # 424 tests, 0 failures, 0 errors, 10 skipped
```

**The tests have teeth.** Each of these was injected, watched to fail, and restored —
**18 injections, 18 caught, 0 blind**:

| Injected bug | Caught by |
|---|---|
| the signature computed over a re-serialised payload | the signer test — the receiver rejects it |
| a non-2xx treated as a success | `WebhookRetryIT` — the delivery never becomes FAILED |
| the schedule's second interval changed to 2h | `WebhookRetryScheduleTest` — the exact list |
| a sixth attempt allowed | `WebhookRetryScheduleTest` — the exhaustion point |
| the delay measured from the wrong moment | `WebhookRetryScheduleTest` — the timeline walk |
| the dead-letter hop removed | `WebhookRetryIT` — no outbox row |
| the dead letter written outside the transaction | `WebhookRetryIT` — the outbox row does not commit with the FAILED mark |
| the discovery role loses BYPASSRLS | `WebhookRetryJobIT` — the job finds nothing |
| the module consults the customer-notification flag | `WebhookModuleRulesTest` — the D25 boundary |
| the replay tolerance unbounded | `WebhookSignerTest` — the module's own verifier |
| the signature comparison not constant-time | `WebhookModuleRulesTest` — the structural check |
| the duplicate-absorbing trigger removed | `WebhookDeliveryIdempotencyIT` — the migration fails |
| the dead letter drops the payload | `WebhookRetryIT` — the verdict is not in the DLT row |
| the dead letter's event id collides | `WebhookRetryIT` — the duplicate key |
| the delivery's progress never updated | `WebhookRetryIT` — the status never moves |
| the tenant context never set | `WebhookRetryIT` — the RLS policy refuses the write |
| the retry job never asks for the tenants | `WebhookRetryJobIT` — nothing is due |
| the discovery function renamed away | `WebhookRetryJobIT` — the migration and the job fail |

### The teeth checks found real gaps, and the gaps were closed

**This is the part worth reading.** The first run of the protocol found **six injections
that did NOT fail a test**, and five of them were genuine holes in the suite:

**1. The D25 boundary was asserted in only one direction.** 9.6's suite checks that the
*notification* module does not reference the webhook. The other half — that the *webhook*
module does not reference the notification — did not exist. A webhook module that read the
customer switch would have passed every test. `WebhookModuleRulesTest` now asserts it
mechanically, in both directions.

**2. The replay tolerance was tested on the RECEIVER only.** The signer carries its own
verifier with its own tolerance check, and no test exercised it — so the signer's copy could
have been missing entirely. The signer's verifier now has its own tests, including the
**future** timestamp, because the window is two-sided and a one-sided check would look fine.

**3. The constant-time comparison could not be caught by any behavioural test.** A timing
leak is invisible to a value assertion: the comparison returns the right answer either way,
just at a different speed. The only way to check it is to check that the code uses
`MessageDigest.isEqual` at all — so `WebhookModuleRulesTest` does that, and also asserts
that no second, early-returning comparison exists elsewhere in the file.

**4. The retry job was never tested end to end.** Every other test drove the dispatcher
directly — and the dispatcher is *told* which tenant to work on. The job is not, and that is
exactly where the discovery problem lives. `WebhookRetryJobIT` now proves the job finds a
due delivery across several tenants with **no tenant context set**, and proves the
complementary half: the job's own role still sees **zero** rows.

**5. The migration's own verification block had a hole.** The checks read the discovery
role's own row, so a **missing** role left the variable NULL — and `IF NULL THEN` is not
true and `IF NOT NULL THEN` is not true either. A check written that way passes on the
absence of the thing it checks. The same applied to the function's owner, where a
`'webhook.due_client_ids()'::regproc` cast **raised** "function does not exist" instead of
answering the question, because the cast resolves against the current `search_path`. Both
are now `to_regprocedure` and explicit NULL checks.

**6. The D25 check was STRIPPING THE VERY THING IT FORBIDS.** This one is the most
instructive, because the check was *written* to be mechanical and *was* mechanical, and it
still could not see the bug it existed to catch.

The rule is *"do not read `notify_customer_on_decision` anywhere in this module"*, and the
check read the module's source with **comments and string literals stripped** — so it
asserted the stripped source did not contain the name. But a column name lives in a
**string literal**:

```java
private static final String READ_CUSTOMER_FLAG_SQL = """
        SELECT notify_customer_on_decision FROM client.tenant_settings WHERE client_id = ?
        """;
```

The stripper removed the SQL, so the check removed the violation and passed. A module that
queried the customer switch satisfied a check written to forbid it, and the teeth-check
reported the injection as **BLIND**.

**THE FIX IS NOT "STOP STRIPPING STRINGS" — IT IS TWO VIEWS OF THE SAME SOURCE.** The
module's own prose that legitimately names the flag lives in **comments**, and a column
name lives in a **string**, so the two rules need different views:

| The rule is about | The violation lives in | The view |
|---|---|---|
| what the module **READS** — a flag, a column, a schema | a string literal | comments stripped, strings kept |
| the module's **STRUCTURE** — an import, a call, a type | the code | comments and strings stripped |

`SourceCodeAssertions.packageCodeWithStrings(...)` is the first and
`SourceCodeAssertions.packageCode(...)` is the second, and each D25 assertion now uses the
one that can actually see it.

**THE LESSON IS GENERAL, AND IT IS WORTH THE PARAGRAPH.** "Strip the comments before you
grep the source" is good advice, and it is the advice that produced this bug: the stripper
was written for a check about *imports*, and then reused for a check about *column names*
without noticing that the two cannot share a view. A check that is subtly unable to see
the thing it checks does not fail — it passes, and it passes *loudly*, which is worse.
The only reason this was found is that the protocol injects a bug and demands that a test
fail; a suite that is read rather than attacked keeps its blind spots.

### A note on the injection protocol itself

Two of the first run's injections were **dead-code injections** — they added a constant
nobody read, or patched a `CREATE ROLE` branch that never runs because the role already
exists. A dead-code injection is a NO-OP after `javac`, and it produces a **false BLIND**:
the suite looks like it has a hole when in fact the bug was never introduced. The
`ekyc_webhook_discovery` injection now targets the **test init**, where the role is
actually created, and the D25 injection makes the module **actually query** the flag.

And the protocol itself had two bugs of its own, both of which had been *reporting
results* while measuring nothing:

- **A stale build output.** The restore put the sources back, but `./mvnw test` does not
  clean `target/`, so a resource file left behind by an earlier injection stayed on the
  test classpath. Flyway scans the **classpath** location, so it found two migrations with
  version 1 and every integration test died with *"Found more than one migration with
  version 1"* before a single assertion ran — and the harness read that as a **CAUGHT**.
  The restore now purges `target/` for the module's own paths.
- **A nested copy in the backup.** `cp -r backup target` copies *into* an existing
  `target`, so the snapshot itself became nested, and every restore from it propagated
  the nesting. The harness now takes the snapshot with an explicit `rm -rf` first, and
  **checks the snapshot for nesting before it runs a single injection** — because a
  corrupt baseline silently corrupts every case.

**A CLASSIFICATION RULE THAT MATTERS: A BUILD FAILURE IS NOT A TEST RESULT.** Both of the
harness's own bugs had the same shape — the run failed *before* the tests could fail —
and both were reported as evidence about the suite. The harness now classifies on the
**numeric** `Failures:`/`Errors:` counts in the summary line, and treats a compile
failure or a missing summary as an **ERROR**, never as a CAUGHT or a BLIND. A protocol
that reports a build error as a test result is worse than no protocol, because it is
confidently wrong.

---

## What a reviewer should look at

1. **The schedule's semantics — each interval is the backoff BEFORE one attempt.** Read §Rule
   2. This is the judgement call in the PR, and it is documented in the class so it is
   visible rather than accidental.
2. **The dead letter is inside the delivery's transaction.** Read §Rule 3. One pool, two
   schemas, one role — and the `shared.outbox` grant is in the API's migration because a
   grant on a table lives in the migration of the schema that OWNS the table (decision D8).
3. **The D25 check is on CODE, with the comments stripped and the STRINGS KEPT.** Read
   §Rule 4. A check that read the raw text would forbid the module from explaining
   itself, and a check that stripped the strings along with the comments would strip the
   violation too — which is exactly the bug gap 6 describes.
4. **The retry job's discovery is a TENANT LIST, not a row list.** The bypass must reach
   exactly as far as "which tenants".

---

## What is NOT in this PR, and why

- **The real endpoint configuration.** The endpoints live in the API's `client` schema and
  the worker has **no grant** on `client`, by design. The lookup is a port, and the default
  reports **no endpoints** — the safe direction. When the cross-repo grant lands, the
  implementation of that one bean changes and nothing else does.
- **The real HTTP client.** `HttpWebhookTransport` uses `java.net.http`. The transport is
  an interface, so a pooled client with retries and circuit-breaking is a new class.
- **The dead letter's Kafka topic's consumer.** The platform's `webhook.delivery_failed`
  topic is created by the infra repo's topic script, and the platform's own DLT
  (`.dlt`) catches anything the platform cannot process.

**AND THE THREE PARTS THAT ARE *NOT* IN THIS REPO.** The `ekyc_webhook_service` role and
the `ekyc_webhook_discovery` role live in the infra repo's `init/02-worker-roles.sql`, and
the `shared.outbox` grant lives in the API's `shared/V1__create_outbox.sql` — because a
grant on a table lives in the migration of the schema that **OWNS** the table (decision
D8), and `shared`'s DDL is the API's. All three are in the two companion PRs above.

---

## The PR this PR unblocks

**@Md-Jahid-Hasan-10 — `feat/9.15-scenario-13-webhook`.** That PR is the acceptance test
for this task, written to fail until 9.7 landed. **I ran it against this branch and all of
its tests pass**, where that branch had four failures:

```
WebhookScenarioIT.aTamperedBodyIsRejected                    PASS
WebhookScenarioIT.aReplayedDeliveryIsRejected                PASS
WebhookScenarioIT.everyAttemptIsRecorded                     PASS
WebhookScenarioIT.aFailedAttemptRecordsTheResponse           PASS
WebhookScenarioIT.theRetryScheduleIsExact                    PASS
```

**That PR can be merged against this branch.** Scenario #16 (the idempotent delivery) is
green too — it was already merged, and this PR does not weaken it.
