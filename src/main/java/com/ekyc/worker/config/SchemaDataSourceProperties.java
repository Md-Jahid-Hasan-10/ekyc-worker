package com.ekyc.worker.config;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The worker's per-schema datasource declarations.
 *
 * <p><strong>One database, ten roles.</strong> The worker owns nine capability schemas and
 * shares one more ({@code shared}) with the API. Each has its OWN Postgres role, and the role
 * is what enforces the boundary — the worker has no grant on {@code auth}, {@code client},
 * {@code session} or {@code workflow}, so a query there fails with
 * {@code permission denied for schema}. That failure is the architecture working, not a bug.
 *
 * <p><strong>Why one DataSource per schema rather than one for all ten.</strong> A single
 * DataSource can only connect as one role. The worker needs ten different roles. So the
 * worker declares ten DataSources, and each piece of code is handed the one that matches its
 * schema. A component that needs the {@code audit} schema receives the {@code audit}
 * DataSource and physically cannot reach {@code document}.
 *
 * <p>The schema order below is the order the datasources are created in, and it matches the
 * module order in MASTER.md §4.
 */
@ConfigurationProperties(prefix = "ekyc.datasources")
public class SchemaDataSourceProperties {

    /**
     * The schemas the worker owns, in the order the datasources are created.
     *
     * <p>These are the worker's nine capability schemas plus {@code shared}. The worker's
     * half of the platform.
     */
    public static final List<String> WORKER_SCHEMAS = List.of(
            "document",
            "ocr",
            "face",
            "screening",
            "risk",
            "notification",
            "webhook",
            "audit",
            "branch",
            "shared");

    /**
     * The base JDBC URL. Every datasource differs from this only by nothing at all — the same
     * host, the same port, the same database. Only the credentials differ.
     */
    private String url = "jdbc:postgresql://localhost:5432/ekyc";

    /** The password for every worker role. Overridden per environment. */
    private String password = "ekyc_local_dev";

    /** The maximum pool size for each datasource. */
    private int maximumPoolSize = 5;

    /** The minimum idle connections per datasource. */
    private int minimumIdle = 1;

    /** The connection timeout in milliseconds. */
    private long connectionTimeoutMs = 30000;

    /**
     * The username of the role that OWNS the schemas, used for DDL only.
     *
     * <p>This is the database superuser that {@code init/01-schemas.sql} runs as. The
     * migrations connect with it, because the application roles deliberately have no DDL
     * rights. No application code ever receives a DataSource built with this username.
     */
    private String ownerUsername = "ek_admin";

    /** The password of the owning role. */
    private String ownerPassword = "ek_admin";

    /**
     * Per-schema username overrides.
     *
     * <p>The default is the convention {@code ekyc_<schema>_app}, which is what
     * {@code init/01-schemas.sql} creates for all fourteen schemas. An entry here overrides
     * that default for one schema, which the {@code prod} profile uses to point at managed
     * credentials.
     */
    private Map<String, String> usernames = new LinkedHashMap<>();

    /**
     * The username of the role that PUBLISHES the outbox.
     *
     * <p><strong>Why this is not {@code ekyc_shared_app}.</strong> The outbox has two writers
     * with different powers. The application's role ({@code ekyc_shared_app}) INSERTS rows —
     * that is the {@code OutboxWriter}, and it must not be able to modify or delete an
     * existing row. The publisher's role needs to UPDATE a row to stamp {@code published_at},
     * set {@code locked_until}, count {@code attempts} and record {@code last_error}.
     *
     * <p>Those are different powers, so they are different roles. If the publisher shared the
     * application's role, that role could also delete outbox rows — and a deleted outbox row
     * is a deleted event, with no trace that it was ever pending.
     *
     * <p>The role is created by Jahid in {@code ekyc-api}'s task 5.4 (hand-off H4): it must
     * have {@code USAGE} on the {@code shared} schema and {@code SELECT, UPDATE} on
     * {@code shared.outbox}. It must NOT have {@code DELETE} and must NOT own the schema.
     */
    private String publisherUsername = "ekyc_shared_publisher";

    /**
     * The password of the publisher role.
     *
     * <p>Defaults to the shared worker password, like every other worker role.
     */
    private String publisherPassword = "ekyc_local_dev";

