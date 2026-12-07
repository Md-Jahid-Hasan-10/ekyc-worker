package com.ekyc.worker.webhook;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * The scheduled job that attempts the webhook deliveries whose turn has come.
 *
 * <p><strong>WHY THE INTERVAL IS SHORT AND THE SCHEDULE IS NOT.</strong> The retry schedule
 * spans twelve hours, and this job runs every few seconds. That is not a contradiction: the
 * schedule lives in the DATABASE, in {@code next_attempt_at}, and the job's only job is to
 * ASK which deliveries are due. A thread that slept between attempts would hold a connection
 * for twelve hours to deliver one message.
 *
 * <p><strong>WHY A SCHEDULED JOB AND NOT AN EVENT-DRIVEN ONE.</strong> The same reason the
 * outbox is drained on a timer: a poller needs no coordination, needs no leader election,
 * and recovers from a crash by itself on the next tick. The cost is a small delay between
 * the moment a delivery becomes due and the moment it is attempted — and the schedule's
 * first interval is a minute, so a delay of a few seconds is a rounding error against the
 * contract with the bank.
 *
 * <p><strong>THE FAILURE IS LOGGED AND SWALLOWED.</strong> A failure here means one delivery
 * could not be attempted — the bank was unreachable, the database was briefly unavailable.
 * Letting the exception escape would kill the scheduled task, and Spring's scheduler would
 * then log the failure every tick for ever while no delivery was ever attempted again. The
 * delivery is still PENDING and still due, so the next tick tries it.
 */
public class WebhookRetryScheduleJob {

    private static final Logger log = LoggerFactory.getLogger(WebhookRetryScheduleJob.class);

    private final WebhookRetryJob retryJob;

    /**
     * Creates the job.
     *
     * @param retryJob the job that finds and attempts the due deliveries
     */
    public WebhookRetryScheduleJob(WebhookRetryJob retryJob) {
        this.retryJob = retryJob;
    }

    /**
     * Attempts the deliveries that are due.
     */
    @Scheduled(fixedDelayString = "${ekyc.webhook.retry-interval-ms:5000}")
    public void attemptDueDeliveries() {
        try {
            int attempted = retryJob.run();
            if (attempted > 0) {
                log.debug("attempted {} due webhook delivery/deliveries", attempted);
            }
        } catch (Exception e) {
            log.warn("could not attempt the due webhook deliveries: {}", e.getMessage());
        }
    }
}
