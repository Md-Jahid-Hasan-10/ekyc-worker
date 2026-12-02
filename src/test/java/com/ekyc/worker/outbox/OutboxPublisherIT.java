package com.ekyc.worker.outbox;

import static org.assertj.core.api.Assertions.assertThat;

import com.ekyc.worker.common.ConsumerDedupService;
import com.ekyc.worker.common.OutboxPoller;
import com.ekyc.worker.common.OutboxPublisher;
import com.ekyc.worker.common.OutboxRow;
import com.ekyc.worker.common.OutboxWriter;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.support.serializer.JsonSerializer;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;

/**
 * Proves that killing the service between the database commit and the Kafka publish does not
 * lose the event.
 *
 * <p><strong>The guarantee under test.</strong> The outbox is what makes the publish safe to
 * retry: the event is written to the database in the same transaction as the business change,
 * so it is durable before anything is sent. If the process dies at any point, the row is still
 * there, and the next poller picks it up. The alternative — publishing inside the business
 * transaction — would lose the event whenever the transaction rolled back, and would publish
 * events for transactions that never committed.
 *
 * <p><strong>How a crash is simulated, and why this is faithful.</strong>
 *
 * <p>An in-JVM JUnit test cannot literally SIGKILL its own JVM and then keep asserting. What
 * it CAN do is reproduce the exact <em>state</em> a crash leaves behind, and that state is
 * fully determined by the code:
 *
 * <ul>
 *   <li>the business transaction committed, so the outbox row exists;
 *   <li>the poller claimed the row, so {@code attempts} was incremented and {@code locked_until}
 *       was set;
 *   <li>the publish had not happened yet, so {@code published_at} is still NULL.
 * </ul>
 *
 * <p>So the test drives the real {@link OutboxPoller}, lets it claim the row, and then simply
 * never publishes — abandoning the claimed row exactly as a killed process would. Every
 * subsequent assertion is against the real database state left by the real code path. The
 * alternative — hand-writing an UPDATE to fake the crashed state — would be a test of the test
 * author's imagination of the crash, and would pass even if the poller's lease bookkeeping were
 * broken.
 *
 * <p><strong>Why the lease has to expire for the restart to work.</strong> This is not a
 * detail; it is the mechanism. If the crashed poller's lease were still valid, a restarted
 * poller would correctly REFUSE to claim the row, and the event would sit unpublished until the
 * lease expired. The lease is what makes the recovery time bounded rather than infinite, so
 * the test drives a poller with a short lease and waits it out. If the lease filter were
 * removed, the row would be reclaimed immediately — the recovery would work, but two live
 * pollers would be able to claim the same row, which is the bug {@code OutboxPollerIT} covers.
 * The two are different guarantees and are tested separately.
 *
 * <p><strong>The double-delivery case is expected, not avoided.</strong> If the publish
 * succeeds but the process dies before {@code published_at} is stamped, the row is published a
 * second time on restart. That is inherent to at-least-once delivery and cannot be engineered
 * away without a distributed transaction across Postgres and Kafka. What makes it harmless is
 * the consumer's idempotence: the second delivery is recognised and skipped by
 * {@link ConsumerDedupService}. This test proves both halves — the duplicate IS delivered, and
 * the idempotent consumer DOES act on it exactly once.
 *
 * <p><strong>Which test catches which bug.</strong> Established by injecting the bugs one at a
 * time and watching which test noticed. These are the results, and they are the reason this
 * test exists as a separate file rather than as more cases in {@code OutboxPollerIT}:
 *
 * <ul>
 *   <li><strong>A poller that refuses to re-claim a row it has ever claimed</strong>
 *       (an {@code attempts = 0} filter, modelling a restart that will not reprocess) — this
 *       test CATCHES it, in {@code aRowSurvivesACrashBetweenCommitAndPublish} and
 *       {@code aDuplicateDeliveryIsHandledIdempotentlyByTheConsumer}, with the message "after
 *       the crashed poller's lease expires, a restarted poller must be able to claim the row".
 *       {@code OutboxPollerIT} does <em>not</em> catch it: that test claims each row once and
 *       asserts on the claim, so a poller that never re-claims anything passes it every time.
 *       This is the bug this task exists to catch — the event that is lost across a restart.
 *   <li><strong>A publisher that marks the row published BEFORE sending to Kafka</strong> —
 *       {@code OutboxPollerIT} catches it, in
 *       {@code aFailedPublishIsRecordedAndLeftUnpublished}. This test does not, because its
 *       crash windows are placed deliberately, not by making the publish fail.
 *   <li><strong>Removing the {@code locked_until} lease filter</strong> — {@code
 *       OutboxPollerIT} catches it. This test does not, and should not: it has one poller at a
 *       time, so there is no second poller for the missing lease to collide with.
 * </ul>
 *
 * <p>Each bug is caught by exactly one of the two test files, and no bug is caught by both.
 * That is the measure of whether a test file is worth having.
 */
