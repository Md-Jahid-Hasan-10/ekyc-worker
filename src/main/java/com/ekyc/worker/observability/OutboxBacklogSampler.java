package com.ekyc.worker.observability;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Samples the outbox's backlog and publishes it as gauges.
 *
 * <p><strong>WHY A SAMPLER AND NOT A GAUGE CALLBACK.</strong> Micrometer's gauge
 * callbacks run when Prometheus scrapes. A callback that queries the database would put
 * a query in the scrape path, and a slow query would make the scrape time out — and a
 * scrape that times out takes the whole TARGET down, not just this one series. So the
 * numbers are read on a timer and pushed in.
 *
 * <p>This matters more here than it usually does: the outbox table is the one table that
 * every write in the platform contends on, and it is the table most likely to be slow
 * precisely when things are going badly — which is exactly when someone is watching the
 * dashboard.
 *
 * <p><strong>WHY THE ROW COUNT AND THE AGE ARE BOTH SAMPLED.</strong> They answer
 * different questions. The count says "is the publisher keeping up" — a large count with
 * a small age means a busy publisher working through a queue. The age says "is something
 * STUCK" — a count of 3 can be perfectly healthy, and a count of 3 where the oldest row
 * is an hour old means three customers have been waiting an hour for an event that never
 * went out.
 *
 * <p>The count alone would have shown the second case as "3", which looks like nothing.
 */
public class OutboxBacklogSampler {

    private static final Logger log = LoggerFactory.getLogger(OutboxBacklogSampler.class);

    /**
     * The unpublished row count and the age of the oldest one.
     *
     * <p>One statement, because two statements could see two different moments — the count
     * from before a publish and the age from after it — and the two numbers would then
     * describe different states of the queue. The panel would show a count and an age
     * that do not belong to the same instant.
     */
    private static final String BACKLOG_SQL = """
            SELECT count(*)::bigint AS unpublished,
                   COALESCE(EXTRACT(EPOCH FROM (now() - min(created_at))), 0)::bigint AS oldest_age
            FROM shared.outbox
            WHERE published_at IS NULL
            """;

    private final JdbcTemplate jdbc;

    private final WorkerMetrics metrics;

    /**
     * Creates the sampler.
     *
     * @param jdbc    the PUBLISHER's template — the role with SELECT on the outbox
     * @param metrics the platform's meters
     */
    public OutboxBacklogSampler(JdbcTemplate jdbc, WorkerMetrics metrics) {
        this.jdbc = jdbc;
        this.metrics = metrics;
    }

    /**
     * Reads the backlog and pushes it into the gauges.
     *
     * <p>The interval is 10 seconds — slow enough not to add meaningful load to the
     * outbox table, and fast enough that a backlog is visible within a tenth of a minute.
     *
     * <p><strong>Why a failure here is swallowed.</strong> This job exists to make a
     * number visible. If the query fails, the number is stale — and a stale number is
     * better than no number, because the previous value is still on the dashboard and
     * still roughly right. Letting the exception escape would kill the scheduled task,
     * and Spring's scheduler would then log it every ten seconds forever while the
     * gauges silently froze at their last value. Logging it and carrying on is the
     * honest choice: the log says the sample failed, and the stale value is visibly old.
     */
    @Scheduled(fixedDelayString = "${ekyc.outbox.backlog-sample-interval-ms:10000}")
    public void sample() {
        try {
            jdbc.query(BACKLOG_SQL, rs -> {
                if (rs.next()) {
                    metrics.setOutboxUnpublishedRows(rs.getLong("unpublished"));
                    metrics.setOutboxOldestUnpublishedAgeSeconds(rs.getLong("oldest_age"));
                }
            });
        } catch (Exception e) {
            log.warn("could not sample the outbox backlog: {}", e.getMessage());
        }
    }
}
