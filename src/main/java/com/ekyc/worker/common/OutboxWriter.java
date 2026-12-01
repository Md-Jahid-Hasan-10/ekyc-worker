package com.ekyc.worker.common;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Connection;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceUtils;

/**
 * Writes an event to {@code shared.outbox} <strong>inside the caller's transaction</strong>.
 *
 * <p><strong>This class is the reason no event is ever lost.</strong> The problem it solves is
 * the dual write: a business transaction that both changes the database and publishes to
 * Kafka. There are two ways to order those, and both fail:
 *
 * <ul>
 *   <li><strong>Publish first, then commit.</strong> If the transaction rolls back, the event
 *       was already on the broker — the consumers act on something that never happened.
 *   <li><strong>Commit first, then publish.</strong> If the process dies in between, the
 *       transaction is durable and the event is not. The event is gone.
 * </ul>
 *
 * <p>The outbox removes the ordering question entirely. The row is written <em>in the same
 * transaction</em> as the business change, so the database decides both or neither. A separate
 * poller then moves rows from the table to Kafka, and a row that was committed is a row that
 * will be published — no matter when the process restarts.
 *
 * <p><strong>Two rules this class must not break.</strong>
 *
 * <ol>
 *   <li><strong>It must not open its own transaction.</strong> It writes through the caller's
 *       {@link JdbcTemplate}, so it joins whatever transaction is already running. If it
 *       started one of its own, the row would commit independently of the business change and
 *       the guarantee would be gone. This is why there is no {@code @Transactional} on any
 *       method here — the annotation would be a lie: it would mean "start a new transaction",
 *       not "join the current one". A caller that needs the row in its transaction must
 *       already be inside one.
 *
 *       <p><strong>How the join happens.</strong> The {@link JdbcTemplate} this writer is given
 *       must be transaction-aware — that is, built on a {@code DataSource} that a
 *       {@code DataSourceTransactionManager} manages. Spring's {@code DataSourceUtils} then
 *       hands the writer the very connection the caller's transaction is running on, instead
 *       of borrowing a second connection from the pool. A plain, non-transaction-aware
 *       {@code JdbcTemplate} would take a fresh connection with its own autocommit, and the
 *       row would commit on its own — the exact failure this class exists to prevent. In the
 *       running application the {@code @Transactional} caller supplies this automatically; the
 *       integration test does it explicitly with a {@code DataSourceTransactionManager}.
 *   <li><strong>It must not mark the row as published.</strong> {@code published_at} stays
 *       {@code NULL}. That is the poller's job (task 5.3), and setting it here would mean
 *       claiming the event reached Kafka when nothing has been published yet.
 * </ol>
 *
 * <p><strong>Why {@code event_id} is a column and not only a field in the payload</strong>
 * (decision D16): deduplication is a database constraint, and a constraint needs a column. The
 * unique index on {@code event_id} is what makes the outbox safe to publish at-least-once — a
 * duplicate is rejected by Postgres, not by application code that someone might forget to
 * write.
 *
 * <p><strong>The envelope is read reflectively.</strong> {@code EventEnvelope} lives in
 * {@code ekyc-common-contracts} and does not exist yet — it is Jahid's task 2.1, and hand-off
 * H1 says never to hand-write a second copy of it in the worker. So this class does not
 * compile against a type that does not exist; it reads the nine agreed fields off whatever
 * envelope it is given, by name, exactly as the correlation-ID interceptor in
 * {@link com.ekyc.worker.config.EventPublisherConfig} already does. When the real record
 * lands, this code needs no change — only the reflective lookups stop being reflective.
 *
 * <p><strong>Column set.</strong> The insert uses exactly the columns MASTER.md task 5.4
 * specifies, in the order they are specified, so the two sides of the seam cannot drift:
 * {@code event_id}, {@code aggregate_type}, {@code aggregate_id}, {@code topic},
 * {@code event_type}, {@code payload}, {@code correlation_id}, {@code client_id},
 * {@code environment}, {@code created_at}, {@code published_at}, {@code attempts}.
 *
 * <p><strong>The guard.</strong> Joining the caller's transaction is only true when the
 * {@link JdbcTemplate}'s DataSource is the one a transaction manager manages. A caller that
 * supplies a template built on a different DataSource would silently get a write that
 * commits on its own. {@link #write(Object, boolean)} therefore fails loudly when it is
 * asked to require a transaction and none is running, instead of letting the mistake turn
 * into a phantom event weeks later.
 */
public class OutboxWriter {

    /**
     * The topic the event will be published to.
     *
     * <p>Topic names are a shared contract and live in {@code ekyc-common-contracts}. Until
     * that library carries them, they are passed in as a plain string — the caller decides,
     * and the value ends up in the {@code topic} column for the poller to use.
     */
    private final String topic;

