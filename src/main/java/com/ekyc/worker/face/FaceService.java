package com.ekyc.worker.face;

import com.ekyc.worker.audit.AuditEvent;
import com.ekyc.worker.audit.AuditEventWriter;
import com.ekyc.worker.common.TenantContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The face module's entry point: assess liveness, compare faces, store, and record.
 *
 * <p><strong>WHY THE PROVIDER IS CALLED OUTSIDE THE TRANSACTION.</strong> Because a
 * provider is an EXTERNAL system. Holding a database transaction open across a network
 * call to a third party is how a connection pool runs dry, and the AWS liveness API in
 * particular takes 1.5–3.5 seconds with the upload included — so a transaction held
 * across it would hold a database connection for seconds on every verification. The
 * provider is asked first, and only the storing happens in a transaction.
 *
 * <p><strong>AND WHY THE RESULT AND ITS AUDIT EVENT COMMIT TOGETHER.</strong> Because
 * a liveness verdict with no audit event is a verdict nobody can show was made — and
 * the bank's regulator will ask exactly that question about the one record that says
 * "we checked this customer was really there". Spring binds a transaction's connection
 * by DataSource INSTANCE, so the row, the audit event and the tenant context are all
 * over ONE pool.
 *
 * <p><strong>WHY A PROVIDER FAILURE LEAVES NO ROW IN THESE TABLES.</strong> Because
 * the tables hold VERDICTS. A provider failure is a statement about the platform, not
 * about the customer: a liveness check that AWS throttled was never performed, and
 * recording "this customer failed a liveness test" would be a false statement about a
 * real person, produced by our vendor's bad day, in the bank's regulatory report. So the
 * failure propagates as a {@link FaceProviderException} and NOTHING is written — the
 * retry happens, and only a real verdict is ever stored.
 */
public class FaceService {

    /**
     * The audit event type for a completed liveness assessment.
     */
    public static final String EVENT_LIVENESS_COMPLETED = "LIVENESS_COMPLETED";

    /**
     * The audit event type for a completed face comparison.
     */
    public static final String EVENT_FACE_MATCH_COMPLETED = "FACE_MATCH_COMPLETED";

    /**
     * The insert of a liveness result.
     */
    private static final String INSERT_LIVENESS_SQL = """
            INSERT INTO face.liveness_results (
                client_id, session_id, application_id, outcome, reason_code,
                score, provider_name, model_version, image_sha256, client_measurements
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb)
            RETURNING id
            """;

    /**
     * The insert of a face-match result.
     */
    private static final String INSERT_FACE_MATCH_SQL = """
            INSERT INTO face.face_match_results (
                client_id, session_id, application_id, matched, similarity,
                threshold, reason_code, provider_name, model_version,
                selfie_sha256, document_sha256
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            RETURNING id
            """;

    private final JdbcTemplate jdbc;
    private final TenantContext tenantContext;
    private final LivenessProvider livenessProvider;
    private final FaceMatchProvider faceMatchProvider;
    private final AuditEventWriter auditWriter;
    private final TransactionTemplate transactionTemplate;
    private final Clock clock;
    private final ObjectMapper objectMapper;

    /**
     * Creates the face service.
     *
     * @param jdbc                the {@link JdbcTemplate} bound to the face service role
     * @param tenantContext       the tenant-context helper, over the same pool
     * @param livenessProvider    the liveness provider
     * @param faceMatchProvider   the face-match provider
     * @param auditWriter         the audit writer, over the same pool
     * @param transactionTemplate the transaction template, over the same pool
     */
    public FaceService(JdbcTemplate jdbc,
                       TenantContext tenantContext,
                       LivenessProvider livenessProvider,
                       FaceMatchProvider faceMatchProvider,
                       AuditEventWriter auditWriter,
                       TransactionTemplate transactionTemplate) {
        this(jdbc, tenantContext, livenessProvider, faceMatchProvider, auditWriter,
                transactionTemplate, Clock.systemUTC());
    }

    /**
     * Creates the face service with an explicit clock.
     *
     * <p>Present so that the tests can pin the timestamps. The production wiring uses the
     * system clock.
     *
     * @param clock the clock
     */
    public FaceService(JdbcTemplate jdbc,
                       TenantContext tenantContext,
                       LivenessProvider livenessProvider,
                       FaceMatchProvider faceMatchProvider,
                       AuditEventWriter auditWriter,
                       TransactionTemplate transactionTemplate,
                       Clock clock) {
        this.jdbc = jdbc;
        this.tenantContext = tenantContext;
        this.livenessProvider = livenessProvider;
        this.faceMatchProvider = faceMatchProvider;
        this.auditWriter = auditWriter;
        this.transactionTemplate = transactionTemplate;
        this.clock = clock;
        this.objectMapper = new ObjectMapper();
    }

