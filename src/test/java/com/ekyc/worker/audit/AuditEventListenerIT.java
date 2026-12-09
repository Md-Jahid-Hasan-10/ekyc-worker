package com.ekyc.worker.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ekyc.contracts.envelope.Actor;
import com.ekyc.contracts.envelope.ActorType;
import com.ekyc.contracts.envelope.Environment;
import com.ekyc.contracts.envelope.EventEnvelope;
import com.ekyc.worker.common.ConsumerDedupService;
import com.ekyc.worker.common.TenantContext;
import com.ekyc.worker.config.AuditConsumerConfig;
import com.ekyc.worker.config.DltErrorHandlerConfig;
import com.ekyc.worker.config.SchemaDataSourceProperties;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.AcknowledgingMessageListener;
import org.springframework.kafka.listener.ConcurrentMessageListenerContainer;
import org.springframework.kafka.listener.ContainerProperties;
import org.springframework.kafka.support.serializer.JsonSerializer;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

/**
 * Proves the audit consumer against a real Postgres AND a real Kafka.
 *
 * <p><strong>Why both, and why in one test class.</strong> The behaviour under test is a
 * chain that crosses two systems: a message arrives on a topic, is deduplicated in the
 * database, and produces a row in another database schema — all in one transaction. Testing
 * either half alone would pass while the chain was broken at the join, which is exactly
 * where the dangerous failures live.
 *
 * <p><strong>The assertion that matters most is "the same message delivered twice produces
 * ONE audit row".</strong> The outbox delivers at-least-once, so this WILL happen in
 * production. A consumer that writes a second row would put a false entry in the
 * compliance record, and a consumer that writes NO row on the redelivery would be
 * ambiguous — is the second delivery a duplicate, or did the write fail?
 *
 * <p><strong>Why the transactional pairing is tested explicitly.</strong> The failure this
 * design exists to prevent is quiet: the dedup row commits, the audit write then fails, the
 * retry arrives and is swallowed as a duplicate, and the audit row is never written. Nothing
 * reports it. So the test makes the audit write fail and asserts that the dedup row went
 * away with it.
 *
 * <p><strong>Why the correlation ID is checked twice.</strong> Once for the header, and
 * once for the header WINNING over the body. The platform's contract is that the body is
 * the authority and the header is a copy — but the task says the correlation ID is "carried
 * through from the Kafka header", so the header is what the listener must read. A listener
 * that read only the body would pass the first test and fail the second.
 *
 * <p><strong>Why the failure test asserts on the OFFSET and on the DLT.</strong> Both.
 * The offset proves the message was not acknowledged; the DLT proves it was not simply
 * lost. A listener that swallowed the exception would show a committed offset and an empty
 * DLT — the message would be gone, and nothing would say so.
 */
