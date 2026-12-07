# [9.6] The notification module — a message that says what happened, and never says what the platform knows

Task 9.6. The platform notifies the customer about a decision — **or it does not, because the
bank said not to** — and the message it sends **never contains an internal detail**.

> "a customer notification never leaks internal detail" — MASTER.md scenario #12
> "Assert on the rendered message body, not on the object."

---

## What lands

| | |
|---|---|
| `NotificationProvider` | ONE interface for email and SMS — MASTER.md task 10.4 requires the real providers to be swappable behind "the existing NotificationProvider interface", singular |
| `NotificationService` | the switch, the channels, the contact, the provider call, the log row, the audit event |
| `TemplateService` | the renderer, and the **parameter filter** that is the load-bearing part |
| `NotificationTemplates` | five templates × two locales — the ONLY text a customer notification may say |
| `RecipientMasker` | the log holds a masked recipient, never the address |
| `notification.notification_log` | the table, with three CHECK constraints and RLS |
| `ekyc_notification_service` | the narrow database role (in the infra repo) |

---

## The three rules, and why they are different kinds of thing

### Rule 1 — ONE switch, and the channel selectors are not a switch

`notify_customer_on_decision` lives in `client.client_compliance_policies`.
`decision_email_enabled` / `decision_sms_enabled` live in `client.notification_preferences`.
**Two tables, one switch.** The effective delivery is:

```
notify_customer_on_decision AND (decision_email_enabled OR decision_sms_enabled)
```

The second copy of the switch is the failure this design refuses to allow: a bank that
turned off customer notification would still get messages if the channel selectors were
read as a second switch.

**The switch is read ONCE, and the channels are NOT EVEN CONSULTED when it is off.** That is
not an optimisation — it is what makes the two independent *in code*, not only in intent.
Reading the channels anyway would be harmless today but would create the possibility of a
future refactor that read the switch out of the preferences table, which is precisely the
second switch D24 forbids.

### Rule 2 — the two paths are INDEPENDENT (D25)

Turning off customer notification must not silence the bank webhook. The bank learns it must
send its own message **through its own webhook** — and the notification module has no power
over that path.

**The webhook module does not exist yet (task 9.7), so this is asserted MECHANICALLY today:**

```java
// (a) the notification package must not REFERENCE the webhook module IN CODE
sources.forEach(path -> assertThat(stripCommentsAndStrings(readFile(path)))
        .doesNotContain("webhook").doesNotContain("Webhook").doesNotContain("WEBHOOK"));

// (b) the notification service role must hold NO rights on the webhook schema
assertThat(hasSchemaPrivilege("ekyc_notification_service", "webhook")).isFalse();
```

**THE COMMENTS ARE STRIPPED FIRST, AND THAT IS THE POINT.** This module's own prose says
things like *"the bank's webhook still fires"* — explaining WHY the two paths are independent
is the whole job of the comments here. A check that read the raw text would forbid the module
from explaining itself, and the first person to hit that would delete the explanation rather
than the rule. What the rule forbids is a CODE reference.

### Rule 3 — only a VERIFIED contact is deliverable (D27)

The phone is verified by `PHONE_OTP`, the email by `EMAIL_OTP`. The verification record is
**the step's own `session_steps` / `step_results` row** — not a flag on the session, so the
two cannot disagree. An email the bank passed at session creation with `EMAIL_OTP` disabled
is stored but **not deliverable** → `SKIPPED_NO_ADDRESS`.

The customer contact, the channel selectors and the switch all arrive through **ports**,
because the worker has no grant on the API's `client` or `session` schemas. Each port's
default answers in the SAFE direction, and **the three defaults point in different directions
on purpose**:

| Port | Default | Why |
|---|---|---|
| `NotificationSwitchSource` | `true` | The bank's webhook still fires either way, so the failure of this direction is a recoverable, sanitised message. The other direction's failure is an **unwanted disclosure**. |
| `NotificationChannelSource` | both `true` | Over-notify beats under-notify. |
| `CustomerContactSource` | `none()` | An irreversible disclosure to an unproven address is worse than a recorded skip — the same reasoning as 9.5's skip default. |

---

## The load-bearing assertion, and why it is on the BODY