    /**
     * Assesses whether the person in a capture is really there.
     *
     * @param request what to assess
     * @return the verdict
     * @throws FaceProviderException if the provider could not answer — nothing is stored
     */
    public LivenessResult assessLiveness(LivenessRequest request) {
        UUID clientId = request.clientId();
        Instant now = Instant.now(clock);

        // THE PROVIDER IS CALLED OUTSIDE THE TRANSACTION.
        //
        // A provider is an EXTERNAL system. Holding a database transaction open across
        // a network call to a third party is how a connection pool runs dry.
        LivenessResult result = livenessProvider.assess(request);

        return transactionTemplate.execute(status -> {
            tenantContext.setClientId(clientId);

            UUID resultId = jdbc.queryForObject(
                    INSERT_LIVENESS_SQL,
                    UUID.class,
                    clientId,
                    request.sessionId(),
                    request.applicationId(),
                    result.outcome().name(),
                    result.reasonCode() == null ? null : result.reasonCode().code(),
                    result.score(),
                    result.providerName(),
                    result.modelVersion(),
                    request.imageSha256(),
                    measurementsJson(request));

            auditWriter.append(new AuditEvent(
                    UUID.randomUUID(),
                    EVENT_LIVENESS_COMPLETED,
                    clientId,
                    AuditEvent.SYSTEM_ACTOR_TYPE,
                    null,
                    null,
                    now,
                    Map.of(
                            "resultId", resultId.toString(),
                            "sessionId", request.sessionId().toString(),
                            "outcome", result.outcome().name(),
                            "providerName", result.providerName(),
                            "modelVersion", result.modelVersion(),
                            "imageSha256", request.imageSha256())));

            return result;
        });
    }

    /**
     * Compares a captured face with the face on a document.
     *
     * @param request what to compare
     * @return the verdict
     * @throws FaceProviderException if the provider could not answer — nothing is stored
     */
    public FaceMatchResult compareFaces(FaceMatchRequest request) {
        UUID clientId = request.clientId();
        Instant now = Instant.now(clock);

        // THE PROVIDER IS CALLED OUTSIDE THE TRANSACTION.
        FaceMatchResult result = faceMatchProvider.compare(request);

        return transactionTemplate.execute(status -> {
            tenantContext.setClientId(clientId);

            UUID resultId = jdbc.queryForObject(
                    INSERT_FACE_MATCH_SQL,
                    UUID.class,
                    clientId,
                    request.sessionId(),
                    request.applicationId(),
                    result.matched(),
                    result.similarity(),
                    result.threshold(),
                    result.reasonCode() == null ? null : result.reasonCode().code(),
                    result.providerName(),
                    result.modelVersion(),
                    request.selfieSha256(),
                    request.documentSha256());

            auditWriter.append(new AuditEvent(
                    UUID.randomUUID(),
                    EVENT_FACE_MATCH_COMPLETED,
                    clientId,
                    AuditEvent.SYSTEM_ACTOR_TYPE,
                    null,
                    null,
                    now,
                    Map.of(
                            "resultId", resultId.toString(),
                            "sessionId", request.sessionId().toString(),
                            "matched", result.matched(),
                            "similarity", result.similarity(),
                            "threshold", result.threshold(),
                            "providerName", result.providerName(),
                            "modelVersion", result.modelVersion(),
                            "selfieSha256", request.selfieSha256(),
                            "documentSha256", request.documentSha256())));

            return result;
        });
    }

    /**
     * The client's own measurements, as the JSON stored on the liveness row.
     *
     * <p><strong>WHY THE MEASUREMENTS ARE STORED.</strong> Because they are the
     * EVIDENCE the provider judged, and a liveness result with no evidence behind it is
     * a number somebody typed. Storing what the client MEASURED — never what it
     * concluded — is what lets the verdict be reconstructed later.
     *
     * @param request the request
     * @return the JSON, or {@code null} if there were no measurements
     */
    private String measurementsJson(LivenessRequest request) {
        if (request.measurements() == null || request.measurements().isEmpty()) {
            return null;
        }

        List<Map<String, Object>> measurements = request.measurements().stream()
                .map(measurement -> {
                    Map<String, Object> entry = new LinkedHashMap<>();
                    entry.put("challenge", measurement.challenge());
                    entry.put("motion", measurement.motion());
                    entry.put("motionDetected", measurement.motionDetected());
                    return entry;
                })
                .toList();

        try {
            return objectMapper.writeValueAsString(measurements);
        } catch (Exception e) {
            throw new IllegalStateException(
                    "the client's liveness measurements could not be serialised, so the "
                            + "assessment cannot be stored: " + e.getMessage(), e);
        }
    }
}
