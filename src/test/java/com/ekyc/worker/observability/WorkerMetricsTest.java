package com.ekyc.worker.observability;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The worker's metrics, and their names.
 *
 * <p><strong>WHY THIS TEST EXISTS.</strong> The Prometheus recording rules live in
 * ANOTHER REPOSITORY — {@code ekyc-platform-infra/prometheus/rules/platform.yml} — and
 * the Grafana dashboards live in that repository too. They read these metric names.
 *
 * <p>That makes the metric names a CONTRACT across two repositories, and a contract with
 * no test on either side is a contract that decays. A rename in {@link WorkerMetrics}
 * compiles, passes every test in this repository, and then silently empties a dashboard
 * panel in the other one. The panel shows "No data", which looks exactly like a system
 * with nothing happening — and the failure is discovered by a customer, not by a test.
 *
 * <p>So the names are asserted HERE, against the names the rules use. If the two ever
 * diverge, this test fails at the point of the rename rather than at the point of the
 * outage.
 *
 * <p><strong>ON WHY THE GAUGES MUST EXIST BEFORE ANYTHING HAPPENS.</strong> A gauge
 * registered lazily — on its first update — does not exist until something updates it.
 * A dashboard reading it then shows "No data" for a system that is working perfectly.
 * The first test below is about exactly that: the meters must be present, with their
 * zero values, from the moment the worker starts.
 */
class WorkerMetricsTest {

    /**
     * The PROMETHEUS registry, not the simple one.
     *
     * <p>The recording rules and the dashboards read PROMETHEUS metric names — the
     * dotted meter name with the dots turned into underscores, and the {@code _total}
     * suffix Micrometer adds to counters. The {@link SimpleMeterRegistry} keeps the
     * dotted name and adds no suffix, so a test written against it would assert names
     * that Prometheus never sees.
     *
     * <p>And the assertion is made against the SCRAPED text, not against the registry's
     * lookup API: the registry speaks meter names (the dotted form), and the Prometheus
     * form is what the scrape produces and the rules are written against. Asserting
     * against {@code registry.find("ekyc_outbox_unpublished_rows")} would pass nothing
     * and fail everything.
     *
     * <p>Using the real registry also means the test fails if the worker is ever built
     * without {@code micrometer-registry-prometheus} — which would leave the dashboards
     * reading names that nothing publishes.
     */
    private PrometheusMeterRegistry registry;

    private WorkerMetrics metrics;

    @BeforeEach
    void setUp() {
        registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        metrics = new WorkerMetrics(registry);
    }

    @Test
    @DisplayName("the gauges exist before anything is recorded")
    void gaugesExistFromTheStart() {
        // The outbox backlog.
        assertThat(registry.find("ekyc.outbox.unpublished.rows").gauge())
                .as("the outbox backlog gauge must be registered up front, not on first use")
                .isNotNull();
        assertThat(registry.get("ekyc.outbox.unpublished.rows").gauge().value())
                .isZero();

        // The oldest unpublished row's age.
        assertThat(registry.find("ekyc.outbox.oldest.unpublished.age.seconds").gauge())
                .as("the oldest-unpublished-age gauge must be registered up front")
                .isNotNull();

        // The audit chain's verification result.
        assertThat(registry.find("ekyc.audit.chain.verified").gauge())
                .as("the audit chain gauge must be registered up front")
                .isNotNull();
        assertThat(registry.get("ekyc.audit.chain.verified").gauge().value())
                .as("a chain that has NOT been verified yet must read as NOT verified — the "
                        + "gauge starts at 0, so the alert can fire before the first "
                        + "verification proves anything")
                .isZero();
    }

    @Test
    @DisplayName("the outbox backlog is published under the name the rules read")
    void outboxBacklogIsPublished() {
        metrics.setOutboxUnpublishedRows(42);
        metrics.setOutboxOldestUnpublishedAgeSeconds(300);

        assertThat(registry.get("ekyc.outbox.unpublished.rows").gauge().value()).isEqualTo(42.0);
        assertThat(registry.get("ekyc.outbox.oldest.unpublished.age.seconds").gauge().value())
                .isEqualTo(300.0);
    }

    @Test
    @DisplayName("the dead-letter counter carries the domain label")
    void deadLetterCounterCarriesTheDomain() {
        metrics.recordDeadLetter("document.uploaded");
        metrics.recordDeadLetter("document.uploaded");
        metrics.recordDeadLetter("audit.event");

        assertThat(registry.get("ekyc.dlt.messages").tag("domain", "document.uploaded").counter().count())
                .isEqualTo(2.0);
        assertThat(registry.get("ekyc.dlt.messages").tag("domain", "audit.event").counter().count())
                .isEqualTo(1.0);
    }

    @Test
    @DisplayName("the dead-letter depth is a gauge, because it goes down when a message is replayed")
    void deadLetterDepthIsAGauge() {
        metrics.setDltDepth("document.uploaded", 5);
        assertThat(registry.get("ekyc.dlt.depth").tag("domain", "document.uploaded").gauge().value())
                .isEqualTo(5.0);

        // A replayed message leaves the topic. A counter could not express this.
        metrics.setDltDepth("document.uploaded", 2);
        assertThat(registry.get("ekyc.dlt.depth").tag("domain", "document.uploaded").gauge().value())
                .isEqualTo(2.0);
    }

