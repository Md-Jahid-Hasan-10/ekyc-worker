package com.ekyc.worker.observability;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

/**
 * The Prometheus scrape endpoint.
 *
 * <p><strong>WHY THIS TEST EXISTS.</strong> Before the endpoint existed, the worker's own
 * {@code ekyc_*} metrics reached Prometheus through the Prometheus JMX exporter java agent
 * — and never arrived. A live scrape of the running worker on port 9404 returned 49 metric
 * families and ZERO {@code ekyc_*} series: only {@code jvm_*}, {@code process_*} and
 * {@code kafka_*}. Every dashboard panel that read a platform metric showed "No data" and
 * every alert that read one could never fire.
 *
 * <p>The cause was structural. Micrometer's JMX registry flattens a tagged meter into one
 * MBean NAME ({@code ekycDltMessages.domain.document}), and the JMX exporter cannot turn
 * text baked into a name back into a label. It can rename the metric; it cannot
 * reconstruct {@code domain="document"}. The rule needs
 * {@code ekyc_dlt_messages_total{domain="document"}} and the JMX route can only ever
 * produce {@code ekyc_ekycDltMessages_domain_document}.
 *
 * <p><strong>WHY THIS TEST TALKS HTTP RATHER THAN CALLING A METHOD.</strong> The defect
 * was not in the registry — the registry has always produced the right names. The defect
 * was that nothing served them over the wire. A test that called
 * {@code registry.scrape()} would have passed before the fix existed, and proved nothing
 * about the thing that was broken. So this test starts the real HTTP server, makes a real
 * request, and asserts on the bytes Prometheus would receive.
 *
 * <p><strong>THE CONTROL CASE.</strong> The assertion that matters is the one at the
 * bottom: a LABELLED series. {@code ekyc_dlt_messages_total{domain="..."}} is the shape
 * that only one of the two mechanisms can produce — the Prometheus registry keeps tags
 * structured and emits them as labels, while the JMX route folds them into the metric
 * name. A test that merely asserted the metric name was present could not tell the two
 * apart.
 */
class PrometheusMetricsEndpointTest {

    private PrometheusMeterRegistry registry;
    private WorkerMetrics metrics;
    private PrometheusMetricsEndpoint endpoint;
    private int port;

    @BeforeEach
    void setUp() {
        registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        metrics = new WorkerMetrics(registry);

        // Port 0 asks the OS for an ephemeral port, so the test never collides with a
        // running worker or with another test, and needs no network.
        endpoint = new PrometheusMetricsEndpoint(providerOf(registry), 0);
        endpoint.afterSingletonsInstantiated();
        port = portOf(endpoint);
    }

    @AfterEach
    void tearDown() {
        endpoint.destroy();
    }

    @Test
    @DisplayName("GET /metrics returns the Prometheus text exposition format")
    void servesThePrometheusTextFormat() throws IOException {
        HttpURLConnection connection = open("/metrics");

        assertThat(connection.getResponseCode()).isEqualTo(200);
        assertThat(connection.getHeaderField("Content-Type"))
                .as("Prometheus's scraper rejects a response without this exact media type")
                .isEqualTo("text/plain; version=0.0.4; charset=utf-8");

        String body = read(connection);

        // The format itself: a TYPE line and a sample line.
        assertThat(body).contains("# TYPE ekyc_outbox_unpublished_rows gauge");
        assertThat(body).contains("ekyc_outbox_unpublished_rows");
    }

    @Test
    @DisplayName("every metric the recording rules read is served")
    void servesEveryNameTheRecordingRulesRead() throws IOException {
        metrics.setOutboxUnpublishedRows(1);
        metrics.setOutboxOldestUnpublishedAgeSeconds(1);
        metrics.recordDeadLetter("audit.event");
        metrics.setDltDepth("audit.event", 1);
        metrics.recordAuditEventWritten("tenant-a");
        metrics.recordConsumerRetry("audit.event");
        metrics.recordOutboxPublish("document.uploaded", "published");

        String body = read(open("/metrics"));

        // The names the recording rules in ekyc-platform-infra read.
        assertThat(body).contains("ekyc_outbox_unpublished_rows");
        assertThat(body).contains("ekyc_outbox_oldest_unpublished_age_seconds");
        assertThat(body).contains("ekyc_dlt_messages_total");
        assertThat(body).contains("ekyc_dlt_depth");
        assertThat(body).contains("ekyc_audit_events_written_total");
        assertThat(body).contains("ekyc_audit_chain_verified");
        assertThat(body).contains("ekyc_consumer_retries_total");
        assertThat(body).contains("ekyc_outbox_publish_total");
    }