    /**
     * The username of the AUDIT CONSUMER's role.
     *
     * <p><strong>Why this role exists separately from {@code ekyc_audit_app}.</strong> The
     * audit consumer has to write to TWO schemas: {@code audit} (the audit rows) and
     * {@code shared} (the dedup table). And those two writes must commit together — if the
     * dedup row committed first and the audit row then failed, the event would be marked as
     * processed while its audit row did not exist, and the retry would be swallowed as a
     * duplicate. The audit row would be lost, silently.
     *
     * <p>One Postgres connection can span both schemas, so one transaction CAN cover both
     * writes. But one Spring transaction cannot span two {@code DataSource}s — each
     * transaction manager commits and rolls back its own connection independently. So the two
     * writes must run on ONE pool, authenticated as ONE role that holds rights on both
     * schemas.
     *
     * <p>That role is a deliberate, documented exception to the "one schema, one role"
     * invariant. It is narrow: {@code USAGE} on {@code audit} and {@code shared},
     * {@code SELECT, INSERT} on {@code audit.audit_events} and
     * {@code shared.consumer_dedup}, and nothing else — no {@code UPDATE}, no
     * {@code DELETE}, no DDL rights, and it owns neither schema. The tamper-evidence
     * property of the audit table (nobody may modify or remove a row) is preserved, because
     * the role still cannot {@code UPDATE} or {@code DELETE} an audit row.
     *
     * <p>The role is created by Jahid in {@code ekyc-api}'s task 5.4 (hand-off H4a, the same
     * hand-off that creates {@link #publisherUsername}).
     */
    private String auditConsumerUsername = "ekyc_audit_consumer";

    /**
     * The password of the audit consumer's role.
     *
     * <p>Defaults to the shared worker password, like every other worker role.
     */
    private String auditConsumerPassword = "ekyc_local_dev";

    /**
     * The username of the audit retention role.
     *
     * <p><strong>A separate role from the audit consumer, and the reason is the whole
     * point of the role split.</strong> The audit trail is append-only (decision D20): the
     * role that WRITES audit rows deliberately cannot UPDATE or DELETE them, because a
     * writer that could erase its own evidence would make the tamper-evident design
     * decorative.
     *
     * <p>But the retention job (task 5.10) has to delete expired rows. So the delete
     * power lives in its own role, which holds {@code SELECT, DELETE} on
     * {@code audit.audit_events} and nothing else — no INSERT, no UPDATE, no DDL, and it
     * owns neither schema. The role that writes cannot erase; the role that erases
     * cannot forge.
     *
     * <p>The role is created in {@code ekyc-platform-infra/init/02-worker-roles.sql} (the
     * worker's own role file), and its table-level grant is in the worker's
     * {@code audit/V2__create_audit_retention.sql}.
     */
    private String auditRetentionUsername = "ekyc_audit_retention";

    /**
     * The password of the audit retention role.
     *
     * <p>Defaults to the shared worker password, like every other worker role.
     */
    private String auditRetentionPassword = "ekyc_local_dev";

    /**
     * The username of the DOCUMENT SERVICE's role.
     *
     * <p><strong>Why this role exists separately from the document schema's own
     * role.</strong> The {@code ekyc_document_app} role can read a document and upload
     * one. It cannot change one. But a document's lifecycle is not just "present" — a row
     * can be stored and then rejected by the server-side quality gate (task 8.13),
     * quarantined by a review, or marked for deletion. Each of those is an UPDATE, and
     * each is a DIFFERENT power from "read it" and "upload it".
     *
     * <p>So the update power lives in its own role, with its own pool. The component that
     * stamps a status asks for this role's DataSource; the component that serves a
     * download asks for the reader's. A role that could both upload a document and then
     * mark its own upload rejected could hide a document it should not have accepted — and
     * a document nobody can find is a document a bank cannot verify and a customer cannot
     * dispute.
     *
     * <p>Neither role gets DELETE. Removing a document's ciphertext is a compliance action
     * governed by the retention floor, and it belongs to a named retention role with its
     * own auditable grant when that requirement lands.
     *
     * <p>The role is created in {@code ekyc-platform-infra/init/02-worker-roles.sql}, and
     * its table-level grant is in the worker's
     * {@code document/V1__create_documents.sql}.
     */
    private String documentServiceUsername = "ekyc_document_service";

    /**
     * The password of the document service's role.
     *
     * <p>Defaults to the shared worker password, like every other worker role.
     */
    private String documentServicePassword = "ekyc_local_dev";

