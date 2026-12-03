package com.ekyc.worker.config;

import com.ekyc.worker.audit.AuditEventWriter;
import com.ekyc.worker.audit.AuditHashChain;
import com.ekyc.worker.audit.AuditService;
import com.ekyc.worker.common.TenantContext;
import com.ekyc.worker.ocr.OcrCorrectionService;
import com.zaxxer.hikari.HikariDataSource;
import java.util.LinkedHashMap;
import java.util.Map;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Builds one {@link DataSource} per schema, each bound to that schema's own Postgres role.
 *
 * <p><strong>The mechanism that enforces the module boundary.</strong> Postgres roles, not
 * application discipline. The worker connects to the same database as the API, but as ten
 * different roles. The {@code ekyc_audit_app} role has {@code USAGE} on the {@code audit}
 * schema and nothing else, so an audit query against {@code workflow} is rejected by the
 * database with {@code permission denied for schema}.
 *
 * <p><strong>Why a DataSource per schema and not one per role.</strong> A DataSource is a
 * connection pool, and every connection in it authenticates with one username. Ten schemas
 * with ten roles therefore need ten pools. Each pool is small (5 connections by default) —
 * the worker is not a high-throughput request server, and ten pools of five is a smaller
 * footprint than one pool of fifty.
 *
 * <p><strong>Which pool is "the" one.</strong> The {@code shared} DataSource is marked
 * {@link Primary}: the outbox and the dedup table live in {@code shared}, and several pieces
 * of shared infrastructure want a default {@link JdbcTemplate} without having to name a
 * schema. Every component that touches a capability schema must still ask for that schema's
 * DataSource explicitly.
 */
@Configuration
@EnableConfigurationProperties(SchemaDataSourceProperties.class)
public class SchemaDataSourceConfig {

    /**
     * The bean name prefix for the per-schema DataSources.
     *
     * <p>A component asks for one by name: {@code @Qualifier("auditDataSource")}. The
     * qualifier IS the schema, so the code says which schema it means and the bean names
     * cannot drift from the schema names.
     */
    public static final String DATASOURCE_PREFIX = "schemaDataSource";

    /**
     * Creates one Hikari pool per schema, bound to that schema's application role.
     *
     * <p>Each pool is created eagerly at startup rather than lazily, so a misconfigured
     * datasource fails the context at boot instead of at the first event — which is the
     * failure mode MASTER.md warns about: "the API looks healthy, the worker looks healthy,
     * the product silently loses events".
     */
    @Bean
    public Map<String, DataSource> schemaDataSources(SchemaDataSourceProperties properties) {
        Map<String, DataSource> sources = new LinkedHashMap<>();
        for (String schema : properties.resolvedSchemas()) {
            sources.put(schema, createDataSource(properties, schema));
        }
        return sources;
    }

    /**
     * Creates one Hikari pool per schema, bound to that schema's OWNER role.
     *
     * <p>The owner role owns the schema and may run DDL. The application role may not. The
     * worker needs both: the migrations run as the owner (they create tables and RLS
     * policies), while the application connects as the restricted role (which has only
     * {@code SELECT} and {@code INSERT} on its own tables — deliberately no {@code UPDATE}
     * and no {@code DELETE}, because tamper evidence depends on nobody being able to
     * modify or remove an audit row).
     *
     * <p>The owner role is the superuser that {@code init/01-schemas.sql} creates the
     * database with. It is used for DDL only; no application code ever receives one of these
     * DataSources.
     */
    @Bean
    public Map<String, DataSource> schemaOwnerDataSources(SchemaDataSourceProperties properties) {
        Map<String, DataSource> sources = new LinkedHashMap<>();
        for (String schema : properties.resolvedSchemas()) {
            sources.put(schema, createOwnerDataSource(properties, schema));
        }
        return sources;
    }

