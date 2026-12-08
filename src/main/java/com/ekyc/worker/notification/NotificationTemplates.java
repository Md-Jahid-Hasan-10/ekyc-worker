package com.ekyc.worker.notification;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * The sanitized template set — the ONLY text a customer notification may say.
 *
 * <p><strong>WHY THE TEMPLATES LIVE HERE AND NOT IN A TENANT-SUPPLIED OVERRIDE.</strong>
 * Because the tenant's {@code notification_preferences.templates} column exists and is
 * null-by-default, and a tenant's template could say anything at all — including a reason
 * code, a score, or a reviewer's comment. MASTER.md scenario #12 is a hard rule about the
 * CUSTOMER path, and a rule that a tenant can opt out of is not a rule.
 *
 * <p>The tenant's templates are therefore NOT read by this module. When the platform
 * supports tenant-authored templates, the sanitization has to be enforced against the
 * tenant's body as well — by inspecting the rendered output, not by trusting the template.
 * That is a later task; what matters here is that the module's own set is sanitized and
 * that there is no path from a caller to an arbitrary body.
 *
 * <p><strong>WHY EVERY TEMPLATE HAS A BANGLA BODY.</strong> Because the customer is
 * reading this on a phone, in Bangla, in the country this platform serves. A customer in
 * Bangla who receives an English KYC decision notice is a notice most of the pilot's
 * customers cannot read — and "we could not verify your identity" is not a thing a
 * customer can act on in a language they do not speak.
 *
 * <p><strong>WHY THE LOCALE FALLS BACK TO BANGLA AND NOT TO ENGLISH.</strong> Because
 * Bangla is this product's default locale — the web app's {@code DEFAULT_LOCALE} is
 * {@code bn} — and a missing locale is a configuration gap. The gap must not degrade the
 * pilot's primary language to the secondary one. (This is the OPPOSITE direction from
 * task 9.5's skip-rule default, and for a different reason: there the wrong answer was an
 * irreversible disclosure to a third party; here it is a readable message versus an
 * unreadable one.)
 */
public class NotificationTemplates {

    /**
     * The template key for an ACCEPTED decision.
     */
    public static final String DECISION_APPROVED = "decision.approved";

    /**
     * The template key for a REJECTED decision.
     */
    public static final String DECISION_REJECTED = "decision.rejected";

    /**
     * The template key for a decision that needs a human review.
     */
    public static final String DECISION_MANUAL_REVIEW = "decision.manualReview";

    /**
     * The template key for a case that has been sent to a branch.
     */
    public static final String BRANCH_ALERT = "branch.alert";

    /**
     * The template key for the resume link.
     */
    public static final String RESUME_LINK = "journey.resumeLink";

    /**
     * The template key for the SHORT resume link — the one that fits in one SMS
     * segment.
     *
     * <p><strong>WHY THERE IS A SECOND RESUME TEMPLATE RATHER THAN A SHORTER ONE.</strong>
     * Because the two channels have different budgets and the SAME link. The email
     * carries the full body, which explains that the link is single-use and expires in
     * 24 hours. The SMS cannot: a Bangla body is UCS-2, so its budget is 70 characters
     * for ONE segment, and the full body's instruction text alone is 106 characters —
     * over the limit before any link is added.
     *
     * <p>So the SMS gets its own body: the link, a short instruction, and nothing
     * else. The expiry is ENFORCED SERVER-SIDE by the API when the link is redeemed,
     * so stating it in the message is information, not a mechanism — and it is
     * information the customer can afford to lose but the platform cannot afford to
     * spend 62 characters on.
     *
     * <p><strong>AND WHY THE LINK IS STILL THE CREDENTIAL HERE.</strong> Because this
     * template carries the same resume token, and it gets its own LOG body for the same
     * reason {@link #RESUME_LINK} does. See {@link #carriesCredential(String)}.
     */
    public static final String RESUME_LINK_SHORT = "journey.resumeLinkShort";

    /**
     * The locale used when the customer's locale is not one this set carries.
     */
    public static final String FALLBACK_LOCALE = "bn";

    /**
     * The bodies, by template key and locale.
     */
    private final Map<String, Map<String, String>> bodies;

    /**
     * The allowed parameter names, by template key.
     */
    private final Map<String, Set<String>> allowedParameters;

    /**
     * The LOG bodies, by template key and locale — the bodies as they may be RECORDED.
     *
     * <p>For most templates this is the same as the body. For a template that carries a
     * CREDENTIAL it is not, and that difference is the whole point — see
     * {@link #carriesCredential(String)}.
     */
    private final Map<String, Map<String, String>> logBodies;