Scenario #12 says *"Assert on the rendered message body, not on the object."* A test that
asserted on the parameter map would pass against a template that interpolated a reason code
into the text — **the map was clean and the body was not.** The body is what the customer
reads, so the body is what is asserted on.

The filter is enforced in **two** places, because the second is the one a future change
breaks:

1. **The template BODY comes from this module's own sanitized set.** There is no template
   whose text contains a reason code, so no rendering can produce one.
2. **The PARAMETERS are filtered against a PER-TEMPLATE allow-list before rendering.** A
   caller passing `reasonCode=FACE_MATCH_BELOW_THRESHOLD` gets it **DROPPED** — not
   rendered, not warned about, dropped.

**The allow-list is per template, not global.** `caseReference` is safe in a decision notice
— it is a code the customer quotes — and meaningless in a branch alert. A global list would
be "everything that is ever safe", and safe-ness depends on the template.

The structural guarantee is asserted **mechanically**, so a new template cannot quietly
widen it:

```java
Set<String> forbidden = Set.of("reasonCode", "reasonDetail", "riskScore", "score",
        "threshold", "providerName", "modelVersion", "reviewerComment", "matchedName",
        "category", "outcome", "recommendedStatus");

for (String templateKey : templateService.templateKeys()) {
    assertThat(templateService.allowedParameters(templateKey))
            .doesNotContainAnyElementsOf(forbidden);
}
```

A template that wanted a risk score would have to add it to an allow-list — and that test
would fail.

---

## The credential, and why the log body is not the sent body

**THE RESUME LINK IS THE CREDENTIAL.** The link the API mints is the credential itself, and
a notification log that carries the token is **a credential store with a different retention
rule than the audit trail** — anyone who can read `notification_log` could resume a
customer's onboarding.

So the log does **not** record the body it was handed. It **renders the LOG body from the
template**, and for the one credential-carrying template the log body is the same message
with the token taken out:

```java
params.put("rendered", templateService.renderForLog(
        request.templateKey(), request.locale(), request.parameters()));
```

**Because the log body is RENDERED rather than passed in, there is no call site at which a
caller could hand the sent body to the log by mistake.** The token cannot reach the row,
because the row never sees it.

The test asserts **both** halves, because a test that only asserted the log was clean would
pass against an implementation that never sent the link either:

```java
assertThat(smsProvider.lastMessage(SMS).body()).contains("SECRET-TOKEN-123"); // the customer GOT it
assertThat(rows.get(0).templateParams()).doesNotContain("SECRET-TOKEN-123");    // the log did NOT
```

---

## The branch alert — always sent, and not the customer's channel

The branch alert is **operational, not a preference**. The bank does not get to decide that
its branches should not hear about a customer who has been sent to them.

**IT IS NEVER GATED.** `notifyBranch(...)` consults no switch and no channel selector. But
the branch's contact is **not the customer's**, and the customer's verified contact says
nothing about where the branch is — so the branch is reached through its own
`BranchContactSource` port, which task 9.9 (the branch module) implements.

The branch's contact carries **no verification flag**, and that asymmetry is deliberate: the
customer's contact is deliverable only if the customer proved they own it; the branch's
contact is the bank's own configuration, not an assertion by a stranger about a third party.
Reusing the customer contact for a branch would apply a proof requirement that makes no
sense — or, worse, relax one that does.

**AND A BRANCH THAT CANNOT BE REACHED IS RECORDED, NOT DROPPED:**

```java
results.add(skip(request, NotificationChannel.BRANCH, NotificationStatus.SKIPPED_NO_ADDRESS,
        "the branch has no email address and no phone number on record", clientId, now));
```

A branch alert that vanishes is a customer who arrives at a branch nobody was told to expect.

---

## The two SKIPPED values are different facts

`SKIPPED_DISABLED` = **the bank's toggle turned this channel off.** We deliberately did not
notify; nothing went wrong.
`SKIPPED_NO_ADDRESS` = **the channel was on and there was no address.** Something is missing
that ought to be there.

**Neither may be collapsed into `FAILED`.** A `FAILED` row means a third party's system may
hold a copy of the message — a very different fact from "we chose not to send it". An
operator's alert must not fire for a deliberate choice, and a bank's coverage report has to
distinguish "we did not notify this customer" from "we notified them and it failed".

The database refuses a contradictory row:

