package com.ekyc.worker.screening;

import java.util.UUID;

/**
 * The default answer to "what is this tenant's screening policy?".
 *
 * <p><strong>WHY THE DEFAULT SCREENS EVERYTHING.</strong> The policy lives in the API's
 * {@code client.client_compliance_policies} table — {@code screening_mandatory} and
 * {@code screening_on_risk_only} are its columns — and the worker has no grant on the
 * {@code client} schema. So the worker cannot read the real policy, and it must answer
 * with something.
 *
 * <p>It answers with {@link ScreeningPolicy#MANDATORY_FOR_ALL}: every case is screened.
 *
 * <p><strong>AND WHY THAT IS THE SAFE DIRECTION.</strong> The two policies differ in
 * which cases they screen. "Screen everything" screens a case that "screen only the
 * risky ones" would have skipped. So the default over-screens rather than
 * under-screens.
 *
 * <p>The reason is the same one the API's column defaults encode: {@code
 * screening_mandatory} defaults to {@code true}, and screening is the control that
 * keeps a regulated bank out of trouble. An ABSENCE of configuration is not a decision
 * to stop screening. Reading a missing policy row as "do not screen" would mean a
 * tenant who had never been configured would send every customer through unchecked —
 * which is the dangerous direction for an omission to fail in.
 *
 * <p><strong>AND WHY IT IS A NAMED CLASS AND NOT AN INLINE LAMBDA.</strong> Because a
 * reader arriving at the wiring needs to find it. A lambda returning a constant is
 * invisible; a class named {@code DefaultScreeningPolicySource} says what it is and
 * what it means.
 *
 * <p><strong>WHEN IT IS REPLACED.</strong> When the worker is given rights to read the
 * tenant's compliance policy, the wiring supplies a real implementation and this one
 * stops being used. The port exists precisely so that the swap is a change in ONE
 * place — here — and not a change in the screening module.
 */
public class DefaultScreeningPolicySource implements ScreeningPolicySource {

    @Override
    public ScreeningPolicy policyFor(UUID clientId) {
        return ScreeningPolicy.MANDATORY_FOR_ALL;
    }
}
