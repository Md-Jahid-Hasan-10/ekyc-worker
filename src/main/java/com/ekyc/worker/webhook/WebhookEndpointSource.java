package com.ekyc.worker.webhook;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Where the webhook module finds the tenant's endpoints, and the secret each one signs with.
 *
 * <p><strong>WHY THIS IS A PORT AND NOT A TABLE READ.</strong> The endpoint configuration
 * lives in {@code client.webhook_endpoints}, in the API's {@code client} schema. The worker
 * has <strong>no grant</strong> on {@code client} — that is the boundary the platform's
 * architecture draws, and it is deliberate: the worker owns nine capability schemas and
 * shares {@code shared} with the API, and it reaches the API's data only through ports.
 *
 * <p>So the lookup is a port, and its default answers in the SAFE direction:
 * {@link DefaultWebhookEndpointSource} reports NO endpoints. A worker with no endpoint
 * configuration wired in delivers nothing — and "delivered nothing" is a recoverable,
 * visible fact, whereas delivering a verdict to the wrong URL is not.
 *
 * <p><strong>WHY THE SECRET COMES FROM HERE AND NOT FROM THE CONFIGURATION TABLE.</strong> The
 * configuration stores a {@code secret_hash}. The platform signs with the plaintext secret, so
 * the plaintext has to come from the secret store. A port that returned the hash would make
 * signing impossible, and one that returned the secret from a table that also holds it in
 * plaintext would recreate the credential-store problem the hash exists to avoid.
 */
public interface WebhookEndpointSource {

    /**
     * The endpoints registered for a tenant that subscribe to an event.
     *
     * @param clientId  the tenant
     * @param eventType the event
     * @return the endpoints, never {@code null}; empty when there are none
     */
    List<WebhookEndpoint> endpointsFor(UUID clientId, WebhookEventType eventType);

    /**
     * The endpoint with a given id.
     *
     * @param clientId   the tenant
     * @param endpointId the endpoint's id
     * @return the endpoint, or empty when the tenant has no such endpoint
     */
    Optional<WebhookEndpoint> endpointById(UUID clientId, UUID endpointId);
}
