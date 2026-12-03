package com.ekyc.worker.risk;

import java.util.List;
import java.util.UUID;
import com.ekyc.worker.common.TenantContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The adapter that answers "was a critical field corrected for this case?" by asking
 * the OCR module's flag table.
 *
 * <p><strong>WHY THIS IS AN ADAPTER AND NOT A QUERY IN THE ASSEMBLER.</strong> The
 * flags live in the {@code ocr} schema, which the OCR module owns. The risk module
 * asks for what it needs through
 * {@link RiskFactorAssembler.CriticalFieldCorrectionSource}, and this class is the
 * implementation. The risk module's own code therefore never names the OCR module's
 * tables — and the coupling is visible in ONE place, the wiring.
 *
 * <p><strong>WHY IT READS THE FLAGS AND NOT THE CORRECTIONS.</strong> Because the flag
 * is the OCR module's own statement that a correction mattered — task 8.12 raises it
 * only for a CRITICAL field, which is the distinction that matters for risk. Reading
 * {@code ocr.ocr_results} and re-deriving criticality here would duplicate that rule,
 * and the two copies could disagree.
 *
 * <p><strong>WHY THE READ IS INSIDE A TRANSACTION.</strong> The setting the RLS
 * policy reads is transaction-local, so a read with no context matches NO ROWS — an
 * empty list, which reads as "no corrections" rather than as an error. That is the
 * quiet failure, and it is why the context is set inside the transaction here.
 */
public class OcrRiskFlagSource implements RiskFactorAssembler.CriticalFieldCorrectionSource {

    /**
     * The read.
     *
     * <p>Schema-qualified on both sides. The search path is a convenience and not a
     * boundary — the role's grants are the boundary.
     *
     * <p>THE FLAG IS MATCHED BY SESSION, NOT BY APPLICATION. The flags table carries
     * the KYC {@code session_id} and no {@code application_id} — a correction belongs
     * to the document-reading session, and the application is a later thing in the
     * pipeline. So the case is identified by its session.
     */
    private static final String COUNT_FLAGS_SQL = """
            SELECT count(*)
            FROM ocr.ocr_risk_flags
            WHERE client_id = ? AND session_id = ?
            """;

    private final JdbcTemplate jdbc;
    private final TenantContext tenantContext;
    private final TransactionTemplate transactionTemplate;

    /**
     * Creates the adapter.
     *
     * @param jdbc                the {@link JdbcTemplate} over the pool that holds the
     *                             risk and OCR schemas
     * @param tenantContext       the tenant-context helper, over the same pool
     * @param transactionTemplate the transaction template over the SAME pool
     */
    public OcrRiskFlagSource(JdbcTemplate jdbc,
                              TenantContext tenantContext,
                              TransactionTemplate transactionTemplate) {
        this.jdbc = jdbc;
        this.tenantContext = tenantContext;
        this.transactionTemplate = transactionTemplate;
    }

    @Override
    public boolean hasCriticalCorrection(UUID clientId, UUID sessionId) {
        Integer count = transactionTemplate.execute(status -> {
            tenantContext.setClientId(clientId);
            return jdbc.queryForObject(
                    COUNT_FLAGS_SQL,
                    Integer.class,
                    clientId,
                    sessionId);
        });
        return count != null && count > 0;
    }

    /**
     * The flags raised for a case.
     *
     * <p>Used by a caller that wants to know WHICH field was corrected, not merely
     * that one was.
     *
     * @param clientId the tenant
     * @param sessionId the KYC session
     * @return the corrected field names, newest first
     */
    public List<String> correctedFields(UUID clientId, UUID sessionId) {
        return transactionTemplate.execute(status -> {
            tenantContext.setClientId(clientId);
            return jdbc.query(
                    "SELECT field_name FROM ocr.ocr_risk_flags "
                            + "WHERE client_id = ? AND session_id = ? "
                            + "ORDER BY corrected_at DESC",
                    (rs, rowNum) -> rs.getString("field_name"),
                    clientId,
                    sessionId);
        });
    }
}
