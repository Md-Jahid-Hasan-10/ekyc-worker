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
