# [9.5] The screening module — a hit that never auto-rejects, and a skip that is recorded

Task 9.5. A case is screened against PEP, sanctions and adverse-media lists; a **HIT
routes to a human review and NEVER to a rejection**, and an earlier step's failure
**SKIPS the screening entirely — and the skip is recorded, not merely not happened.**

> "a HIT NEVER auto-rejects. It routes to a human review with the match attached. NEVER
> auto-reject on a screening hit — this is a core product rule."

## The two rules, and why they are different kinds of thing

**Rule 1 — a hit never auto-rejects.** This is a rule about a DECISION, so it lives in
one class (`ScreeningRouter`) with no branch that can return `REJECTED`, and it is
mirrored in the database as a CHECK constraint on `screening_requests`:

```sql
CONSTRAINT screening_never_rejects
    CHECK (recommended_status IS NULL OR recommended_status <> 'REJECTED')
```

The Java method is where the rule is **applied**; the constraint is where it is
**guaranteed**. A screening list matches NAMES, and names are shared — two people can be
called the same thing, a list entry can be decades out of date, and a sanctions list is
published by someone else who may have had a different person in mind. A match is
evidence to be examined; the examination is a person's job.

**Rule 2 — an earlier step's failure skips the screening.** This is a rule about a
**fact**, so it leaves a record. "We did not screen this customer" and "we screened this
customer and found nothing" are different facts, and a bank reporting its screening
coverage to a regulator needs to tell them apart. So a skip writes a row with
`status = 'SKIPPED'` — and **no provider name and no model version**, because no provider
ran. A row claiming a provider produced a screening that never happened would be a false
provenance claim on precisely the record that matters most: the record of a customer who
was NOT screened.

## The load-bearing assertion, and why it is the awkward one

The skip rule has two halves, and the obvious one is the easy one:

```java
assertThat(providerCalls.get()).isZero();   // the name never left the building
```

A test that only asserted "the row says SKIPPED" would pass against an implementation
that **called the provider and then recorded that it had not called it** — which is
exactly the failure the rule exists to prevent. So `ScreeningServiceIT` wraps the
provider in a counting spy and asserts the count is **zero**.

## Design decisions a reviewer should look at

### 1. The skip rule's input is a PORT, not a database read

The worker has no grant on the API's `session` schema and no model of a session's step
statuses. So `PriorStepFailureSource` is a `@FunctionalInterface` port with a default
implementation, exactly like `RiskFactorAssembler.CriticalFieldCorrectionSource`. If the
screening module read the session schema directly, it would need rights on another
deployable's tables, its pool would span three schemas, and the coupling would be
invisible from the screening module's own files.

**The default answers "no prior failure", and that is the safe direction** — and the
reasoning is worth reading, because it is not obvious:

- Answering "no" wrongly (a step HAD failed): the customer is screened when they should
  not have been. The consequence is that a name reached a third party's system. That is a
  privacy failure, and no row here can undo it.
- Answering "yes" wrongly (no step HAD failed): the screening is skipped, and the
  customer is not screened. The consequence is that a regulatory check was silently not
  performed.

Neither is free. But the first is the failure the specification names as the rule's
purpose, and the second is made visible by the SKIPPED record — a screening that did not
happen is at least *recorded* and can be counted.

### 2. The provider guard reads the OBJECT, not the name

The API's `ProdProfileProviderGuard` checks the provider's **NAME** against a forbidden
list. The worker's guard reads the provider **OBJECT** — the engine that will actually
run — and the worker's is the stronger of the two. The gap between "the name configured"
and "the engine that ran" is exactly where R15 lives: the configuration could name a
real provider while the worker is wired with the mock, and then a name-based guard
passes while the bank receives mock screenings. The worker and the API share no code
except the contracts jar (decision D23), so the worker cannot call the API's guard and
must have its own.

**The failure is a startup failure, not a warning.** The whole value of the check is
that the deployment does not come up believing it is screening.

### 3. A closed case is never resurrected

The rule is that a screening never **produces** a rejection. The corollary, which the
specification does not state and which the code enforces anyway, is that the screening
module does not get to **undo** one either. A case already `REJECTED` was rejected for
some other reason, and moving it back to `PENDING_MAKER` would silently reopen a closed
case — the mirror image of the auto-rejection the rule forbids.

This was found by the tests, not by inspection: the first version of the exhaustive
router loop asserted "no outcome can produce REJECTED" across every status, and it
failed on `(REJECTED, HIT)` because the router returned `PENDING_MAKER`.

### 4. The provider is called OUTSIDE the transaction

A provider is an EXTERNAL system. Holding a database transaction open across a network
call to a third party is how a connection pool runs dry, and a screening provider that is
slow would take the worker's database connections with it. So the call happens first, and
only the storing happens in a transaction.

### 5. Two roles, one pool

`ekyc_screening_app` owns the schema and administers the tables;
`ekyc_screening_service` runs the screening and may **INSERT and SELECT and nothing
else** — no UPDATE, no DELETE. A screening result is a record of what a provider found
about a **named person**, and a record that can be quietly altered or removed is not a
record. The service role holds rights on **two** schemas (`screening` and `audit`) because
the request and its audit event must commit together — two DataSources would mean two
connections and two commits, since Spring binds a transaction's connection by DataSource
INSTANCE.

