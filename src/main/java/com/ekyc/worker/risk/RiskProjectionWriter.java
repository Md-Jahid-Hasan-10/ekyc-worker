package com.ekyc.worker.risk;

import java.math.BigDecimal;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Writes the computed risk grade onto the case — the last link in the chain that
 * scenario #15 and scenario #8 depend on.
 *
 * <p><strong>THE CHAIN, AND THE LINK THAT WAS MISSING.</strong>
 *
 * <pre>
 *   OCR correction → ocr.ocr_risk_flags → risk.risk_results
 *                → ??? → workflow.kyc_applications.risk_grade
 * </pre>
 *
 * <p>Every link except the last one existed. The OCR correction raises the flag into
 * {@code ocr.ocr_risk_flags}, in the same transaction as the correction and the audit event.
 * The risk module reads that table and writes {@code risk.risk_results} — with the score,
 * the grade, the factor snapshot and the application id.
 *
 * <p>And then nothing carried it the last step. {@code workflow.kyc_applications} HAS a
 * {@code risk_grade} column, and it was only ever set at INSERT. Measured by grep over
 * {@code ekyc-worker}'s {@code main}: {@code risk_grade} appears nowhere in the worker's
 * production code. So a case the reviewer saw carried no risk grade at all — not because the
 * grade was wrong, but because it was never written.
 *
 * <p><strong>WHY THE GRADE MUST BE PUSHED, AND NOT PULLED.</strong> The obvious shape is
 * for the API to read the grade when it serves the case: the API would SELECT from
 * {@code risk.risk_results} and project it.
 *
 * <p><strong>THE API CANNOT READ THE {@code risk} SCHEMA AT ALL.</strong> There is no
 * grant to any API role on {@code risk}, and the API reads nothing from
 * {@code risk.risk_results}. The schema boundary is enforced by Postgres — {@code USAGE} on
 * {@code schema} is what lets a role resolve a table's name — so a cross-schema read is
 * refused by the database rather than by a convention.
 *
 * <p>So the grade must be PUSHED by the worker, at the moment it is computed, through the
 * same transaction as the evaluation. And that is not a convenience: <strong>a writer that
 * cannot see its own input cannot be trusted with the output.</strong> If the grade were
 * computed in one place and written in another, the case could carry a grade that no risk
 * result supports — and in a regulated product, a HIGH grade is the thing that stops an
 * auto-reject.
 *
 * <p><strong>WHY THIS OPENS NO TRANSACTION.</strong> It joins the caller's. See
 * {@link RiskService#evaluate} for the full reasoning: the result insert, the audit event
 * and this write must all commit together, and a failure in any of them must roll back the
 * other two.
 *
 * <p><strong>WHY THE GRANT IS COLUMN-SCOPED, AND WHY THAT MATTERS HERE.</strong> The role
 * holds {@code UPDATE (risk_grade, risk_score)} on {@code workflow.kyc_applications} and
 * nothing else on that table — no SELECT, no INSERT, no DELETE, and no whole-row UPDATE. It
 * cannot write {@code status}, and {@code status} is the workflow's authority. A worker that
 * could move a case from {@code PENDING_MAKER} to {@code APPROVED} is not a worker writing
 * a risk grade.
 *
 * <p>The UPDATE statement therefore names ONLY those two columns. A statement that named
 * {@code status} would fail with "permission denied for table kyc_applications", and that
 * refusal is the guard.
 */
public class RiskProjectionWriter {

    /**
     * The projection update.
     *
     * <p><strong>ONLY THE TWO COLUMNS, AND THAT IS THE POINT.</strong> The statement names
     * {@code risk_grade} and {@code risk_score} and nothing else — not {@code status}, not
     * {@code reviewer_id}, not {@code verdict}. The role's grant is column-scoped to exactly
     * these two, so a statement that named a third column would be refused by the database.
     *
     * <p><strong>WHY THE TENANT IS IN THE WHERE CLAUSE AND NOT ONLY IN THE POLICY.</strong>
     * The RLS policy already restricts the rows the statement may touch to the tenant whose
     * context is set. Naming the tenant as well means the statement's own WHERE clause says
     * what it means, and the row count it returns is a statement about THIS tenant's case
     * rather than about whatever the policy happened to permit.
     *
     * <p><strong>WHY THE UPDATE IS AN UPDATE AND NOT A SELECT-THEN-WRITE.</strong> A
     * read-then-write would leave a window in which another writer could change the row, and
     * the write would clobber it. The single statement takes the row lock as it goes.
     */
    private static final String UPDATE_SQL = """
            UPDATE workflow.kyc_applications
               SET risk_grade = ?,
                   risk_score = ?
             WHERE id = ?
               AND client_id = ?
            """;

    private final JdbcTemplate jdbc;

    /**
     * Creates a projection writer.
     *
     * @param jdbc the projection role's {@link JdbcTemplate}. It MUST be built over the SAME
     *             DataSource instance the risk evaluation uses — Spring binds a
     *             transaction's connection by DataSource instance, so a template over a
     *             different instance would put this write on a different connection, and the
     *             evaluation and the grade would commit separately. That is the exact failure
     *             this class exists to prevent.
     */
    public RiskProjectionWriter(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Writes the grade and the score onto the case.
     *
     * <p><strong>MUST run inside the caller's transaction, after the result insert.</strong>
     * The result must already exist — the grade this writes is the grade that result
     * carries — and the two must commit together.
     *
     * <p><strong>WHY A MISSING CASE IS AN ERROR AND NOT A NO-OP.</strong> If the UPDATE
     * matched no row, the evaluation would have committed with its grade nowhere to be seen:
     * the case would carry no risk grade, and it would look to a reviewer like a case that
     * was never scored. That is a divergence, and it is invisible to everything except a
     * caller who happened to look. So the count is checked, and a zero is a failure that
     * rolls the whole transaction back.
     *
     * <p><strong>WHY A CASE WITH NO APPLICATION ID IS NOT AN ERROR HERE.</strong> A
     * provisional evaluation may be made against a session that has not yet become a case.
     * There is no row to write, and the caller decides whether that is expected — this
     * method is simply not called in that case.
     *
     * @param clientId      the tenant
     * @param applicationId the case
     * @param grade         the grade the engine computed
     * @param score         the score the engine computed
     */
    public void project(UUID clientId, UUID applicationId, RiskGrade grade, double score) {
        if (clientId == null) {
            throw new IllegalArgumentException("the tenant id must not be null");
        }
        if (applicationId == null) {
            throw new IllegalArgumentException("the application id must not be null");
        }

        int updated = jdbc.update(
                UPDATE_SQL,
                grade.storedValue(),
                BigDecimal.valueOf(score),
                applicationId,
                clientId);

        if (updated != 1) {
            throw new IllegalStateException(
                    "the risk grade could not be written onto application " + applicationId
                            + " for tenant " + clientId + ": no such case was found for this "
                            + "tenant. The evaluation has been rolled back, because a stored "
                            + "risk result whose grade reached no case would leave the case "
                            + "looking unscored.");
        }
    }
}
