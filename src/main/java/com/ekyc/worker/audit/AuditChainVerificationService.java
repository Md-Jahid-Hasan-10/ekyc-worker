package com.ekyc.worker.audit;

import com.ekyc.worker.common.TenantContext;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Verifies every tenant's audit hash chain.
 *
 * <p><strong>What one pass does.</strong> Find the tenants that have audit rows, and for
 * each one, walk that tenant's chain and prove it is intact.
 *
 * <p><strong>WHY THIS EXISTS AS A SEPARATE SERVICE FROM {@link AuditService}.</strong>
 * {@link AuditService} is the thing that <em>writes</em> the chain and knows how to
 * <em>verify</em> a range of one tenant's chain. It knows nothing about the set of
 * tenants, and it must not: it runs inside the audit consumer's transaction, where the
 * tenant is already established by the envelope.
 *
 * <p>This service is the pass OVER the tenants. It needs two things the audit service
 * cannot have: a way to enumerate the tenants (which the audit consumer's transaction
 * cannot provide, because it only ever sees one tenant), and a way to establish the
 * tenant context itself before each verification.
 *
 * <p><strong>WHY THE TENANT LIST COMES FROM A FUNCTION AND NOT FROM THE TABLE.</strong>
 * The obvious query —
 *
 * <pre>
 *   SELECT DISTINCT client_id FROM audit.audit_events;
 * </pre>
 *
 * — returns ZERO ROWS here, and does not raise an error. The audit table carries a
 * default-deny Row Level Security policy over {@code client_id}, with FORCE RLS so it
 * applies to the owner as well, and this role is NOSUPERUSER NOBYPASSRLS. A statement
 * with no tenant context therefore matches nothing.
 *
 * <p>That is the policy working. But here it would mean the pass lists no tenants,
 * verifies no chains, logs a healthy-looking "0 tenants, 0 chains verified", and the
 * audit trail is quietly never checked. A failure that looks like success is the worst
 * kind — and this is a compliance control, so "looks fine" is exactly the failure it
 * exists to prevent.
 *
 * <p>So the list comes from {@code audit.distinct_client_ids()}, a SECURITY DEFINER
 * function owned by a role with BYPASSRLS that returns the distinct client_ids and
 * nothing else. This role can CALL it; it still cannot read a single audit row without
 * a tenant context. Measured against the deployed database: the role sees <b>0 rows</b>
 * with no context and <b>3 rows</b> with the tenant's context set.
 *
 * <p><strong>WHY THE VERIFICATION RUNS UNDER THE TENANT'S OWN CONTEXT.</strong> The
 * chain walk reads the rows, and the rows are protected by the same default-deny policy
 * as everything else. So the context is set to the tenant being verified, exactly as the
 * writer sets it, and the walk sees that tenant's rows and no others.
 *
 * <p><strong>WHY A FAILURE IN ONE TENANT DOES NOT STOP THE PASS.</strong> The gauge is a
 * single platform-wide value — a broken chain is the worst state this platform can be
 * in, and it needs a human — so the pass records the failure and CARRIES ON. If it
 * stopped at the first broken tenant, one broken chain would hide every other tenant's
 * chain, including a second broken one, and the operator would see one break where there
 * are two.
 *
 * <p><strong>WHY THE RESULT IS NOT SWALLOWED.</strong> A failure to VERIFY (a broken
 * chain) is a finding, and it is logged at ERROR with the tenant and the reason. A
 * failure to RUN the verification (a database error, a missing role) is a defect in the
 * job, and it is logged at ERROR too and the pass ends — but it must NOT be recorded as
 * "verified", because that would be the false pass again. The gauge is only ever set
 * from a result the verifier actually produced.
 */
public class AuditChainVerificationService {

    private static final Logger log = LoggerFactory.getLogger(AuditChainVerificationService.class);