    /**
     * The username of the OCR SERVICE role — the one that may record corrections.
     *
     * <p><strong>WHY THE CORRECTION SERVICE NEEDS ITS OWN ROLE, AND WHY IT NEEDS
     * RIGHTS ON TWO SCHEMAS.</strong> Recording a reading and recording a
     * CORRECTION are different powers. A role that can do both could write a
     * reading that looks like it came from the engine and then correct it,
     * producing a "the customer changed their name" flag against a document the
     * customer never saw.
     *
     * <p>So the readings go in through {@code ekyc_ocr_app} and the corrections
     * through {@code ekyc_ocr_service}. The correction role additionally needs
     * INSERT on {@code audit.audit_events}, because the correction and its audit
     * event must commit in ONE transaction — and two DataSources would mean two
     * connections and two commits, because Spring binds a transaction's
     * connection by DataSource INSTANCE. This is the same constraint the audit
     * consumer already lives with for {@code audit} + {@code shared}.
     *
     * <p>The role is created in {@code ekyc-platform-infra/init/02-worker-roles.sql};
     * its table-level grants are in the worker's
     * {@code ocr/V1__create_ocr_results.sql} and
     * {@code ocr/V2__flag_high_risk_corrections.sql}.
     */
    private String ocrServiceUsername = "ekyc_ocr_service";

    /**
     * The password of the OCR service's role.
     *
     * <p>Defaults to the shared worker password, like every other worker role.
     */
    private String ocrServicePassword = "ekyc_local_dev";

    /**
     * The username of the RISK SERVICE role — the one that may evaluate a case and
     * record a Maker's override of its grade.
     *
     * <p><strong>WHY THIS ROLE EXISTS SEPARATELY FROM {@code ekyc_risk_app}.</strong>
     * Evaluating a case and OVERRIDING a human decision about it are different powers.
     * A role that could do both on its own initiative could compute a score and then
     * change it without anybody having decided anything — and the override record
     * exists precisely so that a human decision is attributable, so a machine-written
     * override stamped {@code MAKER} would be a lie.
     *
     * <p>So {@code ekyc_risk_service} may INSERT results and overrides and READ the
     * configuration, and {@code ekyc_risk_app} has no rights on results or overrides
     * at all.
     *
     * <p><strong>WHY IT NEEDS RIGHTS ON TWO SCHEMAS.</strong> The risk result and its
     * audit event must commit TOGETHER — two DataSources would mean two connections
     * and two commits, because Spring binds a transaction's connection by DataSource
     * INSTANCE. This is the same constraint the OCR correction path and the audit
     * consumer already live with.
     *
     * <p><strong>AND ON A THIRD, READ-ONLY.</strong> Scenario #15: a correction to a
     * CRITICAL field is a risk signal, and the fact of the correction lives in the OCR
     * module's flag table — because only the OCR module knows which fields are
     * CRITICAL. The risk service may READ {@code ocr.ocr_risk_flags} and nothing else
     * in that schema: it may not raise, edit or erase a flag, and it may not read the
     * OCR module's working data.
     *
     * <p>The role is created in {@code ekyc-platform-infra/init/02-worker-roles.sql};
     * its table-level grants are in the worker's
     * {@code risk/V1__create_risk_tables.sql},
     * {@code audit/V5__grant_risk_service_audit.sql} and
     * {@code ocr/V3__grant_risk_service_ocr_flags.sql}.
     */
    private String riskServiceUsername = "ekyc_risk_service";

    /**
     * The password of the risk service role.
     *
     * <p>Defaults to the shared worker password, like every other worker role.
     */
    private String riskServicePassword = "ekyc_local_dev";

    /**
     * The username of the SCREENING SERVICE role — the one that may screen a customer
     * and record the screening and its matches.
     *
     * <p><strong>WHY THIS ROLE EXISTS SEPARATELY FROM {@code ekyc_screening_app}.</strong>
     * The same reason it exists separately in the risk module: administering a table
     * and writing a record into it are different powers. A role that could do both on
     * its own initiative could record a screening AND rewrite the record of it — and a
     * screening result is a regulatory statement about a named person. A result that
     * can be quietly altered is not a result.
     *
     * <p>So {@code ekyc_screening_service} may INSERT screening requests and matches
     * and READ them, and it may not UPDATE or DELETE either.
     *
     * <p><strong>WHY IT NEEDS RIGHTS ON TWO SCHEMAS.</strong> The screening request
     * and its audit event must commit TOGETHER — two DataSources would mean two
     * connections and two commits, because Spring binds a transaction's connection by
     * DataSource INSTANCE. The same constraint the risk path already lives with.
     *
     * <p>The role is created in {@code ekyc-platform-infra/init/02-worker-roles.sql};
     * its table-level grants are in the worker's
     * {@code screening/V1__create_screening_tables.sql} and
     * {@code audit/V6__grant_screening_service_audit.sql}.
     */
    private String screeningServiceUsername = "ekyc_screening_service";

