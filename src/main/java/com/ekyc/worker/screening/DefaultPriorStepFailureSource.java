package com.ekyc.worker.screening;

import java.util.UUID;

/**
 * The default answer to "has an earlier step in this session already failed?".
 *
 * <p><strong>WHY THE DEFAULT IS "NO", AND WHY THAT IS THE SAFE DIRECTION.</strong> The
 * session and its steps live in the API's {@code session} schema, and the worker has no
 * grant on it. So the worker cannot find out for itself, and it must answer with
 * something.
 *
 * <p>It answers "no", which means the screening RUNS.
 *
 * <p><strong>THIS IS THE SAFE DIRECTION, AND IT IS WORTH BEING EXPLICIT ABOUT WHY.</strong>
 * The two answers have different failure modes:
 *
 * <ul>
 *   <li>Answering "no" when a step HAD failed: the customer is screened when they
 *       should not have been. The consequence is that a name reached a screening
 *       provider that it should not have. That is a privacy failure, and it is the
 *       failure the skip rule exists to prevent.</li>
 *   <li>Answering "yes" when no step HAD failed: the screening is skipped, and the
 *       customer is not screened. The consequence is that a regulatory check was
 *       silently not performed — and a bank that reported "screened" when it was not
 *       would be reporting a falsehood.</li>
 * </ul>
 *
 * <p>Neither is free. But the FIRST is the failure the specification names as the
 * rule's purpose, and the second is the failure the SKIPPED record makes visible: a
 * skipped screening is a row, so a screening that did not happen is at least
 * recorded and can be counted. A screening that should not have happened leaves a
 * match row in a third party's system, and no row here can undo that.
 *
 * <p><strong>AND WHY THE DEFAULT IS A NAMED CLASS AND NOT AN INLINE LAMBDA.</strong>
 * Because a reader arriving at the wiring needs to find it. A lambda returning
 * {@code false} is invisible; a class named
 * {@code DefaultPriorStepFailureSource} says what it is and what it means.
 *
 * <p><strong>WHEN IT IS REPLACED.</strong> When the API's workflow module (task 9.1)
 * exists and the session's step statuses are readable, the wiring supplies a real
 * implementation and this one stops being used. The port exists precisely so that the
 * swap is a change in ONE place — here — and not a change in the screening module.
 */
public class DefaultPriorStepFailureSource implements PriorStepFailureSource {

    @Override
    public boolean hasPriorStepFailure(UUID clientId, UUID sessionId) {
        return false;
    }
}
