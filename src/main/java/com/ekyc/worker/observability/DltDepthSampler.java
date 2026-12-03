package com.ekyc.worker.observability;

import java.util.HashMap;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.ListOffsetsResult;
import org.apache.kafka.clients.admin.OffsetSpec;
import org.apache.kafka.common.TopicPartition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.kafka.KafkaProperties;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Samples each dead-letter topic's depth and publishes it as a gauge.
 *
 * <p><strong>WHY THE DEPTH IS SAMPLED RATHER THAN COUNTED.</strong> The number of
 * messages dead-lettered since the process started is a counter the recoverer
 * increments. The DEPTH of the topic — how many messages are sitting in it right now — is
 * a different number, and it is the one an operator acts on. It goes DOWN when a message
 * is replayed and fixed, so it cannot be a counter, and it cannot be derived from the
 * counter: the counter does not know that a replayed message left the topic.
 *
 * <p>So the depth is read from Kafka. That is a network call to the broker on a timer,
 * which is why the interval is a minute rather than the outbox sampler's ten seconds.
 *
 * <p><strong>WHY THE TOPICS ARE DISCOVERED RATHER THAN LISTED.</strong> The platform's
 * topics are created by {@code ekyc-platform-infra/kafka/03-kafka-topics.sh}, which
 * creates a {@code <topic>.dlt} for every topic. Listing the topics and filtering for the
 * suffix means a new domain's dead-letter topic is measured the moment it exists, with
 * no change to this file. A hard-coded list would silently miss every domain added
 * after it was written.
 */
public class DltDepthSampler {

    private static final Logger log = LoggerFactory.getLogger(DltDepthSampler.class);

    /**
     * The suffix that marks a dead-letter topic. The same constant the recoverer uses,
     * and the same one the infra repo's topic script creates.
     */
    public static final String DLT_SUFFIX = ".dlt";

    private final KafkaProperties kafkaProperties;

    private final WorkerMetrics metrics;

    /**
     * Creates the sampler.
     */
    public DltDepthSampler(KafkaProperties kafkaProperties, WorkerMetrics metrics) {
        this.kafkaProperties = kafkaProperties;
        this.metrics = metrics;
    }

    /**
     * Reads every dead-letter topic's depth and pushes it into the gauges.
     *
     * <p>A failure is logged and swallowed, for the same reason the outbox sampler's is:
     * this job makes a number visible, and a stale number is better than none. Letting
     * the exception escape would kill the scheduled task, and Spring's scheduler would
     * then log the failure every minute forever while the gauges stayed frozen.
     */
    @Scheduled(fixedDelayString = "${ekyc.dlt.depth-sample-interval-ms:60000}")
    public void sample() {
        Properties properties = new Properties();
        properties.putAll(kafkaProperties.buildAdminProperties(null));

        try (AdminClient admin = AdminClient.create(properties)) {

            Set<String> topics = admin.listTopics().names().get();

            for (String topic : topics) {
                if (!topic.endsWith(DLT_SUFFIX)) {
                    continue;
                }

                // The label is the ORIGINAL topic, without the suffix — the same label the
                // counter uses, so the two can be compared on the same dashboard.
                String domain = topic.substring(0, topic.length() - DLT_SUFFIX.length());

                long depth = depthOf(admin, topic);
                metrics.setDltDepth(domain, depth);

                log.debug("dead-letter topic {} holds {} message(s)", topic, depth);
            }

        } catch (Exception e) {
            log.warn("could not sample the dead-letter topic depths: {}", e.getMessage());
        }
    }

    /**
     * The number of messages in a topic.
     *
     * <p>The END offset minus the BEGINNING offset. The end offset is the offset the NEXT
     * message will be written at, so the depth is the difference between the two — not
     * the end offset itself, which is a monotonically increasing number that means
     * nothing on its own.
     *
     * <p>A topic that does not exist yet, or that has been deleted between the listing
     * and this call, yields an empty result. That is not an error: the topic simply has no
     * messages, and the depth is zero.
     */
    private long depthOf(AdminClient admin, String topic) {
        try {
            // The partition list is read first: the earliest and latest offsets are
            // requested PER PARTITION, and a topic with three partitions has three
            // independent depths.
            var partitions = admin.describeTopics(Set.of(topic))
                    .allTopicNames()
                    .get()
                    .get(topic)
                    .partitions();

            Map<TopicPartition, OffsetSpec> latestSpecs = new HashMap<>();
            Map<TopicPartition, OffsetSpec> earliestSpecs = new HashMap<>();
            for (var partition : partitions) {
                TopicPartition tp = new TopicPartition(topic, partition.partition());
                latestSpecs.put(tp, OffsetSpec.latest());
                earliestSpecs.put(tp, OffsetSpec.earliest());
            }

            Map<TopicPartition, ListOffsetsResult.ListOffsetsResultInfo> latest =
                    admin.listOffsets(latestSpecs).all().get();
            Map<TopicPartition, ListOffsetsResult.ListOffsetsResultInfo> earliest =
                    admin.listOffsets(earliestSpecs).all().get();

            long depth = 0;
            for (var entry : latest.entrySet()) {
                long endOffset = entry.getValue().offset();
                long startOffset = earliest.get(entry.getKey()).offset();
                depth += Math.max(0, endOffset - startOffset);
            }

            return depth;

        } catch (Exception e) {
            log.debug("could not read the depth of the dead-letter topic {}: {}", topic, e.getMessage());
            return 0;
        }
    }
}
