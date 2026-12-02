package com.ekyc.worker.common;

import ch.qos.logback.classic.spi.ILoggingEvent;
import java.util.List;
import org.springframework.boot.json.JsonWriter;
import org.springframework.boot.logging.structured.StructuredLoggingJsonMembersCustomizer;

/**
 * The platform's log format: one JSON object per line, with the correlation ID on every line.
 *
 * <p><strong>THIS IS THE WORKER'S COPY OF THE API'S CLASS.</strong> The two deployables
 * deliberately share no code except the contracts jar (decision D23): {@code
 * ekyc-common-security} and {@code ekyc-common-web} do not exist. So the class is copied,
 * not shared, and the copies are kept behaviourally identical by hand — exactly as
 * {@code CorrelationIdHolder} is.
 *
 * <p><strong>WHY THE COPIES MUST MATCH.</strong> Hand-off H6 requires ONE correlation ID to
 * appear in the API's log, the worker's log AND the stored {@code audit_events} row. An
 * incident is read by pulling up the API's lines and the worker's lines side by side and
 * joining them on the correlation ID. If the two sides spelled the field differently — or
 * if one side omitted it on lines written outside a request — the join would silently drop
 * lines, and the trace would break at the seam with no error to show for it.
 *
 * <p><strong>THE FORMAT IS BOOT'S OWN.</strong> Spring Boot 3.4+ ships structured logging,
 * so the platform gets JSON without a third-party encoder and without a second dependency
 * to keep in step. See the API's copy of this class for the full reasoning; the short
 * version is that {@code logging.structured.json.context.include=false} hands the four
 * context fields to this class, so each of them has a defined behaviour when the MDC has no
 * value for it — and the correlation ID is always present, saying {@code "none"} when there
 * was no request behind the line.
 */
public final class JsonLoggingConfig implements StructuredLoggingJsonMembersCustomizer<ILoggingEvent> {

    /** The value of the {@code service} member on every line: which deployable logged it. */
    public static final String SERVICE_NAME = "ekyc-worker";

    /** The JSON member and MDC key for the correlation ID. */
    public static final String CORRELATION_ID_FIELD = "correlationId";

    /** The JSON member and MDC key for the distributed trace ID. */
    public static final String TRACE_ID_FIELD = "traceId";

    /** The JSON member and MDC key for the tenant's client id. */
    public static final String CLIENT_ID_FIELD = "clientId";

    /** The JSON member and MDC key for the domain event name. */
    public static final String EVENT_FIELD = "event";

    /**
     * The value the correlation ID carries on a line written outside any request.
     *
     * <p>"none", not null and not "". It says the line had no request behind it, which is a
     * fact about the line — as opposed to an absent key, which is ambiguous.
     */
    public static final String NO_CORRELATION_ID = "none";

    /**
     * The request-scoped fields that appear on every log line.
     *
     * <p>Listed here so a test can assert the exact set. The set is a contract: a log
     * aggregation query over these names must work, and a field that quietly disappears
     * breaks every query that referenced it.
     */
    public static final List<String> CONTEXT_FIELDS =
            List.of(CORRELATION_ID_FIELD, TRACE_ID_FIELD, CLIENT_ID_FIELD, EVENT_FIELD);

    private JsonLoggingConfig() {
        // Not instantiable. This class is a contract and a customizer, not a service.
    }

    /**
     * Adds the platform's members to every structured log line.
     *
     * @param members the members to customise
     */
    @Override
    public void customize(JsonWriter.Members<ILoggingEvent> members) {
        members.add("service", SERVICE_NAME);

        members.add(CORRELATION_ID_FIELD, (ILoggingEvent event) ->
                mdcValue(event, CORRELATION_ID_FIELD, NO_CORRELATION_ID));
        members.add(TRACE_ID_FIELD, (ILoggingEvent event) -> mdcValue(event, TRACE_ID_FIELD, null))
                .whenNotNull();
        members.add(CLIENT_ID_FIELD, (ILoggingEvent event) -> mdcValue(event, CLIENT_ID_FIELD, null))
                .whenNotNull();
        members.add(EVENT_FIELD, (ILoggingEvent event) -> mdcValue(event, EVENT_FIELD, null))
                .whenNotNull();
    }

    /**
     * Reads a context field from the event's MDC, falling back to a default.
     *
     * @param event        the event being written
     * @param key          the MDC key
     * @param defaultValue the value to use when the MDC has no entry; {@code null} means the
     *                     field is omitted
     */
    private static String mdcValue(ILoggingEvent event, String key, String defaultValue) {
        String value = event.getMDCPropertyMap().get(key);
        if (value != null && !value.isBlank()) {
            return value;
        }
        return defaultValue;
    }
}
