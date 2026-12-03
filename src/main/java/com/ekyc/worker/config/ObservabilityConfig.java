package com.ekyc.worker.config;

import com.ekyc.worker.observability.DltDepthSampler;
import com.ekyc.worker.observability.WorkerMetrics;
import org.springframework.boot.autoconfigure.kafka.KafkaProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Wires the worker's observability beans.
 *
 * <p><strong>WHY THIS IS ITS OWN CLASS.</strong> The other configuration classes each own
 * one subsystem — the outbox, the audit consumer, the dead-letter handling. This one owns
 * the measurement of those subsystems. Keeping it separate means the instrumentation can
 * be read, reviewed and removed without touching the behaviour it measures, and it makes
 * the boundary visible: a reviewer looking at what the worker does is not looking at
 * metrics code, and a reviewer looking at the metrics is not reading the platform's
 * delivery guarantees.
 */
@Configuration
public class ObservabilityConfig {

    /**
     * The sampler that reads each dead-letter topic's depth.
     *
     * <p>It uses the shared {@link KafkaProperties}, so it talks to the same broker as
     * everything else in the worker — the one the platform's {@code
     * ekyc-platform-infra/kafka/03-kafka-topics.sh} script created the dead-letter
     * topics in.
     */
    @Bean
    public DltDepthSampler dltDepthSampler(
            KafkaProperties kafkaProperties, WorkerMetrics metrics) {
        return new DltDepthSampler(kafkaProperties, metrics);
    }
}
