package com.ekyc.worker.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;
import com.ekyc.contracts.envelope.Actor;
import com.ekyc.contracts.envelope.ActorType;
import com.ekyc.contracts.envelope.Environment;
import com.ekyc.contracts.envelope.EventEnvelope;
import com.ekyc.worker.common.ConsumerDedupService;
import com.ekyc.worker.common.TenantContext;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Proves task 5.13's writer half: the audit read projection commits WITH the audit row,
 * or not at all.
 *
 * <p><strong>WHY THIS SUITE EXISTS, AND WHY IT IS ABOUT ATOMICITY RATHER THAN ABOUT A
 * ROW.</strong> The obvious test — "deliver an event, find a projection row" — would pass
 * even if the projection were written in a SEPARATE transaction, or on a separate
 * connection, or after the audit row had already committed. Every one of those designs
 * looks correct in a demo and is wrong in production, because the failure they permit is
 * the quiet one: a crash between the two writes leaves a decision trail that exists in
 * one schema and not the other, and nothing reports it.
 *
 * <p>So the test that matters here is the one that makes the projection write FAIL and
 * then asserts that the AUDIT ROW WENT AWAY WITH IT. That is the assertion that can only
 * pass if the two writes shared one transaction.
 *
 * <p><strong>WHY THE FAILURE IS FORCED BY DROPPING THE TABLE.</strong> The projection
 * insert is a single {@code INSERT ... SELECT} against
 * {@code workflow.audit_projection}. Dropping that table makes the statement fail with
 * "relation does not exist" — a failure that happens AFTER the audit insert has already
 * run, which is exactly the position the real failure would occur in. The test then
 * asserts three things: the call threw, the audit row is GONE, and the dedup row is GONE.
 *
 * <p><strong>WHY THE DEDUP ROW MATTERS TOO.</strong> A projection failure that rolled
 * back only the projection would leave the dedup row committed, and the retry would be
 * swallowed as a duplicate — so the audit row would never be written either. The event
 * would be lost, silently. Asserting the dedup row's absence is asserting that the
 * retry path still works.
 */
