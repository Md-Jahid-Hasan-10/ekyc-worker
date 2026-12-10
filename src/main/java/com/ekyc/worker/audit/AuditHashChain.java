package com.ekyc.worker.audit;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Map;

/**
 * Computes the audit chain's hashes.
 *
 * <p><strong>This class is pure.</strong> It touches no database, opens no transaction and
 * holds no state. That is deliberate: the hash formula is the one thing in the audit module
 * that must be reproducible by anyone, at any time, from the same inputs — including a
 * compliance auditor who is not running this code. A hash computation that depended on a
 * database connection, a clock or a thread-local could not be reproduced outside the system
 * that produced it, and a tamper-evidence mechanism you cannot independently recompute is a
 * claim rather than a property.
 *
 * <p><strong>The formula is canonical.</strong> Decision D19:
 *
 * <pre>{@code
 *   event_hash = SHA-256( previous_hash || client_id || sequence_number ||
 *                          event_type || actor_type || actor_id ||
 *                          canonical_payload_json || occurred_at )
 * }</pre>
 *
 * <p>The field ORDER and the field SET are both part of the contract. Every link in every
 * chain in every tenant's history was computed this way. Changing the order, dropping a
 * field or adding one makes previously written chains stop verifying — and the failure is
 * silent, because a chain that does not verify looks exactly like a chain that was
 * tampered with.
 *
 * <p><strong>Why the canonical payload is hashed and not the raw JSON.</strong> The same
 * logical event must always produce the same hash. If the payload were serialised with
 * whatever key order the map happened to have, two events with identical content but
 * different key order would produce different hashes — and the chain would break on
 * verification with no way to tell why. So the payload is canonicalised first: keys sorted,
 * no insignificant whitespace, and the same canonical form is hashed twice — once alone as
 * {@code payload_hash}, and once as part of the chain input as {@code event_hash}.
 *
 * <p><strong>Why {@code payload_hash} is a separate column.</strong> It detects a changed
 * payload on its own, independently of the chain. The chain detects a changed row by
 * breaking a link; the payload hash detects a changed payload by not matching. They fail in
 * different ways and they are evidence of different things: a broken chain says "a row was
 * altered"; a mismatched payload hash says "the content of this row's payload is not what
 * was recorded". A tamperer who recomputed the chain would have to recompute every
 * subsequent hash too — and the payload hash is what shows the payload itself was changed.
 */
public class AuditHashChain {

    /**
     * The genesis value: the {@code previous_hash} of the first event in a client's chain.
     *
     * <p>64 zeros — the hex SHA-256 digest of nothing. It is a constant rather than
     * {@code NULL} because a {@code NULL} previous hash would make the chain's first link
     * unverifiable: there would be no value to compare the first hash against.
     */
    public static final String GENESIS_HASH = "0".repeat(64);

    /**
     * The precision the {@code occurred_at} column can hold, and therefore the precision
     * the hash may cover.
     *
     * <p>{@code timestamptz} stores microseconds. Postgres does not store the bytes it is
     * given — it converts the value to its own internal representation and re-serialises
     * it on the way out — and that conversion is LOSSY for anything finer.
     */
    private static final java.time.temporal.ChronoUnit STORED_PRECISION =
            java.time.temporal.ChronoUnit.MICROS;

