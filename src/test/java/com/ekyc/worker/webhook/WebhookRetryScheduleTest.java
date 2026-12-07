package com.ekyc.worker.webhook;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Proves the retry schedule is EXACT, and that five failures exhaust it.
 *
 * <p><strong>WHY THIS SUITE EXISTS ALONGSIDE THE INTEGRATION TEST.</strong> The integration
 * test proves the schedule survives the round trip through the database and the dispatcher.
 * This suite proves the schedule ITSELF — the five intervals, the boundaries, the exhaustion
 * point — without a container, so that when an interval drifts, the failure names the number
 * that is wrong rather than pointing at a table.
 *
 * <p><strong>"A SCHEDULE THAT IS 'ROUGHLY RIGHT' IS NOT A SCHEDULE."</strong> The bank
 * configured its alerting against 1m, 5m, 30m, 2h and 12h. An attempt at 4m instead of 5m
 * is a different contract with the bank, and it is the kind of difference that nobody
 * notices until the bank's own dashboard disagrees with the platform's.
 *
 * <p><strong>THE THREE THINGS THAT BREAK IT, AND WHAT EACH BREAK LOOKS LIKE.</strong>
 *
 * <ol>
 *   <li><strong>An interval in the wrong place.</strong> Break it by making the second
 *       attempt wait 5m instead of 1m — the schedule still "has five steps", and every
 *       count-based assertion still passes. Only the interval is wrong, and the bank waits
 *       five times as long for the retry that could have recovered the case.</li>
 *   <li><strong>The delay measured from the wrong moment.</strong> Break it by measuring from
 *       the delivery's creation rather than from the moment of the failure, and an attempt
 *       that took four minutes silently shortens the wait before the next one. The schedule
 *       still looks right in a table; it is wrong in the field.</li>
 *   <li><strong>The exhaustion point moved.</strong> Break it by allowing a sixth attempt, and
 *       a bank that is down receives a sixth delivery — a bank that acts on it acts on a
 *       verdict the platform had already given up on.</li>
 * </ol>
 */
class WebhookRetryScheduleTest {

    private static final Instant FAILED_AT = Instant.parse("2026-12-07T10:00:00Z");

    @Test
    @DisplayName("the schedule is 1m, 5m, 30m, 2h, 12h — exactly")
    void theScheduleIsExact() {
        assertThat(WebhookRetrySchedule.INTERVALS).containsExactly(
                Duration.ofMinutes(1),
                Duration.ofMinutes(5),
                Duration.ofMinutes(30),
                Duration.ofHours(2),
                Duration.ofHours(12));
    }

    @Test
    @DisplayName("there are five attempts, and no more")
    void thereAreFiveAttempts() {
        assertThat(WebhookRetrySchedule.MAX_ATTEMPTS).isEqualTo(5);
        assertThat(WebhookRetrySchedule.INTERVALS).hasSize(5);
    }

    @Test
    @DisplayName("each attempt waits the interval before it")
    void eachAttemptWaitsItsInterval() {
        assertThat(WebhookRetrySchedule.intervalBefore(1)).isEqualTo(Duration.ofMinutes(1));
        assertThat(WebhookRetrySchedule.intervalBefore(2)).isEqualTo(Duration.ofMinutes(5));
        assertThat(WebhookRetrySchedule.intervalBefore(3)).isEqualTo(Duration.ofMinutes(30));
        assertThat(WebhookRetrySchedule.intervalBefore(4)).isEqualTo(Duration.ofHours(2));
        assertThat(WebhookRetrySchedule.intervalBefore(5)).isEqualTo(Duration.ofHours(12));
    }

    @Test
    @DisplayName("the FIRST attempt waits the first interval — the schedule has five entries and five attempts")
    void theFirstAttemptWaitsTheFirstInterval() {
        // HLD.md §9.5: "Backoff 1m / 5m / 30m / 2h / 12h — 5 attempts, then FAILED + a DLT
        // event". Five backoffs, five attempts: each interval is the backoff BEFORE one
        // attempt. The reading that leaves 12h with nothing to precede it would make the
        // delivery abandoned twelve hours after a FAILED mark rather than giving the bank
        // a fifth chance.
        assertThat(WebhookRetrySchedule.firstAttemptAt(FAILED_AT))
                .isEqualTo(FAILED_AT.plus(Duration.ofMinutes(1)));
    }

    @Test
    @DisplayName("the next attempt is due the interval after the failure — measured from the failure")
    void theNextAttemptIsDueAfterTheInterval() {
        // After attempt 1 fails, attempt 2 waits intervalBefore(2) — 5m.
        // After attempt 4 fails, attempt 5 waits intervalBefore(5) — 12h.
        assertThat(WebhookRetrySchedule.nextAttemptAt(FAILED_AT, 1))
                .isEqualTo(FAILED_AT.plus(Duration.ofMinutes(5)));
        assertThat(WebhookRetrySchedule.nextAttemptAt(FAILED_AT, 2))
                .isEqualTo(FAILED_AT.plus(Duration.ofMinutes(30)));
        assertThat(WebhookRetrySchedule.nextAttemptAt(FAILED_AT, 3))
                .isEqualTo(FAILED_AT.plus(Duration.ofHours(2)));
        assertThat(WebhookRetrySchedule.nextAttemptAt(FAILED_AT, 4))
                .isEqualTo(FAILED_AT.plus(Duration.ofHours(12)));
    }