    /**
     * The aggregate this event is about — the entity the event happened to.
     *
     * <p>{@code aggregate_id} is one half of the Kafka message key (decision D17: the key is
     * {@code clientId:aggregateId}), so events about one case land in one partition and stay
     * in order.
     */
    private final String aggregateType;

    private final UUID aggregateId;

    private final JdbcTemplate jdbc;

    private final ObjectMapper objectMapper;

    /**
     * Creates a writer bound to one aggregate.
     *
     * @param topic         the Kafka topic the event will be published to
     * @param aggregateType the aggregate type, e.g. {@code "application"}
     * @param aggregateId   the aggregate's id — the per-entity ordering key
     * @param jdbc          the {@code shared} schema's {@link JdbcTemplate}; the caller's
     *                      transaction runs on it
     * @param objectMapper  used to serialise the envelope to JSON
     */
    public OutboxWriter(
            String topic,
            String aggregateType,
            UUID aggregateId,
            JdbcTemplate jdbc,
            ObjectMapper objectMapper) {
        this.topic = topic;
        this.aggregateType = aggregateType;
        this.aggregateId = aggregateId;
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
    }

    /**
     * Writes the event to the outbox, inside the caller's transaction.
     *
     * <p>Returns the {@code event_id} — the idempotency key — so the caller can log it or
     * correlate on it.
     *
     * <p><strong>Not annotated {@code @Transactional}, on purpose.</strong> The method must
     * inherit the caller's transaction, not begin one. If it began its own, the outbox row
     * would commit even when the business transaction rolled back, and the whole mechanism
     * would be defeated. When there is no ambient transaction, the write joins whatever the
     * {@link JdbcTemplate}'s DataSource does by default (autocommit) — which is correct for a
     * caller that genuinely wants the event to stand alone, and wrong for every other caller,
     * which is why every real caller is {@code @Transactional}.
     *
     * @param envelope the event envelope; the nine fields are read from it
     * @return the {@code event_id} written
     */
    public UUID write(Object envelope) {
        return write(envelope, false);
    }

    /**
     * Writes the event to the outbox, requiring that a transaction is already running.
     *
     * <p>This is the variant every production caller should use. It fails loudly when there
     * is no ambient transaction, instead of quietly writing the row with autocommit — which
     * would let the event survive a business rollback, and the product would then publish an
     * event for a change that never happened.
     *
     * <p><strong>Why a check rather than trust.</strong> The write joins the caller's
     * transaction because Spring's {@code DataSourceUtils} hands back the connection the
     * transaction already holds. That works when the {@link JdbcTemplate}'s DataSource is the
     * one a {@code DataSourceTransactionManager} manages. If a caller supplies a template
     * built on a different DataSource — a mistake that is easy to make and hard to see —
     * the write would silently escape the transaction. The check turns that mistake into a
     * stack trace at the moment of the write, instead of a duplicate or phantom event weeks
     * later.
     *
     * @param envelope        the event envelope; the nine fields are read from it
     * @param requireTransaction whether an ambient transaction must be present
     * @return the {@code event_id} written
     */
    public UUID write(Object envelope, boolean requireTransaction) {
        if (requireTransaction && !isTransactionActive()) {
            throw new IllegalStateException(
                    "the outbox write must happen inside the caller's transaction, and none is "
                            + "running. Without one, the row would commit on its own and "
                            + "survive a business rollback — the exact dual-write failure the "
                            + "outbox exists to prevent. Check that the caller is "
                            + "@Transactional and that the JdbcTemplate's DataSource is the one "
                            + "the transaction manager manages.");
        }

        Map<String, Object> envelopeFields = readEnvelope(envelope);

        UUID eventId = asUuid(envelopeFields.get("eventId"), "eventId");
        String eventType = asString(envelopeFields.get("eventType"), "eventType");
        String correlationId = asString(envelopeFields.get("correlationId"), "correlationId");
        UUID clientId = asUuid(envelopeFields.get("clientId"), "clientId");
        String eventEnvironment = asString(envelopeFields.get("environment"), "environment");
        Instant occurredAt = asInstant(envelopeFields.get("occurredAt"), "occurredAt");

        String payloadJson = serialiseEnvelope(envelopeFields);

        jdbc.update(
                """
                INSERT INTO shared.outbox (
                    event_id, aggregate_type, aggregate_id, topic, event_type,
                    payload, correlation_id, client_id, environment,
                    created_at, published_at, attempts
                ) VALUES (?, ?, ?, ?, ?, ?::jsonb, ?, ?, ?, ?, NULL, 0)
                """,
                eventId,
                aggregateType,
                aggregateId,
                topic,
                eventType,
                payloadJson,
                UUID.fromString(correlationId),
                clientId,
                eventEnvironment,
                Timestamp.from(occurredAt));

        return eventId;
    }

