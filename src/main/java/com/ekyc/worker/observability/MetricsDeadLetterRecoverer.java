package com.ekyc.worker.observability;

import java.util.Map;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.support.ExponentialBackOffWithMaxRetries;

/**
 * A dead-letter recoverer that records what it dead-letters.
 *
 * <p><strong>WHY THIS IS A WRAPPER AND NOT A CHANGE TO THE RECOVERER.</strong> The
 * recoverer is where a message stops being processed and starts being a dead letter, so
 * it is the only place that knows both facts at once. But the recoverer is also the
 * component that owns the topic-naming contract — {@code <topic>.dlt} with a dot, not a
 * hyphen — and that contract is guarded by a test. Wrapping it leaves that contract in
 * one place and adds the measurement around it, rather than interleaving the two in a
 * single method where a later edit could break the naming.
 *
 * <p><strong>WHY THE METRIC IS A COUNTER AND NOT A GAUGE.</strong> The number of messages
 * dead-lettered is cumulative: a message that is dead-lettered is dead-lettered once,
 * and the total only goes up. The DEPTH of the dead-letter topic is a different number
 * and a different question — it goes down when an operator replays a message, and it is
 * what says "there are three messages waiting for a human". Both are published; they are
 * not the same thing.
 *
 * <p><strong>WHY THE DOMAIN IS THE ORIGINAL TOPIC.</strong> The label is
 * {@code document.uploaded}, not {@code document.uploaded.dlt}. The label is what an
 * operator searches for, and the domain is what the alert groups by — the recording
 * rules sum the depth by domain, and a label with the suffix already on it would need
 * stripping before every query.
 */
public class MetricsDeadLetterRecoverer {

    private static final Logger log = LoggerFactory.getLogger(MetricsDeadLetterRecoverer.class);

    private final DeadLetterPublishingRecoverer delegate;

    private final WorkerMetrics metrics;

    /**
     * Creates the wrapper.
     *
     * @param delegate the recoverer that actually publishes the dead letter
     * @param metrics  the platform's meters
     */
    public MetricsDeadLetterRecoverer(DeadLetterPublishingRecoverer delegate, WorkerMetrics metrics) {
        this.delegate = delegate;
        this.metrics = metrics;
    }

    /**
     * Dead-letters a record and records that it happened.
     *
     * <p>The metric is recorded AFTER the publish succeeds. A message that was counted
     * as dead-lettered but never reached the dead-letter topic is a lie on the
     * dashboard, and the dead-letter topic is where an operator will look for it.
     *
     * <p>An exception from the publish is NOT swallowed. A dead letter that could not be
     * published is a message that has been lost from every queue — it is still on the
     * original topic and still unprocessed, but the operator's dashboard says it was
     * handled. Letting the exception propagate lets Kafka's error handling see the
     * publish failed too.
     *
     * @param record    the record that could not be processed
     * @param exception the failure
     */
    public void recover(ConsumerRecord<?, ?> record, Exception exception) {
        delegate.accept(record, exception);

        String domain = record.topic();
        metrics.recordDeadLetter(domain);

        log.error(
                "message dead-lettered to {}{}: key={}, partition={}, offset={}, cause={}",
                domain,
                ".dlt",
                record.key(),
                record.partition(),
                record.offset(),
                exception.getClass().getSimpleName() + ": " + exception.getMessage());
    }
}