    @Test
    @DisplayName("the served series carry their labels")
    void servesLabelledSeries() throws IOException {
        // THE CONTROL CASE. This is the assertion that only one mechanism can satisfy.
        //
        // The Prometheus registry keeps the tag as structured data and emits it as a
        // label. The JMX route folds the tag into the metric NAME and emits no label at
        // all, so it produces "ekyc_ekycDltMessages_domain_document" and can never
        // produce the line below.
        metrics.recordDeadLetter("document.uploaded");
        metrics.recordDeadLetter("document.uploaded");

        String body = read(open("/metrics"));

        assertThat(body)
                .as("the tag must arrive as a LABEL, not folded into the metric name")
                .contains("ekyc_dlt_messages_total{domain=\"document.uploaded\"}");
        assertThat(body)
                .as("the JMX route's flattened form must not be what is served")
                .doesNotContain("ekyc_ekycDltMessages_domain_document");
    }

    @Test
    @DisplayName("a path that is not /metrics is a 404")
    void unknownPathIsNotFound() throws IOException {
        HttpURLConnection connection = open("/not-metrics");

        assertThat(connection.getResponseCode()).isEqualTo(404);
    }

    @Test
    @DisplayName("a method that is not GET is a 405")
    void nonGetIsNotAllowed() throws IOException {
        HttpURLConnection connection = open("/metrics");
        connection.setRequestMethod("POST");

        assertThat(connection.getResponseCode()).isEqualTo(405);
    }

    private HttpURLConnection open(String path) throws IOException {
        HttpURLConnection connection =
                (HttpURLConnection) URI.create("http://127.0.0.1:" + port + path).toURL().openConnection();
        connection.setConnectTimeout(5_000);
        connection.setReadTimeout(5_000);
        return connection;
    }

    private static String read(HttpURLConnection connection) throws IOException {
        try (var in = connection.getInputStream()) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @Test
    @DisplayName("no Prometheus registry means the endpoint does not start")
    void withoutARegistryTheEndpointDoesNotStart() {
        // The Prometheus registry only exists when Boot's Prometheus export is enabled,
        // and that is a property rather than a guarantee. A context with it switched off
        // must not fail to start: the worker still has messages to consume.
        PrometheusMetricsEndpoint withoutRegistry =
                new PrometheusMetricsEndpoint(providerOf(null), 0);

        withoutRegistry.afterSingletonsInstantiated();

        assertThat(withoutRegistry.boundPort())
                .as("the endpoint must not bind a port with nothing to serve")
                .isEqualTo(-1);
    }

    /**
     * The port the server actually bound.
     *
     * <p>The endpoint was constructed with port 0, which asks the OS for a free port, so
     * the bound port is only knowable from the server. This reads it through the server's
     * own address rather than hard-coding one, which is what lets the test run anywhere.
     */
    private static int portOf(PrometheusMetricsEndpoint endpoint) {
        return endpoint.boundPort();
    }

    /**
     * An {@link ObjectProvider} that always yields the given registry.
     *
     * <p>The endpoint takes the registry optionally, because the Prometheus registry only
     * exists when Boot's Prometheus export is enabled. A provider stands in for the
     * container's own resolution without needing a Spring context.
     */
    private static ObjectProvider<PrometheusMeterRegistry> providerOf(
            PrometheusMeterRegistry registry) {
        return new ObjectProvider<>() {
            @Override
            public PrometheusMeterRegistry getObject() {
                return registry;
            }

            @Override
            public PrometheusMeterRegistry getObject(Object... args) {
                return registry;
            }

            @Override
            public PrometheusMeterRegistry getIfAvailable() {
                return registry;
            }

            @Override
            public PrometheusMeterRegistry getIfUnique() {
                return registry;
            }
        };
    }
}