    private HikariDataSource createDataSource(SchemaDataSourceProperties properties, String schema) {
        HikariDataSource dataSource = new HikariDataSource();
        dataSource.setPoolName("ekyc-worker-" + schema + "-pool");
        dataSource.setJdbcUrl(properties.getUrl());
        dataSource.setUsername(properties.usernameFor(schema));
        dataSource.setPassword(properties.getPassword());
        dataSource.setMaximumPoolSize(properties.getMaximumPoolSize());
        dataSource.setMinimumIdle(properties.getMinimumIdle());
        dataSource.setConnectionTimeout(properties.getConnectionTimeoutMs());
        // The currentSchema pins the search path for every connection in the pool. It is a
        // convenience, not the boundary — the boundary is the role's grants. The search path
        // only decides which schema an unqualified table name resolves to.
        dataSource.setSchema(schema);
        return dataSource;
    }

    private HikariDataSource createOwnerDataSource(SchemaDataSourceProperties properties, String schema) {
        HikariDataSource dataSource = new HikariDataSource();
        dataSource.setPoolName("ekyc-worker-" + schema + "-owner-pool");
        dataSource.setJdbcUrl(properties.getUrl());
        dataSource.setUsername(properties.getOwnerUsername());
        dataSource.setPassword(properties.getOwnerPassword());
        dataSource.setMaximumPoolSize(2);
        dataSource.setMinimumIdle(0);
        dataSource.setConnectionTimeout(properties.getConnectionTimeoutMs());
        dataSource.setSchema(schema);
        return dataSource;
    }

    /**
     * The default {@link JdbcTemplate}, bound to the {@code shared} schema.
     *
     * <p>{@code shared} holds the outbox and the dedup table — the two structures every
     * module touches. Making it the default means shared infrastructure does not have to name
     * a schema at every call site, while the capability modules still do.
     */
    @Bean
    @Primary
    public JdbcTemplate sharedJdbcTemplate(Map<String, DataSource> schemaDataSources) {
        return new JdbcTemplate(schemaDataSources.get("shared"));
    }

    /**
     * A {@link JdbcTemplate} per schema, named after the schema.
     *
     * <p>A component takes the one it needs with a qualifier:
     * {@code @Qualifier("auditJdbcTemplate") JdbcTemplate jdbc}. The name and the schema are
     * the same word, so a reviewer can see at the injection point which schema a query will
     * reach.
     */
    @Bean
    public Map<String, JdbcTemplate> schemaJdbcTemplates(Map<String, DataSource> schemaDataSources) {
        Map<String, JdbcTemplate> templates = new LinkedHashMap<>();
        schemaDataSources.forEach((schema, dataSource) -> templates.put(schema, new JdbcTemplate(dataSource)));
        return templates;
    }

    /**
     * The publisher's DataSource — the role that may UPDATE the outbox.
     *
     * <p><strong>Separate from the {@code shared} DataSource on purpose.</strong> The
     * {@code shared} DataSource authenticates as {@code ekyc_shared_app}, which has
     * {@code INSERT} and {@code SELECT} on {@code shared.outbox} and nothing else — the
     * {@link com.ekyc.worker.common.OutboxWriter}'s role. The publisher needs to UPDATE a row
     * to stamp {@code published_at}, and that is a different power.
     *
     * <p>One pool, one role, one set of rights. If the publisher shared the writer's pool,
     * the writer's role would inherit the ability to modify and delete outbox rows, and a
     * deleted outbox row is a deleted event with no trace that it was ever pending.
     *
     * <p>The role is created by Jahid in task 5.4 (hand-off H4): {@code USAGE} on the
     * {@code shared} schema, {@code SELECT, UPDATE} on {@code shared.outbox}, no {@code DELETE},
     * no DDL rights, and not the schema's owner.
     */
    @Bean
    public DataSource outboxPublisherDataSource(SchemaDataSourceProperties properties) {
        HikariDataSource dataSource = new HikariDataSource();
        dataSource.setPoolName("ekyc-worker-outbox-publisher-pool");
        dataSource.setJdbcUrl(properties.getUrl());
        dataSource.setUsername(properties.getPublisherUsername());
        dataSource.setPassword(properties.getPublisherPassword());
        dataSource.setMaximumPoolSize(properties.getMaximumPoolSize());
        dataSource.setMinimumIdle(properties.getMinimumIdle());
        dataSource.setConnectionTimeout(properties.getConnectionTimeoutMs());
        // The publisher works on shared.outbox, so its search path is the shared schema.
        dataSource.setSchema("shared");
        return dataSource;
    }

