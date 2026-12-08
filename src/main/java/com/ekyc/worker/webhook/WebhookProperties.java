package com.ekyc.worker.webhook;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The webhook module's properties.
 *
 * <p><strong>THE SECRET IS A PROPERTY, NOT A CONSTANT.</strong> Every other swappable
 * capability in the platform is a configuration change rather than a code change, and the
 * signing secret is the one that must be — a secret that lives in the code is a secret that
 * ends up in the repository and in every build artefact.
 *
 * <p><strong>WHY THERE IS NO PRODUCTION-READY/MOCK SWITCH HERE.</strong> The other modules
 * have a mock provider that the {@code prod} profile refuses. The webhook module has no mock:
 * it signs with a real secret and POSTs to a real URL, and the only fake in the suite is the
 * in-repo sample receiver, which lives in the TEST sources and is never deployed. A mock
 * transport would be a mock that could be wired into production by mistake, and its only
 * benefit — proving the module works — is already provided by the sample receiver.
 */
@ConfigurationProperties(prefix = "ekyc.webhook")
public class WebhookProperties {

    /**
     * The secret the platform signs deliveries with.
     *
     * <p><strong>THIS IS A DEVELOPMENT DEFAULT AND IT MUST BE OVERRIDDEN IN EVERY REAL
     * DEPLOYMENT.</strong> The {@code prod} profile refuses to start with this value — see
     * {@link #isDevelopmentSecret()}.
     */
    private String secret = "ekyc-local-development-webhook-secret";

    /**
     * How far from now a delivery's timestamp may be, in milliseconds.
     *
     * <p>The default is five minutes: long enough that a real delivery is never rejected for
     * being slow, short enough that a captured delivery cannot be replayed for hours.
     */
    private long toleranceMillis = WebhookSigner.DEFAULT_TOLERANCE_MILLIS;

    /**
     * How long a delivery attempt may take, in milliseconds.
     *
     * <p>Short enough that a hung endpoint cannot stall the retry schedule, long enough that
     * a slow-but-working bank is not failed spuriously.
     */
    private long timeoutMillis = 10_000L;

    /**
     * The API's base URL — where the worker reads the tenant's webhook endpoints from.
     *
     * <p><strong>THE WORKER HAS NO GRANT ON THE API'S {@code client} SCHEMA, AND MUST NOT
     * HAVE ONE.</strong> The endpoint configuration is the API's, and the platform's
     * boundary between the two deployables is a GRANT boundary, not a convention. So the
     * worker reads the endpoints over the API's internal route rather than from the
     * table.
     *
     * <p>The default is the compose service name, which is what the dev stack resolves
     * it to.
     */
    private String apiBaseUrl = "http://api:8080";

    /**
     * The development default secret, as a literal.
     *
     * <p>Named as a constant so the {@code prod} profile's guard compares against ONE
     * definition of it. Two separate literals — one in the properties and one in the guard —
     * would drift, and a guard that compares against a drifted literal would let the
     * development secret into production.
     */
    public static final String DEVELOPMENT_SECRET = "ekyc-local-development-webhook-secret";

    /**
     * The secret.
     *
     * @return the secret
     */
    public String getSecret() {
        return secret;
    }

    /**
     * Sets the secret.
     *
     * @param secret the secret
     */
    public void setSecret(String secret) {
        this.secret = secret;
    }

    /**
     * The replay tolerance in milliseconds.
     *
     * @return the tolerance
     */
    public long getToleranceMillis() {
        return toleranceMillis;
    }

    /**
     * Sets the replay tolerance.
     *
     * @param toleranceMillis the tolerance
     */
    public void setToleranceMillis(long toleranceMillis) {
        this.toleranceMillis = toleranceMillis;
    }

    /**
     * The request timeout in milliseconds.
     *
     * @return the timeout
     */
    public long getTimeoutMillis() {
        return timeoutMillis;
    }

    /**
     * Sets the request timeout.
     *
     * @param timeoutMillis the timeout
     */
    public void setTimeoutMillis(long timeoutMillis) {
        this.timeoutMillis = timeoutMillis;
    }

    /**
     * The API's base URL.
     *
     * @return the base URL
     */
    public String getApiBaseUrl() {
        return apiBaseUrl;
    }

    /**
     * Sets the API's base URL.
     *
     * @param apiBaseUrl the base URL
     */
    public void setApiBaseUrl(String apiBaseUrl) {
        this.apiBaseUrl = apiBaseUrl;
    }

    /**
     * Whether the configured secret is still the DEVELOPMENT one.
     *
     * <p>The {@code prod} profile refuses to start when it is, because a bank whose webhook
     * signature can be forged with a secret that is published in the source repository has no
     * webhook at all — and it has the bank's CONFIDENCE that it has one, which is worse.
     *
     * @return {@code true} when the secret is the development default
     */
    public boolean isDevelopmentSecret() {
        return DEVELOPMENT_SECRET.equals(secret);
    }
}