    private final JdbcTemplate jdbc;
    private final AuditService auditService;
    private final TenantContext tenantContext;
    private final TransactionTemplate transactionTemplate;

    /**
     * Creates the verification service.
     *
     * @param jdbc          the template used for tenant discovery; it must be built on the
     *                      same DataSource the tenant context is set on
     * @param auditService  the verifier
     * @param tenantContext the helper that sets {@code app.client_id} on the connection
     */
    public AuditChainVerificationService(
            JdbcTemplate jdbc, AuditService auditService, TenantContext tenantContext) {
        this.jdbc = jdbc;
        this.auditService = auditService;
        this.tenantContext = tenantContext;
        this.transactionTemplate =
                new TransactionTemplate(new DataSourceTransactionManager(jdbc.getDataSource()));
    }

    /**
     * The tenants that have audit rows.
     *
     * <p>The same SECURITY DEFINER function the retention job uses. It is called here for
     * the same reason: a direct {@code SELECT DISTINCT client_id} returns zero rows
     * under the default-deny policy, and a verification pass over zero tenants would
     * report "healthy" over a trail it never read.
     *
     * @return the tenants with audit rows, or an empty list if there are none
     */
    public List<UUID> tenantsWithAuditEvents() {
        return jdbc.query(
                "SELECT client_id FROM audit.distinct_client_ids() ORDER BY client_id",
                (rs, rowNum) -> rs.getObject("client_id", UUID.class));
    }

    /**
     * Verifies every tenant's chain.
     *
     * <p><strong>THE ORDER MATTERS.</strong> The tenant context is set INSIDE the
     * transaction, as the first statement, before anything is read. It is set inside a
     * transaction because {@code set_config(..., true)} is transaction-scoped: it is
     * discarded when the transaction ends, so the connection returns to the pool without
     * the previous tenant's context. A context that leaked to the next borrower would
     * let a verification read another tenant's chain.
     *
     * <p>The transaction is rolled back, not committed. This is a read-only pass, and
     * committing a read-only transaction is not the same as doing nothing — it is one
     * more commit on the database for no benefit.
     *
     * @return the result of the pass: how many chains verified, and how many did not
     */
    public PassResult verifyAllChains() {
        List<UUID> tenants = tenantsWithAuditEvents();

        if (tenants.isEmpty()) {
            log.info("audit chain verification: no tenants have audit rows; nothing to verify");
            return new PassResult(0, 0, 0, 0);
        }

        int verified = 0;
        int broken = 0;
        int errored = 0;

        for (UUID clientId : tenants) {
            try {
                AuditService.VerificationResult result = verifyChain(clientId);

                if (result.valid()) {
                    verified++;
                    log.debug("audit chain verification: client {} — {} link(s) verified",
                            clientId, result.verifiedCount());
                } else {
                    broken++;
                    // The chain is broken. This is the finding the whole control exists
                    // to produce, so it is logged at ERROR with everything an operator
                    // needs to act on it: WHO, WHERE in the chain, and WHY.
                    log.error("audit chain verification FAILED: client {} — {} "
                                    + "(broken at sequence {})",
                            clientId, result.reason(), result.brokenAtSequence());
                }
            } catch (RuntimeException e) {
                // The verification could not RUN. That is a defect in this job or in
                // the database, and it is NOT the same as "the chain is fine". The
                // tenant is counted as errored rather than verified, so a run that
                // could not read a tenant can never be reported as a clean pass.
                errored++;
                log.error("audit chain verification could not run for client {}", clientId, e);
            }
        }

        return new PassResult(tenants.size(), verified, broken, errored);
    }

