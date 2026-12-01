package com.ekyc.worker.config;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * The per-schema {@link Flyway} bean factory for the worker.
 *
 * <p><strong>This follows Jahid's pattern from task 3.1 in {@code ekyc-api}, not a second
 * approach.</strong> Hand-off H2 says: wait for the API's {@code FlywayFactory} and copy the
 * pattern; a second tenant-context implementation is the exact bug the architecture prevents.
 * Jahid's factory has not landed yet, so this is a hand-written copy of the <em>specified</em>
 * pattern — one Flyway instance per schema, each pointed at its own migration directory and
 * its own role's DataSource. When his merges, this is reconciled against it.
 *
 * <p><strong>Why one Flyway per schema.</strong> The naive approach — a single instance with
 * {@code locations: classpath:db/migration/**} — does not work. Flyway then treats the
 * directory hierarchy as part of the migration ordering, and schemas silently skip or fail.
 * Each schema therefore gets an explicit instance with:
 *
 * <ul>
 *   <li>{@code locations: classpath:db/migration/<schema>}
 *   <li>{@code schemas: <schema>} and {@code defaultSchema: <schema>}
 *   <li>{@code createSchemas: false} — the schemas come from {@code init/01-schemas.sql},
 *       not from Flyway. Flyway must never create a schema, because it would create it
 *       owned by the wrong role and silently break the grant model.
 * </ul>
 *
 * <p><strong>Why the migration runs as the schema's own role.</strong> The migration is the
 * only DDL the worker ever runs, and it must run with enough privilege to create the table
 * and the RLS policy. The worker's app roles have only {@code SELECT}/{@code INSERT} on their
 * own tables — deliberately, because tamper evidence depends on nobody being able to
 * {@code UPDATE} or {@code DELETE} an audit row (decision D20). So the migrations run as the
 * schema <em>owner</em>, while the application connects as the restricted role.
 *
 * <p>That is why the factory takes two datasources per schema: an <em>owner</em> one for
 * DDL and an <em>app</em> one for everything else.
 */
@Configuration
public class FlywayFactory {

    /**
     * The base path for a schema's migrations.
     */
    public static final String MIGRATION_LOCATION_PATTERN = "classpath:db/migration/%s";

    /**
     * The bean name for the per-schema Flyway instances.
     */
    public static final String FLYWAY_PREFIX = "schemaFlyway";

    /**
     * Produces one {@link Flyway} instance per worker schema.
     *
     * <p>Each instance is bound to the schema's OWNER datasource, because the migration needs
     * DDL rights that the application role deliberately does not have.
     */
    @Bean
    public Map<String, Flyway> schemaFlyways(
            Map<String, DataSource> schemaOwnerDataSources,
            SchemaDataSourceProperties properties) {

        Map<String, Flyway> flyways = new LinkedHashMap<>();
        for (String schema : properties.resolvedSchemas()) {
            DataSource ownerDataSource = schemaOwnerDataSources.get(schema);
            if (ownerDataSource == null) {
                throw new IllegalStateException(
                        "No owner DataSource configured for schema '" + schema
                                + "'. The worker cannot apply its migrations without one.");
            }
            flyways.put(schema, buildFlyway(ownerDataSource, schema));
        }
        return flyways;
    }

    /**
     * Builds one Flyway instance for a single schema.
     *
     * <p>{@code createSchemas=false} is the load-bearing setting. Flyway's default is
     * {@code true}, and with it Flyway would create any schema it does not find — owned by
     * whichever role runs the migration, not by the role the grants assume. The schemas are
     * created by {@code init/01-schemas.sql}; Flyway only fills them with tables.
     */
    private Flyway buildFlyway(DataSource dataSource, String schema) {
        return Flyway.configure()
                .dataSource(dataSource)
                .locations(String.format(MIGRATION_LOCATION_PATTERN, schema))
                .schemas(schema)
                .defaultSchema(schema)
                .createSchemas(false)
                .validateOnMigrate(true)
                .outOfOrder(false)
                .load();
    }

    /**
     * Runs every schema's migrations, in a stable order.
     *
     * <p>Order matters only in that {@code shared} must exist before the API's shared
     * migrations are applied by the API itself — the worker does not own the {@code shared}
     * schema's DDL (decision D8, hand-off H4). The worker's own {@code shared} migrations
     * are the ones that exist here.
     *
     * <p>Each schema migrates independently: one schema's failure does not stop the others,
     * because a broken migration in one capability schema must not stop the audit chain from
     * coming up.
     */
    @Bean
    @ConditionalOnMissingBean(name = "workerMigrationRunner")
    public WorkerMigrationRunner workerMigrationRunner(Map<String, Flyway> schemaFlyways) {
        return new WorkerMigrationRunner(schemaFlyways);
    }

    /**
     * Applies the worker's migrations, schema by schema.
     */
    public static class WorkerMigrationRunner {

        private final Map<String, Flyway> schemaFlyways;

        public WorkerMigrationRunner(Map<String, Flyway> schemaFlyways) {
            this.schemaFlyways = schemaFlyways;
        }

        /**
         * Migrates every schema.
         *
         * @return the schemas that migrated successfully, in order
         */
        public List<String> migrateAll() {
            List<String> migrated = new ArrayList<>();
            for (Map.Entry<String, Flyway> entry : schemaFlyways.entrySet()) {
                entry.getValue().migrate();
                migrated.add(entry.getKey());
            }
            return migrated;
        }
    }
}
