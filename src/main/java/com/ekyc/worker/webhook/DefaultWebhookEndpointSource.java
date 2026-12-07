package com.ekyc.worker.webhook;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * The endpoint source that reports no endpoints.
 *
 * <p><strong>THE DEFAULT ANSWERS IN THE SAFE DIRECTION.</strong> A worker with no endpoint
 * configuration wired in delivers nothing, and "delivered nothing" is a visible, recoverable
 * fact. The opposite default — delivering a verdict somewhere — is not.
 *
 * <p>It is also the shape the API-side implementation will take: the API owns
 * {@code client.webhook_endpoints}, and the worker's grant on it is a separate, cross-repo
 * change. Until that grant lands, this default is what makes the boundary hold — and the
 * module's behaviour under it is honest, because a delivery to a tenant with no configured
 * endpoint is recorded as "no endpoint" rather than silently dropped.
 */
public class DefaultWebhookEndpointSource implements WebhookEndpointSource {

    @Override
    public List<WebhookEndpoint> endpointsFor(UUID clientId, WebhookEventType eventType) {
        return List.of();
    }

    @Override
    public Optional<WebhookEndpoint> endpointById(UUID clientId, UUID endpointId) {
        return Optional.empty();
    }
}
