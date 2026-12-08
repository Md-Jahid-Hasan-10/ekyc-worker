package com.ekyc.worker.observability;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import org.springframework.stereotype.Component;

/**
 * Every metric the worker publishes.
 *
 * <p><strong>WHY THIS CLASS EXISTS.</strong> Task 9.13 asks for dashboards that answer
 * real operational questions — consumer lag, dead-letter depth, the outbox backlog, the
 * audit chain's health. A dashboard panel is a PromQL expression against a metric name,
 * and a metric name that nothing publishes is a panel that shows "No data" forever.
 *
 * <p>That is not a cosmetic failure. An empty panel and a broken panel look the same to
 * whoever is on call, and the second one — the one where the number is present and wrong
 * — is far more dangerous. So the meters are created here, in one place, with names that
 * the recording rules and the dashboards are written against.
 *
 * <p><strong>WHY THE NAMES ARE A CONTRACT.</strong> The Prometheus recording rules in
 * {@code ekyc-platform-infra/prometheus/rules/platform.yml} read these exact names, and
 * so do the Grafana dashboards. Changing a name here without changing the rules breaks
 * the dashboards silently. The rules are the other half of this contract, and they live
 * in a different repository, so the names below are the contract's single source of
 * truth.
 *
 * <p><strong>ON THE NAMING CONVENTION.</strong> Micrometer turns a meter named
 * {@code ekyc.outbox.unpublished.rows} into the Prometheus metric
 * {@code ekyc_outbox_unpublished_rows}. The dots become underscores, and the counters
 * get Micrometer's {@code _total} suffix. So the meter name here and the Prometheus name
 * in the rules differ by exactly that transformation — which is deliberate, because it
 * keeps the Java side idiomatic and the PromQL side conventional.
 *
 * <p><strong>ON WHAT IS A GAUGE AND WHAT IS A COUNTER.</strong> A counter only ever goes
 * up, and a gauge can go up or down. Getting this wrong is worse than getting the name
 * wrong: Prometheus's {@code rate()} over a gauge that resets is a different number from
 * the rate over a counter, and the difference is not visible on the panel.
 *
 * <ul>
 *   <li>the outbox backlog is a GAUGE — it goes up when an event is written and down
 *       when it is published;
 *   <li>the dead-letter count is a GAUGE for the same reason;
 *   <li>the audit events written is a COUNTER — the total only grows;
 *   <li>the consumer lag is a GAUGE — it goes up and down as the worker catches up.
 * </ul>
 */
@Component
public class WorkerMetrics {

    /**
     * The outbox rows that are written but not yet published.
     *
     * <p>The number is read from the database by a scheduled job and pushed in here as a
     * gauge's value. It is a GAUGE and not a counter because a published row leaves the
     * backlog — the count goes down as well as up, and a counter cannot express that.
     *
     * <p><strong>Why it is pushed rather than polled.</strong> Micrometer's gauge
     * callbacks run when Prometheus scrapes, which would put a database query in the
     * scrape path: a slow query would then make the scrape time out, and a scrape that
     * times out takes the whole target down, not just this one series. A scheduled job
     * that reads the count and pushes it in keeps the database work off the scrape path.
     */
    private final AtomicLong outboxUnpublishedRows = new AtomicLong();

    /**
     * The age, in seconds, of the OLDEST unpublished outbox row.
     *
     * <p>This is the number that says a customer is waiting on an event that has not
     * gone out. The row COUNT can look small while one row sits there for an hour, and
     * a count is the wrong signal for "is something stuck" — it is the right signal for
     * "is the publisher keeping up".
     */
    private final AtomicLong outboxOldestUnpublishedAgeSeconds = new AtomicLong();