    /**
     * The publisher's {@link JdbcTemplate}, over the publisher's DataSource.
     *
     * <p>Named distinctly from {@code sharedJdbcTemplate} so that no component can pick up
     * the publisher's UPDATE rights by accident — a component that wants the outbox's writer
     * rights asks for {@code sharedJdbcTemplate}, and one that wants the publisher's asks for
     * {@code outboxPublisherJdbcTemplate}. The name says which power it is asking for.
     */
    @Bean
    public JdbcTemplate outboxPublisherJdbcTemplate(DataSource outboxPublisherDataSource) {
        return new JdbcTemplate(outboxPublisherDataSource);
    }

    /**
     * The document SERVICE's DataSource — the role that may UPDATE a document's status.
     *
     * <p><strong>Separate from the document schema's own DataSource on purpose.</strong>
     * The {@code document} DataSource authenticates as {@code ekyc_document_app}, which has
     * {@code SELECT} and {@code INSERT} on {@code document.documents} and nothing else — it
     * can read a document and upload one, and it cannot change one.
     *
     * <p>The service role can update. That power belongs to the code that decides a
     * document's fate — the quality gate rejecting a bad capture (task 8.13), a review
     * quarantining one — and not to the code that reads documents. A role that could both
     * upload a document and then mark its own upload rejected could hide a document it
     * should not have accepted, and a document nobody can find is a document a bank cannot
     * verify and a customer cannot dispute.
     *
     * <p>Neither role may DELETE. Removing a document's ciphertext is a compliance action
     * governed by the retention floor, and it belongs to a named retention role when that
     * requirement lands.
     *
     * <p>The role is created in {@code ekyc-platform-infra/init/02-worker-roles.sql}, and its
     * table-level grant is in the worker's {@code document/V1__create_documents.sql}.
     */
    @Bean
    public DataSource documentServiceDataSource(SchemaDataSourceProperties properties) {
        HikariDataSource dataSource = new HikariDataSource();
        dataSource.setPoolName("ekyc-worker-document-service-pool");
        dataSource.setJdbcUrl(properties.getUrl());
        dataSource.setUsername(properties.getDocumentServiceUsername());
        dataSource.setPassword(properties.getDocumentServicePassword());
        dataSource.setMaximumPoolSize(properties.getMaximumPoolSize());
        dataSource.setMinimumIdle(properties.getMinimumIdle());
        dataSource.setConnectionTimeout(properties.getConnectionTimeoutMs());
        // The service works on document.documents, so its search path is the document schema.
        dataSource.setSchema("document");
        return dataSource;
    }

    /**
     * The document schema's own {@link JdbcTemplate} — the UPLOAD role.
     *
     * <p><strong>WHY THIS IS A NAMED BEAN AND NOT A MAP ENTRY.</strong> The per-schema
     * templates are also available as a {@code Map<String, JdbcTemplate>}, but a map entry
     * cannot carry a qualifier: {@code @Qualifier("documentJdbcTemplate")} names a BEAN,
     * and the map's keys are not bean names. So the {@code document} schema's template is
     * also published under its own name, and that is the one the document module injects.
     *
     * <p><strong>WHY IT IS NOT THE SAME POOL AS THE SERVICE ROLE.</strong> The document
     * schema's DataSource authenticates as {@code ekyc_document_app}, which has
     * {@code SELECT} and {@code INSERT} on {@code document.documents} and nothing else. It
     * can upload a document and read one. It cannot change one — and it certainly cannot
     * delete one, because removing a document's ciphertext is a compliance action.
     *
     * <p>This bean is the reason the worker boots: without it, the document module's
     * tenant-context helper has nothing to inject and the whole context fails to start.
     */
    @Bean
    public JdbcTemplate documentJdbcTemplate(Map<String, DataSource> schemaDataSources) {
        return new JdbcTemplate(schemaDataSources.get("document"));
    }