    /**
     * The templates whose body carries a CREDENTIAL.
     */
    private final Set<String> credentialTemplates;

    /**
     * Creates the template set.
     *
     * @param bodies           the bodies, by template key and locale
     * @param allowedParameters the allowed parameters, by template key
     */
    public NotificationTemplates(Map<String, Map<String, String>> bodies,
                                  Map<String, Set<String>> allowedParameters) {
        this(bodies, allowedParameters, bodies, Set.of());
    }

    /**
     * Creates the template set with explicit log bodies.
     *
     * @param bodies            the bodies, by template key and locale
     * @param allowedParameters the allowed parameters, by template key
     * @param logBodies         the bodies as they may be RECORDED, by template key and locale
     * @param credentialTemplates the templates whose body carries a credential
     */
    public NotificationTemplates(Map<String, Map<String, String>> bodies,
                                  Map<String, Set<String>> allowedParameters,
                                  Map<String, Map<String, String>> logBodies,
                                  Set<String> credentialTemplates) {
        this.bodies = new LinkedHashMap<>(bodies);
        this.allowedParameters = new LinkedHashMap<>();
        allowedParameters.forEach((key, value) ->
                this.allowedParameters.put(key, new LinkedHashSet<>(value)));
        this.logBodies = new LinkedHashMap<>(logBodies);
        this.credentialTemplates = new LinkedHashSet<>(credentialTemplates);
    }