    @Test
    @DisplayName("the delay is measured from the moment of the failure, not from the delivery's creation")
    void theDelayIsMeasuredFromTheFailure() {
        // A failure that happened four hours after the delivery was created still waits the
        // full interval. Measuring from the creation would make the wait depend on how long
        // the attempts took — and an attempt that took four minutes would silently shorten
        // the wait before the next one.
        Instant failedAt = FAILED_AT.plus(Duration.ofHours(4));

        assertThat(WebhookRetrySchedule.nextAttemptAt(failedAt, 1))
                .isEqualTo(failedAt.plus(Duration.ofMinutes(5)));
    }

    @Test
    @DisplayName("after five failures there is no next attempt")
    void afterFiveFailuresThereIsNoNextAttempt() {
        assertThat(WebhookRetrySchedule.nextAttemptAt(FAILED_AT, 5)).isNull();
        assertThat(WebhookRetrySchedule.isExhausted(5)).isTrue();
    }

    @Test
    @DisplayName("the schedule is not exhausted before the fifth attempt")
    void theScheduleIsNotExhaustedEarly() {
        assertThat(WebhookRetrySchedule.isExhausted(0)).isFalse();
        assertThat(WebhookRetrySchedule.isExhausted(1)).isFalse();
        assertThat(WebhookRetrySchedule.isExhausted(2)).isFalse();
        assertThat(WebhookRetrySchedule.isExhausted(3)).isFalse();
        assertThat(WebhookRetrySchedule.isExhausted(4)).isFalse();
    }

    @Test
    @DisplayName("an attempt number outside the schedule is refused, not silently clamped")
    void anAttemptNumberOutsideTheScheduleIsRefused() {
        assertThatThrownBy(() -> WebhookRetrySchedule.intervalBefore(0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("1m, 5m, 30m, 2h, 12h");

        assertThatThrownBy(() -> WebhookRetrySchedule.intervalBefore(6))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("five attempts in total");
    }

    @Test
    @DisplayName("the intervals are DISTINCT — a duplicated interval is a schedule that is not exact")
    void theIntervalsAreDistinct() {
        assertThat(WebhookRetrySchedule.INTERVALS).doesNotHaveDuplicates();
    }

    @Test
    @DisplayName("the intervals are INCREASING — a bank waits longer each time, not less")
    void theIntervalsAreIncreasing() {
        for (int attempt = 1; attempt < WebhookRetrySchedule.MAX_ATTEMPTS; attempt++) {
            assertThat(WebhookRetrySchedule.intervalBefore(attempt + 1))
                    .as("the wait before attempt %d must be longer than the wait before attempt %d",
                            attempt + 1, attempt)
                    .isGreaterThan(WebhookRetrySchedule.intervalBefore(attempt));
        }
    }

    @Test
    @DisplayName("the WHOLE schedule, walked from the delivery's creation to the FAILED mark")
    void theWholeScheduleWalkedFromCreation() {
        // The timeline the bank experiences, and the one it configured its alerting
        // against. A delivery created at 10:00 is attempted five times, and only then
        // is it FAILED.
        Instant createdAt = FAILED_AT;

        Instant firstAttempt = WebhookRetrySchedule.firstAttemptAt(createdAt);
        assertThat(firstAttempt).isEqualTo(createdAt.plus(Duration.ofMinutes(1)));

        Instant secondAttempt = WebhookRetrySchedule.nextAttemptAt(firstAttempt, 1);
        assertThat(secondAttempt).isEqualTo(firstAttempt.plus(Duration.ofMinutes(5)));

        Instant thirdAttempt = WebhookRetrySchedule.nextAttemptAt(secondAttempt, 2);
        assertThat(thirdAttempt).isEqualTo(secondAttempt.plus(Duration.ofMinutes(30)));

        Instant fourthAttempt = WebhookRetrySchedule.nextAttemptAt(thirdAttempt, 3);
        assertThat(fourthAttempt).isEqualTo(thirdAttempt.plus(Duration.ofHours(2)));

        Instant fifthAttempt = WebhookRetrySchedule.nextAttemptAt(fourthAttempt, 4);
        assertThat(fifthAttempt).isEqualTo(fourthAttempt.plus(Duration.ofHours(12)));

        // AND THEN THE DELIVERY IS FAILED. No sixth attempt, no further wait.
        assertThat(WebhookRetrySchedule.nextAttemptAt(fifthAttempt, 5)).isNull();
        assertThat(WebhookRetrySchedule.isExhausted(5)).isTrue();
    }
}