    /**
     * The instant as it will be STORED, and therefore as it must be hashed.
     *
     * <p><strong>WHY THIS EXISTS — MEASURED, NOT ASSUMED.</strong> The chain's contract is
     * "the hash is recomputable from the row's own columns". The verifier does exactly
     * that: it re-reads {@code occurred_at} from the table and re-hashes it. So the value
     * that is hashed and the value that is stored have to be THE SAME VALUE — and for a
     * while they were not.
     *
     * <p>The event arrives from Kafka with a nanosecond-precision instant:
     *
     * <pre>
     *   envelope.occurredAt = 2026-12-10T09:31:06.543696889Z
     *   hashed as            2026-12-10T09:31:06.543696889Z
     *   stored as            2026-12-10T09:31:06.543697     ← ROUNDED, by Postgres
     *   re-read as           2026-12-10T09:31:06.543697Z     ← 6 digits, not 9
     * </pre>
     *
     * <p>The stored value is what the verifier re-hashes, and it is not the value that was
     * hashed. So EVERY chain in EVERY tenant failed to verify, and the failure reported
     * itself as tamper evidence:
     *
     * <pre>
     *   ERROR audit chain verification FAILED: client 25a94f38-… —
     *   the event hash does not match the event's contents:
     *   the event at sequence 1 was altered (broken at sequence 1)
     * </pre>
     *
     * <p>Nothing had been altered. The verifier was reading a lossy column and comparing it
     * against a lossless hash. This is the worst kind of false positive: a tamper alarm
     * that fires on an untouched chain trains everyone to ignore the alarm, and the one
     * real tamper is then ignored too.
     *
     * <p><strong>WHY TRUNCATION, AND NOT A COPY OF POSTGRES'S ROUNDING.</strong> Postgres
     * rounds fractional seconds half-to-EVEN when it converts to its internal
     * representation. Mirroring that rule in Java would work, and it would also couple the
     * hash contract to a rounding behaviour that is an implementation detail of one
     * database version — the same mistake {@link #canonicaliseStoredPayload} exists to
     * avoid, in a different guise. A future Postgres that changed the rule would silently
     * invalidate every chain in the platform.
     *
     * <p>Truncation has no such dependency. A value already at microsecond precision
     * round-trips through {@code timestamptz} EXACTLY — there is nothing left for the
     * database to round — so the stored value and the hashed value are the same value by
     * construction, whatever the database does with the parts it cannot represent.
     *
     * <p><strong>WHY TRUNCATION AND NOT ROUNDING.</strong> Truncation is also the
     * conservative direction: it moves the timestamp EARLIER or leaves it, never later. A
     * chain's sequence numbers and the chain's timestamps both increase, and truncation
     * preserves that ordering exactly.
     *
     * <p><strong>WHAT THIS DOES NOT FIX.</strong> Rows written before this change were
     * hashed with the nanosecond instant, and no rewrite of them can make them verify —
     * the information needed to do it was never stored. They stay in the chain (their
     * LINKS are intact; only their recomputation fails), and the verifier reports them as
     * broken. That is the honest answer: a chain written with a lossy hash input cannot
     * be verified, and pretending otherwise would be the false "valid" this whole
     * mechanism exists to prevent.
     *
     * @param occurredAt the instant as it arrived, at any precision
     * @return the same instant at the precision the database can hold
     */
    public java.time.Instant storedPrecision(java.time.Instant occurredAt) {
        return occurredAt == null ? null : occurredAt.truncatedTo(STORED_PRECISION);
    }

    /**
     * The field separator in the canonical hash input.
     *
     * <p>A separator that cannot appear in any of the fields, so that two different field
     * sets cannot produce the same concatenation. Without it, {@code ("ab", "c")} and
     * {@code ("a", "bc")} would hash identically — and a hash that does not distinguish
     * those is not a hash of the data.
     *
     * <p><strong>It is written as the escape sequence, not as a literal NUL character.</strong>
     * The two compile to the same string, but a literal NUL byte in a source file makes git
     * treat the file as binary — so the diff for this class is unreadable, the change cannot
     * be reviewed, and the separator is invisible in every editor. The escape sequence is the
     * same byte at runtime and keeps the source reviewable.
     */
    private static final String FIELD_SEPARATOR = "\0";

    private final ObjectMapper objectMapper;

