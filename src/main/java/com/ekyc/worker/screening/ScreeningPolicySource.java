package com.ekyc.worker.screening;

import java.util.UUID;

/**
 * Tells the screening module what a tenant's screening policy is.
 *
 * <p><strong>WHY THIS IS A PORT.</strong> Because the policy lives in the API's
 * {@code client.client_compliance_policies} table — {@code screening_mandatory} and
 * {@code screening_on_risk_only} are its columns — and the worker has no grant on the
 * {@code client} schema. The same reasoning as {@link PriorStepFailureSource}: a port
 * says what this module needs, and the wiring decides who answers it.
 *
 * <p><strong>WHY A TENANT WITH NO POLICY ROW SCREENS EVERYTHING, RATHER THAN NOTHING.</strong>
 * Because the API's column defaults to {@code screening_mandatory = true}, and because
 * screening is the control that keeps a regulated bank out of trouble. A missing policy
 * row is an ABSENCE of configuration, not a decision to stop screening — and reading it
 * as "do not screen" would mean a tenant who had never been configured would send every
 * customer through unchecked, which is the dangerous direction for an omission to fail
 * in.
 */
@FunctionalInterface
public interface ScreeningPolicySource {

    /**
     * The tenant's screening policy.
     *
     * @param clientId the tenant
     * @return the policy; never {@code null}
     */
    ScreeningPolicy policyFor(UUID clientId);
}