    /**
     * The password of the screening service role.
     *
     * <p>Defaults to the shared worker password, like every other worker role.
     */
    private String screeningServicePassword = "ekyc_local_dev";

    /**
     * The username of the FACE SERVICE role — the one that may assess liveness, compare
     * faces and record the results.
     *
     * <p><strong>WHY THIS ROLE EXISTS SEPARATELY FROM {@code ekyc_face_app}.</strong>
     * The same reason it exists separately in the risk and screening modules:
     * ADMINISTERING A TABLE AND WRITING A RECORD INTO IT ARE DIFFERENT POWERS. A role
     * that could do both on its own initiative could record a liveness verdict AND
     * rewrite the record of it.
     *
     * <p><strong>AND HERE IT IS SHARPER THAN THE OTHER MODULES.</strong> A screening
     * result is a regulatory statement about a named person's NAME. A liveness or
     * face-match result is a regulatory statement about a named person's FACE. So
     * {@code ekyc_face_service} may INSERT liveness and face-match results and READ
     * them, and it may not UPDATE or DELETE either — a biometric result that can be
     * quietly altered is not a result.
     *
     * <p><strong>WHY IT NEEDS RIGHTS ON TWO SCHEMAS.</strong> The face result and its
     * audit event must commit TOGETHER — two DataSources would mean two connections and
     * two commits, because Spring binds a transaction's connection by DataSource
     * INSTANCE. The same constraint the risk and screening paths already live with.
     *
     * <p>The role is created in {@code ekyc-platform-infra/init/02-worker-roles.sql};
     * its table-level grants are in the worker's
     * {@code face/V1__create_face_tables.sql} and
     * {@code audit/V9__grant_face_service_audit.sql}.
     */
    private String faceServiceUsername = "ekyc_face_service";

    /**
     * The password of the face service role.
     *
     * <p>Defaults to the shared worker password, like every other worker role.
     */
    private String faceServicePassword = "ekyc_local_dev";

    /**
     * The username of the NOTIFICATION SERVICE role — the one that may send a customer's
     * message and record that it did.
     *
     * <p><strong>WHY THIS ROLE EXISTS SEPARATELY FROM {@code ekyc_notification_app}.</strong>
     * The same reason it exists separately in the risk, screening, OCR and document
     * modules: ADMINISTERING A TABLE AND SENDING A CUSTOMER'S MESSAGE ARE DIFFERENT
     * POWERS. The {@code ekyc_notification_app} role owns the schema; the service role
     * writes notification log rows and reads them back, and it may not administer
     * anything.
     *
     * <p>The failure it prevents is specific: a role that could both send a customer's KYC
     * decision AND rewrite the record that it was sent could quietly edit the evidence
     * that the customer was told — and a notification log that can be quietly altered is
     * not evidence that the customer was told.
     *
     * <p><strong>WHY IT NEEDS RIGHTS ON TWO SCHEMAS.</strong> The notification log row and
     * its audit event must commit TOGETHER — two DataSources would mean two connections
     * and two commits, because Spring binds a transaction's connection by DataSource
     * INSTANCE. The same constraint the risk, OCR and screening paths already live with.
     *
     * <p>The role is created in {@code ekyc-platform-infra/init/02-worker-roles.sql}; its
     * table-level grants are in the worker's
     * {@code notification/V1__create_notification_log.sql} and
     * {@code audit/V7__grant_notification_service_audit.sql}.
     */
    private String notificationServiceUsername = "ekyc_notification_service";

    /**
     * The password of the notification service role.
     *
     * <p>Defaults to the shared worker password, like every other worker role.
     */
    private String notificationServicePassword = "ekyc_local_dev";