@Testcontainers
class AuditEventListenerIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("ekyc")
            .withUsername("ek_admin")
            .withPassword("ek_admin")
            .withCopyFileToContainer(
                    MountableFile.forClasspathResource("db/test-schema-init.sql"),
                    "/docker-entrypoint-initdb.d/10-test-schemas.sql");

    @Container
    static final KafkaContainer KAFKA = new KafkaContainer(
            DockerImageName.parse("apache/kafka:3.9.0"))
            .withEnv("KAFKA_LISTENERS", "PLAINTEXT://:9092,BROKER://:9093,CONTROLLER://:9094");

    private static final String APP_ROLE_PASSWORD = "ekyc_local_dev";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /**
     * The audit consumer's DataSource.
     *
     * <p>One instance, shared by the template and the transaction manager — the same rule
     * the outbox's writer follows. Spring keys the thread-bound connection by the
     * DataSource INSTANCE, so two instances would mean two connections and the dedup
     * insert would commit on its own.
     */
    private static DataSource auditConsumerDataSource;

    private static DataSource auditConsumerDataSource() {
        if (auditConsumerDataSource == null) {
            var dataSource = new DriverManagerDataSource();
            dataSource.setDriverClassName("org.postgresql.Driver");
            dataSource.setUrl(POSTGRES.getJdbcUrl());
            dataSource.setUsername("ekyc_audit_consumer");
            dataSource.setPassword(APP_ROLE_PASSWORD);
            auditConsumerDataSource = dataSource;
        }
        return auditConsumerDataSource;
    }

    private static JdbcTemplate auditConsumerJdbcTemplate() {
        return new JdbcTemplate(auditConsumerDataSource());
    }

    private static TransactionTemplate transactionTemplate() {
        return new TransactionTemplate(new DataSourceTransactionManager(auditConsumerDataSource()));
    }

    @BeforeAll
    static void applyMigrations() {
        // The audit schema's DDL is the WORKER's (decision D20) — this is the production
        // migration, applied as the owner because the application roles have no DDL rights.
        Flyway.configure()
                .dataSource(ownerDataSource())
                .locations("classpath:db/migration/audit")
                .schemas("audit")
                .defaultSchema("audit")
                .createSchemas(false)
                .load()
                .migrate();

        // The shared schema's DDL is JAHID's (task 5.4, hand-off H4). The migration used
        // here is the worker's TEST FIXTURE of it.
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
     * Empties both tables before every test.
     *
     * <p>As the OWNER role: the audit consumer's role has INSERT and SELECT only, and a
     * test that quietly needed DELETE would be testing a role configuration the product
     * does not have.
     */
    @BeforeEach
    void clearTheTables() {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            statement.execute("TRUNCATE audit.audit_events");
            statement.execute("TRUNCATE shared.consumer_dedup");
        } catch (SQLException e) {
            throw new AssertionError(e);
        }
    }

    @Test
    @DisplayName("an audit event lands in the audit schema with the correlation ID intact")
    void anAuditEventLandsInTheAuditSchema() {
        UUID eventId = UUID.randomUUID();
        UUID clientId = UUID.randomUUID();
        String correlationId = "corr-" + UUID.randomUUID();

        deliver(envelope(eventId, clientId, correlationId), correlationId);

        awaitRow(eventId);

        AuditRow row = readRow(eventId);
        assertThat(row.eventId()).isEqualTo(eventId);
        assertThat(row.clientId()).isEqualTo(clientId);
        assertThat(row.correlationId())
                .as("the correlation ID must survive the trip through Kafka and into the "
                        + "stored row — it is what ties the API's log line, the worker's log "
                        + "line and the audit row together")
                .isEqualTo(correlationId);
        assertThat(row.eventType()).isEqualTo("DOCUMENT_UPLOADED");
        assertThat(row.actorType()).isEqualTo("USER");
        assertThat(row.actorId()).isNotNull();
        assertThat(row.occurredAt()).isNotNull();
        assertThat(row.payload())
                .as("the payload must be stored as it arrived")
                .contains("FRONT");
    }

    @Test
    @DisplayName("the same event delivered TWICE produces exactly ONE audit row")
    void theSameEventDeliveredTwiceProducesOneRow() {
        UUID eventId = UUID.randomUUID();
        UUID clientId = UUID.randomUUID();
        String correlationId = "corr-" + UUID.randomUUID();

        // BOTH deliveries go to the SAME topic, and each uses its OWN group id. So the
        // second container reads the topic from the beginning and sees the first message
        // again — a genuine redelivery, exactly as the outbox's at-least-once delivery
        // produces.
        String topic = uniqueTopic();

        try {
            startContainer(topic, "audit-it-" + UUID.randomUUID(), null, null);
            publish(topic, envelope(eventId, clientId, correlationId), correlationId);
            awaitRow(eventId);

            startContainer(topic, "audit-it-" + UUID.randomUUID(), null, null);
            publish(topic, envelope(eventId, clientId, correlationId), correlationId);
        } catch (Exception e) {
            throw new AssertionError(e);
        }

        // Give the duplicate delivery time to be processed before asserting.
        awaitQuiet();

        assertThat(countAuditRows(eventId))
                .as("the same event delivered twice must produce exactly ONE audit row — the "
                        + "outbox delivers at-least-once, so a duplicate WILL arrive")
                .isEqualTo(1);
    }

    @Test
    @DisplayName("the duplicate delivery is SKIPPED BY THE DEDUP CHECK — not blocked by the UNIQUE constraint")
    void theDuplicateDeliveryIsSkippedByTheDedupCheck() {
        UUID eventId = UUID.randomUUID();
        UUID clientId = UUID.randomUUID();
        String correlationId = "corr-" + UUID.randomUUID();

        // WHY THIS TEST EXISTS ALONGSIDE THE ROW-COUNT ONE.
        //
        // The audit table's `event_id` is UNIQUE, so a second INSERT of the same event
        // would be REJECTED by Postgres even if the dedup check were absent. The row-count
        // assertion alone therefore passes for the WRONG REASON: the second write is
        // stopped by a constraint violation, not skipped by the deduplication logic. And
        // the product's guarantee is the latter — a duplicate must be SKIPPED, not
        // attempted-and-failed, because an attempted-and-failed write means an exception,
        // which means a retry, which means the message goes to the dead-letter topic and
        // an operator has to look at it.
        //
        // So this test counts the WRITES, not the rows. A counting writer records every
        // attempt to append. With the dedup check working, the second delivery never
        // reaches the writer, so the count is 1.
        AtomicInteger writes = new AtomicInteger();

        AuditEventWriter countingWriter = event -> {
            writes.incrementAndGet();
            new AuditService(auditConsumerJdbcTemplate(), new AuditHashChain(MAPPER)).append(event);
        };

        String topic = uniqueTopic();

        try {
            startContainer(topic, "audit-it-" + UUID.randomUUID(), null, countingWriter);
            publish(topic, envelope(eventId, clientId, correlationId), correlationId);
            awaitRow(eventId);

            startContainer(topic, "audit-it-" + UUID.randomUUID(), null, countingWriter);
            publish(topic, envelope(eventId, clientId, correlationId), correlationId);
        } catch (Exception e) {
            throw new AssertionError(e);
        }

        awaitQuiet();

        assertThat(writes.get())
                .as("the duplicate delivery must be SKIPPED by the dedup check, not attempted "
                        + "and failed. The audit table's event_id is UNIQUE, so an attempted "
                        + "second write would be rejected by Postgres — the row count would "
                        + "still be 1, and the row-count test would pass for the wrong "
                        + "reason. But an attempted write raises an exception, which means a "
                        + "retry, which means a dead-letter and an operator")
                .isEqualTo(1);
    }

    @Test
    @DisplayName("the correlation ID comes from the Kafka HEADER, and the header WINS over the body")
    void theCorrelationIdComesFromTheHeader() {
        UUID eventId = UUID.randomUUID();
        UUID clientId = UUID.randomUUID();
        String headerCorrelationId = "from-the-header";
        String bodyCorrelationId = "from-the-body";

        EventEnvelope envelope = envelope(eventId, clientId, bodyCorrelationId);

        deliver(envelope, headerCorrelationId);

        awaitRow(eventId);

        assertThat(readRow(eventId).correlationId())
                .as("the task requires the correlation ID to be carried through FROM THE KAFKA "
                        + "HEADER. A listener that read only the body would pass a test that "
                        + "used the same value in both places — this one uses different values "
                        + "in each, so it can only pass if the header is read")
                .isEqualTo(headerCorrelationId);
    }

    @Test
    @DisplayName("the actor and the client_id come from the ENVELOPE")
    void theActorAndClientComeFromTheEnvelope() {
        UUID eventId = UUID.randomUUID();
        UUID clientId = UUID.randomUUID();

        // The actor id is NOT a UUID, on purpose. The contract types it as a String and
        // says so in its own example ("user-42"), and the audit table's actor_id column
        // is `text`. A worker that parsed the actor id as a UUID would reject this
        // perfectly legitimate event as a poison message and dead-letter it — a
        // compliance record lost over a type assumption.
        String actorId = "case-intake-service";

        EventEnvelope envelope = envelope(
                eventId,
                clientId,
                UUID.randomUUID().toString(),
                new Actor(ActorType.SERVICE, actorId),
                Map.of("caseId", "case-42"));

        deliver(envelope, UUID.randomUUID().toString());

        awaitRow(eventId);

        AuditRow row = readRow(eventId);
        assertThat(row.clientId())
                .as("the tenant must come from the envelope")
                .isEqualTo(clientId);
        assertThat(row.actorType())
                .as("the actor's type must come from the envelope")
                .isEqualTo("SERVICE");
        assertThat(row.actorId())
                .as("the actor's id must come from the envelope, and must be stored as TEXT — "
                        + "the contract types it as a String and the audit column is `text`, "
                        + "because an actor can be a user, a service or the system and not all "
                        + "of those ids are UUIDs")
                .isEqualTo(actorId);
    }

    @Test
    @DisplayName("an actor id that is NOT a UUID is stored, not dead-lettered")
    void aNonUuidActorIdIsStored() {
        UUID eventId = UUID.randomUUID();
        UUID clientId = UUID.randomUUID();

        // THE REGRESSION THIS TEST GUARDS.
        //
        // The actor id used to be typed as a UUID in the worker, and the listener parsed
        // it as one. The contract types it as a String and its own example is "user-42".
        // So every real event whose actor was a plain string identifier would have been
        // rejected by the listener with an IllegalArgumentException — which the error
        // handler classifies as NOT RETRYABLE, so it would go straight to the dead-letter
        // topic. The audit row would never be written. And because it was a poison
        // message, nothing would retry and nothing would report it beyond the DLT.
        //
        // The event would simply be MISSING from the compliance record.
        String actorId = "user-42";

        deliver(envelope(eventId, clientId, "corr-" + UUID.randomUUID(),
                new Actor(ActorType.USER, actorId), Map.of("documentType", "FRONT")),
                "corr-" + UUID.randomUUID());

        awaitRow(eventId);

        assertThat(readRow(eventId).actorId())
                .as("a non-UUID actor id must be stored verbatim. If the listener parsed it as "
                        + "a UUID, this event would have been dead-lettered and never recorded")
                .isEqualTo(actorId);
    }

    @Test
    @DisplayName("the PRODUCTION wiring puts the dedup insert and the audit write on ONE DataSource")
    void theProductionWiringSharesOneDataSource() {
        // WHY THIS TEST EXISTS.
        //
        // Every other test in this class builds its own wiring — and a wiring bug in the
        // production configuration would not show up in any of them. This is the most
        // dangerous bug in the whole consumer: if the dedup service's DataSource differs
        // from the transaction's DataSource, the dedup insert borrows its own connection
        // and commits on its own. Then a failure in the audit write leaves the dedup row
        // committed, the retry is swallowed as a duplicate, and the audit row is never
        // written. The event is lost, and nothing reports it.
        //
        // Spring keys the thread-bound connection by the DataSource INSTANCE, so the
        // assertion is about identity, not about equality.
        SchemaDataSourceProperties properties = new SchemaDataSourceProperties();
        properties.setUrl(POSTGRES.getJdbcUrl());
        properties.setPassword(APP_ROLE_PASSWORD);
        properties.setAuditConsumerPassword(APP_ROLE_PASSWORD);

        AuditConsumerConfig config = new AuditConsumerConfig();

        DataSource consumerDataSource = config.auditConsumerDataSource(properties);
        JdbcTemplate consumerJdbc = config.auditConsumerJdbcTemplate(consumerDataSource);
        PlatformTransactionManager transactionManager =
                config.auditConsumerTransactionManager(consumerDataSource);
        ConsumerDedupService dedupService = config.auditConsumerDedupService(consumerJdbc);
        TenantContext tenantContext = config.auditConsumerTenantContext(consumerJdbc);

        assertThat(transactionManager)
                .as("the transaction manager must be over the SAME DataSource instance the "
                        + "templates use, or the connection lookup misses and every write "
                        + "escapes the transaction")
                .isInstanceOf(DataSourceTransactionManager.class);

        assertThat(((DataSourceTransactionManager) transactionManager).getDataSource())
                .as("the transaction manager's DataSource must be the SAME INSTANCE the "
                        + "audit's JdbcTemplate is built on")
                .isSameAs(consumerDataSource);

        assertThat(consumerJdbc.getDataSource())
                .as("the audit's JdbcTemplate must be built on the audit consumer's DataSource")
                .isSameAs(consumerDataSource);

        // And the dedup service must be built on THAT SAME template's DataSource — this is
        // the assertion that catches the wiring bug.
        assertThat(dedupServiceDataSource(dedupService))
                .as("the dedup service must run on the audit consumer's DataSource, not the "
                        + "shared one. Two DataSources mean two connections and two commits, "
                        + "and the dedup row would survive a failed audit write — the retry "
                        + "would be swallowed as a duplicate and the audit row would be lost")
                .isSameAs(consumerDataSource);

        assertThat(tenantContextDataSource(tenantContext))
                .as("the tenant context must run on the audit consumer's DataSource, so that "
                        + "the set_config lands on the transaction's own connection — the one "
                        + "the RLS policy governs")
                .isSameAs(consumerDataSource);
    }

    /**
     * The DataSource a dedup service writes through.
     *
     * <p>Read reflectively because the service does not expose its template. The field name
     * is stable for as long as the service's internals are, and a rename would fail this
     * test loudly rather than silently weaken it.
     */
    private static DataSource dedupServiceDataSource(ConsumerDedupService service) {
        return serviceDataSource(service, "jdbc");
    }

    private static DataSource tenantContextDataSource(TenantContext tenantContext) {
        return serviceDataSource(tenantContext, "jdbc");
    }

    private static DataSource serviceDataSource(Object service, String fieldName) {
        try {
            var field = service.getClass().getDeclaredField(fieldName);
            field.setAccessible(true);
            JdbcTemplate template = (JdbcTemplate) field.get(service);
            return template.getDataSource();
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(
                    "could not read the '" + fieldName + "' field of " + service.getClass()
                            + ". If the field was renamed, this test must be updated to match "
                            + "— it is the assertion that catches the wiring bug", e);
        }
    }

    @Test
    @DisplayName("a failure INSIDE THE LISTENER propagates — the offset is not committed and the DLT gets it")
    void aFailureInsideTheListenerPropagates() throws Exception {
        UUID eventId = UUID.randomUUID();
        UUID clientId = UUID.randomUUID();
        String groupId = "audit-listener-failure-" + UUID.randomUUID();
        String topic = uniqueTopic();

        // The listener's OWN write fails. This is the case the task's requirement is about:
        // "failures must NOT be swallowed — let them propagate so the error handler retries
        // and eventually routes the DLT".
        //
        // The distinction from the test below is the whole point. That test's container
        // throws from the LISTENER ADAPTER, bypassing AuditEventListener entirely, so it
        // proves the ERROR HANDLER works. This one proves the LISTENER propagates — and a
        // listener that caught its own exception would pass the other test while
        // acknowledging a message it never wrote.
        AuditEventWriter failingWriter = event -> {
            throw new IllegalStateException("the audit write failed");
        };

        startContainer(topic, groupId, null, failingWriter);

        publish(topic, envelope(eventId, clientId, "corr-" + UUID.randomUUID()),
                "corr-" + UUID.randomUUID());

        ConsumerRecord<String, String> dead = consumeOne(topic + ".dlt");
        assertThat(dead)
                .as("a message whose audit write failed must reach the dead-letter topic")
                .isNotNull();

        Long committed = committedOffset(groupId, topic, 0);
        assertThat(committed)
                .as("the offset of a message whose audit write FAILED must not be committed. "
                        + "If the listener swallowed the exception, the container would treat "
                        + "the message as processed, commit the offset, and the audit row "
                        + "would never be written — and nothing would report it")
                .isNull();

        assertThat(countAuditRows(eventId))
                .as("no audit row may exist for a message whose write failed")
                .isZero();
    }

    @Test
    @DisplayName("a failure is NOT swallowed — the offset is not committed and the message reaches the DLT")
    void aFailureIsNotSwallowed() throws Exception {
        UUID eventId = UUID.randomUUID();
        UUID clientId = UUID.randomUUID();
        String groupId = "audit-failure-" + UUID.randomUUID();
        String topic = uniqueTopic();

        // A listener that always throws. This is the shape of a broken database, a broken
        // payload shape, or any other condition the listener cannot recover from.
        AtomicInteger handlerCalls = new AtomicInteger();
        startFailingContainer(topic, groupId, handlerCalls);

        publish(topic, envelope(eventId, clientId, "corr-" + UUID.randomUUID()),
                "corr-" + UUID.randomUUID());

        // The message must reach the DLT — visible, not gone.
        ConsumerRecord<String, String> dead = consumeOne(topic + ".dlt");
        assertThat(dead)
                .as("a message the listener could not process must reach the dead-letter "
                        + "topic. A listener that swallowed the exception would lose it "
                        + "entirely")
                .isNotNull();

        // And the offset must not have moved.
        Long committed = committedOffset(groupId, topic, 0);
        assertThat(committed)
                .as("the offset of a message the listener FAILED on must not be committed. If "
                        + "it were, the message would be silently swallowed — the container "
                        + "would record it as processed and never deliver it again, and the "
                        + "audit row would never be written")
                .isNull();

        assertThat(countAuditRows(eventId))
                .as("no audit row may exist for a message that failed")
                .isZero();
    }

    /**
     * A topic name unique to this call.
     *
     * <p>Unique per test so no test can read another's traffic. This is not cosmetic: a
     * container with a fresh group id reads from the BEGINNING of its topic, so on a
     * shared topic it would see every message any earlier test published.
     */
    private static String uniqueTopic() {
        return "audit-it-" + UUID.randomUUID().toString().substring(0, 8);
    }

    @Test
    @DisplayName("the dedup insert and the audit insert commit TOGETHER — a failed write leaves no dedup row")
    void theDedupAndAuditInsertsCommitTogether() {
        UUID eventId = UUID.randomUUID();
        UUID clientId = UUID.randomUUID();

        // A writer that always fails, standing in for a database that rejects the insert.
        AuditEventWriter failingWriter = event -> {
            throw new IllegalStateException("the audit write failed");
        };

        assertThatThrownBy(() -> transactionTemplate().executeWithoutResult(status -> {
            JdbcTemplate jdbc = auditConsumerJdbcTemplate();
            ConsumerDedupService dedup = new ConsumerDedupService(jdbc);
            new TenantContext(jdbc).setClientId(clientId);

            dedup.isDuplicate(AuditEventListener.CONSUMER_NAME, eventId, clientId);
            failingWriter.append(null);
        }))
                .isInstanceOf(IllegalStateException.class);

        assertThat(countDedupRows(eventId))
                .as("the dedup row must have rolled back WITH the audit write. If it had "
                        + "committed on its own, the retry would be swallowed as a duplicate "
                        + "and the audit row would never be written — silently")
                .isZero();
    }

    @Test
    @DisplayName("a successful delivery leaves BOTH the dedup row and the audit row")
    void aSuccessfulDeliveryLeavesBothRows() {
        UUID eventId = UUID.randomUUID();
        UUID clientId = UUID.randomUUID();
        String correlationId = "corr-" + UUID.randomUUID();

        deliver(envelope(eventId, clientId, correlationId), correlationId);

        awaitRow(eventId);

        assertThat(countDedupRows(eventId))
                .as("the dedup row is the record that this consumer has processed the event — "
                        + "without it, the next delivery would be processed again")
                .isEqualTo(1);
        assertThat(countAuditRows(eventId)).isEqualTo(1);
    }

    @Test
    @DisplayName("the audit consumer's role can INSERT but NOT UPDATE or DELETE an audit row")
    void theAuditConsumerRoleCannotModifyAnAuditRow() {
        UUID eventId = UUID.randomUUID();
        UUID clientId = UUID.randomUUID();
        String correlationId = "corr-" + UUID.randomUUID();

        deliver(envelope(eventId, clientId, correlationId), correlationId);
        awaitRow(eventId);

        // The audit table is append-only BY DESIGN — tamper evidence depends on nobody
        // being able to modify or remove a row. The audit consumer has the same narrow
        // rights as ekyc_audit_app, so the exception to the "one schema, one role" rule
        // does not weaken this.
        assertThatThrownBy(() -> {
            try (Connection connection = auditConsumerConnection();
                    Statement statement = connection.createStatement()) {
                statement.executeUpdate("UPDATE audit.audit_events SET event_type = 'TAMPERED'");
            }
        })
                .isInstanceOf(SQLException.class)
                .satisfies(e -> assertThat(e.getMessage()).containsIgnoringCase("permission denied"));

        assertThatThrownBy(() -> {
            try (Connection connection = auditConsumerConnection();
                    Statement statement = connection.createStatement()) {
                statement.executeUpdate("DELETE FROM audit.audit_events");
            }
        })
                .isInstanceOf(SQLException.class)
                .satisfies(e -> assertThat(e.getMessage()).containsIgnoringCase("permission denied"));
    }

    @Test
    @DisplayName("an audit row is INVISIBLE without the tenant context — the RLS policy denies it")
    void anAuditRowIsInvisibleWithoutTheTenantContext() {
        UUID eventId = UUID.randomUUID();
        UUID clientId = UUID.randomUUID();
        String correlationId = "corr-" + UUID.randomUUID();

        deliver(envelope(eventId, clientId, correlationId), correlationId);
        awaitRow(eventId);

        // The audit table has FORCE ROW LEVEL SECURITY with the canonical tenant policy. A
        // read with no `app.client_id` set must see NO rows — default-deny. This is what
        // stops a query that forgot to establish its tenant context from reading another
        // tenant's rows.
        //
        // The count runs on a RAW template — no transaction, no context — because the whole
        // point is that the context is ABSENT.
        Integer visibleWithoutContext = auditConsumerJdbcTemplate().queryForObject(
                "SELECT count(*) FROM audit.audit_events WHERE event_id = ?", Integer.class, eventId);

        assertThat(visibleWithoutContext)
                .as("with no tenant context set, the RLS policy must hide every row. If a row "
                        + "were visible here, the policy was not applied")
                .isZero();

        // And with the RIGHT context it IS visible — so the assertion above is about the
        // policy, not about the row being absent.
        assertThat(countAuditRows(eventId))
                .as("the row must be visible with its own tenant's context — otherwise the "
                        + "assertion above would pass because the row was never written")
                .isEqualTo(1);
    }

    // ---------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------

    /**
     * Delivers one envelope through a real listener container and waits for the row.
     *
     * <p>Each delivery uses its OWN group id AND its OWN topic. The topic matters as much
     * as the group: a container with a fresh group id and {@code auto-offset-reset=earliest}
     * reads the topic from the BEGINNING, so on a shared topic it would see every message
     * any earlier test published — and each of those is a different event, so each would be
     * written. That is not a product bug, it is test isolation: with a shared topic the
     * "the duplicate is skipped" test counts writes to OTHER tests' events and fails for no
     * reason.
     */
    private void deliver(EventEnvelope envelope, String headerCorrelationId) {
        try {
            String topic = uniqueTopic();
            startContainer(topic, "audit-it-" + UUID.randomUUID(), null, null);
            publish(topic, envelope, headerCorrelationId);
            awaitRow(UUID.fromString(envelope.eventId()));
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    /**
     * Starts a listener container wired the way production wires it.
     *
     * <p>The listener, the dedup service, the transaction and the tenant context are all
     * built the way {@link AuditConsumerConfig} builds them — over ONE DataSource, so the
     * dedup insert and the audit insert share a connection.
     */
    private void startContainer(String topic, String groupId, AtomicInteger handlerCalls) {
        startContainer(topic, groupId, handlerCalls, null);
    }

    /**
     * Starts a listener container wired the way production wires it.
     *
     * <p>The listener, the dedup service, the transaction and the tenant context are all
     * built the way {@link AuditConsumerConfig} builds them — over ONE DataSource, so the
     * dedup insert and the audit insert share a connection.
     *
     * @param writer a writer to use instead of the production one; {@code null} means the
     *                production one
     */
    private void startContainer(String topic, String groupId, AtomicInteger handlerCalls,
            AuditEventWriter override) {
        JdbcTemplate jdbc = auditConsumerJdbcTemplate();
        TransactionTemplate transactions = transactionTemplate();

        AuditEventWriter writer = override != null
                ? override
                : new AuditService(jdbc, new AuditHashChain(MAPPER));

        AuditEventListener listener = new AuditEventListener(
                new ConsumerDedupService(jdbc),
                writer,
                new AuditProjectionWriter(jdbc),
                transactions,
                new TenantContext(jdbc));

        ContainerProperties containerProperties = new ContainerProperties(topic);
        // The PRODUCTION ack mode, read from the production bean. Hardcoding it here
        // would leave the bean untested.
        containerProperties.setAckMode(new DltErrorHandlerConfig().workerAckMode());

        var consumerFactory =
                new DefaultKafkaConsumerFactory<String, EventEnvelope>(consumerConfig(groupId));

        ConcurrentMessageListenerContainer<String, EventEnvelope> container =
                new ConcurrentMessageListenerContainer<>(consumerFactory, containerProperties);

        var errorHandler = new DltErrorHandlerConfig().dltErrorHandler(
                new DltErrorHandlerConfig().deadLetterPublishingRecoverer(dltKafkaTemplate()),
                new DltErrorHandlerConfig().dltRetryBackOff());
        container.setCommonErrorHandler(errorHandler);

        // THE ACKNOWLEDGEMENT IS PART OF THE PATTERN UNDER TEST. The container runs under
        // MANUAL_IMMEDIATE, so a listener that never acknowledges leaves the group's
        // committed offset at `-`. The production container in
        // {@code AuditConsumerConfig} acknowledges; this one must too, or the test would
        // exercise a shape the production code does not use.
        container.setupMessageListener((AcknowledgingMessageListener<String, EventEnvelope>)
                (record, acknowledgment) -> {
                    if (handlerCalls != null) {
                        handlerCalls.incrementAndGet();
                    }
                    listener.onEvent(record.value(), record.headers());
                    acknowledgment.acknowledge();
                });

        container.start();
    }

    /**
     * Starts a container whose listener always throws.
     */
    private void startFailingContainer(String topic, String groupId, AtomicInteger handlerCalls) {
        ContainerProperties containerProperties = new ContainerProperties(topic);
        containerProperties.setAckMode(new DltErrorHandlerConfig().workerAckMode());

        var consumerFactory =
                new DefaultKafkaConsumerFactory<String, EventEnvelope>(consumerConfig(groupId));

        ConcurrentMessageListenerContainer<String, EventEnvelope> container =
                new ConcurrentMessageListenerContainer<>(consumerFactory, containerProperties);

        var errorHandler = new DltErrorHandlerConfig().dltErrorHandler(
                new DltErrorHandlerConfig().deadLetterPublishingRecoverer(dltKafkaTemplate()),
                new DltErrorHandlerConfig().dltRetryBackOff());
        container.setCommonErrorHandler(errorHandler);

        // The failing listener NEVER acknowledges — that is the point. The offset must not
        // advance for a message that was not handled, so the error handler owns it.
        container.setupMessageListener((AcknowledgingMessageListener<String, EventEnvelope>)
                (record, acknowledgment) -> {
                    handlerCalls.incrementAndGet();
                    throw new IllegalStateException("the audit write failed");
                });

        container.start();
    }

    /**
     * The consumer configuration.
     *
     * <p><strong>The deserialization properties are the PRODUCTION ones for the audit
     * consumer</strong> — the typed variant, so the consumer deserializes straight into
     * {@link EventEnvelope}. Using the untyped variant here would make the test prove
     * something the product does not do: the product's audit consumer receives a typed
     * envelope, and a payload whose shape does not match the contract must fail in the
     * deserializer, where the error handler can classify it as a poison message.
     */
    private Map<String, Object> consumerConfig(String groupId) {
        Map<String, Object> props = new java.util.HashMap<>();
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers());
        props.put(ConsumerConfig.GROUP_ID_CONFIG, groupId);
        props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        // The PRODUCTION deserialization properties, for the typed audit consumer.
        props.putAll(new DltErrorHandlerConfig().typedConsumerDeserializerProperties(EventEnvelope.class));
        props.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
        return props;
    }

    /**
     * Publishes an envelope, as the platform's outbox publisher does: a JSON OBJECT, with
     * the correlation ID as a header.
     */
    private void publish(String topic, EventEnvelope envelope, String correlationId) throws Exception {
        Map<String, Object> props = new java.util.HashMap<>();
        props.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers());
        props.put(ProducerConfig.ACKS_CONFIG, "all");
        props.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
        props.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, JsonSerializer.class);

        var factory = new DefaultKafkaProducerFactory<String, Object>(
                props, new StringSerializer(), new JsonSerializer<Object>().noTypeInfo());
        var template = new KafkaTemplate<>(factory);

        ProducerRecord<String, Object> record = new ProducerRecord<>(topic, "key-1", envelope);
        record.headers().add("correlationId", correlationId.getBytes(StandardCharsets.UTF_8));

        template.send(record).get(30, java.util.concurrent.TimeUnit.SECONDS);
    }

    /**
     * The real {@link EventEnvelope} from {@code ekyc-common-contracts}.
     *
     * <p><strong>Why this is the contract's type and not a map.</strong> Hand-off H1 is
     * closed: the contracts jar is published, so the test builds the very type the API
     * produces. A map carrying the nine agreed field names would be a SECOND copy of the
     * contract in the test suite — the thing H1 exists to prevent. It would pass while the
     * real envelope had a tenth field the worker silently ignored, which is exactly the
     * drift the contract is supposed to prevent.
     *
     * <p>Note the actor's id: {@code "user-42"}, NOT a UUID. The contract types it as a
     * {@code String} and its own example is a plain string, because an actor can be a
     * customer id, a staff id, a service name or the name of a rule. The audit table's
     * {@code actor_id} column is {@code text} for the same reason. A worker that parsed the
     * actor id as a UUID would reject a perfectly legitimate event as a poison message and
     * dead-letter it — losing a compliance record over a type assumption.
     */
    private EventEnvelope envelope(UUID eventId, UUID clientId, String correlationId) {
        return envelope(eventId, clientId, correlationId, new Actor(ActorType.USER, "user-42"),
                Map.of("documentType", "FRONT"));
    }

    /**
     * The real envelope, with the actor and the payload supplied by the caller.
     */
    private EventEnvelope envelope(UUID eventId, UUID clientId, String correlationId,
            Actor actor, Map<String, Object> payload) {
        try {
            return EventEnvelope.of(
                    eventId.toString(),
                    "DOCUMENT_UPLOADED",
                    Instant.parse("2026-12-01T10:15:00Z"),
                    clientId.toString(),
                    Environment.SANDBOX,
                    correlationId,
                    actor,
                    MAPPER.readTree(MAPPER.writeValueAsString(payload)));
        } catch (JsonProcessingException e) {
            throw new AssertionError("the test payload could not be turned into a JSON tree", e);
        }
    }

    /**
     * Waits for the audit row to appear.
     *
     * <p>The container consumes asynchronously, so the test has to wait. The wait is bounded
     * so a genuine failure reports as a failed assertion rather than a hung test.
     */
    private void awaitRow(UUID eventId) {
        long deadline = System.currentTimeMillis() + 30_000;
        while (System.currentTimeMillis() < deadline) {
            if (countAuditRows(eventId) > 0) {
                return;
            }
            sleep(100);
        }
        throw new AssertionError(
                "the audit row for event " + eventId + " never appeared. The listener must have "
                        + "failed, and the failure must have propagated — but no row was written");
    }

    /**
     * Waits a moment, so an asynchronous delivery has a chance to be processed before a
     * count is asserted.
     */
    private void awaitQuiet() {
        sleep(3_000);
    }

    private void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    private int countAuditRows(UUID eventId) {
        // The audit table has FORCE ROW LEVEL SECURITY, so the count must run with the
        // tenant context set or it would see no rows at all — and the test would pass for
        // the wrong reason.
        //
        // The context is the row's OWN client. The policy matches the context to the row's
        // client_id, so any other client would see none of the rows.
        UUID clientId = clientIdOf(eventId);
        if (clientId == null) {
            return 0;
        }
        Integer count = transactionTemplate().execute(status -> {
            status.setRollbackOnly();
            new TenantContext(auditConsumerJdbcTemplate()).setClientId(clientId);
            return auditConsumerJdbcTemplate().queryForObject(
                    "SELECT count(*) FROM audit.audit_events WHERE event_id = ?", Integer.class, eventId);
        });
        return count == null ? 0 : count;
    }

    /**
     * The tenant that owns an event.
     *
     * <p>Read as the OWNER, which bypasses the RLS policy — so the test can find out which
     * tenant a row belongs to before it sets a context to read it.
     */
    private UUID clientIdOf(UUID eventId) {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            ResultSet rs = statement.executeQuery(
                    "SELECT client_id FROM audit.audit_events WHERE event_id = '"
                            + eventId + "'");
            return rs.next() ? rs.getObject("client_id", UUID.class) : null;
        } catch (SQLException e) {
            throw new AssertionError(e);
        }
    }

    private int countDedupRows(UUID eventId) {
        Integer count = auditConsumerJdbcTemplate().queryForObject(
                "SELECT count(*) FROM shared.consumer_dedup WHERE event_id = ?", Integer.class, eventId);
        return count == null ? 0 : count;
    }

    private AuditRow readRow(UUID eventId) {
        UUID clientId = clientIdOf(eventId);
        assertThat(clientId)
                .as("the audit row must exist — the owner can see it regardless of the RLS "
                        + "policy, so this distinguishes 'the row is missing' from 'the row is "
                        + "hidden by the policy'")
                .isNotNull();

        List<AuditRow> rows = transactionTemplate().execute(status -> {
            status.setRollbackOnly();
            new TenantContext(auditConsumerJdbcTemplate()).setClientId(clientId);
            return auditConsumerJdbcTemplate().query(
                    "SELECT event_id, client_id, event_type, actor_type, actor_id, "
                            + "correlation_id, occurred_at, payload::text, sequence_number, "
                            + "previous_hash, event_hash, payload_hash "
                            + "FROM audit.audit_events WHERE event_id = ?",
                    (rs, rowNum) -> new AuditRow(
                            rs.getObject("event_id", UUID.class),
                            rs.getObject("client_id", UUID.class),
                            rs.getString("event_type"),
                            rs.getString("actor_type"),
                            // actor_id is a TEXT column, not a uuid — the audit table's
                            // actor may be a user, a service or the system, and the
                            // platform does not assume every actor id is a UUID.
                            rs.getString("actor_id"),
                            rs.getString("correlation_id"),
                            rs.getTimestamp("occurred_at"),
                            rs.getString("payload"),
                            rs.getLong("sequence_number"),
                            rs.getString("previous_hash"),
                            rs.getString("event_hash"),
                            rs.getString("payload_hash")),
                    eventId);
        });
        assertThat(rows).as("the audit row must be readable").isNotNull().hasSize(1);
        return rows.get(0);
    }

    private record AuditRow(
            UUID eventId,
            UUID clientId,
            String eventType,
            String actorType,
            String actorId,
            String correlationId,
            java.sql.Timestamp occurredAt,
            String payload,
            long sequenceNumber,
            String previousHash,
            String eventHash,
            String payloadHash) {
    }

    /**
     * The offset committed for a group and partition, or {@code null} if none is committed.
     */
    private Long committedOffset(String groupId, String topic, int partition) {
        Map<String, Object> props = new java.util.HashMap<>();
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers());
        props.put(ConsumerConfig.GROUP_ID_CONFIG, groupId);
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);

        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(props)) {
            var committed = consumer.committed(
                    new org.apache.kafka.common.TopicPartition(topic, partition));
            return committed == null ? null : committed.offset();
        }
    }

    /**
     * Consumes one record from the topic, or {@code null} if none arrives.
     */
    private ConsumerRecord<String, String> consumeOne(String topic) {
        Map<String, Object> props = new java.util.HashMap<>();
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers());
        props.put(ConsumerConfig.GROUP_ID_CONFIG, "audit-reader-" + UUID.randomUUID());
        props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);

        List<ConsumerRecord<String, String>> received = new ArrayList<>();

        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(props)) {
            consumer.subscribe(List.of(topic));

            long deadline = System.currentTimeMillis() + 60_000;
            while (received.isEmpty() && System.currentTimeMillis() < deadline) {
                ConsumerRecords<String, String> polled = consumer.poll(Duration.ofMillis(500));
                for (ConsumerRecord<String, String> record : polled) {
                    received.add(record);
                }
            }
        }

        return received.isEmpty() ? null : received.get(0);
    }

    private KafkaTemplate<String, Object> dltKafkaTemplate() {
        Map<String, Object> props = new java.util.HashMap<>();
        props.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers());
        props.put(ProducerConfig.ACKS_CONFIG, "all");

        var factory = new DefaultKafkaProducerFactory<String, Object>(
                props, new StringSerializer(), new com.ekyc.worker.config.DltValueSerializer());
        return new KafkaTemplate<>(factory);
    }

    private static DataSource ownerDataSource() {
        var dataSource = new DriverManagerDataSource();
        dataSource.setDriverClassName("org.postgresql.Driver");
        dataSource.setUrl(POSTGRES.getJdbcUrl());
        dataSource.setUsername(POSTGRES.getUsername());
        dataSource.setPassword(POSTGRES.getPassword());
        return dataSource;
    }

    private Connection ownerConnection() throws SQLException {
        return DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    private Connection auditConsumerConnection() throws SQLException {
        return DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), "ekyc_audit_consumer", APP_ROLE_PASSWORD);
    }
}
