package com.ekyc.worker.notification;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * What the caller wants to tell the customer.
 *
 * <p><strong>WHY THIS CARRIES THE TEMPLATE KEY AND NOT THE BODY.</strong> Because the
 * caller must not be able to supply the text. If the caller passed a body, the sanitization
 * rule of scenario #12 would be the caller's problem rather than the module's, and a
 * caller that rendered a body with a reason code in it would be doing exactly what
 * scenario #12 forbids. The caller names a TEMPLATE; the module decides what that
 * template says.
 *
 * <p><strong>WHY THE PARAMETERS ARE STRINGS AND NOT A LOOSE MAP.</strong> Because the
 * allow-list filters them by name, and a typed value would still be a value the module
 * could not vouch for. The filter is what makes it safe.
 *
 * @param clientId      the tenant
 * @param sessionId     the session the notification is about
 * @param applicationId the case, when there is one
 * @param templateKey   the template to render
 * @param locale        the customer's locale
 * @param parameters    the facts the message may state
 * @param correlationId the case's correlation id — recorded on every log row
 */
public record NotificationRequest(
        UUID clientId,
        UUID sessionId,
        UUID applicationId,
        String templateKey,
        String locale,
        Map<String, String> parameters,
        String correlationId) {

    /**
     * Creates a request.
     *
     * @param clientId      the tenant
     * @param sessionId     the session
     * @param applicationId the case, or {@code null}
     * @param templateKey   the template
     * @param locale        the customer's locale
     * @param parameters    the facts the message may state
     * @param correlationId the correlation id
     */
    public NotificationRequest {
        parameters = parameters == null
                ? Map.of()
                : new LinkedHashMap<>(parameters);
    }
}