    @Test
    @DisplayName("a broken audit chain reads as zero")
    void brokenAuditChainReadsAsZero() {
        metrics.setAuditChainVerified(false);
        assertThat(registry.get("ekyc.audit.chain.verified").gauge().value()).isZero();

        metrics.setAuditChainVerified(true);
        assertThat(registry.get("ekyc.audit.chain.verified").gauge().value()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("the audit counter carries the tenant label")
    void auditCounterCarriesTheTenant() {
        metrics.recordAuditEventWritten("tenant-a");
        metrics.recordAuditEventWritten("tenant-a");
        metrics.recordAuditEventWritten("tenant-b");

        assertThat(registry.get("ekyc.audit.events.written").tag("tenant", "tenant-a").counter().count())
                .isEqualTo(2.0);
        assertThat(registry.get("ekyc.audit.events.written").tag("tenant", "tenant-b").counter().count())
                .isEqualTo(1.0);
    }

    @Test
    @DisplayName("a timed operation is recorded as a timer with its labels")
    void timedOperationIsRecorded() {
        String result = metrics.time("worker.publish", Map.of("topic", "document.uploaded"), () -> "done");

        assertThat(result).isEqualTo("done");

        var timer = registry.get("ekyc.worker.publish").tag("topic", "document.uploaded").timer();
        assertThat(timer.count()).isEqualTo(1);
    }

    @Test
    @DisplayName("the publish counter carries the topic and the outcome")
    void publishCounterCarriesTopicAndOutcome() {
        metrics.recordOutboxPublish("document.uploaded", "published");
        metrics.recordOutboxPublish("document.uploaded", "published");
        metrics.recordOutboxPublish("document.uploaded", "failed");
        metrics.recordOutboxPublish("audit.event", "published");

        assertThat(registry.get("ekyc.outbox.publish")
                        .tag("topic", "document.uploaded")
                        .tag("outcome", "published")
                        .counter()
                        .count())
                .isEqualTo(2.0);
        assertThat(registry.get("ekyc.outbox.publish")
                        .tag("topic", "document.uploaded")
                        .tag("outcome", "failed")
                        .counter()
                        .count())
                .isEqualTo(1.0);
        assertThat(registry.get("ekyc.outbox.publish")
                        .tag("topic", "audit.event")
                        .tag("outcome", "published")
                        .counter()
                        .count())
                .isEqualTo(1.0);
    }

    /**
     * The names the recording rules and the dashboards read.
     *
     * <p><strong>THIS LIST IS THE CROSS-REPOSITORY CONTRACT.</strong> Every name here
     * appears in {@code ekyc-platform-infra/prometheus/rules/platform.yml} and in the
     * Grafana dashboards. If a name is changed here, it must be changed there — and
     * this test is what makes the second half impossible to forget.
     *
     * <p>The names are written in the METRIC form — dots replaced by underscores — which
     * is what Micrometer's Prometheus registry produces from the dotted meter name.
     */
    @Test
    @DisplayName("every meter the rules read is published under the name the rules use")
    void meterNamesMatchTheRecordingRules() {
        metrics.setOutboxUnpublishedRows(1);
        metrics.setOutboxOldestUnpublishedAgeSeconds(1);
        metrics.recordDeadLetter("audit.event");
        metrics.setDltDepth("audit.event", 1);
        metrics.recordAuditEventWritten("tenant-a");
        metrics.recordConsumerRetry("audit.event");
        metrics.recordOutboxPublish("document.uploaded", "published");
        metrics.recordOutboxPublish("document.uploaded", "failed");

        // The names the recording rules in the platform infra repo read.
        assertThat(scrapeHasType("ekyc_outbox_unpublished_rows")).isTrue();
        assertThat(scrapeHasType("ekyc_outbox_oldest_unpublished_age_seconds")).isTrue();
        assertThat(scrapeHasType("ekyc_dlt_messages_total")).isTrue();
        assertThat(scrapeHasType("ekyc_dlt_depth")).isTrue();
        assertThat(scrapeHasType("ekyc_audit_events_written_total")).isTrue();
        assertThat(scrapeHasType("ekyc_audit_chain_verified")).isTrue();
        assertThat(scrapeHasType("ekyc_consumer_retries_total")).isTrue();
        assertThat(scrapeHasType("ekyc_outbox_publish_total")).isTrue();
    }

    /**
     * Whether the SCRAPED output declares the given Prometheus metric name.
     *
     * <p><strong>WHY THE SCRAPE TEXT AND NOT {@code registry.find(...)}.</strong> The
     * registry's own lookup API works in METER names — the dotted form — because that is
     * what the meter is called in Java. The rename to underscores, and the {@code _total}
     * suffix Micrometer adds to counters, happen during the Prometheus scrape. So
     * {@code registry.find("ekyc_outbox_unpublished_rows")} finds nothing even when the
     * metric is published correctly, and a test written that way would assert the wrong
     * thing entirely.
     *
     * <p>The scrape text is what Prometheus actually receives, so it is what the rules
     * have to be written against — and it is what this test checks.
     *
     * @param name the Prometheus metric name
     * @return true if the scrape declares a type for that name
     */
    private boolean scrapeHasType(String name) {
        return registry.scrape()
                .lines()
                .anyMatch(line -> line.equals("# TYPE " + name + " gauge")
                        || line.equals("# TYPE " + name + " counter"));
    }
}
