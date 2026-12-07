# [9.4] The risk module — one engine, called twice, and a correction that raises the grade

Task 9.4. A case is scored **PROVISIONALLY** at submission and **FINALLY** at Maker
completion, and both go through the SAME `RiskEngine.evaluate(factors)`.

> One `RiskEngine.evaluate(factors)` called twice — not two different calculations that
> drift apart.

## The design, in the order it fell out

### The engine is pure, and the caller assembles the factors

`evaluate(factors)` takes inputs and returns a result. It reads no database, holds no
state, and is not injected — a risk score that means two different things in two workers
is not auditable, and a bean would only add a way for that to happen.

So `RiskFactorAssembler` is the caller's half: it turns what is *known* about a case
into the factor values the engine weighs. The formula is tested without a database, and
the assembly is tested without re-deriving a score.

The provisional and the final evaluation differ only in **the set of known facts** — at
submission the Maker has not yet completed the missing factors, so they are absent. That
difference shows up in the engine as the MISSING factors, not as a different denominator
and not as a different grade rule.

### The denominator is the weight of the factors PRESENT

A factor measured at `0.0` **is** present — its weight belongs in the denominator. A
factor not measured at all is absent, and the engine reports it in `missing`. That is
what makes a provisional score and a final score comparable, and it is why `null` and
`0.0` are different facts in `MeasuredFactors`.

### The version is a ROW, not a flag

The weights and thresholds are per tenant and **versioned**, because a result computed
months ago must be reconstructible.

"Exactly one active VERSION per tenant" cannot be expressed by a partial unique index
over a version's rows — a version has one row per factor and one per band, so
`UNIQUE (client_id) WHERE active` caps the tenant at ONE active row, not one active
version. Two attempts failed before this one did.

So the version itself is a row, in `risk.risk_config_versions`, carrying the `active`
flag. That also let the `active` column leave `risk_weights` and `risk_thresholds`
**entirely** — those tables now have **no updatable column at all**, which is a stronger
guarantee than a column-level grant and matches the promise the migration makes: *a
version is a promise about what was in force, and an editable row breaks that promise
retroactively*.

### Scenario #15 — the correction raises the grade, and it does not rewrite the read

Scenario #15 is two claims, and the second is the one a naive implementation gets wrong:

1. a correction to a CRITICAL field is a risk signal; and
2. **the OCR value is what the risk scoring sees** — the corrected value is what the rest
   of the pipeline uses.

So the score is computed from the ORIGINAL read. If it were computed from the corrected
value, a customer could edit their way out of a risk signal: correct a mismatched name to
the document's name, and the `NAME_MISMATCH` factor would be zero.

The fact of the correction lives in the OCR module's flag table, because only the OCR
module knows which fields are CRITICAL. So the risk module asks through a **port**:

```java
public interface CriticalFieldCorrectionSource {
    boolean hasCriticalCorrection(UUID clientId, UUID sessionId);
}
```

and the wiring decides who answers it — `OcrRiskFlagSource` reads `ocr.ocr_risk_flags`.
**The risk package's own code never names the OCR module's tables**, and a test asserts
that mechanically (it strips comments first, so a javadoc explaining *why* the class does
not touch the table is not a false positive).

The correction enters the score as its own signal, at `1.0` — the most concerning value
a factor can hold — and it does not touch what the engine read.

