package com.ekyc.worker.notification;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Renders the sanitized template set — and refuses to render anything else.
 *
 * <p><strong>THE RULE THIS CLASS ENFORCES: A CUSTOMER NOTIFICATION NEVER CONTAINS AN
 * INTERNAL DETAIL.</strong> MASTER.md scenario #12: "We could not verify your identity" is
 * acceptable; "FACE_MATCH failed with score 0.62 against threshold 0.75" is not. No
 * internal reason code, no risk score, no threshold, no provider name, no model version,
 * no reviewer comment.
 *
 * <p><strong>AND WHY THE RULE IS ENFORCED IN THE RENDERER AND NOT BY THE CALLER BEING
 * CAREFUL.</strong> Because a rule that depends on every caller remembering it is a rule
 * that holds until the first person who did not remember it. This class makes it
 * STRUCTURAL, in two places:
 *
 * <ol>
 *   <li>The template BODY is chosen from this module's own sanitized set. There is no
 *       template whose text contains a reason code, so no rendering can produce one.</li>
 *   <li>The PARAMETERS are filtered against the template's declared allow-list before
 *       rendering. A caller that passed {@code reasonCode=FACE_MATCH_BELOW_THRESHOLD} gets
 *       that parameter DROPPED — not rendered, not warned about, dropped.</li>
 * </ol>
 *
 * <p>The second is the important one, because it is the one a future change breaks. A new
 * template that wanted a risk score would have to add {@code riskScore} to its allow-list,
 * and the allow-list is where a reviewer looks.
 *
 * <p><strong>AND WHY THE ALLOW-LIST IS PER TEMPLATE AND NOT GLOBAL.</strong> Because a
 * global allow-list is a list of everything that is ever safe, and the safe-ness of a
 * parameter depends on the template it lands in. {@code caseReference} is safe in a
 * decision notice — it is a code the customer quotes — and it is meaningless in a branch
 * alert. A per-template list says "in THIS message, these are the facts that may appear".
 *
 * <p><strong>AND WHY THE RENDERED BODY IS WHAT THE TESTS ASSERT ON.</strong> Scenario #12
 * says "Assert on the rendered message body, not on the object". A test that asserted on
 * the parameter map would pass against a template that interpolated the reason code into
 * the text — the map was clean and the body was not. The body is what the customer reads.
 */
public class TemplateService {

    /**
     * The placeholder syntax: {@code {name}}.
     */
    private static final Pattern PLACEHOLDER = Pattern.compile("\\{([a-zA-Z][a-zA-Z0-9_]*)}");

    /**
     * The templates, by key and locale.
     */
    private final NotificationTemplates templates;

    /**
     * Creates the template service.
     *
     * @param templates the sanitized template set
     */
    public TemplateService(NotificationTemplates templates) {
        this.templates = templates;
    }

    /**
     * The template keys this service knows.
     *
     * @return the keys
     */
    public Set<String> templateKeys() {
        return templates.templateKeys();
    }

    /**
     * The parameter names a template may interpolate.
     *
     * @param templateKey the template
     * @return the allowed parameter names
     */
    public Set<String> allowedParameters(String templateKey) {
        return templates.allowedParameters(templateKey);
    }

    /**
     * Renders a template.
     *
     * <p><strong>THE ORDER MATTERS: THE FILTER RUNS FIRST.</strong> The parameters are
     * filtered against the allow-list BEFORE the body is produced, so a disallowed
     * parameter can never reach the string that goes to the provider — not even
     * transiently, not even inside the renderer.
     *
     * @param templateKey the template to render
     * @param locale      the customer's locale
     * @param parameters  the facts the message may state
     * @return the rendered body
     */
    public String render(String templateKey, String locale, Map<String, String> parameters) {
        String body = templates.body(templateKey, locale);
        return interpolate(body, filter(templateKey, parameters));
    }