    /**
     * The username of the WEBHOOK SERVICE's role.
     *
     * <p><strong>WHY IT IS A SEPARATE ROLE FROM {@code ekyc_webhook_app}.</strong> Administering
     * a table and delivering a bank's verdict are different powers. A role that could both on
     * its own initiative could deliver a verdict AND rewrite the record that it was
     * delivered — and a delivery log that can be quietly altered is not evidence that the
     * bank was told.
     *
     * <p><strong>AND WHY IT MAY UPDATE, WHEN NO OTHER SERVICE ROLE MAY.</strong> The retry
     * schedule needs it: a delivery's attempt count and next attempt time change as the
     * delivery progresses, and there is no way to run a schedule that only ever appends. A
     * delivery that could never be marked DELIVERED would retry five times at a bank that had
     * already accepted the first — and a bank that receives the same verdict five times acts
     * on it five times.
     *
     * <p>It gets NO DELETE. The bank's evidence of what the platform told it must not be
     * erasable by the platform.
     *
     * <p>The role is created in {@code ekyc-platform-infra/init/02-worker-roles.sql}; its
     * table-level grants are in the worker's
     * {@code webhook/V1__create_webhook_deliveries.sql}.
     */
    private String webhookServiceUsername = "ekyc_webhook_service";

    /**
     * The username of the RISK PROJECTION role — the one that writes a computed risk
     * grade onto the case.
     *
     * <p><strong>WHY IT IS SEPARATE FROM {@link #riskServiceUsername}.</strong> The risk
     * service's role evaluates a case and stores the result. It holds NO privilege on
     * {@code workflow} at all, and it must not: widening it would give the module that
     * COMPUTES a grade the ability to DECIDE what the case says about it. And the write it
     * needs is not a table-level UPDATE — a whole-row UPDATE on
     * {@code workflow.kyc_applications} would let the worker change {@code status}, and
     * {@code status} is the workflow's authority. A worker that could move a case from
     * {@code PENDING_MAKER} to {@code APPROVED} is not a worker writing a risk grade.
     *
     * <p>So the projection role holds a COLUMN-SCOPED UPDATE on exactly two columns —
     * {@code risk_grade} and {@code risk_score} — and nothing else on the table.
     *
     * <p><strong>WHY IT NEEDS RIGHTS ON THREE SCHEMAS.</strong> The evaluation, its audit
     * event and the case's grade must be ONE transaction, and Spring binds a transaction's
     * connection by DataSource INSTANCE. So one role, one pool, three schemas.
     *
     * <p>The role is created by the API's {@code db/migration/roles} location — a role is a
     * cluster-wide object, so it belongs to the roles location and not to any schema's
     * series. Its {@code risk} rights are granted by the worker's
     * {@code risk/V2__grant_risk_projection.sql}, its {@code audit} rights by
     * {@code audit/V8__grant_risk_projection_audit.sql}, and its {@code workflow} rights by
     * the API's {@code workflow/V12__grant_risk_projection.sql} — because that is the
     * migration that owns the table.
     */
    private String riskProjectionUsername = "ekyc_risk_projection";

    /**
     * The password of the risk projection role.
     *
     * <p>Defaults to the shared worker password, like every other worker role.
     */
    private String riskProjectionPassword = "ekyc_local_dev";

    /**
     * The password of the webhook service role.
     *
     * <p>Defaults to the shared worker password, like every other worker role.
     */
    private String webhookServicePassword = "ekyc_local_dev";

    public String getUrl() {
        return url;
    }

    public void setUrl(String url) {
        this.url = url;
    }

    public String getPassword() {
        return password;
    }

    public void setPassword(String password) {
        this.password = password;
    }

    public int getMaximumPoolSize() {
        return maximumPoolSize;
    }

    public void setMaximumPoolSize(int maximumPoolSize) {
        this.maximumPoolSize = maximumPoolSize;
    }

    public int getMinimumIdle() {
        return minimumIdle;
    }

    public void setMinimumIdle(int minimumIdle) {
        this.minimumIdle = minimumIdle;
    }

    public long getConnectionTimeoutMs() {
        return connectionTimeoutMs;
    }

    public void setConnectionTimeoutMs(long connectionTimeoutMs) {
        this.connectionTimeoutMs = connectionTimeoutMs;
    }

    public String getOwnerUsername() {
        return ownerUsername;
    }

    public void setOwnerUsername(String ownerUsername) {
        this.ownerUsername = ownerUsername;
    }