    /**
     * Verifies one tenant's chain, with its context set.
     *
     * <p>Package-private and separate from {@link #verifyAllChains()} so a test can
     * verify a single tenant without the discovery step.
     *
     * @param clientId the tenant whose chain to verify
     * @return the verification result
     */
    AuditService.VerificationResult verifyChain(UUID clientId) {
        return transactionTemplate.execute(status -> {
            // A read-only pass. Rolling back leaves the database untouched and the
            // tenant context — which is transaction-scoped — discarded with it.
            status.setRollbackOnly();

            // The context, set FIRST, before anything is read. Without it the policy
            // denies every row and the verification would report "valid" over an
            // empty chain — a silent false pass.
            tenantContext.setClientId(clientId);

            // The range comes from the chain itself. The chain starts at 1, and the
            // range is inclusive, so (first, last) is the WHOLE chain — including the
            // link to the genesis hash, which is what proves the chain's beginning.
            AuditChainVerificationService.SequenceRange range = readRange(clientId);

            if (range == null) {
                // No rows for this tenant under its own context. The discovery
                // function said it had rows, so this is a RLS or grant problem, not
                // an empty tenant. Reporting "valid over 0 links" would be the false
                // pass, so it is a failure.
                return AuditService.VerificationResult.broken(
                        "the tenant has no visible audit rows under its own context — "
                                + "the rows exist (the discovery function listed this tenant) "
                                + "but the row-level security policy did not let them through",
                        0);
            }

            // verifyQuietly, NOT verify. The gauge is ONE platform-wide number and
            // this pass is over MANY tenants. A per-tenant gauge write would let the
            // LAST tenant decide the platform's verdict — with tenant A broken and
            // tenant B healthy the gauge would read 1 and the alert would not fire,
            // and a broken audit trail would be reported as intact.
            return auditService.verifyQuietly(
                    clientId, range.firstSequence(), range.lastSequence());
        });
    }

    /**
     * The tenant's chain range, read under its own context.
     */
    private SequenceRange readRange(UUID clientId) {
        List<SequenceRange> ranges = jdbc.query(
                "SELECT MIN(sequence_number) AS first_sequence, "
                        + "MAX(sequence_number) AS last_sequence "
                        + "FROM audit.audit_events WHERE client_id = ?",
                (rs, rowNum) -> new SequenceRange(
                        clientId,
                        rs.getLong("first_sequence"),
                        rs.getLong("last_sequence")),
                clientId);

        if (ranges.isEmpty()) {
            return null;
        }

        SequenceRange range = ranges.get(0);
        if (range.lastSequence() == 0L && range.firstSequence() == 0L) {
            // MIN and MAX over no rows are both NULL, which the driver reads as 0.
            // That means "no rows", not "a chain from 0 to 0".
            return null;
        }

        return range;
    }

    /**
     * One tenant's chain, as a range of sequence numbers.
     *
     * <p>The range is inclusive at both ends, and the chain starts at 1 — so
     * {@code (1, lastSequence)} is the whole chain.
     *
     * @param clientId      the tenant
     * @param firstSequence the lowest sequence number the tenant holds
     * @param lastSequence  the highest sequence number the tenant holds
     */
    public record SequenceRange(UUID clientId, long firstSequence, long lastSequence) {
    }

    /**
     * The result of one verification pass.
     *
     * @param tenants  how many tenants were considered
     * @param verified how many chains verified
     * @param broken   how many chains were found broken
     * @param errored  how many chains could not be verified because the verification
     *                 could not run
     */
    public record PassResult(int tenants, int verified, int broken, int errored) {

        /**
         * Whether every chain in this pass was verified.
         *
         * <p><strong>AN ERRORED TENANT COUNTS AS NOT VERIFIED.</strong> A tenant whose
         * verification could not run was not proven to be intact. Reporting the pass as
         * clean because nothing was found broken would be the false pass, and it would
         * be the most likely one to occur — a misconfigured role fails every tenant the
         * same way, and a pass that read no rows and reported "verified" would be
         * indistinguishable from a pass that read them all.
         *
         * @return true if every chain verified and none errored
         */
        public boolean allVerified() {
            return broken == 0 && errored == 0;
        }
    }
}
