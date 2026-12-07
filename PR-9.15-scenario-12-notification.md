# Scenario #12 — the notification module's acceptance test

> **This PR is expected to FAIL its integration test.** It is task 9.15's instruction applied
> to task 9.6: *"if the root cause is in the other person's repo, open a PR against it with a
> failing test that demonstrates the bug. Do NOT work around it."*
>
> **What is missing:** the notification module — `NotificationProvider`, `EmailNotificationProvider`,
> `SmsNotificationProvider`, `NotificationService`, `TemplateService`, and the
> `notification.notification_log` table. The `notification` schema and the
> `ekyc_notification_app` role already exist; the module that uses them does not.

---

## The failure, exactly

```
[ERROR] Tests run: 6, Failures: 4, Errors: 0, Skipped: 0 -- in com.ekyc.worker.notification.NotificationScenarioIT
[ERROR] NotificationScenarioIT.theLogCarriesTheColumnsTheSpecNames:162
        [notification.notification_log must exist and carry the columns task 9.6 names: id,
         client_id, channel, recipient (masked), template_key, template_params jsonb,
         provider_name, provider_message_id, status, error, created_at]
[ERROR] NotificationScenarioIT.everyRowCarriesTheCorrelationId:190
        [notification_log must carry correlation_id — without it a row cannot be traced back
         to the case that caused it]
[ERROR] NotificationScenarioIT.theSkippedValuesAreStorable:233
        [notification_log.status must accept SKIPPED_DISABLED and SKIPPED_NO_ADDRESS —
         otherwise 'we deliberately did not notify' cannot be recorded]
[ERROR] NotificationScenarioIT.theRecipientIsMasked:275
        [notification_log must have a recipient column to hold the MASKED address]
```

**The other 328 unit tests remain green.** The build is not broken.

---

## Why the test compiles and fails at RUNTIME, rather than failing to COMPILE

A test written against `new NotificationService(...)` would not compile. A compile error fails
the entire `test-compile` phase, which reports **all 328 green unit tests as failing** and
says nothing about the notification module at all. I verified this on this repo before writing
anything:

```
[ERROR] COMPILATION ERROR :
[ERROR] .../ProbeIT.java:[2,31] package com.ekyc.worker.webhook does not exist
[INFO] BUILD FAILURE
```

**A broken build is not a demonstration of a missing feature — it is a broken build**, and it
would be closed for the wrong reason. So these tests are written against **what must be TRUE**
(the database contract), and they fail on an assertion that names exactly what 9.6 has to build.

---

## What the test asserts, and what each assertion catches

### 1. `theLogCarriesTheColumnsTheSpecNames` — **FAILS**

Task 9.6 names the columns: `id, client_id, channel, recipient (masked), template_key,
template_params jsonb, provider_name, provider_message_id, status, error, created_at`.

The catch: a log that cannot record **which template** was used, or **which provider** sent it,
cannot answer "why did the customer get this message?" — and a bank reporting its
notification coverage needs the provider name.

### 2. `everyRowCarriesTheCorrelationId` — **FAILS**

*"every notification_log row carries the correlation_id of the case that caused it, so an
operator can trace one case from its session through its decision to every message sent."*

The catch: a log row without the correlation id is a message about nothing. The operator can
see that a message was sent and cannot find the case it was about.

### 3. `theSkippedValuesAreStorable` — **FAILS**

This is the assertion with teeth. The table's CHECK constraint must accept **all four**
statuses, and in particular the two SKIPPED ones:

| Status | Means | Collapsing it into `FAILED` would say |
|---|---|---|
| `SENT` | delivered | — |
| `FAILED` | the provider failed | — |
| `SKIPPED_NO_ADDRESS` | the channel was on, and the session had no address for it | "something broke" — but the bank asked for it and there was nowhere to send it |
| `SKIPPED_DISABLED` | **the bank's toggle turned this channel off** | "something broke" — when in fact we deliberately did not notify |

**They are different operational facts and must not be collapsed.** A bank's coverage report
distinguishes "we did not screen this customer" from "we screened them and found nothing", and
the same distinction applies to notifications. An operator's alert must not fire for a
deliberate choice.

**The catch is silent, which is why this assertion exists.** If the table only knows `SENT`
and `FAILED`, an implementation that **ignores the toggle entirely** still looks correct —
because there is nowhere to record that it should have said something and did not.

### 4. `theRecipientIsMasked` — **FAILS**

The log holds a **masked** recipient: last four digits for a phone, first character for an
email. A column sized for the full address invites the full address.

### 5. `theStatusVocabularyIsExactlyFourValues` — **PASSES today**

Declared in the test, not imported from the module — because the module does not exist, and
importing it would be the compile error this PR exists to avoid. **When 9.6 lands, this list
is the contract the module's own enum has to match, and a mismatch is a bug worth failing on.**

### 6. `theLogHasNoColumnForAPlaintextCode` — **PASSES today**

*"It stores NO secrets and NO OTPs. Log the OTP hash or nothing at all."*

The check is on the **column names**, because that is what can be asserted without the module:
a table with a column called `otp` or `code` has somewhere to put a live credential, and *"the
code happens not to be written there"* is a habit, not a guarantee. A column named for the
code's **hash** is fine — a hash is not a credential, and it lets an operator confirm which
code went out.

---

