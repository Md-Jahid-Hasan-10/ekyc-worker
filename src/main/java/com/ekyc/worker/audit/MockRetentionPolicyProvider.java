package com.ekyc.worker.audit;

import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * A MOCKED retention policy provider.
 *
 * <p><strong>This is a mock, and it is labelled as one — in the class name, in this
 * javadoc, and in the PR's Known gaps.</strong> It is not a real implementation of the
 * retention policy, and the platform must not be believed to have one until it is
 * replaced.
 *
 * <p><strong>Why it exists.</strong> The retention period lives in
 * {@code client.client_compliance_policies.audit_retention_days}, in the API's schema.
 * The worker's role has no access to the client schema — that separation is the point
 * of the architecture — so the number has to cross a service boundary. MASTER.md 5.10
 * names two ways to do that:
 *
 * <ul>
 *   <li>a config endpoint on the API: {@code GET /internal/clients/{id}/config}
 *   <li>a configuration event on Kafka
 * </ul>
 *
 * <p>Neither exists yet: ekyc-api has no controllers at all, and the contracts jar has
 * no config or compliance-policy event type. So the job is built against this mock, and
 * one of those two mechanisms replaces it.
 *
 * <p><strong>What it returns, and why that is the SAFE direction.</strong> The floor —
 * 1825 days — for every tenant. A mock that returned a shorter period would delete audit
 * rows earlier than the regulation allows, and the mock would be doing that in
 * production while looking like a placeholder. Returning the floor means the mock
 * deletes LESS than a real policy might, never more. A placeholder that is
 * accidentally left in place keeps more data than required, which is a compliance
 * question; a placeholder that deletes too much is a compliance incident.
 *
 * <p><strong>The floor is still applied by the caller.</strong> This class returns the
 * floor, and {@link AuditRetentionService} applies the floor to whatever it is given —
 * so the guarantee does not depend on this mock getting it right.
 */
public class MockRetentionPolicyProvider implements RetentionPolicyProvider {

    private static final Logger log = LoggerFactory.getLogger(MockRetentionPolicyProvider.class);

    /**
     * The regulatory floor: five years.
     *
     * <p>Same value as {@link AuditRetentionService#MINIMUM_RETENTION_DAYS}. It is
     * duplicated rather than referenced so that this class is a plain statement of "the
     * mock is maximally conservative", not something that changes when the constant
     * does.
     */
    private static final int FLOOR_DAYS = 1825;

    /**
     * A one-time warning that the mock is in use.
     *
     * <p>Logged once, at construction, because a mock that silently produces plausible
     * numbers is the most dangerous kind of mock: everything looks correct and nobody
     * knows the policy is not being applied. The warning is the whole point of the
     * class.
     */
    public MockRetentionPolicyProvider() {
        log.warn("MOCKED RetentionPolicyProvider is in use: every tenant is being given the "
                + "{} day floor. The real per-tenant retention policy is NOT being applied. "
                + "This must be replaced before the platform handles production data.",
                FLOOR_DAYS);
    }

    @Override
    public int retentionDays(UUID clientId) {
        return FLOOR_DAYS;
    }
}
