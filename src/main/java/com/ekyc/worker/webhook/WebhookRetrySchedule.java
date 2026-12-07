package com.ekyc.worker.webhook;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

/**
 * The retry schedule: 1m, 5m, 30m, 2h, 12h.
 *
 * <p><strong>A SCHEDULE THAT IS "ROUGHLY RIGHT" IS NOT A SCHEDULE.</strong> An attempt at
 * 4m instead of 5m is a different contract with the bank. The bank configured its endpoint
 * and its alerting against these intervals, and a platform that drifts on them is a platform
 * the bank has to re-learn. So the schedule is a single, named, immutable list — not five
 * separate literals sprinkled through the dispatcher, each of which could be mis-typed
 * independently.
 *
 * <p><strong>EACH INTERVAL IS THE BACKOFF BEFORE ONE ATTEMPT.</strong> HLD.md §9.5: "Backoff
 * 1m / 5m / 30m / 2h / 12h — 5 attempts, then {@code FAILED} + a DLT event". Five backoffs,
 * five attempts: attempt 1 waits 1m, attempt 2 waits 5m, attempt 3 waits 30m, attempt 4
 * waits 2h, attempt 5 waits 12h, and after that attempt fails the delivery is FAILED and its
 * payload goes to the DLT.
 *
 * <p><strong>THE READING THAT PUTS 12h LAST IS THE ONE THAT USES EVERY INTERVAL.</strong>
 * The alternative — an immediate first attempt and four waits — would leave 12h with nothing
 * to precede, and would make the delivery abandoned twelve hours after a FAILED mark rather
 * than giving the bank a fifth chance. The longest wait belongs immediately before the
 * terminal state: the delivery gets one more chance, twelve hours after the fourth attempt,
 * and only then is it abandoned.
 *
 * <p>Master.md task 9.7: "RETRY SCHEDULE: 1m, 5m, 30m, 2h, 12h — five attempts, then the
 * delivery is marked FAILED and the payload goes to the DLT".
 */
public final class WebhookRetrySchedule {

    /**
     * The retry intervals, in order: 1m, 5m, 30m, 2h, 12h.
     */
    public static final List<Duration> INTERVALS = List.of(
            Duration.ofMinutes(1),
            Duration.ofMinutes(5),
            Duration.ofMinutes(30),
            Duration.ofHours(2),
            Duration.ofHours(12));

    /**
     * How many attempts a delivery gets in total.
     *
     * <p>Five: one per interval. The fifth — the one preceded by the 12h backoff — is the
     * last, and its failure is what marks the delivery FAILED and dead-letters the payload.
     */
    public static final int MAX_ATTEMPTS = INTERVALS.size();

    private WebhookRetrySchedule() {
    }

    /**
     * The interval before the given attempt number.
     *
     * <p>Attempt 1 waits the first interval, attempt 2 the second, and so on.
     *
     * @param attemptNumber the attempt, 1-based
     * @return the interval
     * @throws IllegalArgumentException if the attempt number is not in the schedule's range
     */
    public static Duration intervalBefore(int attemptNumber) {
        if (attemptNumber < 1 || attemptNumber > MAX_ATTEMPTS) {
            throw new IllegalArgumentException(
                    "attempt " + attemptNumber + " is not in the retry schedule. The schedule is "
                            + "1m, 5m, 30m, 2h, 12h — five attempts in total.");
        }
        return INTERVALS.get(attemptNumber - 1);
    }

    /**
     * When the next attempt is due, given a failure now.
     *
     * <p>The delay is measured from the moment of the failure, because that is when the bank
     * told us it had refused the delivery. Measuring from the delivery's creation would make
     * the schedule depend on how long the attempts took, and an attempt that took four
     * minutes would silently shorten the wait before the next one.
     *
     * <p><strong>THE NEXT ATTEMPT IS THE ONE THAT FOLLOWS, AND IT WAITS ITS OWN
     * INTERVAL.</strong> After attempt 1 fails, attempt 2 waits {@code intervalBefore(2)} —
     * the second interval, 5m. After attempt 4 fails, attempt 5 waits
     * {@code intervalBefore(5)} — the last interval, 12h.
     *
     * @param failedAt     when the attempt failed
     * @param attemptCount how many attempts have been made, INCLUDING the one that failed
     * @return the moment the next attempt is due, or {@code null} when the schedule is
     *         exhausted
     */
    public static Instant nextAttemptAt(Instant failedAt, int attemptCount) {
        if (attemptCount >= MAX_ATTEMPTS) {
            return null;
        }
        return failedAt.plus(intervalBefore(attemptCount + 1));
    }

    /**
     * Whether the schedule is exhausted.
     *
     * @param attemptCount how many attempts have been made
     * @return {@code true} when no further attempt is scheduled
     */
    public static boolean isExhausted(int attemptCount) {
        return attemptCount >= MAX_ATTEMPTS;
    }

    /**
     * When a delivery's FIRST attempt is due.
     *
     * <p>The first attempt waits {@code intervalBefore(1)} — the first interval, 1m — from
     * the moment the delivery was created. It is not immediate, because the schedule's first
     * entry is the backoff before the first attempt, and the five intervals are the five
     * attempts.
     *
     * <p>So a delivery created at 10:00 is first attempted at 10:01, retried at 10:06, at
     * 10:36, at 12:36 and at 00:36 the next day — and if that fifth attempt fails, the
     * delivery is FAILED and its payload is dead-lettered.
     *
     * @param createdAt when the delivery was created
     * @return the moment the first attempt is due
     */
    public static Instant firstAttemptAt(Instant createdAt) {
        return createdAt.plus(intervalBefore(1));
    }
}
