package com.ekyc.worker.webhook;

import java.util.Set;
import java.util.UUID;

/**
 * A tenant's registered webhook endpoint, as the webhook module sees it.
 *
 * <p><strong>THE PLAINTEXT SECRET IS CARRIED HERE, AND THAT IS THE POINT.</strong> The
 * tenant's endpoint configuration in {@code client.webhook_endpoints} stores a
 * {@code secret_hash}, not the secret — because a configuration table holding a plaintext
 * credential would be a credential store with a different retention rule than the secret
 * store's. But the platform SIGNS with the secret, so it must be able to obtain the
 * <em>plaintext</em> secret from the secret store, and the hash is only ever used to check what
 * the caller presented.
 *
 * <p>So the lookup this module performs goes to the secret store, not to the tenant's
 * configuration row. That is why it is a port: the worker has no grant on the API's
 * {@code client} schema, and it must not have one.
 */
public record WebhookEndpoint(
        UUID endpointId,
        String url,
        String secret,
        Set<WebhookEventType> subscribedEvents) {

    /**
     * Whether this endpoint subscribes to an event.
     *
     * @param eventType the event
     * @return {@code true} if the endpoint wants this event
     */
    public boolean subscribesTo(WebhookEventType eventType) {
        return subscribedEvents.contains(eventType);
    }
}