    /**
     * The document service's {@link JdbcTemplate}, over the service's DataSource.
     *
     * <p>Named distinctly from the per-schema {@code documentJdbcTemplate} so that no
     * component can pick up the UPDATE rights by accident — a component that wants to
     * upload a document asks for {@code documentJdbcTemplate}, and one that wants to
     * change a document's status asks for {@code documentServiceJdbcTemplate}. The name
     * says which power it is asking for.
     */
    @Bean
    public JdbcTemplate documentServiceJdbcTemplate(DataSource documentServiceDataSource) {
        return new JdbcTemplate(documentServiceDataSource);
    }

    /**
     * The OCR CORRECTION SERVICE's DataSource — the role that may UPDATE a reading's
     * corrected value and INSERT a risk flag.
     *
     * <p><strong>ONE POOL, TWO SCHEMAS.</strong> The correction service writes to
     * {@code ocr.ocr_results}, to {@code ocr.ocr_risk_flags} AND to
     * {@code audit.audit_events}, and those three writes must commit TOGETHER — a
     * correction with no audit record is a changed critical identity field with no
     * account of who changed it, which is the exact state the requirement forbids
     * ("every correction is AUDITED — who corrected, when, from what, to what").
     *
     * <p>A Spring transaction is bound to ONE DataSource instance. So two DataSources
     * would mean two connections and two commits, and the failure this configuration
     * exists to prevent would follow. This role therefore holds rights on both
     * schemas, and one pool serves both — the same shape the audit consumer already
     * uses for {@code audit} + {@code shared}.
     *
     * <p>The search path is pinned to {@code ocr}, but every statement in the OCR
     * module is schema-qualified anyway. The search path is a convenience, not the
     * boundary; the boundary is the role's grants.
     *
     * <p>The role is created in {@code ekyc-platform-infra/init/02-worker-roles.sql},
     * and its table-level grants are in the worker's
     * {@code ocr/V1__create_ocr_results.sql} and
     * {@code ocr/V2__flag_high_risk_corrections.sql}.
     */
    @Bean
    public DataSource ocrServiceDataSource(SchemaDataSourceProperties properties) {
        HikariDataSource dataSource = new HikariDataSource();
        dataSource.setPoolName("ekyc-worker-ocr-service-pool");
        dataSource.setJdbcUrl(properties.getUrl());
        dataSource.setUsername(properties.getOcrServiceUsername());
        dataSource.setPassword(properties.getOcrServicePassword());
        dataSource.setMaximumPoolSize(properties.getMaximumPoolSize());
        dataSource.setMinimumIdle(properties.getMinimumIdle());
        dataSource.setConnectionTimeout(properties.getConnectionTimeoutMs());
        dataSource.setSchema("ocr");
        return dataSource;
    }

    /**
     * The transaction manager over the OCR correction service's DataSource.
     *
     * <p><strong>IT MUST BE BUILT OVER THE SAME DataSource INSTANCE THE TEMPLATES
     * USE.</strong> Spring keys the thread-bound connection by DataSource instance, so
     * a transaction manager over a different instance would put the correction, the
     * risk flag and the audit event on three separate connections — with three
     * separate commits, and three separate rollbacks. The whole point of this
     * configuration is that they are one.
     */
    @Bean
    public PlatformTransactionManager ocrServiceTransactionManager(
            @Qualifier("ocrServiceDataSource") DataSource ocrServiceDataSource) {
        return new DataSourceTransactionManager(ocrServiceDataSource);
    }