## The database's own constraints, and why they are not decoration

Three CHECK constraints on `screening_requests`, each catching a corruption the Java
code is supposed to prevent:

| Constraint | Catches |
|---|---|
| `screening_status_valid` | a status that is not one of the four |
| `screening_never_rejects` | a `REJECTED` recommendation |
| `screening_provider_provenance` | a skipped row naming a provider, **or** a completed row naming none |

The third one is the interesting one. It is what makes "skipped" and "run-and-clear"
impossible to confuse at the storage layer — and it is why teeth-check 2 (writing `CLEAR`
instead of `SKIPPED`) fails with a `DataIntegrityViolation` before the assertion is even
reached.

## The teeth checks, and what each one caught

Every check below was injected, run, and restored.

| # | The injected bug | What failed |
|---|---|---|
| 1 | Ignore `PriorStepFailureSource` — always call the provider | **6 IT failures**, including the provider-count assertion |
| 2 | Write `CLEAR` instead of `SKIPPED` on the skip path | **6 IT failures** — the provenance constraint refused the row |
| 3 | Map `HIT` to `REJECTED` in the router | **5 router + 7 IT failures** — the `screening_never_rejects` constraint refused the write |
| 4 | Remove the provider name from the stored row | **8 IT failures** — the provenance constraint refused the row |
| 5 | Accept a non-production-ready provider in `prod` | **2 guard failures** |

Note what checks 2, 3 and 4 have in common: **the database caught them too.** The
service layer is not the only thing standing between a bug and a bad row, and that is the
point of putting the rules in constraints.

## Verification

```
./mvnw -B verify
  Tests run: 350, Failures: 0, Errors: 0, Skipped: 10
  BUILD SUCCESS
```

350 tests, of which 30 are new:

| Suite | Tests | What it covers |
|---|---|---|
| `ScreeningRouterTest` | 9 | the product rule, exhaustively across every status × outcome |
| `MockScreeningProviderTest` | 13 | the YAML map, the provenance, and the refusals |
| `ScreeningProviderGuardTest` | 5 | the `prod` refusal, and the unknown-name startup failure |
| `ScreeningServiceIT` | 16 | the skip rule, the hit rule, provenance, tenant isolation, the constraints |

The whole worker context was also booted (`JsonLoggingIT`), which confirms the new
beans assemble and the provider is selected:

```
"message":"the screening module is using the 'mock-screening' provider (model 'mock-1')"
```

## What is NOT here, and why

- **A real screening provider.** There is none to have — the bank's vendor is not
  chosen. What IS here is the seam: `ScreeningProvider` is an interface, the mock is
  swappable by configuration with no code change, and the `prod` profile refuses the
  mock. The guard is what makes the absence safe.
- **A policy that reads the API's `client.client_compliance_policies` table.** The worker
  has no grant on the `client` schema, so `ScreeningPolicySource` is a port whose default
  screens **everything** — the safe direction, because "screen everything" over-screens
  and "screen only the risky ones" under-screens. An ABSENCE of configuration is not a
  decision to stop screening.
- **A real prior-step-failure source.** Same reason: the API's workflow module (task
  9.1) does not exist yet, so the port's default answers "no failure".
- **The case's status being set.** The screening module **recommends** a status; it does
  not set one. The case's status belongs to the workflow module, which does not exist
  yet. The recommendation is recorded on the screening request for whoever owns the
  workflow to act on.

## The infra half

The role itself lives in the other repo: `ekyc-platform-infra` `6e9151d`, branch
`feat/9.5-screening-service-grant`. It adds `ekyc_screening_service` to
`init/02-worker-roles.sql` — USAGE on two schemas and nothing else, with the
table-level grants in the migrations that own the tables.

**That database was built and checked end-to-end**, not just written: the real
`init/01-schemas.sql` and `init/02-worker-roles.sql` were run as Postgres init
scripts, the worker's Flyway migrations were applied on top, and the real
`ScreeningService` was then run against it as the real `ekyc_screening_service`
role. The results are in the task breakdown's verification block. The worker's own
integration tests use the worker's TEST FIXTURE instead, so this path had never been
exercised before — and it is the path production takes.

## The one thing a reviewer should be careful about

`ScreeningService.screen(...)` returns `ScreeningOutcome.CLEAR` for a **skip**. That is
deliberate and it is the API's sharpest edge: the return value answers "what did the
screening find", and a screening that did not happen found nothing. **The caller must
read the stored row to know whether a screening actually ran** — the row's `status` is
the authoritative answer, and `SKIPPED` there means the provider was never called.

This is called out in the code and it is the thing most likely to surprise the next
caller.

There is a second sharp edge, this one in the database rather than the API: **reading
the screening rows back outside a transaction, with no tenant context set, returns zero
rows rather than an error.** That is the RLS policy working exactly as designed — the
`NULLIF` comparison denies every row — and it is why the first attempt at reading the
rows back looked like data loss.
