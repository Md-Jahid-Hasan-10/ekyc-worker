package com.ekyc.worker.audit;

import java.util.UUID;

/**
 * Where the worker learns each tenant's audit retention period.
 *
 * <p><strong>Why this is an interface and not a repository.</strong> The retention
 * period lives in {@code client.client_compliance_policies.audit_retention_days} — in the
 * API's schema, owned by the API. The worker's database role has no access to the client
 * schema, and that separation is the point of the architecture: a grant says "you may
 * touch this table", and the worker deliberately may not touch the client's tables.
 *
 * <p>So the number has to arrive through a mechanism that crosses a service boundary
 * rather than a schema boundary. MASTER.md 5.10 names two candidates: a config endpoint
 * on the API ({@code GET /internal/clients/{id}/config}) or a configuration event on
 * Kafka. Neither exists yet — the API has no controllers at all, and the contracts jar
 * has no config event type — so this interface is the SEAM that either one plugs into
 * later.
 *
 * <p><strong>Why one method and not a bulk method.</strong> A bulk method
 * ({@code Map<UUID, Integer> retentionDays()}) would be more efficient, and it would be
 * wrong for now: it implies the worker knows the full set of tenants, which it does not
 * and should not. The worker learns about tenants from the audit rows it has written, and
 * it asks about them one at a time.
 */
public interface RetentionPolicyProvider {

    /**
     * The tenant's configured audit retention period, in days.
     *
     * <p><strong>The value returned here is NOT the value used.</strong> It is the raw
     * configured value, and it may be below the regulatory floor, because a data
     * misconfiguration must not be able to shorten a retention period. The floor is
     * applied by {@link AuditRetentionService}, not here — so that no implementation of
     * this interface can accidentally bypass it by returning a number that is already
     * adjusted, or by not adjusting it.
     *
     * @param clientId the tenant
     * @return the configured retention period in days
     */
    int retentionDays(UUID clientId);
}