    /**
     * Is a transaction currently running on this thread, for THIS writer's DataSource?
     *
     * <p>True when the {@link JdbcTemplate}'s DataSource has a connection bound to the current
     * thread by a transaction manager — which is exactly the connection the insert will use.
     *
     * <p>The check is deliberately about <em>this</em> DataSource, not about "is any
     * transaction running". A transaction on some other DataSource would commit this write
     * independently, which is the failure this guard exists to catch.
     */
    private boolean isTransactionActive() {
        DataSource dataSource = jdbc.getDataSource();
        if (dataSource == null) {
            return false;
        }
        // DataSourceUtils.getConnection returns the thread-bound, transaction-managed
        // connection when there is one — the same connection the insert below will use.
        // It is obtained here only to inspect it, and released immediately.
        Connection connection = DataSourceUtils.getConnection(dataSource);
        try {
            return DataSourceUtils.isConnectionTransactional(connection, dataSource);
        } finally {
            DataSourceUtils.releaseConnection(connection, dataSource);
        }
    }

    /**
     * Reads the nine agreed envelope fields off the envelope.
     *
     * <p>Reflective, because {@code EventEnvelope} does not exist yet (hand-off H1). The field
     * names are the contract from MASTER.md task 2.1: {@code eventId}, {@code eventType},
     * {@code version}, {@code occurredAt}, {@code clientId}, {@code environment},
     * {@code correlationId}, {@code actor}, {@code payload}.
     */
    private Map<String, Object> readEnvelope(Object envelope) {
        if (envelope == null) {
            throw new IllegalArgumentException("the envelope must not be null");
        }

        Map<String, Object> fields = new LinkedHashMap<>();
        for (String field : ENVELOPE_FIELDS) {
            fields.put(field, readField(envelope, field));
        }
        return fields;
    }

    /**
     * The envelope's nine fields, in the order task 2.1 lists them.
     */
    private static final String[] ENVELOPE_FIELDS = {
        "eventId", "eventType", "version", "occurredAt",
        "clientId", "environment", "correlationId", "actor", "payload"
    };

    private Object readField(Object envelope, String field) {
        // A record exposes its component as an accessor with the same name.
        try {
            var getter = envelope.getClass().getMethod(field);
            return getter.invoke(envelope);
        } catch (ReflectiveOperationException ignored) {
            // Fall through to the map shape below.
        }

        // A plain Map carries the same names.
        if (envelope instanceof Map<?, ?> map) {
            return map.get(field);
        }

        throw new IllegalArgumentException(
                "the envelope does not expose '" + field + "'. The outbox writer needs the nine "
                        + "fields agreed in MASTER.md task 2.1; a different envelope shape will "
                        + "fail here rather than write a malformed outbox row.");
    }

    /**
     * Serialises the envelope for the {@code payload} column.
     *
     * <p><strong>The column holds the WHOLE envelope, not just the envelope's {@code payload}
     * field.</strong> The published Kafka message must be the envelope — hand-off H6 says the
     * {@code shared.outbox} writer publishes "the same envelope shape Yamin's consumer
     * expects", and the consumer reads {@code eventType}, {@code occurredAt} and {@code actor}
     * off the message. So the whole envelope is stored, and the poller (task 5.3) publishes
     * this column verbatim.
     *
     * <p><strong>Why the envelope's fields are ALSO columns.</strong> Decision D16 exists so
     * the publisher does not have to re-parse the payload JSON to route the message: the
     * topic, the Kafka key ({@code clientId:aggregateId}), the dedup key
     * ({@code event_id}) and the event type are all available as scalars. The JSON is the
     * message body; the columns are the index.
     *
     * <p>The envelope's field names are the nine from MASTER.md task 2.1. They are written
     * here as-is rather than taken from Jackson's bean naming, because the serialised shape
     * IS the contract and must not drift with a naming strategy.
     */
    private String serialiseEnvelope(Map<String, Object> envelopeFields) {
        Map<String, Object> envelope = new LinkedHashMap<>();
        for (Map.Entry<String, Object> field : envelopeFields.entrySet()) {
            envelope.put(field.getKey(), field.getValue());
        }
        try {
            return objectMapper.writeValueAsString(envelope);
        } catch (Exception e) {
            throw new IllegalArgumentException("the envelope could not be serialised", e);
        }
    }

    private String asString(Object value, String field) {
        if (value == null) {
            throw new IllegalArgumentException(
                    "the envelope's '" + field + "' must not be null — the outbox row needs it");
        }
        return value.toString();
    }

    private UUID asUuid(Object value, String field) {
        String raw = asString(value, field);
        try {
            return UUID.fromString(raw);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(
                    "the envelope's '" + field + "' must be a UUID, but was '" + raw + "'", e);
        }
    }

    private Instant asInstant(Object value, String field) {
        if (value instanceof Instant instant) {
            return instant;
        }
        String raw = asString(value, field);
        try {
            return Instant.parse(raw);
        } catch (java.time.format.DateTimeParseException e) {
            throw new IllegalArgumentException(
                    "the envelope's '" + field + "' must be an ISO-8601 instant, but was '"
                            + raw + "'", e);
        }
    }
}