    /**
     * Creates a hash chain.
     *
     * @param objectMapper used to canonicalise the payload; it is configured for sorted keys
     */
    public AuditHashChain(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    /**
     * The canonical JSON of a payload: sorted keys, no insignificant whitespace.
     *
     * <p><strong>This is the form that is hashed, so it must be stable.</strong> Jackson's
     * {@code ORDER_MAP_ENTRIES_BY_KEYS} makes the key order deterministic; the maps are built
     * as {@code LinkedHashMap}s by the listener, so the ordering is stable end to end.
     *
     * @param payload the payload to canonicalise
     * @return the canonical JSON
     */
    public String canonicalPayloadJson(Map<String, Object> payload) {
        try {
            return objectMapper
                    .writer()
                    .with(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
                    .writeValueAsString(payload == null ? Map.of() : payload);
        } catch (Exception e) {
            throw new IllegalArgumentException("the audit payload could not be serialised", e);
        }
    }

    /**
     * The canonical form of a payload that has been through the database.
     *
     * <p><strong>Why this exists, and why the verifier MUST use it.</strong> The payload
     * column is {@code jsonb}, and Postgres does not store the bytes it was given. It
     * stores a parsed tree and re-serialises it on the way out, and that re-serialisation
     * is NOT byte-identical to what was inserted:
     *
     * <pre>
     *   written:   {"alpha":0,"middle":{"nested":"value"},"zeta":"last"}
     *   read back: {"zeta": "last", "alpha": 0, "middle": {"nested": "value"}}
     * </pre>
     *
     * <p>The key order differs and there are spaces after the separators. So the text the
     * verifier reads back from the database is NOT the text the writer hashed, and hashing
     * it directly would make EVERY chain fail to verify — including the untampered ones.
     *
     * <p>And hashing the raw stored text instead would be worse than useless: it would
     * make the hash depend on Postgres's JSON formatting, which is an implementation
     * detail of one database version. A different major version could reformat the output
     * and silently invalidate every chain in the platform.
     *
     * <p><strong>So the canonical form is re-derived from the stored text.</strong> The
     * stored text is parsed and canonicalised again by the SAME canonicaliser the writer
     * used. Jackson's sorted-key compact form is stable under a {@code jsonb} round trip
     * for everything the audit trail carries: key order is re-sorted, and whitespace is
     * re-normalised, so the two forms agree. One canonicaliser, two callers — the writer
     * and the verifier cannot drift apart.
     *
     * <p><strong>One caveat, stated rather than hidden.</strong> {@code jsonb} normalises
     * some number literals on the way in: {@code 1e2} is stored as {@code 100}. The
     * listener converts every JSON number to a {@code BigDecimal} before it reaches the
     * writer, so the number the writer hashes ({@code 100}) is the number the database
     * stores ({@code 100}) — they agree. A payload that reached the writer as raw JSON
     * text, bypassing the listener's conversion, could disagree here; there is no such
     * path today, and {@link AuditEventListener#asPayload} is the only way a payload
     * enters the audit trail.
     *
     * @param storedJsonText the payload as read back from the database
     * @return the canonical JSON
     */
    public String canonicaliseStoredPayload(String storedJsonText) {
        if (storedJsonText == null || storedJsonText.isBlank()) {
            return canonicalPayloadJson(Map.of());
        }
        try {
            Object parsed = objectMapper.readValue(storedJsonText, Object.class);
            if (parsed instanceof Map<?, ?> map) {
                return canonicalPayloadJson(toStringKeyedMap(map));
            }
            return canonicalPayloadJson(Map.of("value", parsed));
        } catch (Exception e) {
            throw new IllegalArgumentException(
                    "the stored audit payload could not be canonicalised", e);
        }
    }

    /**
     * Converts a parsed JSON object's keys to strings, recursively.
     *
     * <p>Jackson parses a JSON object into a map whose keys are already strings, but the
     * static type does not say so, and the canonicaliser needs a {@code Map<String,
     * Object>} to sort.
     */
    private Map<String, Object> toStringKeyedMap(Map<?, ?> map) {
        Map<String, Object> result = new java.util.LinkedHashMap<>();
        map.forEach((key, value) -> result.put(String.valueOf(key), value));
        return result;
    }

    /**
     * The payload hash: SHA-256 over the canonical payload JSON alone.
     *
     * <p>Independent of the chain. It detects a changed payload even if the chain itself
     * were bypassed.
     *
     * @param canonicalPayloadJson the canonical payload JSON
     * @return the lowercase hex digest
     */
    public String payloadHash(String canonicalPayloadJson) {
        return sha256Hex(canonicalPayloadJson);
    }

    /**
     * The chain hash of one event — decision D19, in its exact field order.
     *
     * <p><strong>The order is canonical and must not change.</strong> Every link in every
     * chain is computed this way; changing the order or dropping a field makes previously
     * written chains stop verifying.
     *
     * @param previousHash        the previous event's hash, or {@link #GENESIS_HASH}
     * @param clientId            the tenant
     * @param sequenceNumber      the event's position in the tenant's chain
     * @param eventType           the event's type
     * @param actorType           the actor's type
     * @param actorId             the actor's id; {@code null} becomes the empty string
     * @param canonicalPayloadJson the canonical payload JSON
     * @param occurredAt          when the event happened
     * @return the lowercase hex digest
     */
    public String eventHash(
            String previousHash,
            java.util.UUID clientId,
            long sequenceNumber,
            String eventType,
            String actorType,
            String actorId,
            String canonicalPayloadJson,
            String occurredAt) {

        String canonicalInput = String.join(
                FIELD_SEPARATOR,
                previousHash == null ? GENESIS_HASH : previousHash,
                clientId == null ? "" : clientId.toString(),
                Long.toString(sequenceNumber),
                eventType == null ? "" : eventType,
                actorType == null ? "" : actorType,
                actorId == null ? "" : actorId,
                canonicalPayloadJson,
                occurredAt == null ? "" : occurredAt);

        return sha256Hex(canonicalInput);
    }

    /**
     * The chain hash of one event, with the event's own fields read off it.
     *
     * <p>A convenience over the explicit form, for the write path. The verify path uses the
     * explicit form, because it must be able to hash the values it READ FROM THE TABLE
     * rather than the values the event object carries — that is the whole point of
     * verification.
     *
     * @param event                the event
     * @param sequenceNumber       the event's allocated position
     * @param previousHash         the previous event's hash, or {@link #GENESIS_HASH}
     * @param canonicalPayloadJson the canonical payload JSON
     * @return the lowercase hex digest
     */
    public String eventHash(
            AuditEvent event,
            long sequenceNumber,
            String previousHash,
            String canonicalPayloadJson) {
        return eventHash(
                event,
                sequenceNumber,
                previousHash,
                canonicalPayloadJson,
                storedPrecision(event.occurredAt()));
    }

    /**
     * The chain hash of one event, with the event's own fields read off it and the
     * timestamp given explicitly.
     *
     * <p><strong>WHY THE TIMESTAMP IS A PARAMETER AND NOT TAKEN FROM THE EVENT.</strong>
     * The write path must hash the instant it is going to STORE, and the stored instant is
     * the event's instant at the database's precision — not the event's instant as it
     * arrived. Passing it in makes the caller responsible for the value that will be
     * persisted, which is the only way the "recomputable from the row's own columns"
     * contract can hold.
     *
     * <p>See {@link #storedPrecision} for what happens when it does not.
     *
     * @param event                the event
     * @param sequenceNumber       the event's allocated position
     * @param previousHash         the previous event's hash, or {@link #GENESIS_HASH}
     * @param canonicalPayloadJson the canonical payload JSON
     * @param occurredAt           when the event happened, at the precision it will be
     *                             stored at
     * @return the lowercase hex digest
     */
    public String eventHash(
            AuditEvent event,
            long sequenceNumber,
            String previousHash,
            String canonicalPayloadJson,
            java.time.Instant occurredAt) {
        return eventHash(
                previousHash,
                event.clientId(),
                sequenceNumber,
                event.eventType(),
                event.actorTypeOrSystem(),
                event.actorId(),
                canonicalPayloadJson,
                occurredAt == null ? "" : occurredAt.toString());
    }

    /**
     * The lowercase hex SHA-256 of a string.
     */
    public String sha256Hex(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(value.getBytes(StandardCharsets.UTF_8));

            StringBuilder hex = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                hex.append(Character.forDigit((b >> 4) & 0xF, 16));
                hex.append(Character.forDigit(b & 0xF, 16));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            // SHA-256 is required of every Java platform. If it is missing, the JVM is not
            // a JVM.
            throw new IllegalStateException("SHA-256 is not available on this JVM", e);
        }
    }
}
