package com.ekyc.worker.common;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.LoggingEvent;
import ch.qos.logback.core.ConsoleAppender;
import ch.qos.logback.core.encoder.Encoder;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

/**
 * Proves the worker really emits one JSON object per line, on stdout, with the correlation
 * ID on every line.
 *
 * <p><strong>WHY THIS IS AN INTEGRATION TEST AND NOT A UNIT TEST.</strong> The thing under
 * test is the WIRING: {@code logging.structured.format.console=logstash} in
 * {@code application.yml} makes Boot swap the console encoder for a
 * {@code StructuredLogEncoder}, and {@code logging.structured.json.context.include=false}
 * stops Boot writing the MDC as well, so the customizer alone owns the context fields.
 * Neither property does anything until Boot's logging system has run against a real
 * environment — a unit test would be asserting on Logback's default configuration, which is
 * not what the worker runs with.
 *
 * <p><strong>WHY THE DATABASE IS HERE BUT NOT THE POINT.</strong> The worker's context
 * needs its ten schema datasources, so a container is required to boot it. The database is
 * a means, not the subject: no assertion in this class touches a table.
 *
 * <p><strong>THE ASSERTION THAT MATTERS.</strong> The formatted JSON line must carry
 * {@code service}, must carry {@code correlationId} on a line written outside a request, and
 * must carry exactly one {@code correlationId} key. A JSON object with two
 * {@code correlationId} keys is not something a log aggregator should have to parse, and it
 * is exactly what happens if Boot's MDC dump and the customizer both write the field.
 */
