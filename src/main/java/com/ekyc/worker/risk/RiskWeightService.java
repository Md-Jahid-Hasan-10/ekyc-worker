package com.ekyc.worker.risk;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import com.ekyc.worker.common.TenantContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The VERSIONED weights — how much each factor counts, per tenant, per version.
 *
 * <p><strong>WHY THE WEIGHTS ARE VERSIONED, AND WHY THAT IS THE WHOLE POINT OF THIS
 * CLASS.</strong> Task 9.4: "the weights and thresholds are PER TENANT and VERSIONED. A
 * change creates a new version; past results keep the version they were computed with.
 * This is what makes the risk decision auditable months later."
 *
 * <p>Consider what "auditable months later" has to mean in practice. A bank's regulator
 * asks why a customer was graded MEDIUM in March. The answer has to be reconstructible
 * in September. If the weights were a single mutable row, the September weights are the
 * March weights — the answer would be "we do not know what the weights were then", and
 * the decision is unauditable no matter how well the rest of the platform is built.
 *
 * <p>So a change NEVER overwrites. It starts a new version. A risk result stores the
 * version it was computed with, and that version still resolves to the same weights it
 * resolved to on the day.
 *
 * <p><strong>WHY THE WEIGHTS ARE IMMUTABLE ONCE WRITTEN.</strong> Because a version is
 * a promise: "these are the weights that were in force". A weight that could be edited
 * after the fact would break that promise retroactively, and the version number would be
 * worthless — a promise that can be withdrawn.
 *
 * <p><strong>WHY A NEW VERSION IS A BATCH, NOT A ROW.</strong> A version that changes
 * ONE factor's weight is still a new version of the WHOLE set. If the weights were
 * versioned per factor, then "the version" of a result would be a set of versions, and
 * the result would have to store all of them. One version number for the whole set means
 * one number on the result, and it is unambiguous.
 *
 * <p><strong>AND WHY A VERSION IS ACTIVATED, NOT INSERTED.</strong> The tenant's CURRENT
 * weights are the active version. A new version is written and then activated, so that
 * a half-written set of weights is never the set in force.
 *
 * <p><strong>WHY EVERY STATEMENT RUNS INSIDE A TRANSACTION.</strong> This is the detail
 * the class exists to get right, and it is easy to get wrong. The tables have Row Level
 * Security ENABLED and FORCED with the canonical policy over {@code client_id}, and the
 * policy reads the {@code app.client_id} setting. That setting is set with
 * {@code set_config(..., true)} — TRANSACTION-LOCAL. Setting it outside a transaction
 * applies it to the implicit single-statement transaction that the {@code set_config} call
 * itself opens, which ends the instant that call returns. The setting is then discarded,
 * the connection returns to the pool clean, and the INSERT that follows runs with NO
 * tenant context — so the policy refuses it:
 *
 * <pre>
 *   ERROR: new row violates row-level security policy for table "risk_weights"
 * </pre>
 *
 * <p>That is the policy working, not a bug in it. So this class opens the transaction
 * FIRST and sets the context as the first statement INSIDE it, exactly as
 * {@code OcrCorrectionService} does for the same reason.
 */
public class RiskWeightService {

    /**
     * The insert of one weight within a version.
     */
    private static final String INSERT_SQL = """
            INSERT INTO risk.risk_weights (
                client_id, version, factor_code, weight
            ) VALUES (?, ?, ?, ?)
            """;

    /**
     * The read of a version's weights.
     */
    private static final String SELECT_VERSION_SQL = """
            SELECT factor_code, weight
            FROM risk.risk_weights
            WHERE client_id = ? AND version = ?
            ORDER BY factor_code
            """;

    /**
     * The insert of a VERSION row — the row that says which version is in force.
     */
    private static final String INSERT_VERSION_SQL = """
            INSERT INTO risk.risk_config_versions (
                client_id, version, active, engine_version
            ) VALUES (?, ?, ?, ?)
            """;

    /**
     * The deactivation — every version of this tenant retires.
     */
    private static final String DEACTIVATE_SQL = """
            UPDATE risk.risk_config_versions
            SET active = FALSE
            WHERE client_id = ?
            """;

    /**
     * The activation — the named version comes into force.
     */
    private static final String ACTIVATE_SQL = """
            UPDATE risk.risk_config_versions
            SET active = TRUE
            WHERE client_id = ? AND version = ?
            """;

    /**
     * The tenant's active version.
     */
    private static final String SELECT_ACTIVE_VERSION_SQL = """
            SELECT version
            FROM risk.risk_config_versions
            WHERE client_id = ? AND active = TRUE
            ORDER BY version DESC
            LIMIT 1
            """;

    private final JdbcTemplate jdbc;
    private final TenantContext tenantContext;
    private final TransactionTemplate transactionTemplate;

    /**
     * Creates the weight service.
     *
     * @param jdbc the {@link JdbcTemplate} bound to the {@code risk} schema's role
     * @param tenantContext the tenant-context helper, over the same pool
     * @param transactionTemplate the transaction template over the SAME pool — a template
     *                           over a different {@code DataSource} would set the context
     *                           on a different connection than the one the write uses
     */
    public RiskWeightService(JdbcTemplate jdbc,
                             TenantContext tenantContext,
                             TransactionTemplate transactionTemplate) {
        this.jdbc = jdbc;
        this.tenantContext = tenantContext;
        this.transactionTemplate = transactionTemplate;
    }

