package com.ekyc.worker.common;

import org.slf4j.MDC;

/**
 * The worker's own copy of the correlation-ID holder.
 *
 * <p>This is a COPY of Jahid's pattern from task 4.2 in {@code ekyc-api}, not a shared
 * component. The two deployables deliberately share no code except the contracts jar
 * (decision D23): {@code ekyc-common-security} and {@code ekyc-common-web} do not exist, so
 * a ThreadLocal holder in one deployable cannot be reached from the other. Each side keeps its
 * own copy, and the copies are kept behaviourally identical by hand.
 *
 * <p><strong>Why it exists.</strong> The correlation ID is the thread that ties the API's log
 * line, the worker's log line and the stored {@code audit_events} row together. If it does not
 * survive serialisation into Kafka, the trace breaks across the seam and the audit row cannot
 * be tied back to the request that caused it.
 *
 * <p><strong>Thread discipline.</strong> The value lives in a {@link ThreadLocal} <em>and</em>
 * in the SLF4J {@link MDC}. The MDC copy is what puts {@code correlationId} on every log line;
 * the ThreadLocal copy is what the Kafka producer interceptor reads when it has no ambient
 * request to take it from. {@link #clear()} MUST be called in a finally block — a leaked value
 * on a pooled thread attributes one tenant's event to another.
 */
public final class CorrelationIdHolder {

    /**
     * The maximum length of a correlation ID. An inbound value longer than this is truncated
     * rather than rejected, because a correlation ID is not a security boundary — it is a
     * tracing label. The cap exists so a hostile client cannot push an unbounded string into
     * every log line and every Kafka header.
     */
    public static final int MAX_LENGTH = 64;

    /** The MDC key under which the correlation ID is published to the log pattern. */
    public static final String MDC_KEY = "correlationId";

    private static final ThreadLocal<String> CORRELATION_ID = new ThreadLocal<>();

    private CorrelationIdHolder() {
    }

    /**
     * Sets the correlation ID for the current thread and publishes it to the MDC so it appears
     * on every log line emitted from this thread.
     *
     * @param correlationId the correlation ID; blank or {@code null} clears it
     */
    public static void set(String correlationId) {
        if (correlationId == null || correlationId.isBlank()) {
            clear();
            return;
        }
        String capped = correlationId.length() > MAX_LENGTH ? correlationId.substring(0, MAX_LENGTH) : correlationId;
        CORRELATION_ID.set(capped);
        MDC.put(MDC_KEY, capped);
    }

    /**
     * Returns the correlation ID for the current thread, or {@code null} when none is set.
     *
     * <p>This does NOT throw when unset. Unlike the API's tenant context — where reading an
     * unset context must fail loudly — a worker thread may legitimately publish an event with
     * no ambient request behind it (a scheduled job, a retry of an event whose original request
     * is long gone). Forcing a failure there would make scheduled work impossible. The
     * producer interceptor substitutes a freshly generated UUID in that case, so every
     * published message still carries a correlation ID.
     */
    public static String get() {
        return CORRELATION_ID.get();
    }

    /**
     * Returns the correlation ID for the current thread, generating one if none is set.
     *
     * <p>Used by the producer interceptor so that <em>every</em> outbound message carries a
     * correlation ID, even one published outside a request context.
     */
    public static String getOrCreate() {
        String current = CORRELATION_ID.get();
        if (current != null && !current.isBlank()) {
            return current;
        }
        String generated = java.util.UUID.randomUUID().toString();
        set(generated);
        return generated;
    }

    /** Returns {@code true} when a correlation ID is set on the current thread. */
    public static boolean isSet() {
        String current = CORRELATION_ID.get();
        return current != null && !current.isBlank();
    }

    /**
     * Clears the correlation ID from both the ThreadLocal and the MDC.
     *
     * <p>Call this in a finally block, always.
     */
    public static void clear() {
        CORRELATION_ID.remove();
        MDC.remove(MDC_KEY);
    }
}