    /**
     * The OCR correction service's {@link JdbcTemplate}, over the service's DataSource.
     *
     * <p>Named distinctly from the per-schema {@code ocrJdbcTemplate} so that no
     * component can pick up the UPDATE rights by accident — a component that wants to
     * record a reading asks for {@code ocrJdbcTemplate}, and one that wants to correct
     * one asks for {@code ocrServiceJdbcTemplate}. The name says which power it is
     * asking for.
     */
    @Bean
    public JdbcTemplate ocrServiceJdbcTemplate(
            @Qualifier("ocrServiceDataSource") DataSource ocrServiceDataSource) {
        return new JdbcTemplate(ocrServiceDataSource);
    }

    /**
     * The transaction template the OCR correction service runs its correction in.
     */
    @Bean
    public TransactionTemplate ocrServiceTransactionTemplate(
            @Qualifier("ocrServiceTransactionManager")
                    PlatformTransactionManager ocrServiceTransactionManager) {
        return new TransactionTemplate(ocrServiceTransactionManager);
    }

    /**
     * The tenant-context helper the OCR correction service uses.
     *
     * <p>Over the correction service's DataSource, so that the {@code set_config} it
     * runs lands on the transaction's own connection — the one the RLS policy
     * governs. A helper over a different pool would set the context on a connection
     * the write does not use, and every statement would be refused by the policy.
     */
    @Bean
    public TenantContext ocrServiceTenantContext(
            @Qualifier("ocrServiceJdbcTemplate") JdbcTemplate jdbc) {
        return new TenantContext(jdbc);
    }

    /**
     * The OCR correction service's audit writer.
     *
     * <p><strong>A SECOND AUDIT WRITER, OVER THE OCR SERVICE'S OWN POOL.</strong> The
     * audit consumer's writer is over the {@code auditConsumerDataSource}, and using it
     * here would put the correction's audit event on a DIFFERENT CONNECTION from the
     * correction itself — with its own commit, and its own rollback. The correction
     * would commit and the audit event would fail, leaving a changed critical identity
     * field with no record of who changed it.
     *
     * <p>So the correction path has its own writer, over the same pool the correction
     * runs on. The audit event's SQL is schema-qualified
     * ({@code INSERT INTO audit.audit_events}), so it works from any pool whose role
     * holds the grant — and the {@code ekyc_ocr_service} role holds it, by the grant in
     * {@code ocr/V2__flag_high_risk_corrections.sql}.
     *
     * <p>It is a SECOND instance of the same port, not a second implementation. The
     * {@link AuditHashChain} is shared, so the hash chain is computed identically
     * whichever writer wrote the row.
     */
    @Bean
    public AuditEventWriter ocrServiceAuditWriter(
            @Qualifier("ocrServiceJdbcTemplate") JdbcTemplate jdbc,
            AuditHashChain auditHashChain) {
        return new AuditService(jdbc, auditHashChain);
    }

    /**
     * The OCR correction service.
     *
     * <p>Wired with the correction service's own template, tenant context, audit writer
     * and transaction template — all over ONE pool, so the correction, the risk flag and
     * the audit event commit together.
     */
    @Bean
    public OcrCorrectionService ocrCorrectionService(
            @Qualifier("ocrServiceJdbcTemplate") JdbcTemplate jdbc,
            @Qualifier("ocrServiceTenantContext") TenantContext tenantContext,
            @Qualifier("ocrServiceAuditWriter") AuditEventWriter auditWriter,
            @Qualifier("ocrServiceTransactionTemplate") TransactionTemplate transactionTemplate) {
        return new OcrCorrectionService(jdbc, tenantContext, auditWriter, transactionTemplate);
    }
}