**How far the grade rises is the tenant's decision.** The weight is the tenant's, the
thresholds are the tenant's, and the default weights are explicitly placeholders pending
compliance sign-off (MASTER.md open item #8). The correction raises the grade; the
magnitude is the bank's call. The tests cover both: the default configuration raises it,
and a tenant that weights the correction heavily gets HIGH RISK and human review.

### The session is recorded, not just the application

`risk.risk_results` carries `session_id` as well as `application_id`. The score was
computed against the reading that belonged to that session, and a stored result that
cannot be traced to the reading it was computed against cannot be reconstructed — which
is what scenario #15's second clause asks for.

### The override is a separate row

The result is a record of what the ENGINE computed; an override is a record of what a
HUMAN decided about it. Overwriting the result's grade would destroy the first and leave
only the second — and then nobody could tell whether the engine had said HIGH and been
overruled, or had never said anything at all. The original result stays; the override
sits beside it, carrying the original score and grade, the new grade, the reason and
who did it.

### The role

`ekyc_risk_service` is a **third power**, distinct from `ekyc_risk_app` (which reads the
factor catalogue). It may evaluate a case and record a Maker's override — but a role
that could do both on its own initiative could compute a score and then change it, and
the override record — which exists precisely so that a human decision is attributable —
would say `MAKER` for something no Maker did.

It holds rights on **three** schemas:

| Schema | Rights | Why |
|---|---|---|
| `risk` | SELECT, INSERT | the result, the override, the catalogue |
| `audit` | SELECT, INSERT | the result and its audit event must commit **together** |
| `ocr` | **SELECT on `ocr_risk_flags` only** | the scenario #15 flag |

The third is read-only and one table only. The risk service may **not** raise, edit or
erase a flag of its own, and it may **not** read `ocr.ocr_results` — the OCR module's
working data. A risk module that could raise its own flags could invent a HIGH RISK case
out of nothing; one that could delete them could erase the signal it is supposed to be
scoring.

## Test plan

`./mvnw verify -Pintegration` — **332 unit + 175 integration = 507 tests, 0 failures.**

| Suite | Tests | What it proves |
|---|---|---|
| `RiskEngineTest` | unit | the engine is pure, the same factors give the same score, the unweighted factor is ignored, the missing factors are reported |
| `RiskServiceIT` | 17 | the result and its audit event commit together, a failed audit write rolls the result back, a tenant cannot see another tenant's data, the override does not rewrite the result, one version is active at a time |
| `CriticalFieldCorrectionRaisesTheGradeIT` | 6 | **scenario #15**: a critical correction raises the grade; a NON-critical correction does not; the score is computed from the ORIGINAL read; the risk service may read the flag and write nothing there; the risk package never names the OCR tables in code |
| `WorkerSchemaIsolationIT` | 23 | the risk reader may read the configuration and nothing else; the risk service may not rewrite a version's promise, erase a result or an override, or reach another schema |

### The tests were teeth-checked

Two defects were injected to confirm the tests actually fail without the behaviour:

1. **The assembler ignores the correction source** → **3 tests fail**
   (`aCorrectionToACriticalFieldRaisesTheGrade`, `aCorrectionReachesHighRiskWhenTheTenantWeightsItThatWay`,
   `theScoreIsComputedFromTheOriginalReadNotTheCorrectedValue`).
2. **The risk service is granted INSERT on `ocr.ocr_risk_flags`** → the migration's own
   verification block **refuses the deployment** with the reason spelled out, so the
   widened grant can never ship.

Both were reverted and the suite re-run green.

## Notes for the reviewer

- **`ocr/V3` and `audit/V5` are grants on tables other schemas own.** A GRANT on a table
  that does not exist yet FAILS, and the worker's Flyway instances run in the order of
  `SchemaDataSourceProperties.WORKER_SCHEMAS`. So a grant on a table lives in the
  migration of the schema that **owns** the table: `ocr/V3` grants on
  `ocr.ocr_risk_flags`, `audit/V5` grants on `audit.audit_events`.
- **The infra half is a separate PR** in `ekyc-platform-infra`
  (`feat/9.4-risk-service-grant`) — the role itself and its `USAGE ON SCHEMA ocr`.
  **The two must land together**, or the risk service cannot connect.
- **`risk_config_versions` is a new table.** A deployment that already has
  `risk.risk_weights` with an `active` column needs the new migration to run; this
  repository's migration history has not been applied anywhere yet, so this is a
  first-deployment change.

🤖 Generated with [puku-cli](https://puku.sh)