## Three things this PR deliberately does NOT assert — and why

These are the three that matter most, and **none of them can be asserted from this repo**.
That is a finding, not a gap in the test, and it is the most important thing in this PR.

### (a) The rendered message body — scenario #12's actual subject

Task 9.6 says: *"Assert on the **rendered message body**, not on the object."* The rendered
body is the product of a `TemplateService` that does not exist, so asserting it here would fail
on the **absence of a class** rather than on a leak.

**The leak assertion belongs in 9.6's own suite, where the template exists**, and it must be:

> Render a REJECTED decision notification and assert the **serialised bytes** contain none of:
> an internal reason code, a risk score, a threshold, a provider name, a model version, or a
> reviewer comment.
>
> *"We could not verify your identity"* is acceptable.
> *"FACE_MATCH failed with score 0.62 against threshold 0.75"* is not.
>
> Assert on the **bytes**, not on a parsed object — two objects can look identical while their
> serialised forms differ, and the leak is in the serialised form. That is the bank receives.

### (b) The toggle matrix — and it needs a cross-repo grant

The switches live in the **API's** `client` schema:

- `client.client_compliance_policies.notify_customer_on_decision` — **the single switch** for
  *"do we contact the customer at all"*
- `client.notification_preferences.decision_email_enabled` / `decision_sms_enabled` — **channel
  selectors**, which apply only when the switch is on
- `client.client_compliance_policies.notify_bank_on_decision` — **independent** of both (D25)

Effective customer delivery = `notify_customer_on_decision AND (decision_email_enabled OR
decision_sms_enabled)`.

**The worker has no grant on `client`** — by design. `src/test/resources/db/test-schema-init.sql`
creates the API-side schemas precisely so the worker's tests can prove the worker cannot reach
them. So the toggle matrix **cannot be driven from this repo**, and asserting it here would fail
on the *grant*, not on the notification module.

> **The grant 9.6 needs, and where it has to live.**
>
> The worker needs `SELECT` on `client.client_compliance_policies` and
> `client.notification_preferences`. The `client` schema is owned by `ekyc-api`, and its role is
> `ekyc_client_app` — so **the grant is an `ekyc-api` change, plus a matching role in
> `ekyc-platform-infra`**. It is not a worker-only change, and the worker cannot grant itself.
>
> **`SELECT` only.** The worker reads the switches; it never writes them. A role that could
> `UPDATE` the compliance policy could turn off a bank's screening — which is the tenant's
> compliance function's decision, not the worker's.

### (c) The verified-contact rule (D27)

*"ONLY DELIVER TO A VERIFIED CONTACT."* If the session has an email that was never OTP-verified,
the email channel is `SKIPPED_NO_ADDRESS` and **no email provider is called**.

The verification record is the EMAIL_OTP step's own `session_steps` / `step_results` row — in
the API's `session` schema, which the worker also cannot read. Task 9.6 says: *"read that, do
not add a separate 'verified' flag that could disagree with it."*

**So 9.6 needs a read path to `session.session_steps` too** — and it must be a **read of the
step row itself**, not a new column. A separate flag is a second source of truth, and the two
would disagree the first time a step was corrected.

> **A `SKIPPED_NO_ADDRESS` here is not a formality.** The address *is* in the database — the
> bank passed it at session creation — so a naive implementation delivers to it and leaks a KYC
> decision to an address nobody proved the customer owns. This is the leak that scenario #12
> exists to prevent, and it is the reason the email channel needs the verification record.

---

## One thing worth flagging about the shape of 9.6

The API **already declares the port** this module has to fill:
`com.ekyc.api.session.otp.OtpSender`, with `MockOtpSender` shipping today. Its javadoc says the
swap should be *"a configuration change and not a rewrite"* — so 9.6's real provider lands
behind that same port.

**The API's mock never fails and never delivers anything.** That is deliberate (a mock that
failed would make every journey untestable), but it means **the API's own journey tests have
never proved that a code reaches a customer.** Scenario #12 is where that proof belongs, and
it belongs on the **provider spy**, not on the API's mock: the module's own suite must assert
that the provider was invoked, with the right channel and the right recipient.

---

## What 9.6 has to build to turn this green

1. `src/main/resources/db/migration/notification/V1__create_notification_log.sql` — the table,
   with the columns named above, RLS enabled and forced, tenant-isolated, a CHECK constraint
   admitting **all four** statuses, and grants for `ekyc_notification_app`.
2. `NotificationService` — the module's entry point: the switch, the channels, the
   verified-contact rule, the provider call, and the log row.
3. `TemplateService` — the sanitized, per-locale templates (**the customer notification must
   exist in Bangla**), with the leak assertions above.
4. `NotificationProvider` + `EmailNotificationProvider` + `SmsNotificationProvider` — the real
   provider behind the API's `OtpSender` port, swapped in by configuration. The SMS provider
   contract is business-owned and may be late, so the interface ships with a mock first; **the
   mock must be recorded as a fallback**, because without SMS the OTP is the only resume path.
5. **The grants on `client` and `session`** — in `ekyc-api` and `ekyc-platform-infra`, as
   described above.

---

*Filed under task 9.15 (the 22-scenario acceptance run), Jahid's half. The scenario ledger is
in `MASTER.md`; scenario #12 is red because 9.6 does not exist.*
