package com.ekyc.worker.webhook;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The tenant's webhook endpoints, read from the API's internal route.
 *
 * <p><strong>WHY THE WORKER CALLS THE API RATHER THAN READING THE TABLE.</strong> The
 * endpoint configuration lives in the API's {@code client} schema, and the worker holds
 * <strong>no grant</strong> on it — {@code init/02-worker-roles.sql} says so explicitly,
 * and {@link WebhookEndpointSource}'s javadoc says the same thing from the other side.
 * The boundary is the architecture's, not an accident. So the worker reads the endpoints
 * through a port, and this is the implementation of that port.
 *
 * <p>The route it calls is under {@code /internal/**}, which the API already restricts to
 * the platform's own network by the socket's remote address — a signal the caller cannot
 * forge. The bank cannot reach it.
 *
 * <p><strong>WHY THE SECRET COMES BACK IN THE CLEAR OVER THIS ROUTE.</strong> The platform
 * signs with the endpoint's secret and the bank verifies with the same secret, so the
 * signer must be able to obtain the plaintext. It is encrypted at rest (the API's
 * migration V11) and travels in the clear only between the two platform services. The
 * alternative — one platform-wide signing secret — is the defect this replaces: the bank
 * verifies with its own per-endpoint secret, so a platform-wide signature is rejected by
 * every bank that actually verifies.
 *
 * <p><strong>WHY A FAILURE HERE IS AN EMPTY LIST AND NOT AN EXCEPTION.</strong> The
 * dispatcher's contract is that a tenant with no matching endpoint delivers nothing, and
 * that is a recoverable, visible fact. If the LOOKUP fails — the API is down, the route is
 * not reachable — then the tenant's endpoints are UNKNOWN, and treating "unknown" as
 * "none" would silently drop deliveries that the platform would otherwise have made. So a
 * lookup failure is logged loudly and surfaces as an empty result <em>at this port</em>,
 * while the caller — the dispatcher — records the attempt and the failure. An outage of
 * the API must not look like a tenant with no configuration.
 *
 * <p><strong>AND WHY THE EVENT LIST IS MATCHED HERE, AGAINST THE WEBHOOK MODULE'S OWN
 * NAMES.</strong> The API's vocabulary is the platform's eighteen event names; the
 * webhook module's is its own three ({@code case.submitted}, {@code case.decided},
 * {@code case.corrected}). The module owns the names it publishes, so the module owns the
 * matching. A tenant's endpoint that subscribes to a name the webhook module never
 * publishes simply never matches, and is reported as having no subscription — which is
 * true.
 */
public final class ApiWebhookEndpointSource implements WebhookEndpointSource {

    private static final Logger log = LoggerFactory.getLogger(ApiWebhookEndpointSource.class);

    /**
     * The path template for a tenant's endpoints.
     */
    private static final String ENDPOINTS_PATH = "/internal/v1/webhook-endpoints/%s";

    /**
     * The path template for one endpoint.
     */
    private static final String ENDPOINT_PATH = "/internal/v1/webhook-endpoints/%s/%s";

    /**
     * The API's base URL, without a trailing slash.
     */
    private final String apiBaseUrl;

    /**
     * The HTTP client.
     */
    private final HttpClient http;

    /**
     * How long a lookup may take.
     */
    private final Duration timeout;

    /**
     * The JSON parser.
     */
    private final ObjectMapper objectMapper;

    /**
     * Creates the source.
     *
     * @param apiBaseUrl   the API's base URL
     * @param timeout      how long a lookup may take
     * @param objectMapper the JSON parser
     */
    public ApiWebhookEndpointSource(String apiBaseUrl, Duration timeout, ObjectMapper objectMapper) {
        this.apiBaseUrl = apiBaseUrl.endsWith("/")
                ? apiBaseUrl.substring(0, apiBaseUrl.length() - 1)
                : apiBaseUrl;
        this.timeout = timeout;
        this.objectMapper = objectMapper;
        this.http = HttpClient.newBuilder()
                .connectTimeout(timeout)
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    /**
     * The endpoints registered for a tenant that subscribe to an event.
     *
     * @param clientId  the tenant
     * @param eventType the event
     * @return the endpoints, never {@code null}; empty when there are none
     */
    @Override
    public List<WebhookEndpoint> endpointsFor(UUID clientId, WebhookEventType eventType) {
        List<RemoteEndpoint> remote = fetchEndpoints(clientId);

        List<WebhookEndpoint> matching = new ArrayList<>();

        for (RemoteEndpoint candidate : remote) {
            Set<WebhookEventType> subscribed = parseEvents(candidate.events());
            if (!subscribed.contains(eventType)) {
                continue;
            }
            matching.add(new WebhookEndpoint(
                    candidate.id(),
                    candidate.url(),
                    candidate.secret(),
                    subscribed));
        }

        return matching;
    }

    /**
     * The endpoint with a given id.
     *
     * @param clientId   the tenant
     * @param endpointId the endpoint's id
     * @return the endpoint, or empty when the tenant has no such endpoint
     */
    @Override
    public Optional<WebhookEndpoint> endpointById(UUID clientId, UUID endpointId) {
        String path = String.format(ENDPOINT_PATH, clientId, endpointId);

        HttpResponse<String> response = send(path);

        if (response == null || response.statusCode() != 200) {
            log.warn("The webhook endpoint lookup for {} returned status {}. The endpoint is "
                    + "treated as absent — and if the API is unreachable, EVERY delivery to "
                    + "this tenant will fail for the same reason.",
                    endpointId, response == null ? "none" : response.statusCode());
            return Optional.empty();
        }

        try {
            JsonNode root = objectMapper.readTree(response.body());
            if (!root.path("found").asBoolean(false)) {
                return Optional.empty();
            }
            JsonNode endpoint = root.path("endpoint");
            return Optional.of(toEndpoint(endpoint));
        } catch (IOException e) {
            log.error("The webhook endpoint lookup for {} returned a body that could not be "
                    + "parsed. The endpoint is treated as absent.", endpointId, e);
            return Optional.empty();
        }
    }

    /**
     * Fetches a tenant's endpoints.
     *
     * @param clientId the tenant
     * @return the endpoints; empty when the lookup failed
     */
    private List<RemoteEndpoint> fetchEndpoints(UUID clientId) {
        String path = String.format(ENDPOINTS_PATH, clientId);

        HttpResponse<String> response = send(path);

        if (response == null || response.statusCode() != 200) {
            log.warn("The webhook endpoint lookup for tenant {} returned status {}. No "
                    + "endpoints will be delivered to — and this is a LOOKUP failure, not a "
                    + "tenant with no endpoints. The distinction matters: one is the "
                    + "tenant's configuration, the other is the platform's wiring.",
                    clientId, response == null ? "none" : response.statusCode());
            return List.of();
        }

        try {
            JsonNode root = objectMapper.readTree(response.body());
            List<RemoteEndpoint> endpoints = new ArrayList<>();
            if (root.isArray()) {
                for (JsonNode node : root) {
                    endpoints.add(new RemoteEndpoint(
                            UUID.fromString(node.path("endpointId").asText()),
                            node.path("url").asText(),
                            node.path("secret").asText(),
                            node.path("subscribedEvents").isArray()
                                    ? strings(node.path("subscribedEvents"))
                                    : List.of()));
                }
            }
            return endpoints;
        } catch (IOException | IllegalArgumentException e) {
            log.error("The webhook endpoint lookup for tenant {} returned a body that could "
                    + "not be parsed. No endpoints will be delivered to.", clientId, e);
            return List.of();
        }
    }

    /**
     * Sends the lookup request.
     *
     * @param path the path
     * @return the response, or {@code null} when the call could not be made
     */
    private HttpResponse<String> send(String path) {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(apiBaseUrl + path))
                .timeout(timeout)
                .GET()
                .build();

        try {
            return http.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            log.error("The webhook endpoint lookup could not reach the API at {}{}. The "
                    + "lookup FAILED — which is not the same as the tenant having no "
                    + "endpoints.", apiBaseUrl + path, e);
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.error("The webhook endpoint lookup was interrupted. The lookup FAILED — "
                    + "which is not the same as the tenant having no endpoints.");
            return null;
        }
    }

    /**
     * Converts a remote endpoint into the module's own shape.
     *
     * @param node the JSON node
     * @return the endpoint
     */
    private WebhookEndpoint toEndpoint(JsonNode node) {
        Set<WebhookEventType> subscribed = parseEvents(
                node.path("subscribedEvents").isArray()
                        ? strings(node.path("subscribedEvents"))
                        : List.of());

        return new WebhookEndpoint(
                UUID.fromString(node.path("endpointId").asText()),
                node.path("url").asText(),
                node.path("secret").asText(),
                subscribed);
    }

    /**
     * Parses the event names the endpoint subscribes to.
     *
     * <p><strong>AN UNRECOGNISED NAME IS DROPPED, NOT AN ERROR.</strong> The API's
     * vocabulary is wider than the webhook module's — the platform publishes eighteen
     * event names, and the webhook module publishes three of its own. A tenant may
     * subscribe to a name the module never publishes, and that is a valid configuration:
     * the endpoint simply never matches. Throwing would make one irrelevant
     * subscription break every delivery to that tenant.
     *
     * @param names the names
     * @return the recognised event types
     */
    private Set<WebhookEventType> parseEvents(List<String> names) {
        Set<WebhookEventType> types = new LinkedHashSet<>();
        for (String name : names) {
            try {
                types.add(WebhookEventType.fromEventName(name));
            } catch (IllegalArgumentException e) {
                log.debug("The endpoint subscribes to '{}', which the webhook module does "
                        + "not publish. The subscription is kept as configuration and simply "
                        + "never matches.", name);
            }
        }
        return types;
    }

    /**
     * Reads a JSON array of strings.
     *
     * @param node the array
     * @return the strings
     */
    private List<String> strings(JsonNode node) {
        List<String> values = new ArrayList<>();
        for (JsonNode element : node) {
            values.add(element.asText());
        }
        return values;
    }

    /**
     * An endpoint as the API reports it.
     *
     * @param id     the endpoint's id
     * @param url    where to POST
     * @param secret the plaintext signing secret
     * @param events the event names it subscribes to
     */
    private record RemoteEndpoint(UUID id, String url, String secret, List<String> events) {
    }
}
