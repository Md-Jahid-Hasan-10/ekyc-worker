package com.ekyc.worker.common;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * The scheduled job that drains the outbox to Kafka.
 *
 * <p>This is the thin layer that ties the poller and the publisher together. It does nothing
 * itself: claim a batch, publish it, repeat.
 *
 * <p><strong>Why a scheduled job and not an event-driven one.</strong> The outbox is a queue
 * that is drained on a timer. That is deliberate — a poller needs no coordination, needs no
 * leader election, and recovers from a crash by itself on the next tick. The cost is a small
 * delay between the commit and the publish, which for this platform is a non-issue: the
 * events are workflow steps, not user-facing state changes.
 *
 * <p><strong>Why the batch is claimed and published separately.</strong> The claim commits
 * before the publish, so no transaction is held open across a Kafka round trip. See
 * {@link OutboxPoller} for why that matters.
 */
public class OutboxPublishJob {

    private static final Logger log = LoggerFactory.getLogger(OutboxPublishJob.class);

    private final OutboxPoller poller;

    private final OutboxPublisher publisher;

    public OutboxPublishJob(OutboxPoller poller, OutboxPublisher publisher) {
        this.poller = poller;
        this.publisher = publisher;
    }

    /**
     * Claims and publishes one batch.
     *
     * <p>The interval is 500ms — short enough that an event reaches its consumer promptly,
     * long enough that an idle worker does not hammer the database. The batch size bounds
     * how much one tick can do, so a backlog is worked through in batches rather than in one
     * enormous publish.
     */
    @Scheduled(fixedDelayString = "${ekyc.outbox.poll-interval-ms:500}")
    public void publishPendingEvents() {
        var rows = poller.claimBatch();
        if (rows.isEmpty()) {
            return;
        }

        int published = publisher.publish(rows);
        log.debug("published {} of {} claimed outbox row(s)", published, rows.size());
    }
}