    /**
     * Writes one weight into a version.
     *
     * <p>Does NOT activate the version. A version is written in full and then activated,
     * so a partially written version is never the set in force.
     *
     * @param clientId   the tenant
     * @param version    the version the weight belongs to
     * @param factorCode the factor the weight is for
     * @param weight     the weight, in {@code [0.0, 1.0]}
     */
    public void define(UUID clientId, int version, String factorCode, double weight) {
        // The record validates the weight, so a bad weight is refused here rather than
        // reaching the database and failing there with a constraint violation.
        RiskWeight validated = new RiskWeight(factorCode, weight);
        transactionTemplate.executeWithoutResult(status -> {
            tenantContext.setClientId(clientId);
            jdbc.update(
                    INSERT_SQL,
                    clientId,
                    version,
                    validated.factorCode(),
                    validated.weight());
        });
    }

    /**
     * Writes a whole version's weights, then activates it.
     *
     * <p><strong>WHY THE VERSION ROW IS WRITTEN HERE.</strong> The version row on
     * {@code risk.risk_config_versions} is what says this version exists and which
     * engine interpreted it. It is written with the weights, because a version with no
     * weights behind it is not a version — it is a number.
     *
     * <p><strong>WHY THE ACTIVATION IS SEPARATE FROM THE WRITE.</strong> Because the
     * caller may want to write a version and only activate it once every factor is in
     * place. Activating inside the write loop would mean a half-written version could be
     * the active one for as long as the loop takes.
     *
     * @param clientId the tenant
     * @param version  the version number
     * @param weights  the weights in the version
     */
    public void defineVersion(UUID clientId, int version, Map<String, RiskWeight> weights) {
        for (RiskWeight weight : weights.values()) {
            define(clientId, version, weight.factorCode(), weight.weight());
        }
        writeVersionRow(clientId, version);
        activate(clientId, version);
    }

    /**
     * Records that a version exists.
     *
     * <p>Idempotent: a version that has already been written is not written again. The
     * thresholds service writes the SAME version row — one version covers the weights
     * AND the bands — so whichever service runs first creates it and the other finds it
     * already there.
     */
    private void writeVersionRow(UUID clientId, int version) {
        transactionTemplate.executeWithoutResult(status -> {
            tenantContext.setClientId(clientId);
            Integer existing = jdbc.query(
                    "SELECT 1 FROM risk.risk_config_versions "
                            + "WHERE client_id = ? AND version = ?",
                    (rs, rowNum) -> rs.getInt(1),
                    clientId,
                    version).stream().findFirst().orElse(null);
            if (existing != null) {
                return;
            }
            jdbc.update(
                    INSERT_VERSION_SQL,
                    clientId,
                    version,
                    false,
                    RiskEngine.ENGINE_VERSION);
        });
    }

    /**
     * Makes a version the tenant's active one.
     *
     * <p><strong>WHY IT IS TWO STATEMENTS AND NOT ONE.</strong> The obvious single
     * statement is {@code SET active = (version = ?)}. It is tempting, and it looks
     * atomic. But Postgres checks a unique index PER ROW as the update proceeds, so a
     * single statement that sets the new version active while the old version is still
     * active trips the index mid-statement. The order is therefore DEACTIVATE then
     * ACTIVATE, and both run in ONE transaction — so no reader ever sees a moment with
     * no active version, and no reader ever sees two.
     *
     * @param clientId the tenant
     * @param version  the version to activate
     */
    public void activate(UUID clientId, int version) {
        transactionTemplate.executeWithoutResult(status -> {
            tenantContext.setClientId(clientId);
            jdbc.update(DEACTIVATE_SQL, clientId);
            jdbc.update(ACTIVATE_SQL, clientId, version);
        });
    }

    /**
     * A version's weights.
     *
     * @param clientId the tenant
     * @param version  the version
     * @return the weights, by factor code
     */
    public Map<String, RiskWeight> findVersion(UUID clientId, int version) {
        Map<String, RiskWeight> weights = new LinkedHashMap<>();
        transactionTemplate.executeWithoutResult(status -> {
            tenantContext.setClientId(clientId);
            jdbc.query(
                    SELECT_VERSION_SQL,
                    (RowCallbackHandler) rs -> {
                        weights.put(
                                rs.getString("factor_code"),
                                new RiskWeight(
                                        rs.getString("factor_code"),
                                        rs.getDouble("weight")));
                    },
                    clientId,
                    version);
        });
        return weights;
    }

    /**
     * The tenant's ACTIVE weights — the ones in force right now.
     *
     * @param clientId the tenant
     * @return the active weights, by factor code; empty if the tenant has none
     */
    public Map<String, RiskWeight> findActive(UUID clientId) {
        List<Integer> versions = transactionTemplate.execute(status -> {
            tenantContext.setClientId(clientId);
            return jdbc.query(
                    SELECT_ACTIVE_VERSION_SQL,
                    (rs, rowNum) -> rs.getInt("version"),
                    clientId);
        });
        if (versions == null || versions.isEmpty()) {
            return Map.of();
        }
        return findVersion(clientId, versions.get(0));
    }
}
