package com.ekyc.worker.outbox;

import static org.assertj.core.api.Assertions.assertThat;

import com.ekyc.worker.common.OutboxRow;
import com.ekyc.worker.common.OutboxPoller;
import com.ekyc.worker.common.OutboxPublisher;
import com.ekyc.worker.common.OutboxWriter;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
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
 * Proves the outbox publisher against a real Postgres AND a real Kafka.
 *
 * <p><strong>The assertion that matters is the concurrency one.</strong> "No row is published
 * twice" is not something one poller can demonstrate — a single poller publishes each row
 * once by construction. The guarantee only exists when two pollers race for the same rows,
 * which is the normal case on a two-pod deployment. So the test runs two pollers against the
 * same rows at the same time and asserts that the union of what they claimed is a partition:
 * no row appears in both.
 *
 * <p>Two supporting assertions keep that honest:
 *
 * <ul>
 *   <li>every row ends up published exactly once — a claim that excluded rows would make
 *       the "no duplicates" assertion pass vacuously;
 *   <li>the published message carries the key {@code clientId:aggregateId} and the
 *       correlation-ID header, so the events for one case land in one partition and the
 *       trace survives the seam.
 * </ul>
 *
 * <p><strong>The concurrency test and the lease test cover DIFFERENT bugs, and neither
 * substitutes for the other.</strong> This was established by injecting the bugs one at a
 * time and watching which test noticed:
 *
 * <ul>
 *   <li>removing {@code SKIP LOCKED} from the candidate query makes two concurrent pollers
 *       both claim the whole batch — {@code |A ∪ B| = 40, |A| = 40, |B| = 40}. The
 *       concurrency test catches this, and nothing else does.
 *   <li>removing the {@code locked_until} filter lets an already-claimed row be claimed
 *       again on the next poll. The concurrency test does NOT catch this — the pollers are
 *       still disjoint, because {@code SKIP LOCKED} alone prevents the overlap. Only
 *       {@code aClaimedRowIsNotClaimedTwice} catches it.
 * </ul>
 */
@Testcontainers
class OutboxPollerIT {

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
     * <p><strong>Why there is no {@code withListener} call.</strong> The defaults Testcontainers
     * installs are enough for a single-broker test, and every attempt to add one ran into a
     * second failure: {@code withListener} ADDS a listener rather than replacing the defaults,
     * its string is split on {@code :} and so must be a bare {@code host:port} with a protocol
     * prefix removed, and the added port must differ from the three the image already uses
     * (Kafka refuses to start on a duplicate port). Adding a listener buys nothing here and
     * costs a second way for the broker to fail to start.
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
    private static final int ROW_COUNT = 40;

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
     * <p><strong>Why this is necessary, and why it is not a shortcut.</strong> The outbox is a
     * shared table and the poller claims whatever it finds in it. Without a clean slate, the
     * rows one test seeds are still there when the next test runs, and every count in every
     * test is then a function of JUnit's method-execution order rather than of the behaviour
     * under test. A test that asserts "the publisher published 1 row" would pass or fail
     * depending on whether a sibling test had already run. That is a flaky test wearing a
     * deterministic coat, and it is worse than useless: it would hide a genuine regression.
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

    @Test
    @DisplayName("two concurrent pollers claim DISJOINT rows — no row is published twice")
    void twoConcurrentPollersDoNotClaimTheSameRow() throws Exception {
        List<UUID> eventIds = seedRows(ROW_COUNT);

        OutboxPoller pollerOne = new OutboxPoller(publisherJdbc(), publisherTransactionTemplate());
        OutboxPoller pollerTwo = new OutboxPoller(publisherJdbc(), publisherTransactionTemplate());

        ConcurrentLinkedQueue<OutboxRow> claimedByOne = new ConcurrentLinkedQueue<>();
        ConcurrentLinkedQueue<OutboxRow> claimedByTwo = new ConcurrentLinkedQueue<>();

        CountDownLatch startGate = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);

        pool.submit(() -> {
            startGate.await();
            claimedByOne.addAll(pollerOne.claimBatch());
            return null;
        });
        pool.submit(() -> {
            startGate.await();
            claimedByTwo.addAll(pollerTwo.claimBatch());
            return null;
        });

        // Both pollers start at the same moment and race for the same rows.
        startGate.countDown();
        pool.shutdown();
        assertThat(pool.awaitTermination(30, TimeUnit.SECONDS)).isTrue();

        List<OutboxRow> allClaimed = new ArrayList<>();
        allClaimed.addAll(claimedByOne);
        allClaimed.addAll(claimedByTwo);

        Set<UUID> idsFromOne = new HashSet<>();
        claimedByOne.forEach(row -> idsFromOne.add(row.id()));
        Set<UUID> idsFromTwo = new HashSet<>();
        claimedByTwo.forEach(row -> idsFromTwo.add(row.id()));