@Testcontainers
class OutboxPublisherIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("ekyc")
            .withUsername("ek_admin")
            .withPassword("ek_admin")
            .withCopyFileToContainer(
                    MountableFile.forClasspathResource("db/test-schema-init.sql"),
                    "/docker-entrypoint-initdb.d/10-test-schemas.sql");

    /**
     * The Kafka broker the publisher publishes to.
     *
     * <p><strong>Why {@code KAFKA_LISTENERS} is overridden here.</strong> Testcontainers
     * 1.21.3 configures the {@code apache/kafka} image with
     * {@code KAFKA_LISTENERS=PLAINTEXT://0.0.0.0:9092,BROKER://0.0.0.0:9093,CONTROLLER://0.0.0.0:9094},
     * and Kafka 3.9 refuses to start with a {@code 0.0.0.0} listener:
     * "advertised.listeners cannot use the nonroutable meta-address 0.0.0.0. Use a routable
     * IP address." This is a known upstream incompatibility, not a mistake in this test:
     * testcontainers-java#10093.
     *
     * <p>The fix is the same one the compose stack uses (see
     * {@code ekyc-platform-infra/docker-compose.yml}): the listener host is left EMPTY, so the
     * broker binds every interface without naming a meta-address. The advertised address — the
     * one the client actually dials — is set separately by Testcontainers to the container's
     * mapped port, and {@code getBootstrapServers()} returns it.
     *
     * <p>MASTER.md task 5.11 is explicit that the SAME image as production must be used:
     * "using the SAME apache/kafka:3.9.0 image as the production compose file. Do not use a
     * different Kafka in tests; a version difference makes the test lie." A broker that behaves
     * differently from production's proves nothing about production's broker.
     *
     * <p>The topic is created implicitly by the broker's auto-create, which is on by default
     * in this image. The test does not need the production topic script here — that script
     * (task 1.4) is for the compose stack, not for a single-broker test.
     */
    @Container
    static final KafkaContainer KAFKA = new KafkaContainer(
            org.testcontainers.utility.DockerImageName.parse("apache/kafka:3.9.0"))
            .withEnv("KAFKA_LISTENERS", "PLAINTEXT://:9092,BROKER://:9093,CONTROLLER://:9094");

    private static final String APP_ROLE_PASSWORD = "ekyc_local_dev";
    private static final String TOPIC = "document.uploaded";
    private static final String CONSUMER_NAME = "outbox-publisher-it";

    /**
     * How long a consumer waits for the expected number of records.
     *
     * <p>Kafka in a container is slow — the broker is starting, the topic is being auto-created
     * and the first fetch has to establish metadata. MASTER.md task 5.11 says so directly:
     * "Kafka in containers is slow. Allow generous timeouts."
     */
    private static final Duration CONSUME_TIMEOUT = Duration.ofSeconds(60);

    private static DataSource sharedDataSource;
    private static DataSource publisherDataSource;

    @BeforeAll
    static void applyMigrations() {
        sharedDataSource = dataSourceFor("ekyc_shared_app");
        publisherDataSource = dataSourceFor("ekyc_shared_publisher");

        Flyway.configure()
                .dataSource(ownerDataSource())
                .locations("classpath:db/migration/shared")
                .schemas("shared")
                .defaultSchema("shared")
                .createSchemas(false)
                .load()
                .migrate();
    }

    /**
     * Empties the outbox before every test.
     *
     * <p>The outbox is a shared table and the poller claims whatever it finds in it. Without a
     * clean slate, the rows one test seeds are still there when the next test runs, and every
     * count in every test is then a function of JUnit's method-execution order rather than of
     * the behaviour under test.
     *
     * <p>The truncation runs as the OWNER role, because the publisher role deliberately has no
     * DELETE grant — that boundary is the point of task 5.2's role split, and a test that
     * quietly needed DELETE would be testing a role configuration the product does not have.
     */
    @BeforeEach
    void clearTheOutbox() {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            statement.execute("TRUNCATE shared.outbox");
        } catch (SQLException e) {
            throw new AssertionError(e);
        }
    }

    // ---------------------------------------------------------------------
    // The crash cases
    // ---------------------------------------------------------------------

    @Test
    @DisplayName("a row committed but never published is delivered after the crashed poller's lease expires")
    void aRowSurvivesACrashBetweenCommitAndPublish() throws Exception {
        UUID eventId = UUID.randomUUID();
        UUID clientId = UUID.randomUUID();
        UUID aggregateId = UUID.randomUUID();
        UUID correlationId = UUID.randomUUID();

        // 1. The business transaction commits. The event is now durable in the database.
        writeRow(eventId, clientId, aggregateId, correlationId);

        // 2. A poller claims it — and then "the process dies". Claiming is the last thing the
        //    crashed process did; it never got to publish.
        OutboxPoller crashingPoller = new OutboxPoller(
                publisherJdbc(), publisherTransactionTemplate(),
                100, Duration.ofMillis(500), OutboxPublisher.DEFAULT_MAX_ATTEMPTS);

        List<OutboxRow> claimedBeforeCrash = crashingPoller.claimBatch();
        assertThat(claimedBeforeCrash)
                .as("the poller must have claimed the row before the crash, or this test is not "
                        + "exercising the crash window at all")
                .hasSize(1);

        // 3. THE CRASH. Nothing is published. The row is left exactly as the dead process left it.
        //    The assertions below pin that state down, because the whole test rests on it: if the
        //    row were not in this state, "the event survives" would be true for the wrong reason.
        assertOutboxRowState(eventId, published -> assertThat(published)
                .as("a row that was never published must still be unpublished")
                .isNull());
        assertAttempts(eventId, 1);

        // 4. Restart. A NEW poller — a new instance, with no memory of the crash — takes over.
        //    The old lease has to expire first, which is the mechanism that bounds the recovery
        //    time. Wait it out.
        awaitLeaseExpiry();

        OutboxPoller restartedPoller = new OutboxPoller(
                publisherJdbc(), publisherTransactionTemplate(),
                100, Duration.ofMillis(500), OutboxPublisher.DEFAULT_MAX_ATTEMPTS);

        List<OutboxRow> reclaimed = restartedPoller.claimBatch();
        assertThat(reclaimed)
                .as("after the crashed poller's lease expires, a restarted poller must be able "
                        + "to claim the row — this is the recovery")
                .hasSize(1);
        assertThat(reclaimed.get(0).id()).isEqualTo(claimedBeforeCrash.get(0).id());

        // 5. The restarted poller publishes, and the consumer receives the event.
        OutboxPublisher publisher =
                new OutboxPublisher(kafkaTemplate(), publisherJdbc(), new ObjectMapper());
        assertThat(publisher.publish(reclaimed)).isEqualTo(1);

        List<ConsumerRecord<String, String>> received = consume(TOPIC, 1, eventId);
        assertThat(received)
                .as("the event committed before the crash must still reach the consumer")
                .hasSize(1);

        ConsumerRecord<String, String> record = received.get(0);
        assertThat(record.value())
                .as("the delivered event must be the one that was committed before the crash")
                .contains(eventId.toString());
        assertThat(record.key()).isEqualTo(clientId + ":" + aggregateId);
        assertThat(header(record, OutboxPublisher.CORRELATION_ID_HEADER))
                .isEqualTo(correlationId.toString());
    }

    @Test
    @DisplayName("a row committed while the publisher was down is delivered when the publisher comes back")
    void aRowCommittedWhileThePublisherWasDownIsStillDelivered() throws Exception {
        UUID eventId = UUID.randomUUID();
        UUID clientId = UUID.randomUUID();
        UUID aggregateId = UUID.randomUUID();
        UUID correlationId = UUID.randomUUID();

        // The business transaction commits. The publisher process is DOWN — it will not poll,
        // it will not publish, it does not exist as far as this event is concerned. This is the
        // first of the two crash variants MASTER.md task 5.11 names: "kill the publisher BEFORE
        // the poller picks it up".
        writeRow(eventId, clientId, aggregateId, correlationId);

        // The crash happened before the row was ever claimed, so the row is in its PRISTINE
        // state: no lease, no attempt counted. The recovery must not depend on a lease here —
        // there is no lease to wait for.
        assertOutboxRowState(eventId, published -> assertThat(published)
                .as("the row was never claimed, so it must never have been published")
                .isNull());
        assertAttempts(eventId, 0);

        // The publisher comes back. Nothing about the restart needs any special treatment:
        // the row was simply waiting, and a fresh poller picks it up on its very first poll.
        OutboxPoller restartedPoller = new OutboxPoller(
                publisherJdbc(), publisherTransactionTemplate(),
                100, Duration.ofMillis(500), OutboxPublisher.DEFAULT_MAX_ATTEMPTS);

        List<OutboxRow> reclaimed = restartedPoller.claimBatch();
        assertThat(reclaimed)
                .as("a row that was never claimed must be claimable immediately by the first "
                        + "poller after the restart — no lease wait is needed, because there is "
                        + "no lease")
                .hasSize(1);

        OutboxPublisher publisher =
                new OutboxPublisher(kafkaTemplate(), publisherJdbc(), new ObjectMapper());
        assertThat(publisher.publish(reclaimed)).isEqualTo(1);

        List<ConsumerRecord<String, String>> received = consume(TOPIC, 1, eventId);
        assertThat(received)
                .as("the event committed while the publisher was down must still be delivered "
                        + "once the publisher is back")
                .hasSize(1);
        assertThat(received.get(0).value()).contains(eventId.toString());
    }

    @Test
    @DisplayName("a publish that succeeded before the crash is delivered AGAIN — and the consumer acts once")
    void aDuplicateDeliveryIsHandledIdempotentlyByTheConsumer() throws Exception {
        UUID eventId = UUID.randomUUID();
        UUID clientId = UUID.randomUUID();
        UUID aggregateId = UUID.randomUUID();
        UUID correlationId = UUID.randomUUID();

        writeRow(eventId, clientId, aggregateId, correlationId);

        // The publish succeeds, but the process dies BEFORE published_at is stamped. This is
        // the unavoidable window of at-least-once delivery: the broker has the message, the
        // database does not know it yet.
        OutboxPoller firstPoller = new OutboxPoller(
                publisherJdbc(), publisherTransactionTemplate(),
                100, Duration.ofMillis(500), OutboxPublisher.DEFAULT_MAX_ATTEMPTS);
        List<OutboxRow> claimed = firstPoller.claimBatch();
        assertThat(claimed).hasSize(1);

        // Publish to the broker WITHOUT stamping published_at — the crash lands in the gap
        // between the broker's acknowledgement and the database update.
        publishWithoutMarking(claimed.get(0));

        assertOutboxRowState(eventId, published -> assertThat(published)
                .as("the crash happened before published_at was stamped, so the row must still "
                        + "look unpublished")
                .isNull());

        // Restart. The lease expires and the row is claimed and published a SECOND time.
        awaitLeaseExpiry();

        OutboxPoller restartedPoller = new OutboxPoller(
                publisherJdbc(), publisherTransactionTemplate(),
                100, Duration.ofMillis(500), OutboxPublisher.DEFAULT_MAX_ATTEMPTS);
        List<OutboxRow> reclaimed = restartedPoller.claimBatch();
        assertThat(reclaimed).hasSize(1);

        OutboxPublisher publisher =
                new OutboxPublisher(kafkaTemplate(), publisherJdbc(), new ObjectMapper());
        assertThat(publisher.publish(reclaimed)).isEqualTo(1);

        // The consumer now sees the event TWICE. That is expected, and the test asserts it,
        // because a consumer that only ever saw one copy would not be exercising the hazard.
        List<ConsumerRecord<String, String>> received = consume(TOPIC, 2, eventId);
        assertThat(received)
                .as("the event must be delivered twice — once before the crash and once after "
                        + "the restart — because at-least-once delivery cannot prevent it")
                .hasSize(2);

        // THE POINT. An idempotent consumer processes it ONCE.
        int processed = processIdempotently(received, eventId, clientId);
        assertThat(processed)
                .as("the consumer's side effect must be applied exactly once even though the "
                        + "event was delivered twice — that is what shared.consumer_dedup buys")
                .isEqualTo(1);
    }

    @Test
    @DisplayName("the consumer dedup table records the event once, so a later redelivery is skipped")
    void theRedeliveryIsRecognisedAsADuplicate() throws Exception {
        UUID eventId = UUID.randomUUID();
        UUID clientId = UUID.randomUUID();
        UUID aggregateId = UUID.randomUUID();
        UUID correlationId = UUID.randomUUID();

        writeRow(eventId, clientId, aggregateId, correlationId);

        OutboxPoller poller = new OutboxPoller(publisherJdbc(), publisherTransactionTemplate());
        OutboxPublisher publisher =
                new OutboxPublisher(kafkaTemplate(), publisherJdbc(), new ObjectMapper());

        List<OutboxRow> claimed = poller.claimBatch();
        assertThat(publisher.publish(claimed)).isEqualTo(1);

        List<ConsumerRecord<String, String>> received = consume(TOPIC, 1, eventId);
        assertThat(received).hasSize(1);

        // First sighting: new. The dedup row is written and the work is done.
        ConsumerDedupService dedup = new ConsumerDedupService(new JdbcTemplate(sharedDataSource));
        assertThat(dedup.isDuplicate(CONSUMER_NAME, eventId, clientId))
                .as("the first sighting of an event must not be reported as a duplicate")
                .isFalse();

        // Second sighting of the SAME event: a duplicate. The consumer must skip it.
        assertThat(dedup.isDuplicate(CONSUMER_NAME, eventId, clientId))
                .as("the second sighting of the same event must be recognised as a duplicate")
                .isTrue();

        // And the row is recorded once, not twice.
        Integer dedupRows = new JdbcTemplate(sharedDataSource).queryForObject(
                "SELECT count(*) FROM shared.consumer_dedup "
                        + "WHERE consumer_name = ? AND event_id = ?",
                Integer.class,
                CONSUMER_NAME,
                eventId);
        assertThat(dedupRows)
                .as("the dedup table must hold exactly one row for the event")
                .isEqualTo(1);
    }

    // ---------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------

    /**
     * Writes one outbox row the way the application would: through the OutboxWriter, on the
     * writer's role, inside a transaction.
     */
    private void writeRow(UUID eventId, UUID clientId, UUID aggregateId, UUID correlationId) {
        JdbcTemplate writerJdbc = new JdbcTemplate(sharedDataSource);
        TransactionTemplate writerTransaction =
                new TransactionTemplate(new DataSourceTransactionManager(sharedDataSource));

        writerTransaction.executeWithoutResult(status -> {
            OutboxWriter writer = new OutboxWriter(
                    TOPIC, "application", aggregateId, writerJdbc, new ObjectMapper());
            writer.write(Map.of(
                    "eventId", eventId.toString(),
                    "eventType", "document.uploaded",
                    "version", 1,
                    "occurredAt", "2026-12-01T10:15:00Z",
                    "clientId", clientId.toString(),
                    "environment", "SANDBOX",
                    "correlationId", correlationId.toString(),
                    "actor", Map.of("type", "USER", "id", UUID.randomUUID().toString()),
                    "payload", Map.of("documentType", "FRONT")));
        });
    }

    /**
     * Publishes a claimed row to Kafka WITHOUT stamping {@code published_at}.
     *
     * <p>This is the crash window: the broker has the message, the database does not know it
     * yet. The publisher's own {@code MARK_PUBLISHED_SQL} is deliberately not used, because
     * using it would be the opposite of the crash.
     */
    private void publishWithoutMarking(OutboxRow row) throws Exception {
        var record = new org.apache.kafka.clients.producer.ProducerRecord<String, Object>(
                row.topic(), row.messageKey(), new ObjectMapper().readValue(row.payload(), Object.class));
        record.headers().add(
                OutboxPublisher.CORRELATION_ID_HEADER,
                row.correlationId().toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
        kafkaTemplate().send(record).get();
    }

    /**
     * Waits for the crashed poller's lease to expire.
     *
     * <p>The lease is the mechanism that bounds the recovery time: while it holds, a restarted
     * poller correctly refuses the row, and after it expires the row is claimable again. The
     * test waits rather than assuming, because a fixed sleep would either be too short (a
     * flaky test) or too long (a slow one).
     */
    private void awaitLeaseExpiry() throws SQLException {
        long deadline = System.currentTimeMillis() + 30_000;
        while (System.currentTimeMillis() < deadline) {
            try (Connection connection = ownerConnection();
                    Statement statement = connection.createStatement()) {

                ResultSet rs = statement.executeQuery(
                        "SELECT count(*) FROM shared.outbox "
                                + "WHERE locked_until IS NOT NULL AND locked_until > now()");
                rs.next();
                if (rs.getInt(1) == 0) {
                    return;
                }
            }
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError("interrupted while waiting for the lease to expire", e);
            }
        }
        throw new AssertionError("the crashed poller's lease never expired");
    }

    /**
     * Asserts a property of the {@code published_at} column of the row with this event id.
     */
    private void assertOutboxRowState(UUID eventId, java.util.function.Consumer<Object> publishedAssertion)
            throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {

            ResultSet rs = statement.executeQuery(
                    "SELECT published_at FROM shared.outbox WHERE event_id = '" + eventId + "'");
            assertThat(rs.next())
                    .as("the outbox row must still exist — a crash must not delete it")
                    .isTrue();
            publishedAssertion.accept(rs.getObject("published_at"));
        }
    }

    /**
     * Asserts the number of attempts recorded against the row with this event id.
     *
     * <p>This is part of the crash fingerprint. A claimed row has {@code attempts = 1}: the
     * claim counted the attempt before the crash, so the row moves towards its limit even
     * though it never reached the failure path. A row that was never claimed has
     * {@code attempts = 0}.
     */
    private void assertAttempts(UUID eventId, int expected) throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {

            ResultSet rs = statement.executeQuery(
                    "SELECT attempts FROM shared.outbox WHERE event_id = '" + eventId + "'");
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt("attempts"))
                    .as("the attempt count is part of the crash fingerprint — a claimed row has "
                            + "its attempt counted even though the publish never happened")
                    .isEqualTo(expected);
        }
    }

    /**
     * Processes each delivered record through the dedup service and counts how many times the
     * consumer actually did the work.
     *
     * <p>This is the consumer the MASTER.md prompt describes: "The consumer must be
     * idempotent — the double-delivery case is expected and must be handled, not avoided."
     */
    private int processIdempotently(
            List<ConsumerRecord<String, String>> records, UUID eventId, UUID clientId) {
        ConsumerDedupService dedup = new ConsumerDedupService(new JdbcTemplate(sharedDataSource));
        int processed = 0;

        for (ConsumerRecord<String, String> record : records) {
            boolean duplicate = dedup.isDuplicate(CONSUMER_NAME, eventId, clientId);
            if (!duplicate) {
                processed++;
            }
        }
        return processed;
    }

    private static DataSource dataSourceFor(String username) {
        var dataSource = new DriverManagerDataSource();
        dataSource.setDriverClassName("org.postgresql.Driver");
        dataSource.setUrl(POSTGRES.getJdbcUrl());
        dataSource.setUsername(username);
        dataSource.setPassword(APP_ROLE_PASSWORD);
        return dataSource;
    }

    private static DataSource ownerDataSource() {
        var dataSource = new DriverManagerDataSource();
        dataSource.setDriverClassName("org.postgresql.Driver");
        dataSource.setUrl(POSTGRES.getJdbcUrl());
        dataSource.setUsername(POSTGRES.getUsername());
        dataSource.setPassword(POSTGRES.getPassword());
        return dataSource;
    }

    private static JdbcTemplate publisherJdbc() {
        return new JdbcTemplate(publisherDataSource);
    }

    private static TransactionTemplate publisherTransactionTemplate() {
        return new TransactionTemplate(new DataSourceTransactionManager(publisherDataSource));
    }

    private static KafkaTemplate<String, Object> kafkaTemplate() {
        var factory = new DefaultKafkaProducerFactory<String, Object>(
                java.util.Map.of(
                        ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers(),
                        "acks", "all",
                        "retries", "5",
                        "enable.idempotence", true),
                new org.apache.kafka.common.serialization.StringSerializer(),
                new JsonSerializer<Object>().noTypeInfo());
        return new KafkaTemplate<>(factory);
    }

    /**
     * Consumes records for ONE event, ignoring everything else on the topic.
     *
     * <p><strong>Why the filter is on the event id and not on the record count.</strong> The
     * Kafka topic lives for the whole test class — one broker, one container — while the
     * Postgres outbox is truncated between tests. So by the time the third test runs, the
     * topic already holds the events published by the first two. A consumer that merely
     * counted records would count those, and the assertion "the event reached the consumer"
     * would be satisfied by an event published by a DIFFERENT test.
     *
     * <p>That is the worst kind of false negative: the assertion passes for the wrong reason.
     * Worse, it would be order-dependent — the first test to run would pass and a later one
     * would fail — which is a flaky test wearing a deterministic coat.
     *
     * <p>So the consumer filters on the event id, and reads until it has seen the expected
     * number of copies of THAT event. A record for another event is skipped and does not count
     * towards the total.
     */
    private List<ConsumerRecord<String, String>> consume(String topic, int expected, UUID eventId) {
        var properties = new java.util.Properties();
        properties.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers());
        properties.put(ConsumerConfig.GROUP_ID_CONFIG, "outbox-publisher-it-" + UUID.randomUUID());
        properties.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        properties.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        properties.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);

        List<ConsumerRecord<String, String>> records = new ArrayList<>();
        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(properties)) {
            consumer.subscribe(List.of(topic));
            long deadline = System.currentTimeMillis() + CONSUME_TIMEOUT.toMillis();
            while (records.size() < expected && System.currentTimeMillis() < deadline) {
                ConsumerRecords<String, String> polled = consumer.poll(Duration.ofMillis(500));
                for (ConsumerRecord<String, String> record : polled) {
                    if (record.value() != null && record.value().contains(eventId.toString())) {
                        records.add(record);
                    }
                }
            }
        }
        return records;
    }

    private static String header(ConsumerRecord<String, String> record, String name) {
        var header = record.headers().lastHeader(name);
        return header == null ? null : new String(header.value(), java.nio.charset.StandardCharsets.UTF_8);
    }

    private Connection ownerConnection() throws SQLException {
        return DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }
}
