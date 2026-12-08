package com.ekyc.worker.observability;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Serves the worker's Prometheus scrape endpoint.
 *
 * <p><strong>WHY THIS CLASS EXISTS.</strong> The worker registers its platform meters in
 * {@link WorkerMetrics} under names that the Prometheus recording rules and the Grafana
 * dashboards are written against — {@code ekyc_outbox_unpublished_rows},
 * {@code ekyc_dlt_depth{domain=...}}, {@code ekyc_audit_events_written_total{tenant=...}}.
 * Before this class existed, NONE of those names ever reached Prometheus. Every panel that
 * read one showed "No data" forever, and every alert that read one could never fire.
 *
 * <p><strong>WHY THE JMX EXPORTER COULD NOT CARRY THEM.</strong> The worker already
 * exports its JVM and Kafka metrics through the Prometheus JMX exporter java agent on port
 * 9404, and it was tempting to think the application's own meters would ride the same
 * route. They do not, and the reason is structural rather than a configuration mistake.
 *
 * <p>Micrometer's JMX registry flattens a meter into a single MBean name: the meter
 * {@code ekyc.dlt.messages} tagged {@code domain=document} becomes the MBean
 * {@code metrics:name=ekycDltMessages.domain.document,type=meters}. The JMX exporter's
 * match string is {@code domain<key-properties, attribute>}, so a rule CAN rename that
 * MBean — but the tag values are baked into the NAME as text, and the exporter has no way
 * to turn {@code .domain.document} back into a {@code domain="document"} label. It also
 * cannot snake_case a captured group: {@code attrNameSnakeCase} applies to the attribute,
 * not to the captured meter name.
 *
 * <p>The measured consequence is that the JMX route can only ever produce
 * {@code ekyc_ekycDltMessages_domain_document} — a high-cardinality metric NAME with no
 * labels at all — while the recording rule reads
 * {@code ekyc_dlt_messages_total{domain="document"}}. Those are not reconcilable by
 * renaming; they are different metrics. A live scrape of the running worker on 9404
 * returned 49 metric families and ZERO {@code ekyc_*} series.
 *
 * <p>The Prometheus registry, by contrast, holds the meter name and its tags as
 * STRUCTURED DATA and renders them on scrape:
 *
 * <pre>
 * ekyc_dlt_messages_total{domain="document"} 1.0
 * ekyc_outbox_unpublished_rows 42.0
 * </pre>
 *
 * which is exactly what the rules read. So the fix is to serve that registry's own scrape
 * text over HTTP.
 *
 * <p><strong>WHY THIS IS NOT A WEB APPLICATION.</strong> The worker's POM states plainly
 * that it is not one: adding {@code spring-boot-starter-web} would silently turn the
 * worker into a second API server. This class does not do that. It is the JDK's own
 * {@link HttpServer} — a plain socket listener, no servlet container — with exactly one
 * read-only {@code GET /metrics} that returns the registry's own scrape text. There is no
 * Spring MVC, no actuator web endpoint, no security filter chain, no JSON, and no business
 * logic reachable over HTTP.
 *
 * <p><strong>WHY 9405 AND NOT 9404.</strong> 9404 belongs to the JMX exporter, and the
 * JMX exporter keeps it because it is the only route for the KAFKA CLIENT's own MBeans
 * (Micrometer does not re-export those, and they are working today). The two coexist: the
 * exporter keeps 9404 for the Kafka metrics, this endpoint takes 9405 for the platform's
 * own meters, and Prometheus scrapes both under the same job. The Kafka path is therefore
 * untouched by this change.
 *
 * <p><strong>WHY {@code afterSingletonsInstantiated}.}</strong> The obvious lifecycle hooks
 * are both wrong here, and both were measured rather than assumed:
 * {@code @PostConstruct} fires before the gauges are registered (0 meters at that point),
 * and {@code @EventListener(ApplicationReadyEvent.class)} never fired at all in this worker.
 * {@code afterSingletonsInstantiated()} runs once every singleton exists, so both the
 * registry and {@link WorkerMetrics} are in place.
 *
 * <p><strong>WHY THE CLASS IS NAMED THIS.</strong> The obvious name — {@code
 * MetricsEndpoint} — is already taken. Spring Boot's actuator auto-configuration
 * registers a bean of exactly that name
 * ({@code MetricsEndpointAutoConfiguration.metricsEndpoint}), and a component whose
 * simple name collides with it fails the context at startup with
 * {@code BeanDefinitionOverrideException}. That failure was measured on the running
 * worker, not predicted. The {@code Prometheus} prefix is what makes the two
 * distinguishable.
 *
 * <p><strong>WHY THE REGISTRY IS INJECTED OPTIONALLY.</strong> The Prometheus registry
 * only exists when Boot's Prometheus export is enabled, and that is a property, not a
 * guarantee — a context that switches it off has no {@code PrometheusMeterRegistry} bean
 * at all. Making this bean a hard dependency on that registry would take the whole
 * worker down over a metrics endpoint: the worker still has messages to consume and audit
 * rows to write. So the registry is resolved optionally and the endpoint simply does not
 * start when it is absent. This was measured, not assumed — the integration test
 * {@code JsonLoggingIT} boots the whole context with the Prometheus export switched off
 * and failed with {@code UnsatisfiedDependencyException} until this was changed.
 */