```sql
CONSTRAINT notification_log_provider_provenance
    CHECK ((status IN ('SENT', 'FAILED') AND provider_name IS NOT NULL)
        OR (status IN ('SKIPPED_NO_ADDRESS', 'SKIPPED_DISABLED') AND provider_name IS NULL))
```

A row claiming a provider produced a send that never happened is a **false provenance claim**
on precisely the record that matters most: the record of a customer who was NOT notified.

---

## The masking is enforced in the DATABASE, not only in the service

```sql
CONSTRAINT notification_log_no_recipient_secret
    CHECK (recipient IS NULL OR recipient NOT LIKE '%@%' OR recipient LIKE '%***%')
```

*"The service masks it"* is a convention that drifts. Only a constraint distinguishes **"the
mask was removed"** from **"the mask was never there"**. The phone keeps its last four
digits (`******1234`); the email keeps its first character and its domain (`h***@example.com`)
— enough for an operator to recognise which of the bank's own addresses a message went to,
and not enough to reconstruct the rest.

---

## The provider is called OUTSIDE the transaction

A provider is an external system, and holding a transaction open across a network call to a
third party is how a connection pool runs dry. So the send happens first, and only the
**storing** happens in a transaction — and the log row and its audit event commit
**TOGETHER**, on one pool.

**ONE POOL, TWO SCHEMAS, ONE ROLE.** The notification log row and its audit event must
commit together, and Spring binds a transaction's connection by DataSource **INSTANCE** — so
the notification service, its tenant context and its audit writer are all over one pool. A
notification with no audit event is a message nobody can see was sent; and for a SKIPPED row
— the record that a customer's KYC decision was deliberately NOT delivered — an un-audited
skip is a skip nobody can demonstrate happened.

---

## The prod profile refuses the mock, and it reads the OBJECT

The `prod` profile **refuses to start** with a provider that is not production-ready. The
guard reads the provider **OBJECT**, not the configured NAME — the gap between "the name
configured" and "the engine that ran" is exactly where R15 lives. And an **unknown provider
name is a startup failure**, because a silent fallback to the mock means a bank holds a log
of messages nobody sent.

---

## Bangla, and the fallback

**Every template has a Bangla body**, because a customer in Bangla who receives an English
KYC decision notice is a notice most of the pilot's customers cannot read — and *"we could
not verify your identity"* is not a thing a customer can act on in a language they do not
speak.

**The locale falls back to BANGLA, not to English.** Bangla is this product's default locale
and a missing locale is a configuration gap; the gap must not degrade the pilot's primary
language to the secondary one. (This is the **opposite** direction from 9.5's skip-rule
default, and for a different reason: there the wrong answer was an irreversible disclosure
to a third party; here it is a readable message versus an unreadable one.)

---

## The five toggle-matrix tests

| # | Setup | Expected |
|---|---|---|
| 1 | switch on, email on, phone bound | exactly ONE notification, `SENT` |
| 2 | switch **off** | nothing sent; **no provider called**; two `SKIPPED_DISABLED` rows |
| 3 | no email address | the **phone** still goes out; **no email provider called** |
| 4 | switch off | the customer is not notified — **and the bank's webhook is not suppressed** |
| 5 | email present but **never OTP-verified** | **no email provider is called**; `SKIPPED_NO_ADDRESS` |

Test 2 and test 3 and test 5 assert on the **provider's call count**, not on the log row. A
test that only asserted the row says `SKIPPED` would pass against an implementation that
**called the provider and then recorded that it had not called it** — exactly the failure
the rule exists to prevent.

---

## Verification

```
./mvnw -B verify        # 366 tests, 0 failures, 10 skipped
```

**The tests have teeth.** Each of these was injected, watched to fail, and restored:

| Injected bug | Caught by |
|---|---|
| the switch ignored (`notifyCustomer = true`) | TEST 2 — no provider called |
| the channel selectors read as the switch | TEST 2 — the channels are not consulted |
| delivery to an unverified email | TEST 5 — no email provider called |
| the raw email stored as the recipient | the log row — and the DB's own CHECK constraint |
| the webhook named in the notification package's code | the D25 boundary test |
| the parameter filter disabled | `TemplateServiceTest` — the parameter is still in the filtered set |
| a non-production-ready provider accepted in `prod` | `NotificationProviderGuardTest` |
| the credential template's log body falling back to the sent body | `TemplateServiceTest` — the token is in the log |