    public String getOwnerPassword() {
        return ownerPassword;
    }

    public void setOwnerPassword(String ownerPassword) {
        this.ownerPassword = ownerPassword;
    }

    public Map<String, String> getUsernames() {
        return usernames;
    }

    public void setUsernames(Map<String, String> usernames) {
        this.usernames = usernames == null ? new LinkedHashMap<>() : new LinkedHashMap<>(usernames);
    }

    public String getPublisherUsername() {
        return publisherUsername;
    }

    public void setPublisherUsername(String publisherUsername) {
        this.publisherUsername = publisherUsername;
    }

    public String getPublisherPassword() {
        return publisherPassword;
    }

    public void setPublisherPassword(String publisherPassword) {
        this.publisherPassword = publisherPassword;
    }

    public String getAuditConsumerUsername() {
        return auditConsumerUsername;
    }

    public void setAuditConsumerUsername(String auditConsumerUsername) {
        this.auditConsumerUsername = auditConsumerUsername;
    }

    public String getAuditConsumerPassword() {
        return auditConsumerPassword;
    }

    public void setAuditConsumerPassword(String auditConsumerPassword) {
        this.auditConsumerPassword = auditConsumerPassword;
    }

    public String getAuditRetentionUsername() {
        return auditRetentionUsername;
    }

    public void setAuditRetentionUsername(String auditRetentionUsername) {
        this.auditRetentionUsername = auditRetentionUsername;
    }

    public String getAuditRetentionPassword() {
        return auditRetentionPassword;
    }

    public void setAuditRetentionPassword(String auditRetentionPassword) {
        this.auditRetentionPassword = auditRetentionPassword;
    }

    public String getDocumentServiceUsername() {
        return documentServiceUsername;
    }

    public void setDocumentServiceUsername(String documentServiceUsername) {
        this.documentServiceUsername = documentServiceUsername;
    }

    public String getDocumentServicePassword() {
        return documentServicePassword;
    }

    public void setDocumentServicePassword(String documentServicePassword) {
        this.documentServicePassword = documentServicePassword;
    }

    /**
     * Returns the OCR service role's username — the one that may record corrections.
     *
     * @return the username
     */
    public String getOcrServiceUsername() {
        return ocrServiceUsername;
    }

    /**
     * Sets the OCR service role's username.
     *
     * @param ocrServiceUsername the username
     */
    public void setOcrServiceUsername(String ocrServiceUsername) {
        this.ocrServiceUsername = ocrServiceUsername;
    }

    /**
     * Returns the OCR service role's password.
     *
     * @return the password
     */
    public String getOcrServicePassword() {
        return ocrServicePassword;
    }

    /**
     * Sets the OCR service role's password.
     *
     * @param ocrServicePassword the password
     */
    public void setOcrServicePassword(String ocrServicePassword) {
        this.ocrServicePassword = ocrServicePassword;
    }

    /**
     * Returns the RISK SERVICE role's username — the one that may evaluate a case and
     * record an override.
     *
     * @return the username
     */
    public String getRiskServiceUsername() {
        return riskServiceUsername;
    }

    /**
     * Sets the RISK SERVICE role's username.
     *
     * @param riskServiceUsername the username
     */
    public void setRiskServiceUsername(String riskServiceUsername) {
        this.riskServiceUsername = riskServiceUsername;
    }

    /**
     * Returns the RISK SERVICE role's password.
     *
     * @return the password
     */
    public String getRiskServicePassword() {
        return riskServicePassword;
    }

    /**
     * Sets the RISK SERVICE role's password.
     *
     * @param riskServicePassword the password
     */
    public void setRiskServicePassword(String riskServicePassword) {
        this.riskServicePassword = riskServicePassword;
    }

    /**
     * Returns the SCREENING SERVICE role's username — the one that may screen a
     * customer and record the screening.
     *
     * @return the username
     */
    public String getScreeningServiceUsername() {
        return screeningServiceUsername;
    }

    /**
     * Sets the SCREENING SERVICE role's username.
     *
     * @param screeningServiceUsername the username
     */
    public void setScreeningServiceUsername(String screeningServiceUsername) {
        this.screeningServiceUsername = screeningServiceUsername;
    }

    /**
     * Returns the SCREENING SERVICE role's password.
     *
     * @return the password
     */
    public String getScreeningServicePassword() {
        return screeningServicePassword;
    }