@Component
public class PrometheusMetricsEndpoint implements SmartInitializingSingleton, DisposableBean {

    /**
     * The Prometheus text exposition format's content type.
     *
     * <p>Prometheus's own scraper requires this exact media type, version and charset.
     * A response without it is rejected by the scraper even when the body is perfect
     * text, so the header is part of the contract rather than decoration.
     */
    private static final String CONTENT_TYPE = "text/plain; version=0.0.4; charset=utf-8";

    private final PrometheusMeterRegistry registry;
    private final int port;
    private HttpServer server;

    /**
     * @param registryProvider the registry whose scrape text is served
     * @param port the port to listen on; {@code 0} asks the OS for an ephemeral port and
     *     a negative value disables the endpoint
     */
    public PrometheusMetricsEndpoint(ObjectProvider<PrometheusMeterRegistry> registryProvider,
                                     @Value("${ekyc.metrics.port:9405}") int port) {
        this.registry = registryProvider.getIfAvailable();
        this.port = port;
    }

    @Override
    public void afterSingletonsInstantiated() {
        if (port < 0) {
            return;
        }
        if (registry == null) {
            // The Prometheus registry is absent (its export is switched off, or the
            // micrometer-registry-prometheus dependency is missing). The endpoint has
            // nothing to serve, so it does not start. Failing the whole worker context
            // over a metrics endpoint would be the wrong trade: the worker still has
            // messages to consume and audit rows to write.
            return;
        }
        try {
            // Bind 0.0.0.0, not loopback: Prometheus scrapes the worker by service name
            // over the compose network, so the container must be reachable on all
            // interfaces. A loopback bind would work in a unit test and fail in the
            // deployment it was written for.
            server = HttpServer.create(new InetSocketAddress("0.0.0.0", port), 0);
            server.createContext("/metrics", this::handleMetrics);
            server.start();
        } catch (IOException e) {
            throw new IllegalStateException(
                    "could not start the Prometheus metrics endpoint on port " + port, e);
        }
    }

    private void handleMetrics(HttpExchange exchange) throws IOException {
        if (!"GET".equals(exchange.getRequestMethod())) {
            exchange.sendResponseHeaders(405, -1);
            exchange.close();
            return;
        }
        byte[] body = registry.scrape().getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", CONTENT_TYPE);
        exchange.sendResponseHeaders(200, body.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(body);
        }
    }

    @Override
    public void destroy() {
        if (server != null) {
            server.stop(0);
        }
    }

    /**
     * The port the server is actually listening on.
     *
     * <p>When the configured port is 0 the OS picks a free one, which is only knowable
     * from the bound server. A test needs it to make a real request, and reading it from
     * here is what lets the test run without a hard-coded port.
     *
     * @return the bound port, or {@code -1} if the endpoint is not running
     */
    int boundPort() {
        return server == null ? -1 : server.getAddress().getPort();
    }
}