@SpringBootTest
@Testcontainers
class JsonLoggingIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("ekyc")
            .withUsername("ek_admin")
            .withPassword("ek_admin")
            .withCopyFileToContainer(
                    MountableFile.forClasspathResource("db/test-schema-init.sql"),
                    "/docker-entrypoint-initdb.d/10-test-schemas.sql");

    /**
     * A real broker, because this test boots the WHOLE worker context.
     *
     * <p>The worker's Kafka listener containers are created by the context, and a
     * {@code ConcurrentKafkaListenerContainerFactory} builds its consumers eagerly — it
     * will not start with an unresolvable {@code bootstrap.servers}. The other worker
     * integration tests do not need one because they wire the beans they care about by
     * hand rather than booting the application; this one boots the application, so the
     * broker has to exist.
     *
     * <p>The alternative — pointing at a broker that is not there — fails with
     * "No resolvable bootstrap urls given in bootstrap.servers", which names the
     * symptom rather than the cause, and took a bisect to find.
     */
    @Container
    static final KafkaContainer KAFKA = new KafkaContainer(
            DockerImageName.parse("apache/kafka:3.9.0"))
            .withEnv("KAFKA_LISTENERS", "PLAINTEXT://:9092,BROKER://:9093,CONTROLLER://:9094");

    @DynamicPropertySource
    static void datasourceProperties(DynamicPropertyRegistry registry) {
        registry.add("ekyc.datasources.url", POSTGRES::getJdbcUrl);
        registry.add("ekyc.datasources.password", () -> "ekyc_local_dev");
        registry.add("ekyc.datasources.owner-username", POSTGRES::getUsername);
        registry.add("ekyc.datasources.owner-password", POSTGRES::getPassword);
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.kafka.bootstrap-servers", KAFKA::getBootstrapServers);

        // The idle keeper blocks the ApplicationReadyEvent thread on a latch that is only
        // released at shutdown. That is what keeps the DEPLOYED worker alive, and it is
        // also what would stop this context from ever finishing loading — so the test
        // would hang before a single assertion ran.
        registry.add("ekyc.worker.idle-keeper.enabled", () -> "false");
    }

    private LoggerContext loggerContext;
    private ConsoleAppender<ILoggingEvent> consoleAppender;

    @BeforeEach
    void setUp() {
        loggerContext = (LoggerContext) LoggerFactory.getILoggerFactory();
        consoleAppender = findConsoleAppender(
                loggerContext.getLogger(Logger.ROOT_LOGGER_NAME));
    }

    /**
     * Finds the console appender by TYPE, not by name.
     *
     * <p>The name differs between the two deployables and that is not a mistake: the API is
     * a servlet application and the worker is not, so Boot configures them differently and
     * the API's appender is called {@code CONSOLE} while the worker's is called
     * {@code console}. Looking the appender up by name would have made this test fail on
     * one side or the other — and the failure would have said nothing about the thing being
     * tested.
     */
    private static ConsoleAppender<ILoggingEvent> findConsoleAppender(Logger root) {
        Iterator<ch.qos.logback.core.Appender<ILoggingEvent>> iterator =
                root.iteratorForAppenders();
        while (iterator.hasNext()) {
            ch.qos.logback.core.Appender<ILoggingEvent> appender = iterator.next();
            if (appender instanceof ConsoleAppender<ILoggingEvent> console) {
                return console;
            }
        }
        throw new IllegalStateException(
                "no ConsoleAppender is attached to the root logger — the platform logs to "
                        + "stdout, so there must be one");
    }

    @Test
    @DisplayName("the console encoder is Boot's StructuredLogEncoder, so the line is JSON")
    void theConsoleEncoderIsBootsStructuredLogEncoder() {
        assertThat(consoleAppender).isNotNull();
        assertThat(consoleAppender.getEncoder())
                .isInstanceOf(org.springframework.boot.logging.logback.StructuredLogEncoder.class);
    }

    @Test
    @DisplayName("a line written with NO request behind it still carries a correlationId")
    void aLineWrittenWithNoRequestBehindItStillCarriesACorrelationId() {
        String json = format(eventWith(Map.of()));

        assertThat(json)
                .as("the correlation ID must be on EVERY line — a field that is sometimes "
                        + "present and sometimes absent cannot be queried reliably")
                .contains("\"correlationId\":\"none\"");
    }

    @Test
    @DisplayName("a line written for a request carries THAT request's correlation ID")
    void aLineWrittenForARequestCarriesThatRequestsCorrelationId() {
        String json = format(eventWith(Map.of(CorrelationIdHolder.MDC_KEY, "req-abc-123")));

        assertThat(json).contains("\"correlationId\":\"req-abc-123\"");
    }

    @Test
    @DisplayName("the service member names the WORKER — the two deployables must be tellable apart")
    void theServiceMemberNamesTheWorker() {
        String json = format(eventWith(Map.of()));

        assertThat(json)
                .as("the API and the worker write to the same aggregator; a line that does "
                        + "not say which deployable produced it cannot be attributed")
                .contains("\"service\":\"ekyc-worker\"");
    }

    @Test
    @DisplayName("the request-scoped fields are OMITTED when absent, not written empty")
    void theRequestScopedFieldsAreOmittedWhenAbsent() {
        String json = format(eventWith(Map.of()));

        assertThat(json)
                .as("there is no meaningful \"no value\" for \"which tenant\"; writing an "
                        + "empty string would make a query for an empty tenant match every "
                        + "line written outside a request")
                .doesNotContain("\"clientId\"")
                .doesNotContain("\"traceId\"")
                .doesNotContain("\"event\"");
    }

    @Test
    @DisplayName("the field names appear EXACTLY ONCE in a line — never twice")
    void theFieldNamesAppearExactlyOnceInALine() {
        String json = format(eventWith(Map.of(CorrelationIdHolder.MDC_KEY, "req-abc-123")));

        assertThat(countOccurrences(json, "\"correlationId\""))
                .as("a JSON object with two `correlationId` keys is not something a log "
                        + "aggregator should have to parse")
                .isEqualTo(1);
    }

    /**
     * Builds a logging event with the given MDC.
     */
    private ILoggingEvent eventWith(Map<String, String> mdc) {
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

    /**
     * Formats an event through the console appender's encoder — the exact encoder the
     * platform writes to — and returns the JSON line.
     */
    private String format(ILoggingEvent event) {
        @SuppressWarnings("unchecked")
        Encoder<ILoggingEvent> encoder = (Encoder<ILoggingEvent>) consoleAppender.getEncoder();
        return new String(encoder.encode(event), StandardCharsets.UTF_8);
    }

    /**
     * Counts how many times a literal appears in a string.
     */
    private static int countOccurrences(String haystack, String needle) {
        int count = 0;
        int index = haystack.indexOf(needle);
        while (index >= 0) {
            count++;
            index = haystack.indexOf(needle, index + needle.length());
        }
        return count;
    }
}