    /**
     * The depth of each domain's dead-letter topic.
     *
     * <p>Keyed by the ORIGINAL topic, without the {@code .dlt} suffix — so the label
     * reads {@code document.uploaded}, not {@code document.uploaded.dlt}. The label is
     * the thing an operator searches for, and the domain is what the rules group by.
     */
    private final java.util.Map<String, AtomicLong> dltDepth = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * How many messages have been dead-lettered, per domain, in total.
     */
    private final java.util.Map<String, Counter> dltMessages = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * How many audit events have been written, per tenant.
     */
    private final java.util.Map<String, Counter> auditEventsWritten = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * The audit chain's verification result: 1 when it verified, 0 when it did not.
     *
     * <p>A gauge and not a counter, because the question is "is the chain intact RIGHT
     * NOW" and a counter cannot answer it. A broken chain is the worst state this
     * platform can be in: the trail is supposed to be tamper-evident, and a broken chain
     * means either tampering or a bug, and both need a human.
     *
     * <p><strong>IT STARTS AT 0, AND THAT IS THE POINT.</strong> Before the first
     * verification runs, the chain has NOT been verified, and the gauge must say so.
     *
     * <p>This used to start at 1 — "verified" — and that was a real defect, not a
     * default. The alert rule reads {@code ekyc:audit_chain_verified == 0}, so a gauge
     * that started at 1 could only ever fire if something actively wrote a 0 to it, and
     * nothing did: the verification code had no caller. A guard that can never fire is
     * not a guard, and this one guarded the platform's single most important compliance
     * claim — that the audit trail is intact.
     *
     * <p>Starting at 0 means the alert fires until the first verification succeeds,
     * which is the honest state: the chain is unproven. The job that verifies it
     * ({@link com.ekyc.worker.audit.AuditChainVerificationJob}) is what turns it to 1.
     */
    private final AtomicLong auditChainVerified = new AtomicLong();

    /**
     * The number of messages a consumer retried, per topic.
     *
     * <p>The retry rate is what separates a transient blip from a genuinely broken
     * message. A message that fails once and then succeeds is noise; a message that
     * fails three times is heading for the dead-letter topic.
     */
    private final java.util.Map<String, Counter> consumerRetries = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * The number of outbox rows published, per topic and outcome.
     *
     * <p>One counter with an {@code outcome} LABEL rather than two separate counters.
     * One counter answers "how many failed", "how many succeeded" and "what is the
     * total" with three queries over one series; two counters answer the first two
     * and leave the third to be computed by summing, which is how the two numbers
     * drift apart.
     *
     * <p>The topic is a label because the platform has one outbox per topic, and the
     * question "is document.uploaded failing while audit.event is fine" is exactly
     * the question the "THE WORKER" dashboard exists to answer.
     */
    private final java.util.Map<String, java.util.Map<String, Counter>> outboxPublish =
            new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * The registry. Everything above is registered against it.
     */
    private final MeterRegistry registry;

    /**
     * Creates the metrics and registers the gauges.
     *
     * <p>The gauges are registered HERE, in the constructor, rather than at the call
     * site that updates them. A gauge that is registered lazily — on first update — does
     * not exist until something happens, so the dashboard shows "No data" for a system
     * that is working perfectly. Registering up front means the series is present with
     * its zero value from the moment the worker starts.
     */
    public WorkerMetrics(MeterRegistry registry) {
        this.registry = registry;

        Gauge.builder("ekyc.outbox.unpublished.rows", outboxUnpublishedRows, AtomicLong::get)
                .description("Outbox rows that are written but not yet published.")
                .register(registry);

        Gauge.builder("ekyc.outbox.oldest.unpublished.age.seconds", outboxOldestUnpublishedAgeSeconds,
                        AtomicLong::get)
                .description("The age in seconds of the oldest unpublished outbox row.")
                .register(registry);

        Gauge.builder("ekyc.audit.chain.verified", auditChainVerified, AtomicLong::get)
                .description("1 when the audit hash chain verified, 0 when it did not.")
                .register(registry);

        // The domain-keyed gauges cannot all be registered up front, because the set of
        // domains is not known until a message is dead-lettered. They are registered on
        // first use — see dltDepthGauge — and that is acceptable for them specifically
        // because a domain with no dead letters is a domain with nothing to report.
    }

    /**
     * The registry, for the code that needs to register its own meters.
     */
    public MeterRegistry registry() {
        return registry;
    }

    // -- The outbox ---------------------------------------------------------------

    /**
     * Sets the number of unpublished outbox rows.
     */
    public void setOutboxUnpublishedRows(long rows) {
        outboxUnpublishedRows.set(rows);
    }

    /**
     * Sets the age of the oldest unpublished outbox row, in seconds.
     */
    public void setOutboxOldestUnpublishedAgeSeconds(long seconds) {
        outboxOldestUnpublishedAgeSeconds.set(seconds);
    }

    // -- The dead letters ---------------------------------------------------------

    /**
     * Records that a message was dead-lettered.
     *
     * <p>The counter is cumulative for the life of the process. A counter that resets on
     * restart is a counter whose {@code increase()} is wrong across the restart — which
     * is why the dead-letter ALERT uses {@code increase(...)} rather than a raw value.
     *
     * @param domain the ORIGINAL topic, without the {@code .dlt} suffix
     */
    public void recordDeadLetter(String domain) {
        dltMessages
                .computeIfAbsent(domain, this::dltCounter)
                .increment();
    }

