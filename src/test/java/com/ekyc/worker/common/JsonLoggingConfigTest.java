package com.ekyc.worker.common;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.LoggingEvent;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.json.JsonWriter;
import org.springframework.boot.logging.structured.StructuredLoggingJsonMembersCustomizer;

/**
 * Proves the worker's log format matches the API's.
 *
 * <p><strong>WHY THE COPIES MUST MATCH.</strong> Hand-off H6 requires ONE correlation ID to
 * appear in the API's log, the worker's log AND the stored {@code audit_events} row. An
 * incident is read by putting the two sides' lines side by side and joining them on the
 * correlation ID. The two deployables share no code except the contracts jar (decision
 * D23), so these classes are copies — and a copy that drifts breaks the join silently,
 * with no error to show for it.
 *
 * <p>So the field names are asserted here against the same constants the API uses. The
 * assertion is deliberately about the exact strings, not about behaviour: a rename on one
 * side is the failure this catches, and it would not show up as an exception anywhere.
 *
 * <p><strong>WHY THIS IS A UNIT TEST AND THE ENCODER IS PROVED ELSEWHERE.</strong> The
 * customizer is a pure function of a logging event: no broker, no database and no container
 * is involved. The console encoder — the thing that actually turns an event into the JSON
 * line — is Boot's, and it is proved in {@code JsonLoggingIT}, because a Boot encoder only
 * exists once Boot's logging system has run. Asserting the encoder's type here would test
 * Logback's default configuration, which is not what the worker runs with.
 */
class JsonLoggingConfigTest {

    private final LoggerContext loggerContext = new LoggerContext();

    @Test
    @DisplayName("the field names are exactly the API's")
    void theContextFieldNamesAreExactlyTheApis() {
        // The API's constants. If one side is renamed and the other is not, this fails —
        // and the failure is a join that silently drops lines in production.
        assertThat(JsonLoggingConfig.CONTEXT_FIELDS)
                .containsExactly("correlationId", "traceId", "clientId", "event");
        assertThat(JsonLoggingConfig.CORRELATION_ID_FIELD).isEqualTo("correlationId");
        assertThat(JsonLoggingConfig.TRACE_ID_FIELD).isEqualTo("traceId");
        assertThat(JsonLoggingConfig.CLIENT_ID_FIELD).isEqualTo("clientId");
        assertThat(JsonLoggingConfig.EVENT_FIELD).isEqualTo("event");
        assertThat(JsonLoggingConfig.NO_CORRELATION_ID).isEqualTo("none");
    }

    @Test
    @DisplayName("the service member names the WORKER — the two deployables must be tellable apart")
    void theServiceMemberNamesTheWorker() {
        assertThat(JsonLoggingConfig.SERVICE_NAME).isEqualTo("ekyc-worker");
    }

    @Test
    @DisplayName("the customizer writes `service` and the four context fields")
    void theCustomizerWritesServiceAndTheFourContextFields() {
        String json = customize(eventWith(java.util.Map.of()));

        assertThat(json).contains("\"service\":\"ekyc-worker\"");
        assertThat(json).contains("\"correlationId\":\"none\"");
    }

    @Test
    @DisplayName("a line written for a request carries THAT request's correlation ID")
    void aLineWrittenForARequestCarriesThatRequestsCorrelationId() {
        String json = customize(eventWith(java.util.Map.of(
                CorrelationIdHolder.MDC_KEY, "req-abc-123")));

        assertThat(json).contains("\"correlationId\":\"req-abc-123\"");
    }

    @Test
    @DisplayName("the request-scoped fields are OMITTED when absent, not written empty")
    void theRequestScopedFieldsAreOmittedWhenAbsent() {
        String json = customize(eventWith(java.util.Map.of()));

        assertThat(json)
                .as("there is no meaningful \"no value\" for \"which tenant\"; writing an "
                        + "empty string would make a query for an empty tenant match every "
                        + "line written outside a request")
                .doesNotContain("\"clientId\"")
                .doesNotContain("\"traceId\"")
                .doesNotContain("\"event\"");
    }

    @Test
    @DisplayName("the request-scoped fields are WRITTEN when the MDC has them")
    void theRequestScopedFieldsAreWrittenWhenTheMdcHasThem() {
        String json = customize(eventWith(java.util.Map.of(
                CorrelationIdHolder.MDC_KEY, "req-abc-123",
                JsonLoggingConfig.TRACE_ID_FIELD, "trace-9",
                JsonLoggingConfig.CLIENT_ID_FIELD, "client-abc",
                JsonLoggingConfig.EVENT_FIELD, "kyc.started")));

        assertThat(json).contains("\"correlationId\":\"req-abc-123\"");
        assertThat(json).contains("\"traceId\":\"trace-9\"");
        assertThat(json).contains("\"clientId\":\"client-abc\"");
        assertThat(json).contains("\"event\":\"kyc.started\"");
    }

    @Test
    @DisplayName("a BLANK MDC value is treated as absent, not written as an empty string")
    void aBlankMdcValueIsTreatedAsAbsent() {
        String json = customize(eventWith(java.util.Map.of(
                JsonLoggingConfig.CLIENT_ID_FIELD, "   ")));

        assertThat(json)
                .as("a whitespace value is not an identifier; writing it would make the "
                        + "field present-but-empty, which is the ambiguity this design exists "
                        + "to avoid")
                .doesNotContain("\"clientId\"");
    }

    @Test
    @DisplayName("the customizer is Boot's own extension point")
    void theCustomizerIsBootsOwnExtensionPoint() {
        assertThat(JsonLoggingConfig.class)
                .isAssignableTo(StructuredLoggingJsonMembersCustomizer.class);
    }

    /**
     * Runs the customizer over an event and returns the JSON it produces.
     *
     * <p>The customizer is instantiated the way Boot instantiates it — through
     * {@link org.springframework.boot.util.Instantiator}, which is what reads
     * {@code META-INF/spring.factories} — rather than with a {@code new}. The class has a
     * private constructor on purpose, so this is also the proof that Boot can still create
     * it: if the constructor were ever made unusable by reflection, this test fails.
     *
     * <p>{@link JsonWriter#of} is Boot's public entry point for building a writer from a
     * members customizer, so this exercises exactly the code the running application runs.
     */
    private String customize(ILoggingEvent event) {
        JsonLoggingConfig customizer = (JsonLoggingConfig)
                new org.springframework.boot.util.Instantiator<>(
                        JsonLoggingConfig.class, parameters -> { })
                        .instantiateType(JsonLoggingConfig.class);
        JsonWriter<ILoggingEvent> writer = JsonWriter.of(customizer::customize);
        return writer.writeToString(event);
    }

    /**
     * Builds a logging event with the given MDC.
     */
    private ILoggingEvent eventWith(java.util.Map<String, String> mdc) {
        LoggingEvent event = new LoggingEvent();
        event.setLoggerName("json-probe");
        event.setLevel(Level.INFO);
        event.setMessage("a log line");
        event.setThreadName("some-thread");
        event.setTimeStamp(System.currentTimeMillis());
        event.setLoggerContext(loggerContext);
        event.setMDCPropertyMap(mdc);
        return event;
    }
}
