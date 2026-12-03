package com.ekyc.worker.risk;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import com.ekyc.worker.common.TenantContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The VERSIONED thresholds — the bands a score is graded against, per tenant, per
 * version.
 *
 * <p><strong>WHY THE THRESHOLDS ARE VERSIONED ALONGSIDE THE WEIGHTS.</strong> For the
 * same reason the weights are, and the reasoning is in {@link RiskWeightService}: a
 * decision that cannot be reconstructed months later is not auditable, and a score
 * without its thresholds is meaningless — 62 means nothing without knowing where MEDIUM
 * started.
 *
 * <p>So the thresholds carry a version, and that version is the SAME version as the
 * weights'. One version number for the whole risk policy — the weights AND the bands —
 * so a stored result resolves to exactly one configuration, and that configuration is
 * identified by one number.
 *
 * <p><strong>WHY A THRESHOLD ROW CANNOT BE EDITED.</strong> Same reason as the weights:
 * a version is a promise about what was in force. An editable threshold row would let
 * the March answer become unanswerable retroactively.
 *
 * <p><strong>WHY EVERY STATEMENT RUNS INSIDE A TRANSACTION.</strong> The setting the
 * RLS policy reads is transaction-local, so it must be set as the first statement
 * INSIDE a transaction — otherwise it is discarded before the write runs and the policy
 * refuses the INSERT. See {@link RiskWeightService} for the full reasoning.
 */
public class RiskThresholdService {

    /**
     * The insert of one threshold within a version.
     */
    private static final String INSERT_SQL = """
            INSERT INTO risk.risk_thresholds (
                client_id, version, band, grade, minimum_score
            ) VALUES (?, ?, ?, ?, ?)
            """;

    /**
     * The read of a version's thresholds.
     */
    private static final String SELECT_VERSION_SQL = """
            SELECT band, grade, minimum_score
            FROM risk.risk_thresholds
            WHERE client_id = ? AND version = ?
            ORDER BY minimum_score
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
     * Creates the threshold service.
     *
     * @param jdbc the {@link JdbcTemplate} bound to the {@code risk} schema's role
     * @param tenantContext the tenant-context helper, over the same pool
     * @param transactionTemplate the transaction template over the SAME pool
     */
    public RiskThresholdService(JdbcTemplate jdbc,
                                 TenantContext tenantContext,
                                 TransactionTemplate transactionTemplate) {
        this.jdbc = jdbc;
        this.tenantContext = tenantContext;
        this.transactionTemplate = transactionTemplate;
    }

    /**
     * Writes one threshold into a version.
     *
     * @param clientId     the tenant
     * @param version      the version the threshold belongs to
     * @param band         the band's name
     * @param grade        the grade the band gets
     * @param minimumScore the band's floor
     */
    public void define(UUID clientId, int version, String band, RiskGrade grade,
                       double minimumScore) {
        RiskThreshold validated = new RiskThreshold(band, grade, minimumScore);
        transactionTemplate.executeWithoutResult(status -> {
            tenantContext.setClientId(clientId);
            jdbc.update(
                    INSERT_SQL,
                    clientId,
                    version,
                    validated.band(),
                    validated.grade().storedValue(),
                    validated.minimumScore());
        });
    }

    /**
     * Writes a whole version's thresholds, then activates it.
     *
     * <p><strong>WHY THE VERSION ROW IS WRITTEN HERE TOO.</strong> One version covers
     * the weights AND the bands, so there is ONE version row and both services may
     * write it. Whichever runs first creates it; the other finds it already there.
     *
     * @param clientId   the tenant
     * @param version    the version number
     * @param thresholds the thresholds in the version
     */
    public void defineVersion(UUID clientId, int version, List<RiskThreshold> thresholds) {
        for (RiskThreshold threshold : thresholds) {
            define(clientId, version, threshold.band(), threshold.grade(),
                    threshold.minimumScore());
        }
        writeVersionRow(clientId, version);
        activate(clientId, version);
    }

    /**
     * Records that a version exists.
     *
     * <p>Idempotent — see {@link RiskWeightService} for why both services write the
     * same version row.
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
     * <p><strong>WHY IT IS TWO STATEMENTS AND NOT ONE.</strong> Postgres checks a
     * unique index PER ROW as an update proceeds, so a single {@code SET active =
     * (version = ?)} can trip the index mid-statement. The order is DEACTIVATE then
     * ACTIVATE, both in ONE transaction, so no reader ever sees a moment with no
     * active version, and no reader ever sees two.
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
     * A version's thresholds.
     *
     * @param clientId the tenant
     * @param version  the version
     * @return the thresholds, ordered from the lowest band up
     */
    public List<RiskThreshold> findVersion(UUID clientId, int version) {
        List<RiskThreshold> thresholds = new ArrayList<>();
        transactionTemplate.executeWithoutResult(status -> {
            tenantContext.setClientId(clientId);
            jdbc.query(
                    SELECT_VERSION_SQL,
                    (RowCallbackHandler) rs -> thresholds.add(new RiskThreshold(
                            rs.getString("band"),
                            RiskGrade.parse(rs.getString("grade")),
                            rs.getDouble("minimum_score"))),
                    clientId,
                    version);
        });
        return thresholds;
    }

    /**
     * The tenant's ACTIVE thresholds — the ones in force right now.
     *
     * @param clientId the tenant
     * @return the active thresholds, ordered from the lowest band up
     */
    public List<RiskThreshold> findActive(UUID clientId) {
        List<Integer> versions = transactionTemplate.execute(status -> {
            tenantContext.setClientId(clientId);
            return jdbc.query(
                    SELECT_ACTIVE_VERSION_SQL,
                    (rs, rowNum) -> rs.getInt("version"),
                    clientId);
        });
        if (versions == null || versions.isEmpty()) {
            return List.of();
        }
        return findVersion(clientId, versions.get(0));
    }
}