    /**
     * The parameters a template may actually state — the ones that survived the filter.
     *
     * <p><strong>WHY THIS EXISTS AS A SEPARATE, OBSERVABLE METHOD.</strong> Because a test
     * that asserts only on the RENDERED BODY cannot tell "the parameter was dropped by the
     * filter" from "the parameter was kept but the template never mentions it". Those two
     * are very different states, and only the second one is safe:
     *
     * <ul>
     *   <li>If the parameter was DROPPED, the template can never state it — the fact is
     *       gone before rendering.</li>
     *   <li>If the parameter was KEPT and the template simply does not mention it today,
     *       then the moment somebody adds {@code {reasonCode}} to the body, the reason
     *       code reaches the customer — and the test asserting "the body has no reason
     *       code" would STILL PASS, because it was only ever checking today's body.</li>
     * </ul>
     *
     * <p>So the filter's effect is asserted directly, and separately from what today's
     * bodies happen to say. The body assertions still matter — they are what the customer
     * reads — but they are not what proves the filter works.
     *
     * @param templateKey the template
     * @param parameters  the facts the caller passed
     * @return the facts the template may state
     */
    public Map<String, String> filteredParameters(String templateKey,
                                                  Map<String, String> parameters) {
        return filter(templateKey, parameters);
    }

    /**
     * Drops every parameter the template did not declare.
     *
     * @param templateKey the template
     * @param parameters  the facts the caller passed
     * @return the facts the template may state
     */
    private Map<String, String> filter(String templateKey, Map<String, String> parameters) {
        Set<String> allowed = templates.allowedParameters(templateKey);

        Map<String, String> safe = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : parameters.entrySet()) {
            if (allowed.contains(entry.getKey())) {
                safe.put(entry.getKey(), entry.getValue());
            }
            // NOT ALLOWED — DROPPED SILENTLY, AND DELIBERATELY.
            //
            // Not thrown: a caller that passed an extra parameter must not break a
            // customer's notification over a fact it was not allowed to state. The
            // parameter simply does not appear. And the ALLOW-LIST is where a reviewer
            // looks when a new fact is proposed for a template — that is the whole
            // point of making the list per-template rather than global.
        }

        return safe;
    }

    /**
     * Renders the body as it may be RECORDED in the notification log.
     *
     * <p><strong>WHY THIS IS NOT THE SAME AS {@link #render}.</strong> Because the
     * notification log records what the customer was TOLD, and for a template that carries
     * a CREDENTIAL — the resume link — what the customer was told IS a credential. A log
     * holding the resume token is a credential store with a different retention rule than
     * the audit trail, and anyone who can read `notification_log` could resume a
     * customer's onboarding.
     *
     * <p>So the log body is rendered from the template's REDACTED body, and the credential
     * appears nowhere in the row. The parameters are filtered exactly as they are for the
     * real body — the filter is not relaxed for the log, because the log is the place a
     * disallowed parameter would hide best.
     *
     * @param templateKey the template to render
     * @param locale      the customer's locale
     * @param parameters  the facts the message may state
     * @return the loggable body
     */
    public String renderForLog(String templateKey, String locale,
                                Map<String, String> parameters) {
        if (!templates.carriesCredential(templateKey)) {
            return render(templateKey, locale, parameters);
        }

        String body = templates.logBody(templateKey, locale);
        return interpolate(body, filter(templateKey, parameters));
    }

    /**
     * Substitutes the placeholders.
     *
     * <p><strong>WHY A PLACEHOLDER WITH NO VALUE IS LEFT ALONE.</strong> Because a missing
     * value is a bug in the caller, and a rendered body with a literal {@code {reasonCode}}
     * in it is VISIBLE — an operator reading the message sees the placeholder and knows
     * something did not render. An empty string would hide the bug behind a sentence that
     * reads as though it were complete.
     *
     * @param body       the template body
     * @param parameters the allowed parameters
     * @return the rendered body
     */
    private String interpolate(String body, Map<String, String> parameters) {
        Matcher matcher = PLACEHOLDER.matcher(body);
        StringBuilder rendered = new StringBuilder();

        while (matcher.find()) {
            String name = matcher.group(1);
            String value = parameters.get(name);
            matcher.appendReplacement(rendered,
                    Matcher.quoteReplacement(value == null ? matcher.group(0) : value));
        }
        matcher.appendTail(rendered);

        return rendered.toString();
    }
}