    /**
     * The counter of dead-lettered messages for a domain.
     */
    private Counter dltCounter(String domain) {
        return Counter.builder("ekyc.dlt.messages")
                .description("Messages that were dead-lettered after their retries were exhausted.")
                .tag("domain", domain)
                .register(registry);
    }

    /**
     * The gauge of dead-letter depth for a domain.
     */
    private AtomicLong dltDepthGauge(String domain) {
        return dltDepth.computeIfAbsent(domain, d -> {
            AtomicLong holder = new AtomicLong();
            Gauge.builder("ekyc.dlt.depth", holder, AtomicLong::get)
                    .description("The depth of this domain's dead-letter topic.")
                    .tag("domain", d)
                    .register(registry);
            return holder;
        });
    }

    /**
     * Sets the depth of a domain's dead-letter topic.
     */
    public void setDltDepth(String domain, long depth) {
        dltDepthGauge(domain).set(depth);
    }

    // -- The audit trail ----------------------------------------------------------

    /**
     * Records that an audit event was written.
     *
     * @param tenant the tenant whose chain the event was appended to
     */
    public void recordAuditEventWritten(String tenant) {
        auditEventsWritten
                .computeIfAbsent(tenant, t -> Counter.builder("ekyc.audit.events.written")
                        .description("Audit events appended to this tenant's hash chain.")
                        .tag("tenant", t)
                        .register(registry))
                .increment();
    }

    /**
     * Records the result of an audit chain verification.
     *
     * @param verified whether the chain verified
     */
    public void setAuditChainVerified(boolean verified) {
        auditChainVerified.set(verified ? 1 : 0);
    }

    // -- The outbox's publish outcomes ---------------------------------------------

    /**
     * Records one outbox publish outcome.
     *
     * @param topic   the topic the row was destined for
     * @param outcome {@code published} or {@code failed}
     */
    public void recordOutboxPublish(String topic, String outcome) {
        outboxPublish
                .computeIfAbsent(topic, t -> new java.util.concurrent.ConcurrentHashMap<>())
                .computeIfAbsent(outcome, o -> Counter.builder("ekyc.outbox.publish")
                        .description("Outbox rows published, and the ones that failed to publish.")
                        .tag("topic", topic)
                        .tag("outcome", o)
                        .register(registry))
                .increment();
    }

    // -- The consumers ------------------------------------------------------------

    /**
     * Records that a consumer retried a message.
     *
     * @param topic the topic the message came from
     */
    public void recordConsumerRetry(String topic) {
        consumerRetries
                .computeIfAbsent(topic, t -> Counter.builder("ekyc.consumer.retries")
                        .description("Messages a consumer retried before processing them.")
                        .tag("topic", t)
                        .register(registry))
                .increment();
    }

    /**
     * Times a unit of work and records it.
     *
     * <p>A timer, because the question a duration answers — "how long did this take" —
     * is not answerable by a counter, and the platform's step-duration panels need the
     * histogram, not just the average.
     *
     * @param name the meter's name, without the {@code ekyc.} prefix
     * @param tags the labels
     * @param work the work to time
     * @param <T> the work's result type
     * @return whatever the work returned
     */
    public <T> T time(String name, java.util.Map<String, String> tags, Supplier<T> work) {
        return Timer.builder("ekyc." + name)
                .tags(toTags(tags))
                .register(registry)
                .record(work);
    }

    /**
     * Times a unit of work and records it, for work that returns nothing.
     */
    public void time(String name, java.util.Map<String, String> tags, Runnable work) {
        Timer.builder("ekyc." + name)
                .tags(toTags(tags))
                .register(registry)
                .record(work);
    }

    /**
     * Turns a map of labels into Micrometer's {@link io.micrometer.core.instrument.Tag}s.
     *
     * <p>Micrometer's builder takes a varargs of {@code String...} pairs or an
     * {@code Iterable<Tag>} — not a {@code Map}. The map is the nicer shape at the call
     * site, so it is converted here.
     *
     * <p>The iteration order is sorted, so the same map always produces the same tag
     * list. Micrometer's own tag ordering is a set, so this does not change the metric,
     * but it means a test that compares two meters does not depend on {@code HashMap}'s
     * iteration order.
     */
    private static java.util.List<io.micrometer.core.instrument.Tag> toTags(
            java.util.Map<String, String> tags) {
        if (tags == null || tags.isEmpty()) {
            return java.util.List.of();
        }
        return tags.entrySet().stream()
                .sorted(java.util.Map.Entry.comparingByKey())
                .map(entry -> io.micrometer.core.instrument.Tag.of(entry.getKey(), entry.getValue()))
                .collect(java.util.stream.Collectors.toList());
    }
}