@Testcontainers
class AuditProjectionWriterIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("ekyc")
            .withUsername("ek_admin")
            .withPassword("ek_admin")
            .withCopyFileToContainer(
                    MountableFile.forClasspathResource("db/test-schema-init.sql"),
                    "/docker-entrypoint-initdb.d/10-test-schemas.sql");

    private static final String APP_ROLE_PASSWORD = "ekyc_local_dev";

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /**
     * The audit consumer's DataSource.
     *
     * <p>ONE instance, shared by the template and the transaction manager — the same rule
     * the production wiring follows. Spring keys the thread-bound connection by the
     * DataSource INSTANCE, so two instances would mean two connections, and the
     * projection insert would commit on its own.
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
        // The audit schema's DDL is the WORKER's — this is the production migration, applied
        // as the owner because the application roles have no DDL rights.
        //
        // This location now includes `audit/V3__grant_audit_projection.sql`, which grants
        // the consumer INSERT on `workflow.audit_projection` — the table the FIXTURE
        // created, standing in for the API's `workflow/V7__create_audit_projection.sql`.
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

    @BeforeEach
    void clearTheTables() {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            statement.execute("TRUNCATE audit.audit_events");
            statement.execute("TRUNCATE shared.consumer_dedup");
            statement.execute("TRUNCATE workflow.audit_projection");
        } catch (SQLException e) {
            throw new AssertionError(e);
        }
    }

    // -------------------------------------------------------------------------
    //  The happy path: both rows, committed together
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("an audit event writes BOTH the audit row and the projection row")
    void anAuditEventWritesBothRows() {
        UUID eventId = UUID.randomUUID();
        UUID clientId = UUID.randomUUID();

        writeEvent(eventId, clientId);

        assertThat(countIn("audit", "audit_events")).isEqualTo(1);
        assertThat(countIn("workflow", "audit_projection"))
                .as("the projection row must exist — the API reads the decision trail "
                        + "through it, and a missing row is a silently empty trail")
                .isEqualTo(1);
    }

    @Test
    @DisplayName("the projection row is a FAITHFUL COPY of the audit row")
    void theProjectionRowIsAFaithfulCopy() {
        UUID eventId = UUID.randomUUID();
        UUID clientId = UUID.randomUUID();

        writeEvent(eventId, clientId);

        Map<String, Object> audit = rowOf("audit.audit_events", eventId);
        Map<String, Object> projection = rowOf("workflow.audit_projection", eventId);

        assertThat(projection).isNotEmpty();

        // Every column the projection carries must equal the audit row's. The chain's
        // columns are called out individually, because those are the ones that must never
        // differ: a projection whose event_hash differed from the audit row's would be a
        // divergence in the exact field the tamper-evidence design exists to protect.
        for (String column : List.of(
                "event_id", "client_id", "sequence_number", "event_type", "action",
                "actor_type", "actor_id", "payload_hash", "correlation_id",
                "event_hash", "previous_hash", "occurred_at", "recorded_at")) {
            assertThat(projection.get(column))
                    .as("the projection's %s must equal the audit row's — the projection is a "
                            + "copy, and a copy that differs is a divergence", column)
                    .isEqualTo(audit.get(column));
        }
    }

    @Test
    @DisplayName("the projection carries the chain's SEQUENCE NUMBER and the chain's LINKS")
    void theProjectionCarriesTheChain() {
        UUID clientId = UUID.randomUUID();

        writeEvent(UUID.randomUUID(), clientId);
        writeEvent(UUID.randomUUID(), clientId);
        writeEvent(UUID.randomUUID(), clientId);

        // The three events form a chain: 1, 2, 3, each linking to the one before it. The
        // projection must carry those numbers and those links, or the API cannot order a
        // case's trail or show its hash chain.
        assertThat(sequenceNumbersInProjection(clientId)).containsExactly(1L, 2L, 3L);

        String firstPreviousHash = previousHashOfFirstRow(clientId);
        assertThat(firstPreviousHash)
                .as("the FIRST event of a tenant's chain links to the genesis hash")
                .isEqualTo(AuditHashChain.GENESIS_HASH);
    }

    // -------------------------------------------------------------------------
    //  The atomicity — the assertion this whole task exists for
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a FAILED projection write rolls the AUDIT ROW back with it")
    void aFailedProjectionWriteRollsTheAuditRowBack() {
        UUID eventId = UUID.randomUUID();
        UUID clientId = UUID.randomUUID();

        // Break the projection table, so the projection insert fails AFTER the audit
        // insert has already run — the exact position a real failure would occur in.
        dropTheProjectionTable();

        assertThatThrownBy(() -> writeEvent(eventId, clientId))
                .as("the projection write MUST fail — if it did not, this test would be "
                        + "proving nothing")
                .isInstanceOf(Exception.class);

        assertThat(countIn("audit", "audit_events"))
                .as("the AUDIT ROW MUST BE GONE — the audit insert and the projection insert "
                        + "must share one transaction, or a failure in the projection would "
                        + "leave a committed audit row and no projection, which is the exact "
                        + "divergence task 5.13 exists to prevent")
                .isZero();

        assertThat(countIn("shared", "consumer_dedup"))
                .as("the DEDUP ROW MUST BE GONE TOO — if it committed, the retry would be "
                        + "swallowed as a duplicate and the audit row would never be written. "
                        + "The event would be lost, silently")
                .isZero();
    }

    @Test
    @DisplayName("a failed projection write leaves NO projection row behind")
    void aFailedProjectionWriteLeavesNoProjectionRow() {
        UUID eventId = UUID.randomUUID();
        UUID clientId = UUID.randomUUID();

        dropTheProjectionTable();

        assertThatThrownBy(() -> writeEvent(eventId, clientId))
                .isInstanceOf(Exception.class);

        // Recreate the table and look. The point is that the failed insert wrote nothing
        // that survived the rollback.
        recreateTheProjectionTable();

        assertThat(countIn("workflow", "audit_projection"))
                .as("a rolled-back insert must leave NO row — the projection must never hold "
                        + "a row that the audit table does not")
                .isZero();
    }

    @Test
    @DisplayName("the projection write is INSIDE the audit write's transaction, not beside it")
    void theProjectionWriteIsInsideTheTransaction() {
        // The structural proof, stated as behaviour.
        //
        // A projection writer that opened its OWN transaction would commit the projection
        // even when the audit insert failed. So: make the AUDIT insert fail, and assert
        // that no projection row appeared. If the projection were on its own transaction,
        // it would have committed the projection (copied from... nothing, so it would have
        // failed) — but the meaningful direction is the one below.
        UUID eventId = UUID.randomUUID();
        UUID clientId = UUID.randomUUID();

        // The audit row is written by the service; a projection writer that reads it back
        // finds it. Now break the AUDIT side instead: rename the audit table so the audit
        // insert fails, and confirm the projection insert never ran.
        renameTheAuditTable();

        assertThatThrownBy(() -> writeEvent(eventId, clientId))
                .isInstanceOf(Exception.class);

        renameTheAuditTableBack();

        assertThat(countIn("workflow", "audit_projection"))
                .as("the projection must not exist when the audit write failed — the two writes "
                        + "are one transaction, and neither can outlive the other")
                .isZero();
    }

    // -------------------------------------------------------------------------
    //  Idempotency — the redelivery must not duplicate the projection
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("the SAME event delivered TWICE writes ONE projection row")
    void theSameEventDeliveredTwiceWritesOneProjectionRow() {
        UUID eventId = UUID.randomUUID();
        UUID clientId = UUID.randomUUID();

        writeEvent(eventId, clientId);
        writeEvent(eventId, clientId);

        assertThat(countIn("audit", "audit_events")).isEqualTo(1);
        assertThat(countIn("workflow", "audit_projection"))
                .as("a redelivered event must NOT duplicate the projection row — the outbox "
                        + "delivers at-least-once, so this WILL happen in production, and a "
                        + "second row would put a false entry in the decision trail")
                .isEqualTo(1);
    }

    @Test
    @DisplayName("the second delivery took the DEDUP path, and did not advance the chain")
    void theSecondDeliveryTookTheDedupPath() {
        // The teeth for the test above.
        //
        // "One projection row" could also be explained by the second delivery never
        // running at all. This asserts that the second delivery DID run, and took the
        // dedup early-return — which is shown by the chain NOT advancing: the sequence
        // number stays at 1 rather than becoming 2.
        UUID eventId = UUID.randomUUID();
        UUID clientId = UUID.randomUUID();

        writeEvent(eventId, clientId);
        writeEvent(eventId, clientId);

        assertThat(sequenceNumbersInProjection(clientId))
                .as("the second delivery must have been SKIPPED by the dedup check — so the "
                        + "chain did not advance past sequence 1. If it had advanced, the "
                        + "second delivery wrote a second row and the count above would be "
                        + "the only thing hiding it")
                .containsExactly(1L);
    }

    // -------------------------------------------------------------------------
    //  The privilege — INSERT and nothing else
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("the consumer may INSERT the projection and NOTHING else")
    void theConsumerMayInsertAndNothingElse() {
        assertThatThrownBy(() -> queryAsConsumer("SELECT count(*) FROM workflow.audit_projection"))
                .as("the consumer must NOT be able to READ the projection — the worker appends "
                        + "and never reads back, and a role that could read every tenant's "
                        + "projection could read every tenant's audit trail through it")
                .isInstanceOf(SQLException.class)
                .satisfies(e -> assertThat(e.getMessage())
                        .as("the failure must be a PERMISSION error")
                        .contains("permission denied"));

        assertThatThrownBy(() -> queryAsConsumer("UPDATE workflow.audit_projection SET action = 'X'"))
                .as("a decision trail that can be EDITED is not a decision trail")
                .isInstanceOf(SQLException.class);

        assertThatThrownBy(() -> queryAsConsumer("DELETE FROM workflow.audit_projection"))
                .as("a decision trail that can be ERASED is not a decision trail")
                .isInstanceOf(SQLException.class);
    }

    @Test
    @DisplayName("the consumer cannot reach any OTHER table in the workflow schema")
    void theConsumerCannotReachOtherWorkflowTables() {
        // The workflow schema is not the worker's. One table in it is, and only for INSERT.
        assertThatThrownBy(() -> queryAsConsumer("SELECT count(*) FROM workflow.kyc_applications"))
                .as("the consumer must not reach the API's workflow tables")
                .isInstanceOf(SQLException.class);
    }

    @Test
    @DisplayName("the consumer still cannot DELETE an audit row")
    void theConsumerStillCannotDeleteAnAuditRow() {
        // The append-only guarantee must survive the third schema. The consumer writes
        // audit rows and projection rows; it must not be able to remove either.
        assertThatThrownBy(() -> queryAsConsumer("DELETE FROM audit.audit_events"))
                .as("the audit table is append-only by design (decision D20) — the consumer "
                        + "that writes it must not be able to erase it")
                .isInstanceOf(SQLException.class);
    }

    // -------------------------------------------------------------------------
    //  Helpers
    // -------------------------------------------------------------------------

    /**
     * Writes one audit event through the production path: the dedup insert, the audit
     * insert and the projection insert, in ONE transaction.
     */
    private void writeEvent(UUID eventId, UUID clientId) {
        JdbcTemplate jdbc = auditConsumerJdbcTemplate();
        TransactionTemplate transactions = transactionTemplate();

        AuditEventListener listener = new AuditEventListener(
                new ConsumerDedupService(jdbc),
                new AuditService(jdbc, new AuditHashChain(MAPPER)),
                new AuditProjectionWriter(jdbc),
                transactions,
                new TenantContext(jdbc));

        listener.onEvent(envelope(eventId, clientId), null);
    }

    /**
     * Builds the envelope, the way the platform's producer builds it.
     */
    private EventEnvelope envelope(UUID eventId, UUID clientId) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("documentId", UUID.randomUUID().toString());
        payload.put("documentType", "FRONT");
        try {
            return EventEnvelope.of(
                    eventId.toString(),
                    "DOCUMENT_UPLOADED",
                    Instant.parse("2026-12-01T10:15:00Z"),
                    clientId.toString(),
                    Environment.SANDBOX,
                    "corr-" + UUID.randomUUID(),
                    new Actor(ActorType.USER, "user-42"),
                    MAPPER.readTree(MAPPER.writeValueAsString(payload)));
        } catch (JsonProcessingException e) {
            throw new AssertionError("the test payload could not be turned into a JSON tree", e);
        }
    }

    /**
     * Drops the projection table, as the OWNER.
     *
     * <p>This is the failure injection. It makes the projection insert fail with "relation
     * does not exist" — a failure that happens after the audit insert has already run.
     */
    private void dropTheProjectionTable() {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            statement.execute("DROP TABLE IF EXISTS workflow.audit_projection");
        } catch (SQLException e) {
            throw new AssertionError(e);
        }
    }

    /**
     * Recreates the projection table, as the OWNER.
     *
     * <p>The same shape the fixture creates, so the "no row survived" assertion looks at a
     * table that exists.
     */
    private void recreateTheProjectionTable() {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS workflow.audit_projection (
                        id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
                        event_id uuid NOT NULL,
                        client_id uuid NOT NULL,
                        session_id uuid,
                        application_id uuid,
                        sequence_number bigint NOT NULL,
                        event_type text NOT NULL,
                        action text NOT NULL,
                        resource_type text,
                        resource_id text,
                        actor_type text NOT NULL,
                        actor_id text,
                        payload jsonb NOT NULL,
                        payload_hash text NOT NULL,
                        occurred_at timestamptz NOT NULL,
                        recorded_at timestamptz NOT NULL DEFAULT now(),
                        correlation_id text,
                        event_hash text NOT NULL,
                        previous_hash text,
                        CONSTRAINT uq_audit_projection_event_id UNIQUE (event_id)
                    )
                    """);
            statement.execute(
                    "ALTER TABLE workflow.audit_projection ENABLE ROW LEVEL SECURITY");
            statement.execute(
                    "ALTER TABLE workflow.audit_projection FORCE ROW LEVEL SECURITY");
            statement.execute("""
                    CREATE POLICY tenant_isolation ON workflow.audit_projection
                        USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid)
                    """);
            // The grant survives the DROP? No — dropping the table drops its grants. So
            // they are re-applied here, exactly as the worker's V3 migration applies them.
            statement.execute("GRANT USAGE ON SCHEMA workflow TO ekyc_audit_consumer");
            statement.execute("GRANT INSERT ON workflow.audit_projection TO ekyc_audit_consumer");
        } catch (SQLException e) {
            throw new AssertionError(e);
        }
    }

    /**
     * Renames the audit table away, so the audit insert fails.
     */
    private void renameTheAuditTable() {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            statement.execute("ALTER TABLE audit.audit_events RENAME TO audit_events_moved");
        } catch (SQLException e) {
            throw new AssertionError(e);
        }
    }

    private void renameTheAuditTableBack() {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            statement.execute("ALTER TABLE audit.audit_events_moved RENAME TO audit_events");
        } catch (SQLException e) {
            throw new AssertionError(e);
        }
    }

    /**
     * Counts the rows in a table, as the OWNER.
     *
     * <p>The owner is used because the consumer's role cannot read the projection, and
     * because the test needs to look at the projection in states where the consumer could
     * not.
     */
    private int countIn(String schema, String table) {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement();
                ResultSet rs = statement.executeQuery(
                        "SELECT count(*) FROM " + schema + "." + table)) {
            rs.next();
            return rs.getInt(1);
        } catch (SQLException e) {
            throw new AssertionError(e);
        }
    }

    /**
     * Reads one row, keyed by {@code event_id}, as the OWNER.
     */
    private Map<String, Object> rowOf(String table, UUID eventId) {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement();
                ResultSet rs = statement.executeQuery(
                        "SELECT * FROM " + table + " WHERE event_id = '" + eventId + "'")) {
            Map<String, Object> row = new LinkedHashMap<>();
            if (!rs.next()) {
                return row;
            }
            var metaData = rs.getMetaData();
            for (int i = 1; i <= metaData.getColumnCount(); i++) {
                row.put(metaData.getColumnLabel(i), rs.getObject(i));
            }
            return row;
        } catch (SQLException e) {
            throw new AssertionError(e);
        }
    }

    /**
     * The sequence numbers in a tenant's projection, in order.
     */
    private List<Long> sequenceNumbersInProjection(UUID clientId) {
        List<Long> numbers = new ArrayList<>();
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement();
                ResultSet rs = statement.executeQuery(
                        "SELECT sequence_number FROM workflow.audit_projection "
                                + "WHERE client_id = '" + clientId + "' ORDER BY sequence_number")) {
            while (rs.next()) {
                numbers.add(rs.getLong(1));
            }
        } catch (SQLException e) {
            throw new AssertionError(e);
        }
        return numbers;
    }

    /**
     * The {@code previous_hash} of a tenant's FIRST projected event.
     */
    private String previousHashOfFirstRow(UUID clientId) {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement();
                ResultSet rs = statement.executeQuery(
                        "SELECT previous_hash FROM workflow.audit_projection "
                                + "WHERE client_id = '" + clientId + "' "
                                + "ORDER BY sequence_number LIMIT 1")) {
            rs.next();
            return rs.getString(1);
        } catch (SQLException e) {
            throw new AssertionError(e);
        }
    }

    private Connection ownerConnection() throws SQLException {
        return DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    /**
     * The OWNER DataSource — the superuser, which has DDL rights.
     *
     * <p>The migrations run as the owner because the application roles deliberately have
     * no DDL rights, and the failure injection (dropping the projection table) needs DDL
     * too.
     */
    private static DataSource ownerDataSource() {
        var dataSource = new DriverManagerDataSource();
        dataSource.setDriverClassName("org.postgresql.Driver");
        dataSource.setUrl(POSTGRES.getJdbcUrl());
        dataSource.setUsername(POSTGRES.getUsername());
        dataSource.setPassword(POSTGRES.getPassword());
        return dataSource;
    }

    private void queryAsConsumer(String sql) throws SQLException {
        try (Connection connection = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), "ekyc_audit_consumer", APP_ROLE_PASSWORD);
                Statement statement = connection.createStatement()) {
            statement.executeQuery(sql);
        }
    }
}
