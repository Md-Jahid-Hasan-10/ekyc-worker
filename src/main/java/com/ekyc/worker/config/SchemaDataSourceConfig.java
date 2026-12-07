package com.ekyc.worker.config;

import com.ekyc.worker.audit.AuditEventWriter;
import com.ekyc.worker.audit.AuditHashChain;
import com.ekyc.worker.audit.AuditService;
import com.ekyc.worker.common.TenantContext;
import com.ekyc.worker.ocr.OcrCorrectionService;
import com.ekyc.worker.risk.OcrRiskFlagSource;
import com.ekyc.worker.risk.RiskFactorAssembler;
import com.ekyc.worker.risk.RiskFactorService;
import com.ekyc.worker.risk.RiskProjectionWriter;
import com.ekyc.worker.risk.RiskService;
import com.ekyc.worker.risk.RiskThresholdService;
import com.ekyc.worker.risk.RiskWeightService;
import com.fasterxml.jackson.databind.ObjectMapper;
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

    /**
     * The RISK SERVICE's DataSource — the role that may evaluate a case and record a
     * Maker's override of its grade.
     *
     * <p><strong>ONE POOL, TWO SCHEMAS.</strong> The risk service writes to
     * {@code risk.risk_results} and to {@code audit.audit_events}, and those two writes
     * must commit TOGETHER — a stored risk result with no audit event is a decision
     * nobody can see was made, and an audit event for a result that does not exist is
     * an event about nothing.
     *
     * <p>A Spring transaction is bound to ONE DataSource instance. So two DataSources
     * would mean two connections and two commits, and the failure this configuration
     * exists to prevent would follow. This role therefore holds rights on both
     * schemas, and one pool serves both — the same shape as the OCR correction path.
     *
     * <p><strong>AND A THIRD, READ-ONLY.</strong> The role may also READ
     * {@code ocr.ocr_risk_flags} — and nothing else in the {@code ocr} schema.
     * Scenario #15: a correction to a CRITICAL field is a risk signal, and the fact of
     * the correction lives in the OCR module's flag table, because only the OCR module
     * knows which fields are CRITICAL. The risk module reads the FLAG; it never reads
     * the OCR module's working data, and it can neither raise, edit nor erase a flag
     * of its own.
     *
     * <p>The search path is pinned to {@code risk}, but every statement in the risk
     * module is schema-qualified anyway. The search path is a convenience, not the
     * boundary; the boundary is the role's grants.
     *
     * <p>The role is created in {@code ekyc-platform-infra/init/02-worker-roles.sql},
     * and its table-level grants are in the worker's
     * {@code risk/V1__create_risk_tables.sql},
     * {@code audit/V5__grant_risk_service_audit.sql} and
     * {@code ocr/V3__grant_risk_service_ocr_flags.sql}.
     */
    @Bean
    public DataSource riskServiceDataSource(SchemaDataSourceProperties properties) {
        HikariDataSource dataSource = new HikariDataSource();
        dataSource.setPoolName("ekyc-worker-risk-service-pool");
        dataSource.setJdbcUrl(properties.getUrl());
        dataSource.setUsername(properties.getRiskServiceUsername());
        dataSource.setPassword(properties.getRiskServicePassword());
        dataSource.setMaximumPoolSize(properties.getMaximumPoolSize());
        dataSource.setMinimumIdle(properties.getMinimumIdle());
        dataSource.setConnectionTimeout(properties.getConnectionTimeoutMs());
        dataSource.setSchema("risk");
        return dataSource;
    }

    /**
     * The transaction manager over the RISK SERVICE's DataSource.
     *
     * <p><strong>IT MUST BE BUILT OVER THE SAME DataSource INSTANCE THE TEMPLATES
     * USE.</strong> Spring keys the thread-bound connection by DataSource instance, so
     * a transaction manager over a different instance would put the risk result and its
     * audit event on two separate connections — with two separate commits, and two
     * separate rollbacks.
     */
    @Bean
    public PlatformTransactionManager riskServiceTransactionManager(
            @Qualifier("riskServiceDataSource") DataSource riskServiceDataSource) {
        return new DataSourceTransactionManager(riskServiceDataSource);
    }

    /**
     * The RISK SERVICE's {@link JdbcTemplate}, over the service's DataSource.
     *
     * <p>Named distinctly from the per-schema {@code riskJdbcTemplate} so that no
     * component can pick up the service's rights by accident — a component that wants
     * to READ the risk configuration asks for {@code riskJdbcTemplate}, and one that
     * wants to evaluate a case or record an override asks for
     * {@code riskServiceJdbcTemplate}.
     */
    @Bean
    public JdbcTemplate riskServiceJdbcTemplate(
            @Qualifier("riskServiceDataSource") DataSource riskServiceDataSource) {
        return new JdbcTemplate(riskServiceDataSource);
    }

    /**
     * The transaction template the risk service runs its evaluations in.
     */
    @Bean
    public TransactionTemplate riskServiceTransactionTemplate(
            @Qualifier("riskServiceTransactionManager")
                    PlatformTransactionManager riskServiceTransactionManager) {
        return new TransactionTemplate(riskServiceTransactionManager);
    }

    /**
     * The tenant-context helper the risk service uses.
     *
     * <p>Over the risk service's DataSource, so that the {@code set_config} it runs
     * lands on the transaction's own connection — the one the RLS policy governs. A
     * helper over a different pool would set the context on a connection the write
     * does not use, and every statement would be refused by the policy.
     */
    @Bean
    public TenantContext riskServiceTenantContext(
            @Qualifier("riskServiceJdbcTemplate") JdbcTemplate jdbc) {
        return new TenantContext(jdbc);
    }

    /**
     * The RISK SERVICE's audit writer.
     *
     * <p><strong>A SECOND AUDIT WRITER, OVER THE RISK SERVICE'S OWN POOL.</strong> The
     * audit consumer's writer is over the {@code auditConsumerDataSource}, and using it
     * here would put the risk result's audit event on a DIFFERENT CONNECTION from the
     * result itself — with its own commit, and its own rollback.
     *
     * <p>It is a SECOND instance of the same port, not a second implementation. The
     * {@link AuditHashChain} is shared, so the hash chain is computed identically
     * whichever writer wrote the row.
     */
    @Bean
    public AuditEventWriter riskServiceAuditWriter(
            @Qualifier("riskServiceJdbcTemplate") JdbcTemplate jdbc,
            AuditHashChain auditHashChain) {
        return new AuditService(jdbc, auditHashChain);
    }

    /**
     * The risk module's factor catalogue.
     *
     * <p>Takes the tenant context and the transaction template because the catalogue
     * tables are RLS-protected and the setting the policy reads is transaction-local.
     * Without a transaction the context is discarded before the write runs, and the
     * policy refuses the INSERT.
     */
    @Bean
    public RiskFactorService riskFactorService(
            @Qualifier("riskServiceJdbcTemplate") JdbcTemplate jdbc,
            @Qualifier("riskServiceTenantContext") TenantContext tenantContext,
            @Qualifier("riskServiceTransactionTemplate") TransactionTemplate transactionTemplate) {
        return new RiskFactorService(jdbc, tenantContext, transactionTemplate);
    }

    /**
     * The risk module's versioned weights.
     */
    @Bean
    public RiskWeightService riskWeightService(
            @Qualifier("riskServiceJdbcTemplate") JdbcTemplate jdbc,
            @Qualifier("riskServiceTenantContext") TenantContext tenantContext,
            @Qualifier("riskServiceTransactionTemplate") TransactionTemplate transactionTemplate) {
        return new RiskWeightService(jdbc, tenantContext, transactionTemplate);
    }

    /**
     * The risk module's versioned thresholds.
     */
    @Bean
    public RiskThresholdService riskThresholdService(
            @Qualifier("riskServiceJdbcTemplate") JdbcTemplate jdbc,
            @Qualifier("riskServiceTenantContext") TenantContext tenantContext,
            @Qualifier("riskServiceTransactionTemplate") TransactionTemplate transactionTemplate) {
        return new RiskThresholdService(jdbc, tenantContext, transactionTemplate);
    }

    /**
     * The risk module's entry point.
     *
     * <p><strong>WIRED OVER THE PROJECTION'S POOL, NOT THE RISK SERVICE'S.</strong> And
     * that is the whole point of the projection pool.
     *
     * <p>The evaluation writes to {@code risk.risk_results}, to
     * {@code audit.audit_events} and to {@code workflow.kyc_applications}. Those three
     * writes must be ONE transaction, so they must be on ONE connection, so they must be
     * on ONE DataSource instance — and the role that can perform all three is
     * {@code ekyc_risk_projection}, because it is the only one with the column-scoped
     * UPDATE on the case.
     *
     * <p>So this bean runs over {@code riskProjectionJdbcTemplate}. The
     * {@code riskServiceJdbcTemplate} pool still exists and still serves the parts that do
     NOT write to the case — the weight catalogue, the thresholds, the factor service — and
     * those parts are read-mostly, so a separate transaction for them is harmless. But the
     * EVALUATION itself runs here, because the evaluation is what has to commit together
     * with the grade.
     */
    @Bean
    public RiskService riskService(
            @Qualifier("riskProjectionJdbcTemplate") JdbcTemplate jdbc,
            @Qualifier("riskProjectionTenantContext") TenantContext tenantContext,
            RiskWeightService weightService,
            RiskThresholdService thresholdService,
            @Qualifier("riskProjectionAuditWriter") AuditEventWriter auditWriter,
            @Qualifier("riskProjectionTransactionTemplate") TransactionTemplate transactionTemplate,
            ObjectMapper objectMapper,
            RiskProjectionWriter projectionWriter) {
        return new RiskService(jdbc, tenantContext, weightService, thresholdService,
                auditWriter, transactionTemplate, objectMapper, projectionWriter,
                java.time.Clock.systemUTC());
    }

    // ---------------------------------------------------------------------------
    //  THE RISK PROJECTION POOL (worker task 9.4's write-back — scenarios #8, #15).
    //
    //  WHY A SEPARATE POOL AND NOT THE RISK SERVICE'S.
    //
    //  The risk service's role (`ekyc_risk_service`) holds NO privilege on
    //  `workflow` at all, and it must not: widening it would give the module
    //  that COMPUTES a grade the ability to DECIDE what the case says about
    //  it. And the write it needs is not a table-level UPDATE — a whole-row
    //  UPDATE on `kyc_applications` would let the worker change `status`,
    //  and `status` is the workflow's authority.
    //
    //  So the write-back runs on its OWN pool, as `ekyc_risk_projection`, a
    //  role whose whole job is the risk grade.
    //
    //  WHY ONE POOL SERVES THREE SCHEMAS, AND WHY THAT IS THE POINT.
    //
    //  The role holds rights on `risk`, on `audit` and on `workflow`, and ONE
    //  pool serves all three. Spring binds a transaction's connection by
    //  DataSource INSTANCE, so three pools would mean three connections and
    //  three commits — and the write-back would be a DUAL WRITE:
    //
    //    * the evaluation commits and the grade does not -> the case carries
    //      no risk grade and looks unscored;
    //    * the grade commits and the evaluation does not -> the case carries
    //      a grade that NO risk result supports. **That is the worse one: a
    //      case with an unsupported HIGH grade forces a review for no reason,
    //      and a case with an unsupported LOW grade auto-rejects a customer
    //      the engine never looked at.**
    //
    //  One pool, one transaction, three writes, one commit. This is the same
    //  shape as the audit consumer (audit + shared + workflow) and the OCR
    //  correction service (ocr + audit) — the third sanctioned exception to
    //  "one role per schema", and the reason for it is always ATOMICITY.
    //
    //  THE ROLE'S RIGHTS ARE:
    //
    //    risk      SELECT on the configuration; SELECT, INSERT on results;
    //              UPDATE (active) on the version tables
    //    audit     SELECT, INSERT on audit.audit_events — and no UPDATE and
    //              no DELETE, because the audit trail is append-only
    //    workflow  UPDATE (risk_grade, risk_score) on kyc_applications — and
    //              NOTHING ELSE: no SELECT, no INSERT, no DELETE, and no
    //              whole-row UPDATE, so `status` is unreachable
    //
    //  The role is created by the API's `db/migration/roles/V1` (a role is a
    //  cluster-wide object, so it belongs to the roles location, not to any
    //  schema's series). Its `risk` rights are granted by the worker's
    //  `risk/V2__grant_risk_projection.sql`, its `audit` rights by
    //  `audit/V8__grant_risk_projection_audit.sql`, and its `workflow` rights
    //  by the API's `workflow/V12__grant_risk_projection.sql` — because that
    //  is the migration that owns the table.
    // ---------------------------------------------------------------------------

    /**
     * The RISK PROJECTION's DataSource — the role that writes the computed grade onto
     * the case.
     *
     * <p>ONE pool for {@code risk}, {@code audit} and {@code workflow}, so the evaluation,
     * its audit event and the case's grade are ONE transaction.
     */
    @Bean
    public DataSource riskProjectionDataSource(SchemaDataSourceProperties properties) {
        HikariDataSource dataSource = new HikariDataSource();
        dataSource.setPoolName("ekyc-worker-risk-projection-pool");
        dataSource.setJdbcUrl(properties.getUrl());
        dataSource.setUsername(properties.getRiskProjectionUsername());
        dataSource.setPassword(properties.getRiskProjectionPassword());
        dataSource.setMaximumPoolSize(properties.getMaximumPoolSize());
        dataSource.setMinimumIdle(properties.getMinimumIdle());
        dataSource.setConnectionTimeout(properties.getConnectionTimeoutMs());
        // The search path is a convenience, not the boundary — every statement in the
        // projection path is schema-qualified anyway. The boundary is the role's grants.
        dataSource.setSchema("risk");
        return dataSource;
    }

    /**
     * The transaction manager over the RISK PROJECTION's DataSource.
     *
     * <p>Built over the SAME DataSource instance the templates use — Spring keys the
     * thread-bound connection by DataSource instance, so a transaction manager over a
     * different instance would put the result, its audit event and the case's grade on
     * three separate connections.
     */
    @Bean
    public PlatformTransactionManager riskProjectionTransactionManager(
            @Qualifier("riskProjectionDataSource") DataSource riskProjectionDataSource) {
        return new DataSourceTransactionManager(riskProjectionDataSource);
    }

    /**
     * The RISK PROJECTION's {@link JdbcTemplate}, over the projection's DataSource.
     */
    @Bean
    public JdbcTemplate riskProjectionJdbcTemplate(
            @Qualifier("riskProjectionDataSource") DataSource riskProjectionDataSource) {
        return new JdbcTemplate(riskProjectionDataSource);
    }

    /**
     * The transaction template the risk projection runs its write-back in.
     */
    @Bean
    public TransactionTemplate riskProjectionTransactionTemplate(
            @Qualifier("riskProjectionTransactionManager")
                    PlatformTransactionManager riskProjectionTransactionManager) {
        return new TransactionTemplate(riskProjectionTransactionManager);
    }

    /**
     * The tenant-context helper the risk projection uses.
     *
     * <p>Over the projection's DataSource, so the {@code set_config} it runs lands on the
     * transaction's own connection — the one the RLS policy governs.
     */
    @Bean
    public TenantContext riskProjectionTenantContext(
            @Qualifier("riskProjectionJdbcTemplate") JdbcTemplate jdbc) {
        return new TenantContext(jdbc);
    }

    /**
     * The RISK PROJECTION's audit writer.
     *
     * <p>A SECOND instance of the audit writer PORT, over the projection's OWN pool — for
     * the same reason the OCR and screening services have their own: the consumer's
     * writer is over a different pool, and using it here would put the evaluation's audit
     * event on a DIFFERENT CONNECTION from the evaluation itself.
     *
     * <p>It is a SECOND instance of the same port, not a second implementation. The
     * {@link AuditHashChain} is shared, so the hash chain is computed identically
     * whichever writer wrote the row.
     */
    @Bean
    public AuditEventWriter riskProjectionAuditWriter(
            @Qualifier("riskProjectionJdbcTemplate") JdbcTemplate jdbc,
            AuditHashChain auditHashChain) {
        return new AuditService(jdbc, auditHashChain);
    }

    /**
     * The writer that puts the computed grade onto the case.
     */
    @Bean
    public RiskProjectionWriter riskProjectionWriter(
            @Qualifier("riskProjectionJdbcTemplate") JdbcTemplate jdbc) {
        return new RiskProjectionWriter(jdbc);
    }

    /**
     * The adapter that answers "was a critical field corrected for this case?" by asking
     * the OCR module's flag table.
     *
     * <p><strong>IT RUNS OVER THE RISK SERVICE'S OWN POOL.</strong> The risk service's
     * role holds rights on three schemas — {@code ocr}, {@code risk} and {@code audit} —
     * and one pool serves all three. The reason is the same one that put the audit
     * writer on this pool: a Spring transaction binds its connection by DataSource
     * INSTANCE, so a SECOND pool for the OCR read would put the read on a different
     * connection from the result it feeds — with its own commit, and its own
     * visibility rules.
     *
     * <p>The read needs no transaction of its own to be CORRECT, but it does need one
     * to be VISIBLE: the RLS policy reads a transaction-local setting, so a read with
     * no tenant context matches zero rows rather than raising an error — the quiet
     * failure. The adapter opens its own transaction for that reason.
     */
    @Bean
    public OcrRiskFlagSource ocrRiskFlagSource(
            @Qualifier("riskServiceJdbcTemplate") JdbcTemplate jdbc,
            @Qualifier("riskServiceTenantContext") TenantContext tenantContext,
            @Qualifier("riskServiceTransactionTemplate") TransactionTemplate transactionTemplate) {
        return new OcrRiskFlagSource(jdbc, tenantContext, transactionTemplate);
    }

    /**
     * The assembler that turns what is KNOWN about a case into the factor values the
     * engine weighs.
     *
     * <p><strong>WHY THE ENGINE IS NOT INJECTED AND THE ASSEMBLER IS.</strong> Task
     * 9.4: "the engine is PURE: evaluate(factors) takes inputs and returns a result. It
     * does not read the database itself — the caller assembles the factors." So the
     * engine takes a list of values, and this is the thing that builds that list.
     *
     * <p>The assembler is given the OCR adapter rather than the OCR adapter's table, so
     * the risk package's own code never names the OCR module's tables. The coupling is
     * visible in ONE place — here, in the wiring.
     */
    @Bean
    public RiskFactorAssembler riskFactorAssembler(OcrRiskFlagSource ocrRiskFlagSource) {
        return new RiskFactorAssembler(ocrRiskFlagSource);
    }

    // ---------------------------------------------------------------------------
    // THE SCREENING MODULE (task 9.5).
    //
    // The same shape as the risk module's wiring: ONE pool for the service role,
    // holding rights on the screening schema AND the audit schema, so that a
    // screening request and its audit event commit together.
    //
    // The screening schema is owned by `ekyc_screening_app`, and the service role
    // `ekyc_screening_service` may INSERT and SELECT and nothing else — no UPDATE,
    // no DELETE — so a screening record about a named person cannot be altered or
    // removed.
    // ---------------------------------------------------------------------------

    /**
     * The SCREENING SERVICE's DataSource.
     *
     * <p><strong>WHY IT IS A SEPARATE POOL FROM THE PER-SCHEMA ONE.</strong> The
     * per-schema {@code screeningJdbcTemplate} runs as {@code ekyc_screening_app},
     * which OWNS the screening schema and administers its tables. The service role
     * is the narrower one: it may write a screening and read it back, and it may
     * not administer anything. A component that wants to WRITE a screening asks for
     * {@code screeningServiceJdbcTemplate}; one that wants to read the catalogue
     * asks for the per-schema template.
     *
     * <p><strong>AND WHY IT NEEDS THE AUDIT SCHEMA TOO.</strong> The screening request
     * and its audit event must commit together, and Spring binds a transaction's
     * connection by DataSource INSTANCE — so two pools would mean two connections
     * and two commits. The role holds USAGE on both schemas.
     *
     * <p>The role is created in {@code ekyc-platform-infra/init/02-worker-roles.sql},
     * and its table-level grants are in the worker's
     * {@code screening/V1__create_screening_tables.sql} and
     * {@code audit/V6__grant_screening_service_audit.sql}.
     */
    @Bean
    public DataSource screeningServiceDataSource(SchemaDataSourceProperties properties) {
        HikariDataSource dataSource = new HikariDataSource();
        dataSource.setPoolName("ekyc-worker-screening-service-pool");
        dataSource.setJdbcUrl(properties.getUrl());
        dataSource.setUsername(properties.getScreeningServiceUsername());
        dataSource.setPassword(properties.getScreeningServicePassword());
        dataSource.setMaximumPoolSize(properties.getMaximumPoolSize());
        dataSource.setMinimumIdle(properties.getMinimumIdle());
        dataSource.setConnectionTimeout(properties.getConnectionTimeoutMs());
        dataSource.setSchema("screening");
        return dataSource;
    }

    /**
     * The transaction manager over the SCREENING SERVICE's DataSource.
     *
     * <p>Built over the SAME DataSource instance the templates use — Spring keys the
     * thread-bound connection by DataSource instance, so a transaction manager over a
     * different instance would put the screening request and its audit event on two
     * separate connections.
     */
    @Bean
    public PlatformTransactionManager screeningServiceTransactionManager(
            @Qualifier("screeningServiceDataSource") DataSource screeningServiceDataSource) {
        return new DataSourceTransactionManager(screeningServiceDataSource);
    }

    /**
     * The SCREENING SERVICE's {@link JdbcTemplate}, over the service's DataSource.
     */
    @Bean
    public JdbcTemplate screeningServiceJdbcTemplate(
            @Qualifier("screeningServiceDataSource") DataSource screeningServiceDataSource) {
        return new JdbcTemplate(screeningServiceDataSource);
    }

    /**
     * The transaction template the screening service runs its screenings in.
     */
    @Bean
    public TransactionTemplate screeningServiceTransactionTemplate(
            @Qualifier("screeningServiceTransactionManager")
                    PlatformTransactionManager screeningServiceTransactionManager) {
        return new TransactionTemplate(screeningServiceTransactionManager);
    }

    /**
     * The tenant-context helper the screening service uses.
     *
     * <p>Over the screening service's DataSource, so the {@code set_config} it runs
     * lands on the transaction's own connection — the one the RLS policy governs.
     */
    @Bean
    public TenantContext screeningServiceTenantContext(
            @Qualifier("screeningServiceJdbcTemplate") JdbcTemplate jdbc) {
        return new TenantContext(jdbc);
    }

    /**
     * The SCREENING SERVICE's audit writer.
     *
     * <p>A SECOND instance of the same port, over the screening service's OWN pool.
     * The audit consumer's writer is over a different pool, and using it here would
     * put the screening request's audit event on a DIFFERENT CONNECTION from the
     * request itself — with its own commit, and its own rollback.
     */
    @Bean
    public AuditEventWriter screeningServiceAuditWriter(
            @Qualifier("screeningServiceJdbcTemplate") JdbcTemplate jdbc,
            AuditHashChain auditHashChain) {
        return new AuditService(jdbc, auditHashChain);
    }

    // -------------------------------------------------------------------------
    //  The FACE SERVICE (worker task 10.3).
    //
    //  WHY IT NEEDS ITS OWN ROLE. Administering a table and writing a record into it
    //  are different powers. The `face:` entry owns the schema; the service role runs
    //  the assessment and records it. A role that could do both on its own initiative
    //  could record a liveness verdict AND rewrite the record of it — and a biometric
    //  result about a named person is a regulatory statement, so a result that can be
    //  quietly altered is not a result.
    //
    //  WHY IT NEEDS THE AUDIT SCHEMA TOO. The face result and its audit event must
    //  commit together, and Spring binds a transaction's connection by DataSource
    //  INSTANCE — so two pools would mean two connections and two commits. The role
    //  holds USAGE on both schemas.
    //
    //  The same shape as the risk and screening modules' wiring: ONE pool for the
    //  service role, holding rights on the face schema AND the audit schema.
    // -------------------------------------------------------------------------

    /**
     * The FACE SERVICE's DataSource.
     *
     * <p><strong>WHY IT IS A SEPARATE POOL FROM THE PER-SCHEMA ONE.</strong> The
     * per-schema {@code faceJdbcTemplate} runs as {@code ekyc_face_app}, which OWNS the
     * face schema and administers its tables. The service role is the narrower one: it
     * may write a liveness or face-match result and read it back, and it may not
     * administer anything. A component that wants to WRITE a result asks for
     * {@code faceServiceJdbcTemplate}; one that wants to read the catalogue asks for
     * the per-schema template.
     *
     * <p><strong>AND WHY IT NEEDS THE AUDIT SCHEMA TOO.</strong> The face result and its
     * audit event must commit together, and Spring binds a transaction's connection by
     * DataSource INSTANCE — so two pools would mean two connections and two commits.
     * The role holds USAGE on both schemas.
     *
     * <p>The role is created in {@code ekyc-platform-infra/init/02-worker-roles.sql},
     * and its table-level grants are in the worker's
     * {@code face/V1__create_face_tables.sql} and
     * {@code audit/V9__grant_face_service_audit.sql}.
     */
    @Bean
    public DataSource faceServiceDataSource(SchemaDataSourceProperties properties) {
        HikariDataSource dataSource = new HikariDataSource();
        dataSource.setPoolName("ekyc-worker-face-service-pool");
        dataSource.setJdbcUrl(properties.getUrl());
        dataSource.setUsername(properties.getFaceServiceUsername());
        dataSource.setPassword(properties.getFaceServicePassword());
        dataSource.setMaximumPoolSize(properties.getMaximumPoolSize());
        dataSource.setMinimumIdle(properties.getMinimumIdle());
        dataSource.setConnectionTimeout(properties.getConnectionTimeoutMs());
        dataSource.setSchema("face");
        return dataSource;
    }

    /**
     * The transaction manager over the FACE SERVICE's DataSource.
     *
     * <p>Built over the SAME DataSource instance the templates use — Spring keys the
     * thread-bound connection by DataSource instance, so a transaction manager over a
     * different instance would put the face result and its audit event on two separate
     * connections.
     */
    @Bean
    public PlatformTransactionManager faceServiceTransactionManager(
            @Qualifier("faceServiceDataSource") DataSource faceServiceDataSource) {
        return new DataSourceTransactionManager(faceServiceDataSource);
    }

    /**
     * The FACE SERVICE's {@link JdbcTemplate}, over the service's DataSource.
     */
    @Bean
    public JdbcTemplate faceServiceJdbcTemplate(
            @Qualifier("faceServiceDataSource") DataSource faceServiceDataSource) {
        return new JdbcTemplate(faceServiceDataSource);
    }

    /**
     * The transaction template the face service runs its assessments in.
     */
    @Bean
    public TransactionTemplate faceServiceTransactionTemplate(
            @Qualifier("faceServiceTransactionManager")
                    PlatformTransactionManager faceServiceTransactionManager) {
        return new TransactionTemplate(faceServiceTransactionManager);
    }

    /**
     * The tenant-context helper the face service uses.
     *
     * <p>Over the face service's DataSource, so the {@code set_config} it runs lands on
     * the transaction's own connection — the one the RLS policy governs.
     */
    @Bean
    public TenantContext faceServiceTenantContext(
            @Qualifier("faceServiceJdbcTemplate") JdbcTemplate jdbc) {
        return new TenantContext(jdbc);
    }

    /**
     * The FACE SERVICE's audit writer.
     *
     * <p>A SECOND instance of the same port, over the face service's OWN pool. The
     * audit consumer's writer is over a different pool, and using it here would put the
     * face result's audit event on a DIFFERENT CONNECTION from the result itself — with
     * its own commit, and its own rollback.
     */
    @Bean
    public AuditEventWriter faceServiceAuditWriter(
            @Qualifier("faceServiceJdbcTemplate") JdbcTemplate jdbc,
            AuditHashChain auditHashChain) {
        return new AuditService(jdbc, auditHashChain);
    }

    // -------------------------------------------------------------------------
    //  The NOTIFICATION SERVICE (worker task 9.6).
    //
    //  WHY IT NEEDS ITS OWN ROLE. Administering a table and sending a customer's
    //  message are different powers. The `notification:` entry below owns the schema;
    //  the service role runs the notification and records it. A role that could do both
    //  on its own initiative could send a customer's KYC decision AND rewrite the record
    //  that it was sent — and a notification log that can be quietly altered is not
    //  evidence that the customer was told.
    //
    //  WHY IT NEEDS THE AUDIT SCHEMA TOO. The notification and its audit event must
    //  commit together, and Spring binds a transaction's connection by DataSource
    //  INSTANCE — so two pools would mean two connections and two commits. The role
    //  holds USAGE on both schemas.
    //
    //  The role is created in ekyc-platform-infra/init/02-worker-roles.sql, and its
    //  table-level grants are in the worker's
    //  notification/V1__create_notification_log.sql and
    //  audit/V7__grant_notification_service_audit.sql.
    // -------------------------------------------------------------------------

    /**
     * The NOTIFICATION SERVICE's DataSource.
     *
     * <p>Distinct from the per-schema {@code notificationJdbcTemplate}, which runs as
     * {@code ekyc_notification_app} and owns the schema. The service role is the
     * narrower one: it writes notification log rows and reads them back, and it may not
     * administer anything.
     */
    @Bean
    public DataSource notificationServiceDataSource(SchemaDataSourceProperties properties) {
        HikariDataSource dataSource = new HikariDataSource();
        dataSource.setPoolName("ekyc-worker-notification-service-pool");
        dataSource.setJdbcUrl(properties.getUrl());
        dataSource.setUsername(properties.getNotificationServiceUsername());
        dataSource.setPassword(properties.getNotificationServicePassword());
        dataSource.setMaximumPoolSize(properties.getMaximumPoolSize());
        dataSource.setMinimumIdle(properties.getMinimumIdle());
        dataSource.setConnectionTimeout(properties.getConnectionTimeoutMs());
        dataSource.setSchema("notification");
        return dataSource;
    }

    /**
     * The transaction manager over the NOTIFICATION SERVICE's DataSource.
     *
     * <p>Built over the SAME DataSource instance the templates use — Spring keys the
     * thread-bound connection by DataSource instance, so a transaction manager over a
     * different instance would put the notification log row and its audit event on two
     * separate connections.
     */
    @Bean
    public PlatformTransactionManager notificationServiceTransactionManager(
            @Qualifier("notificationServiceDataSource") DataSource notificationServiceDataSource) {
        return new DataSourceTransactionManager(notificationServiceDataSource);
    }

    /**
     * The NOTIFICATION SERVICE's {@link JdbcTemplate}, over the service's DataSource.
     */
    @Bean
    public JdbcTemplate notificationServiceJdbcTemplate(
            @Qualifier("notificationServiceDataSource") DataSource notificationServiceDataSource) {
        return new JdbcTemplate(notificationServiceDataSource);
    }

    /**
     * The transaction template the notification service records its sends in.
     */
    @Bean
    public TransactionTemplate notificationServiceTransactionTemplate(
            @Qualifier("notificationServiceTransactionManager")
                    PlatformTransactionManager notificationServiceTransactionManager) {
        return new TransactionTemplate(notificationServiceTransactionManager);
    }

    /**
     * The tenant-context helper the notification service uses.
     *
     * <p>Over the notification service's DataSource, so the {@code set_config} it runs
     * lands on the transaction's own connection — the one the RLS policy governs.
     */
    @Bean
    public TenantContext notificationServiceTenantContext(
            @Qualifier("notificationServiceJdbcTemplate") JdbcTemplate jdbc) {
        return new TenantContext(jdbc);
    }

    /**
     * The NOTIFICATION SERVICE's audit writer.
     *
     * <p>A SECOND instance of the same port, over the notification service's OWN pool.
     * The consumer's writer is over a different pool, and using it here would put the
     * notification log row's audit event on a DIFFERENT CONNECTION from the row itself —
     * with its own commit, and its own rollback.
     */
    @Bean
    public AuditEventWriter notificationServiceAuditWriter(
            @Qualifier("notificationServiceJdbcTemplate") JdbcTemplate jdbc,
            AuditHashChain auditHashChain) {
        return new AuditService(jdbc, auditHashChain);
    }
}