    /**
     * Sets the SCREENING SERVICE role's password.
     *
     * @param screeningServicePassword the password
     */
    public void setScreeningServicePassword(String screeningServicePassword) {
        this.screeningServicePassword = screeningServicePassword;
    }

    /**
     * Returns the FACE SERVICE role's username — the one that may assess liveness,
     * compare faces and record the results.
     *
     * @return the username
     */
    public String getFaceServiceUsername() {
        return faceServiceUsername;
    }

    /**
     * Sets the FACE SERVICE role's username.
     *
     * @param faceServiceUsername the username
     */
    public void setFaceServiceUsername(String faceServiceUsername) {
        this.faceServiceUsername = faceServiceUsername;
    }

    /**
     * Returns the FACE SERVICE role's password.
     *
     * @return the password
     */
    public String getFaceServicePassword() {
        return faceServicePassword;
    }

    /**
     * Sets the FACE SERVICE role's password.
     *
     * @param faceServicePassword the password
     */
    public void setFaceServicePassword(String faceServicePassword) {
        this.faceServicePassword = faceServicePassword;
    }

    /**
     * Returns the NOTIFICATION SERVICE role's username — the one that may send a
     * customer's message and record it.
     *
     * @return the username
     */
    public String getNotificationServiceUsername() {
        return notificationServiceUsername;
    }

    /**
     * Sets the NOTIFICATION SERVICE role's username.
     *
     * @param notificationServiceUsername the username
     */
    public void setNotificationServiceUsername(String notificationServiceUsername) {
        this.notificationServiceUsername = notificationServiceUsername;
    }

    /**
     * Returns the NOTIFICATION SERVICE role's password.
     *
     * @return the password
     */
    public String getNotificationServicePassword() {
        return notificationServicePassword;
    }

    /**
     * Sets the NOTIFICATION SERVICE role's password.
     *
     * @param notificationServicePassword the password
     */
    public void setNotificationServicePassword(String notificationServicePassword) {
        this.notificationServicePassword = notificationServicePassword;
    }

    /**
     * Returns the WEBHOOK SERVICE role's username.
     *
     * @return the username
     */
    public String getWebhookServiceUsername() {
        return webhookServiceUsername;
    }
    /**
     * Sets the WEBHOOK SERVICE role's username.
     *
     * @param webhookServiceUsername the username
     */
    public void setWebhookServiceUsername(String webhookServiceUsername) {
        this.webhookServiceUsername = webhookServiceUsername;
    }

    /**
     * Returns the WEBHOOK SERVICE role's password.
     *
     * @return the password
     */
    public String getWebhookServicePassword() {
        return webhookServicePassword;
    }

    /**
     * Sets the WEBHOOK SERVICE role's password.
     *
     * @param webhookServicePassword the password
     */
    public void setWebhookServicePassword(String webhookServicePassword) {
        this.webhookServicePassword = webhookServicePassword;
    }

    /**
     * Returns the RISK PROJECTION role's username — the one that writes a computed risk
     * grade onto the case.
     *
     * @return the username
     */
    public String getRiskProjectionUsername() {
        return riskProjectionUsername;
    }

    /**
     * Sets the RISK PROJECTION role's username.
     *
     * @param riskProjectionUsername the username
     */
    public void setRiskProjectionUsername(String riskProjectionUsername) {
        this.riskProjectionUsername = riskProjectionUsername;
    }

    /**
     * Returns the RISK PROJECTION role's password.
     *
     * @return the password
     */
    public String getRiskProjectionPassword() {
        return riskProjectionPassword;
    }

    /**
     * Sets the RISK PROJECTION role's password.
     *
     * @param riskProjectionPassword the password
     */
    public void setRiskProjectionPassword(String riskProjectionPassword) {
        this.riskProjectionPassword = riskProjectionPassword;
    }

    /**
     * Returns the username for a schema — the per-schema override if one is configured,
     * otherwise the {@code ekyc_<schema>_app} convention.
     */
    public String usernameFor(String schema) {
        String override = usernames.get(schema);
        if (override != null && !override.isBlank()) {
            return override;
        }
        return "ekyc_" + schema + "_app";
    }

    /**
     * Returns the schemas the worker owns, in declaration order.
     */
    public List<String> resolvedSchemas() {
        return new ArrayList<>(WORKER_SCHEMAS);
    }
}