        // DISJOINTNESS, stated as a counting identity rather than as "the sets have no
        // element in common".
        //
        // The counting form is used because a poller may legitimately claim ZERO rows — the
        // race does not have to go either way. AssertJ's doesNotContainAnyElementsOf refuses
        // an empty "values to look for", so the natural formulation would throw on the very
        // case where one poller won the whole batch. |A ∪ B| == |A| + |B| holds for any two
        // disjoint sets, including empty ones, and fails the moment a row is in both.
        Set<UUID> union = new HashSet<>(idsFromOne);
        union.addAll(idsFromTwo);

        assertThat(union)
                .as("the two pollers must claim DISJOINT sets of rows — a row claimed by both "
                        + "would be published twice. Expected |A ∪ B| == |A| + |B|, but got "
                        + "|A ∪ B| = " + union.size() + ", |A| = " + idsFromOne.size()
                        + ", |B| = " + idsFromTwo.size())
                .hasSize(idsFromOne.size() + idsFromTwo.size());

        assertThat(allClaimed)
                .as("every seeded row must be claimed exactly once — if rows were left "
                        + "unclaimed, the no-duplicates assertion above would pass vacuously")
                .hasSize(ROW_COUNT);

        Set<UUID> distinctIds = new HashSet<>();
        allClaimed.forEach(row -> distinctIds.add(row.id()));
        assertThat(distinctIds)
                .as("every claimed row must be distinct — the same row appearing twice in one "
                        + "poller's batch would be published twice")
                .hasSize(ROW_COUNT);
    }

    @Test
    @DisplayName("a claimed row is not claimable again while its lease holds")
    void aClaimedRowIsNotClaimedTwice() {
        seedRows(5);

        OutboxPoller poller = new OutboxPoller(publisherJdbc(), publisherTransactionTemplate());

        List<OutboxRow> first = poller.claimBatch();
        assertThat(first).hasSize(5);

        // The lease is still held, so a second poll finds nothing. This is the property that
        // makes the two-poller test above deterministic rather than lucky.
        List<OutboxRow> second = poller.claimBatch();
        assertThat(second)
                .as("a row whose lease has not expired must not be claimable again")
                .isEmpty();
    }

    @Test
    @DisplayName("the claim increments attempts and takes a lease")
    void theClaimTakesALeaseAndCountsTheAttempt() throws SQLException {
        seedRows(1);

        OutboxPoller poller = new OutboxPoller(publisherJdbc(), publisherTransactionTemplate());
        List<OutboxRow> claimed = poller.claimBatch();

        assertThat(claimed).hasSize(1);
        assertThat(claimed.get(0).attempts())
                .as("claiming counts the attempt, so a poller that dies mid-publish still "
                        + "moves the row towards its limit")
                .isEqualTo(1);

        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {

            ResultSet rs = statement.executeQuery(
                    "SELECT attempts, locked_until, published_at FROM shared.outbox WHERE id = '"
                            + claimed.get(0).id() + "'");
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt("attempts")).isEqualTo(1);
            assertThat(rs.getObject("locked_until"))
                    .as("the claim must take a lease, or another poller could claim the row")
                    .isNotNull();
            assertThat(rs.getObject("published_at"))
                    .as("claiming must not publish the row")
                    .isNull();
        }
    }

    @Test
    @DisplayName("the message key is clientId:aggregateId and the correlation ID travels as a header")
    void theMessageKeyAndHeaderAreCorrect() throws Exception {
        UUID clientId = UUID.randomUUID();
        UUID aggregateId = UUID.randomUUID();
        UUID eventId = UUID.randomUUID();
        UUID correlationId = UUID.randomUUID();

        writeRow(eventId, clientId, aggregateId, correlationId);

        OutboxPoller poller = new OutboxPoller(publisherJdbc(), publisherTransactionTemplate());
        OutboxPublisher publisher = new OutboxPublisher(
                kafkaTemplate(), publisherJdbc(), new ObjectMapper());

        List<OutboxRow> claimed = poller.claimBatch();
        assertThat(claimed).hasSize(1);
        assertThat(claimed.get(0).messageKey())
                .as("the key is composed from the row's COLUMNS, never read out of the "
                        + "payload JSON — a payload shape change must not silently reorder a "
                        + "case's events")
                .isEqualTo(clientId + ":" + aggregateId);

        publisher.publish(claimed);

        List<ConsumerRecord<String, String>> received = consume(TOPIC, 1);
        assertThat(received).hasSize(1);

        ConsumerRecord<String, String> record = received.get(0);
        assertThat(record.key()).isEqualTo(clientId + ":" + aggregateId);
        assertThat(header(record, OutboxPublisher.CORRELATION_ID_HEADER))
                .as("the correlation ID must travel as a Kafka header so a consumer can trace "
                        + "the event without deserialising the body")
                .isEqualTo(correlationId.toString());
        assertThat(record.value())
                .as("the published message is the envelope, verbatim")
                .contains("\"eventId\"")
                .contains(eventId.toString());
    }

    @Test
    @DisplayName("a successful publish marks the row published and releases the lease")
    void aSuccessfulPublishMarksTheRowPublished() throws Exception {
        seedRows(1);

        OutboxPoller poller = new OutboxPoller(publisherJdbc(), publisherTransactionTemplate());
        OutboxPublisher publisher = new OutboxPublisher(
                kafkaTemplate(), publisherJdbc(), new ObjectMapper());

        List<OutboxRow> claimed = poller.claimBatch();
        assertThat(publisher.publish(claimed)).isEqualTo(1);

        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {

            ResultSet rs = statement.executeQuery(
                    "SELECT published_at, locked_until, last_error FROM shared.outbox WHERE id = '"
                            + claimed.get(0).id() + "'");
            assertThat(rs.next()).isTrue();
            assertThat(rs.getObject("published_at"))
                    .as("a published row must be marked, or it would be published again")
                    .isNotNull();
            assertThat(rs.getObject("locked_until")).isNull();
            assertThat(rs.getString("last_error")).isNull();
        }
    }

    @Test
    @DisplayName("a failed publish leaves the row unpublished, records the error, and does not mark it published")
    void aFailedPublishIsRecordedAndLeftUnpublished() {
        seedRows(1);

        OutboxPoller poller = new OutboxPoller(publisherJdbc(), publisherTransactionTemplate());
        // A template pointed at a broker that does not exist: every send fails.
        OutboxPublisher publisher = new OutboxPublisher(
                kafkaTemplateFor("localhost:1"), publisherJdbc(), new ObjectMapper());

        List<OutboxRow> claimed = poller.claimBatch();
        assertThat(publisher.publish(claimed)).isZero();

        try {
            Connection connection = ownerConnection();
            Statement statement = connection.createStatement();
            ResultSet rs = statement.executeQuery(
                    "SELECT published_at, last_error, attempts FROM shared.outbox WHERE id = '"
                            + claimed.get(0).id() + "'");
            assertThat(rs.next()).isTrue();
            assertThat(rs.getObject("published_at"))
                    .as("a failed publish must leave the row unpublished so it can be retried")
                    .isNull();
            assertThat(rs.getString("last_error"))
                    .as("the failure must be recorded, so the row explains itself")
                    .isNotNull();
            connection.close();
        } catch (SQLException e) {
            throw new AssertionError(e);
        }
    }

    @Test
    @DisplayName("a row that has used up its attempts is never claimed again")
    void anExhaustedRowIsNeverClaimedAgain() {
        seedRows(1);

        // A poller whose attempt limit is 1: the first claim takes the only attempt.
        OutboxPoller poller = new OutboxPoller(
                publisherJdbc(), publisherTransactionTemplate(), 100, Duration.ofMillis(1), 1);

        assertThat(poller.claimBatch()).hasSize(1);

        // The lease has expired, so the row is claimable in principle — but it has used up
        // its only attempt, so it must be left alone rather than retried forever.
        assertThat(poller.claimBatch())
                .as("an exhausted row must be given up on, not retried forever")
                .isEmpty();
    }

    // ---------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------

    private List<UUID> seedRows(int count) {
        List<UUID> eventIds = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            UUID eventId = UUID.randomUUID();
            writeRow(eventId, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
            eventIds.add(eventId);
        }
        return eventIds;
    }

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

    private static KafkaTemplate<String, Object> kafkaTemplate() {
        return kafkaTemplateFor(KAFKA.getBootstrapServers());
    }

    private static KafkaTemplate<String, Object> kafkaTemplateFor(String bootstrapServers) {
        var factory = new DefaultKafkaProducerFactory<String, Object>(
                java.util.Map.of(
                        ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers,
                        "acks", "all",
                        "retries", "5",
                        "enable.idempotence", true),
                new org.apache.kafka.common.serialization.StringSerializer(),
                new JsonSerializer<Object>().noTypeInfo());
        return new KafkaTemplate<>(factory);
    }

    private List<ConsumerRecord<String, String>> consume(String topic, int expected) {
        var properties = new java.util.Properties();
        properties.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers());
        properties.put(ConsumerConfig.GROUP_ID_CONFIG, "outbox-poller-it-" + UUID.randomUUID());
        properties.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        properties.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        properties.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);

        List<ConsumerRecord<String, String>> records = new ArrayList<>();
        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(properties)) {
            consumer.subscribe(List.of(topic));
            long deadline = System.currentTimeMillis() + 30_000;
            while (records.size() < expected && System.currentTimeMillis() < deadline) {
                ConsumerRecords<String, String> polled = consumer.poll(Duration.ofMillis(500));
                polled.forEach(records::add);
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
