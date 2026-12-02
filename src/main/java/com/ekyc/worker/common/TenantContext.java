package com.ekyc.worker.common;

import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Sets the tenant context on the current transaction's connection, so that Row Level Security
 * can tell whose rows a statement is allowed to see.
 *
 * <p><strong>Why this exists.</strong> Every table in the platform carries a {@code client_id}
 * and a Row Level Security policy over it:
 *
 * <pre>
 *   USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid)
 * </pre>
 *
 * The policy reads a session setting named {@code app.client_id}. When that setting is unset,
 * {@code current_setting} returns the empty string, {@code NULLIF} turns it into {@code NULL},
 * and the comparison is {@code NULL} — which is not true. The policy therefore DENIES.
 *
 * <p>So a statement that does not set the context is refused by the database. That is not a
 * bug in the policy; it is the policy working. It is default-deny, and it means a query that
 * forgot to establish its tenant context fails loudly instead of quietly reading another
 * tenant's rows.
 *
 * <p><strong>Why {@code set_config} and not {@code SET}.</strong> This is the single most
 * important detail in the class.
 *
 * <ul>
 *   <li>{@code SET app.client_id = '...'} is SESSION-scoped. It survives the transaction, and
 *       the connection goes back to the pool still carrying it. The next borrower of that
 *       connection inherits the previous tenant's context — so a query that should have been
 *       refused reads another tenant's rows, and a query that should have seen its own tenant's
 *       rows sees none. A leaked tenant context is a cross-tenant data leak, and it is silent.
 *   <li>{@code SELECT set_config('app.client_id', '...', true)} is TRANSACTION-scoped: the
 *       third argument {@code true} means "local to the current transaction". The setting is
 *       discarded when the transaction ends — commit or rollback — and the connection returns
 *       to the pool clean.
 * </ul>
 *
 * <p><strong>Why it must run INSIDE the transaction.</strong> {@code set_config(..., true)}
 * takes effect at the point it is executed and lasts until the transaction ends. If it runs
 * before the transaction begins, the setting is applied to whatever transaction later opens on
 * that connection — which is the right one only by accident, and is wrong as soon as the
 * connection is handed out and used for something else first. Executing it as the FIRST
 * statement of the transaction is the only placement that is correct by construction.
 *
 * <p><strong>Why the role's own grant is not enough.</strong> A role with {@code SELECT} on a
 * table still sees only the rows the policy allows. The grant says "you may look at this
 * table"; the policy says "you may look at <em>your tenant's</em> rows in it". Both are needed,
 * and this class supplies the second one's input.
 *
 * <p><strong>Why this is a worker's own copy.</strong> The API has an equivalent helper in
 * {@code ekyc-api} (hand-off H2). The two deployables deliberately share no code except the
 * contracts jar (decision D23), so this is a hand-written copy of the specified pattern. When
 * the API's version exists, the two are reconciled by hand — the same way
 * {@link CorrelationIdHolder} is.
 */
public class TenantContext {

    /**
     * The name of the Postgres setting that holds the tenant's id.
     *
     * <p>The same name the RLS policies read. It is a constant rather than a configuration
     * property because changing it would silently disable every policy in the platform — the
     * policies would read a setting nobody sets, and every tenant-isolated query would fail.
     */
    public static final String SETTING_NAME = "app.client_id";

    private final JdbcTemplate jdbc;

    /**
     * Creates a tenant-context helper.
     *
     * @param jdbc the {@link JdbcTemplate} of the connection the transaction runs on; it must
     *             be built on the same {@code DataSource} the transaction manager manages, or
     *             the setting is applied to a different connection than the one the write uses
     */
    public TenantContext(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Sets the tenant context on the current transaction's connection.
     *
     * <p><strong>Must be called as the first statement of the transaction.</strong> See the
     * class javadoc: the setting is transaction-local, so it lasts exactly as long as the
     * transaction, and it must be set on the connection the transaction is using.
     *
     * @param clientId the tenant's id
     * @throws IllegalArgumentException if the tenant id is null — a statement with no tenant
     *                                  context is denied by the RLS policy anyway, and failing
     *                                  here with a clear message beats a policy violation
     */
    public void setClientId(UUID clientId) {
        if (clientId == null) {
            throw new IllegalArgumentException(
                    "the tenant context must not be null. Every tenant-isolated table has a "
                            + "row-level-security policy that reads the '" + SETTING_NAME
                            + "' setting, and an unset setting denies the statement. A query "
                            + "with no tenant context would be refused by the database — and a "
                            + "refusal here, with a clear message, beats a refusal there.");
        }

        // The third argument is `true`: transaction-local. See the class javadoc for why this
        // is not `SET`.
        //
        // `set_config` is a SELECT, so it must be run as a QUERY, not as an update. A
        // `JdbcTemplate.update(...)` on a statement that returns a result set fails with
        // "A result was returned when none was expected" — and it would fail on EVERY
        // message, so every audit write would fail, so every audit event would go to the
        // dead-letter topic and the audit trail would be permanently empty.
        //
        // The value that comes back is the setting's new value, which is the tenant id.
        jdbc.queryForObject(
                "SELECT set_config(?, ?, true)",
                String.class,
                SETTING_NAME,
                clientId.toString());
    }
}
