package com.ekyc.worker.risk;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import com.ekyc.worker.common.TenantContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The catalogue of risk FACTORS — what the platform measures about a case.
 *
 * <p><strong>WHAT A FACTOR IS, AND WHY IT IS NOT A WEIGHT.</strong> A factor names
 * something that is measured ("the customer's name did not match the document"), and
 * the catalogue says what kind of thing it is and whether the platform can derive it or
 * a Maker must complete it. How MUCH it counts is {@link RiskWeightService}'s business,
 * and it is versioned there.
 *
 * <p>So this service answers "what factors exist?" and {@link RiskWeightService} answers
 * "what do they count?". The split is what lets a tenant change a weight without
 * rewriting its factor catalogue, and lets a stored result still resolve to the weights
 * it was computed with.
 *
 * <p><strong>WHY THE FACTORS ARE PER TENANT.</strong> A bank may define its own factors
 * on top of the platform's. So every factor row carries a {@code client_id}, and a
 * tenant sees only its own.
 *
 * <p><strong>WHY THE CATALOGUE IS READ-ONLY ONCE WRITTEN.</strong> The factor row is
 * what a stored result's snapshot refers to. If a factor could be rewritten in place,
 * the stored snapshot would refer to something that no longer says what it said. So the
 * catalogue appends a new row for a change rather than editing one, and the
 * {@code active} flag retires the old one.
 *
 * <p><strong>WHY EVERY STATEMENT RUNS INSIDE A TRANSACTION.</strong> The setting the
 * RLS policy reads is transaction-local, so it must be set as the first statement
 * INSIDE a transaction — otherwise it is discarded before the write runs and the policy
 * refuses the INSERT. See {@link RiskWeightService} for the full reasoning.
 */
public class RiskFactorService {

    /**
     * The insert.
     *
     * <p>Schema-qualified, because the search path is a convenience and not a boundary —
     * the role's grants are the boundary.
     */
    private static final String INSERT_SQL = """
            INSERT INTO risk.risk_factors (
                client_id, factor_code, factor_type, description,
                auto_calculated, version, active
            ) VALUES (?, ?, ?, ?, ?, ?, ?)
            """;

    /**
     * The read of a tenant's ACTIVE factors.
     */
    private static final String SELECT_ACTIVE_SQL = """
            SELECT factor_code, factor_type, description, auto_calculated, version
            FROM risk.risk_factors
            WHERE client_id = ? AND active = TRUE
            ORDER BY factor_code
            """;

    private final JdbcTemplate jdbc;
    private final TenantContext tenantContext;
    private final TransactionTemplate transactionTemplate;

    /**
     * Creates the factor service.
     *
     * @param jdbc the {@link JdbcTemplate} bound to the {@code risk} schema's role
     * @param tenantContext the tenant-context helper, over the same pool
     * @param transactionTemplate the transaction template over the SAME pool
     */
    public RiskFactorService(JdbcTemplate jdbc,
                              TenantContext tenantContext,
                              TransactionTemplate transactionTemplate) {
        this.jdbc = jdbc;
        this.tenantContext = tenantContext;
        this.transactionTemplate = transactionTemplate;
    }

    /**
     * Records a factor in a tenant's catalogue.
     *
     * @param clientId       the tenant
     * @param factorCode     the factor's code; not blank
     * @param factorType     the kind of factor; not blank
     * @param description    what the factor measures; may be null
     * @param autoCalculated whether the platform derives it, or a Maker must complete it
     * @param version        the catalogue version
     * @return the factor's id
     */
    public UUID define(UUID clientId,
                       String factorCode,
                       String factorType,
                       String description,
                       boolean autoCalculated,
                       int version) {
        if (factorCode == null || factorCode.isBlank()) {
            throw new IllegalArgumentException("a factor must have a code");
        }
        if (factorType == null || factorType.isBlank()) {
            throw new IllegalArgumentException(
                    "a factor must have a type — 'the platform derives it' and 'a Maker "
                            + "completes it' are different powers, and the engine needs to "
                            + "know which one it is looking at");
        }
        return transactionTemplate.execute(status -> {
            tenantContext.setClientId(clientId);
            return jdbc.queryForObject(
                    INSERT_SQL,
                    UUID.class,
                    clientId,
                    factorCode,
                    factorType,
                    description,
                    autoCalculated,
                    version,
                    true);
        });
    }

    /**
     * A tenant's active factors.
     *
     * @param clientId the tenant
     * @return the factors, ordered by code
     */
    public List<RiskFactorDefinition> findActive(UUID clientId) {
        return transactionTemplate.execute(status -> {
            tenantContext.setClientId(clientId);
            return jdbc.query(
                    SELECT_ACTIVE_SQL,
                    (rs, rowNum) -> new RiskFactorDefinition(
                            rs.getString("factor_code"),
                            rs.getString("factor_type"),
                            rs.getString("description"),
                            rs.getBoolean("auto_calculated"),
                            rs.getInt("version")),
                    clientId);
        });
    }

    /**
     * A tenant's active factor with a given code.
     *
     * @param clientId   the tenant
     * @param factorCode the factor's code
     * @return the factor, if the tenant has it and it is active
     */
    public Optional<RiskFactorDefinition> find(UUID clientId, String factorCode) {
        return findActive(clientId).stream()
                .filter(factor -> factor.factorCode().equals(factorCode))
                .findFirst();
    }

    /**
     * A factor as the catalogue records it.
     *
     * @param factorCode     the factor's code
     * @param factorType     the kind of factor
     * @param description    what it measures
     * @param autoCalculated whether the platform derives it
     * @param version        the catalogue version
     */
    public record RiskFactorDefinition(String factorCode,
                                        String factorType,
                                        String description,
                                        boolean autoCalculated,
                                        int version) {
    }
}