    /**
     * The default, built-in template set.
     *
     * <p><strong>LOOK AT WHAT IS NOT IN ANY ALLOW-LIST.</strong> No reason code. No risk
     * score. No threshold. No provider name. No model version. No reviewer comment. The
     * parameter lists are short and every entry is a fact the customer already knows or
     * can act on: a reference code, a branch name, a link.
     *
     * @return the built-in set
     */
    public static NotificationTemplates builtIn() {
        Map<String, Map<String, String>> bodies = new LinkedHashMap<>();
        Map<String, Set<String>> allowed = new LinkedHashMap<>();
        Map<String, Map<String, String>> logBodies = new LinkedHashMap<>();

        // --- The ACCEPTED decision ------------------------------------------------
        //
        // "We could not verify your identity" is the ACCEPTABLE shape of a rejection
        // message, and this is its mirror image: an approval that says nothing beyond
        // the fact of the approval.
        bodies.put(DECISION_APPROVED, Map.of(
                "en", "Your identity verification is complete and your application has been "
                        + "approved. Reference: {caseReference}. A bank representative may "
                        + "contact you if anything further is needed.",
                "bn", "আপনার পরিচয় যাচাই সম্পন্ন হয়েছে এবং আপনার আবেদন অনুমোদিত হয়েছে। "
                        + "রেফারেন্স: {caseReference}। "
                        + "আরও কিছু প্রয়োজন হলে ব্যাংকের প্রতিনিধি আপনার সাথে যোগাযোগ করতে পারেন।"));
        allowed.put(DECISION_APPROVED, Set.of("caseReference"));

        // --- The REJECTED decision ------------------------------------------------
        //
        // THE MOST IMPORTANT TEMPLATE IN THE PRODUCT, because it is the one most likely
        // to leak. It states the OUTCOME and the NEXT STEP and nothing else. There is no
        // reason code, no score, no threshold and no reviewer comment — because a
        // customer told "FACE_MATCH_BELOW_THRESHOLD" learns nothing actionable, and a
        // customer told "your face did not match" learns something that is both
        // unactionable and, per task 10.8's copy rule, something we must never say.
        bodies.put(DECISION_REJECTED, Map.of(
                "en", "We could not verify your identity from the information provided. "
                        + "Reference: {caseReference}. A bank representative will contact "
                        + "you to explain the next steps.",
                "bn", "আপনার দেওয়া তথ্য থেকে আপনার পরিচয় যাচাই করা যায়নি। "
                        + "রেফারেন্স: {caseReference}। "
                        + "পরবর্তী পদক্ষেপ সম্পর্কে ব্যাংকের প্রতিনিধি আপনার সাথে যোগাযোগ করবেন।"));
        allowed.put(DECISION_REJECTED, Set.of("caseReference"));

        // --- A decision that needs a human ---------------------------------------
        //
        // The customer is told the truth — that a person will look at this — and nothing
        // about why. "A reviewer will look at this" is the whole message, and it is
        // honest: we do not yet know the outcome.
        bodies.put(DECISION_MANUAL_REVIEW, Map.of(
                "en", "Your application has been received and a bank representative will "
                        + "review it. Reference: {caseReference}. We will contact you once "
                        + "the review is complete.",
                "bn", "আপনার আবেদন গ্রহণ করা হয়েছে এবং ব্যাংকের প্রতিনিধি সেটি পর্যালোচনা "
                        + "করবেন। রেফারেন্স: {caseReference}। "
                        + "পর্যালোচনা শেষ হলে আমরা আপনার সাথে যোগাযোগ করব।"));
        allowed.put(DECISION_MANUAL_REVIEW, Set.of("caseReference"));

        // --- The branch alert -----------------------------------------------------
        //
        // This one goes to the BRANCH, not to the customer, so it is not bound by the
        // customer-path sanitization rule in the same way — but it is still sanitized,
        // because a branch operator is not a regulator and has no need for a score.
        bodies.put(BRANCH_ALERT, Map.of(
                "en", "A customer has been routed to your branch for identity verification. "
                        + "Reference: {caseReference}. Branch: {branchName}.",
                "bn", "পরিচয় যাচাইয়ের জন্য একজন গ্রাহক আপনার শাখায় এসেছেন। "
                        + "রেফারেন্স: {caseReference}। শাখা: {branchName}।"));
        allowed.put(BRANCH_ALERT, Set.of("caseReference", "branchName"));

        // --- The resume link ------------------------------------------------------
        //
        // CARRIES NO OTP AND NO SESSION TOKEN. The link is a resume TOKEN the API minted,
        // and the link itself IS the credential — which is why this template's allow-list
        // contains exactly one entry and why the module never logs the link.
        bodies.put(RESUME_LINK, Map.of(
                "en", "Continue your identity verification: {resumeLink}. This link can be "
                        + "used once and expires in 24 hours.",
                "bn", "আপনার পরিচয় যাচাই চালিয়ে যান: {resumeLink}। "
                        + "এই লিঙ্কটি একবার ব্যবহার করা যাবে এবং ২৪ ঘণ্টার মধ্যে এর মেয়াদ শেষ হবে।"));
        allowed.put(RESUME_LINK, Set.of("resumeLink"));

        // THE LOG BODY IS DIFFERENT, AND THAT IS THE POINT.
        //
        // The notification log records what the customer was TOLD, so an operator can
        // answer "what did we send them?" — but the resume link IS THE CREDENTIAL. A log
        // that carries the token is a credential store, and a credential store with a
        // different retention rule than the audit trail is a leak: the log would let
        // anyone with read access to `notification_log` resume a customer's onboarding.
        //
        // So the resume link is the ONE template with a separate LOG body. The log body
        // says the same thing without the token, and the token itself appears NOWHERE in
        // the row — not in the recipient, not in the params, not in the error.
        logBodies.put(RESUME_LINK, Map.of(
                "en", "Continue your identity verification. This link can be used once and "
                        + "expires in 24 hours.",
                "bn", "আপনার পরিচয় যাচাই চালিয়ে যান। "
                        + "এই লিঙ্কটি একবার ব্যবহার করা যাবে এবং ২৪ ঘণ্টার মধ্যে এর মেয়াদ শেষ হবে।"));

        // --- The SHORT resume link -------------------------------------------------
        //
        // THE ONE THAT FITS IN ONE SMS SEGMENT.
        //
        // The full body above cannot. A Bangla body is UCS-2, so its budget is 70
        // characters for a single segment, and the full body's instruction text alone
        // is 106 characters — over the limit BEFORE the link is added. With a
        // realistic link the whole message is 134 characters, which is two segments,
        // and a two-segment message on a handset that shows one segment is a link cut
        // off in the middle.
        //
        // So the SMS body is the link and a short instruction, and nothing else. The
        // expiry is enforced server-side when the link is redeemed, so stating it is
        // information rather than a mechanism.
        //
        // The characters here are chosen to leave room for a short link of about 30
        // characters inside the 70 character budget. The segment check in the SMS
        // provider is what actually enforces it — this body is written to fit, and the
        // check is what says so.
        bodies.put(RESUME_LINK_SHORT, Map.of(
                "en", "Continue your verification: {resumeLink}",
                "bn", "যাচাই চালিয়ে যান: {resumeLink}"));
        allowed.put(RESUME_LINK_SHORT, Set.of("resumeLink"));

        // THE SAME CREDENTIAL RULE APPLIES, AND FOR THE SAME REASON.
        //
        // This template carries the same resume token, so its LOG body omits it in
        // exactly the way the full one does.
        logBodies.put(RESUME_LINK_SHORT, Map.of(
                "en", "Continue your verification.",
                "bn", "যাচাই চালিয়ে যান।"));

        return new NotificationTemplates(bodies, allowed, logBodies,
                Set.of(RESUME_LINK, RESUME_LINK_SHORT));
    }