### Three teeth checks found real gaps, and the gaps were closed

**This is the part worth reading.** Three of the eight injected bugs did NOT fail a test, and
each one was a genuine hole in the suite rather than a bad injection:

**1. The parameter filter had no test of its own.** The suite asserted that the rendered
body contains no reason code — which **passes against a filter that does not exist at all**,
because no template's body mentions `{reasonCode}`. It was a true statement about today's
bodies and a useless statement about the filter. If the parameter were merely *kept* rather
than *dropped*, then the day somebody added `{reasonCode}` to the rejected-decision body, the
reason code would reach the customer — **and the body assertion would still pass.**

The fix is `TemplateService.filteredParameters(...)`, which exposes what the renderer was
actually given, and a test that asserts the reason code is **gone from that set**:

```java
assertThat(templateService.filteredParameters(DECISION_REJECTED, Map.of(
        "caseReference", "KYC-1234", "reasonCode", "FACE_MATCH_BELOW_THRESHOLD")))
        .containsOnlyKeys("caseReference");
```

**2. The prod guard was never exercised.** `NotificationServiceIT` builds the service by
hand and never starts a Spring context, so the guard never ran — and the guard is the whole
of R15's mitigation for this module. `NotificationProviderGuardTest` now covers it, and
covers **both** channels (the resume link goes out by SMS, so a guard covering only email
would let the credential-carrying provider record sends in production).

**3. A credential-carrying template with no log body would have logged the token.**
`logBody(...)` fell back to the sent body, which for the resume link IS the credential — and
the fallback was **silent**: the row would look ordinary and nothing would report a problem.
The fallback is now an `IllegalStateException` for a credential-carrying template.

---

## What a reviewer should look at

1. **The three port defaults point in different directions on purpose.** The switch defaults
   to `true` and the contact to `none()`. Read §"Rule 3" above — the reason is that an
   unwanted-but-sanitised message is recoverable and an irreversible disclosure is not.
2. **The log body is RENDERED, not passed in.** That is what makes "the token cannot reach
   the row" a structural property rather than a convention.
3. **The branch alert goes to the BRANCH's contact, not the customer's.** Reusing the
   customer contact would apply a proof requirement that makes no sense — or relax one that
   does.
4. **The masking rule is in the DATABASE.** The service masks it too, but only the
   constraint distinguishes "the mask was removed" from "the mask was never there".

---

## What is NOT in this PR, and why

- **The real email and SMS providers.** Task 10.4. The interface, the config binding, the
  `prod` guard and the swap point are all here, so landing a real provider is a new class
  and a property — not a change to this module.
- **The branch module's contact lookup.** Task 9.9 implements `BranchContactSource`. Until
  then the default reports no address, and the branch alert is recorded as
  `SKIPPED_NO_ADDRESS` rather than vanishing.
- **The webhook module.** Task 9.7. The D25 independence is asserted mechanically today and
  gains its second half — "the webhook WAS delivered" — when 9.7 lands.
- **Reading the switch and the contacts from the database.** The worker has no grant on the
  API's `client` or `session` schemas. The ports are the seam; the swap is one bean.

---

## The PR this PR unblocks

**@Md-Jahid-Hasan-10 — `feat/9.15-scenario-12-notification`.** That PR is the acceptance
test for this task, written to fail until 9.6 landed. **I ran it against this branch and all
six of its tests pass**, where that branch had four failures:

```
NotificationScenarioIT.theLogCarriesTheColumnsTheSpecNames      PASS
NotificationScenarioIT.everyRowCarriesTheCorrelationId           PASS
NotificationScenarioIT.theStatusVocabularyIsExactlyFourValues    PASS
NotificationScenarioIT.theSkippedValuesAreStorable               PASS
NotificationScenarioIT.theLogHasNoColumnForAPlaintextCode        PASS
NotificationScenarioIT.theRecipientIsMasked                       PASS
```

The log carries every column that PR names, `correlation_id` is present and `NOT NULL`, the
CHECK constraint accepts both `SKIPPED` values, the recipient column holds a masked
address, and no column could hold a plaintext OTP. **That PR can be merged against this
branch.**