    /**
     * The template keys this set carries.
     *
     * @return the keys
     */
    public Set<String> templateKeys() {
        return bodies.keySet();
    }

    /**
     * Whether a template's body carries a CREDENTIAL.
     *
     * <p><strong>WHY THIS IS A PROPERTY OF THE TEMPLATE AND NOT OF THE CALLER.</strong>
     * Because the caller is the one who put the credential in. If the rule were "the
     * caller decides whether what it passed is a secret", then every future caller would
     * have to make that judgement correctly, and the one that did not would leave a token
     * in a log table with a different retention rule than the audit trail. The template
     * knows what it interpolates, so the template declares it.
     *
     * @param templateKey the template
     * @return whether the template carries a credential
     */
    public boolean carriesCredential(String templateKey) {
        return credentialTemplates.contains(templateKey);
    }

    /**
     * The body of a template as it may be RECORDED.
     *
     * <p>For most templates this is the body. For a credential-carrying template it is the
     * redacted body — the same message with the credential taken out.
     *
     * @param templateKey the template
     * @param locale      the customer's locale
     * @return the loggable body
     */
    public String logBody(String templateKey, String locale) {
        Map<String, String> byLocale = logBodies.get(templateKey);
        if (byLocale == null) {
            // A CREDENTIAL-CARRYING TEMPLATE WITH NO LOG BODY IS A FAILURE, NOT A
            // FALLBACK.
            //
            // Falling back to the sent body here would put the credential straight into
            // the log — the exact thing the log body exists to prevent. And the failure
            // would be silent: the log would carry the token, the row would look
            // ordinary, and nothing would report a problem.
            //
            // So this is an error. It is raised the first time the template is rendered
            // for the log, which is the first time it could have leaked — and it is
            // better to fail that one notification than to record a credential.
            if (carriesCredential(templateKey)) {
                throw new IllegalStateException(
                        "notification template '" + templateKey + "' carries a credential but "
                                + "has no LOG body. A credential-carrying template must declare "
                                + "the body it may be RECORDED with, because the body it is "
                                + "SENT with IS the credential, and falling back to it would "
                                + "write that credential into the notification log.");
            }
            return body(templateKey, locale);
        }

        String body = locale == null ? null : byLocale.get(locale);
        if (body != null) {
            return body;
        }

        String fallback = byLocale.get(FALLBACK_LOCALE);
        if (fallback == null) {
            throw new IllegalStateException(
                    "notification template '" + templateKey + "' has no Bangla LOG body, and "
                            + "Bangla is the fallback locale. Every template must carry one: "
                            + "a log body that cannot be rendered is a log body that records "
                            + "the wrong thing.");
        }
        return fallback;
    }

    /**
     * The allowed parameter names for a template.
     *
     * @param templateKey the template
     * @return the allowed names
     */
    public Set<String> allowedParameters(String templateKey) {
        Set<String> parameters = allowedParameters.get(templateKey);
        if (parameters == null) {
            throw new IllegalArgumentException(
                    "unknown notification template '" + templateKey + "'. Known templates are "
                            + bodies.keySet() + ". An unknown template is a startup failure "
                            + "rather than a silent fallback, because a fallback would send "
                            + "a customer a message nobody wrote.");
        }
        return parameters;
    }

    /**
     * The body of a template in a locale.
     *
     * @param templateKey the template
     * @param locale      the customer's locale
     * @return the body
     */
    public String body(String templateKey, String locale) {
        Map<String, String> byLocale = bodies.get(templateKey);
        if (byLocale == null) {
            throw new IllegalArgumentException(
                    "unknown notification template '" + templateKey + "'. Known templates are "
                            + bodies.keySet() + ".");
        }

        String body = locale == null ? null : byLocale.get(locale);
        if (body != null) {
            return body;
        }

        // THE FALLBACK IS BANGLA, NOT ENGLISH.
        //
        // Bangla is this product's default locale, and a missing locale is a
        // configuration gap — the gap must not degrade the pilot's primary language to
        // the secondary one.
        String fallback = byLocale.get(FALLBACK_LOCALE);
        if (fallback == null) {
            throw new IllegalStateException(
                    "notification template '" + templateKey + "' has no Bangla body, and "
                            + "Bangla is the fallback locale. Every template must carry one: "
                            + "a customer in Bangla who receives an English notice cannot "
                            + "read it, and a notice nobody can read is not a notice.");
        }
        return fallback;
    }
}
