package com.ekyc.worker.config;

import com.ekyc.worker.audit.AuditRetentionJob;
import com.ekyc.worker.audit.AuditRetentionService;
import com.ekyc.worker.audit.MockRetentionPolicyProvider;
import com.ekyc.worker.audit.RedisRetentionLock;
import com.ekyc.worker.audit.RetentionPolicyProvider;
import com.zaxxer.hikari.HikariDataSource;
import java.time.Duration;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * The retention job's wiring.
 *
 * <p><strong>It has its OWN DataSource, authenticated as the retention role.</strong>
 * Not the audit consumer's pool. The consumer's role holds {@code SELECT, INSERT} on the
 * audit table and no {@code DELETE} — which is the point of it, because the audit trail
 * is append-only. A job that needed to delete would either have to run as the consumer
 * (granting the consumer {@code DELETE} and destroying the append-only guarantee) or run
 * as a third role that holds {@code DELETE} and nothing else.
 *
 * <p>So the retention job runs as {@code ekyc_audit_retention}, and it gets a separate
 * pool for the same reason the consumer has its own: a role's powers are the module
 * boundary, and a pool is a role's powers made concrete.
 */
@Configuration
public class AuditRetentionConfig {

    /**
     * The retention role's DataSource.
     */
    @Bean
    public DataSource auditRetentionDataSource(SchemaDataSourceProperties properties) {
        HikariDataSource dataSource = new HikariDataSource();
        dataSource.setPoolName("ekyc-worker-audit-retention-pool");
        dataSource.setJdbcUrl(properties.getUrl());
        dataSource.setUsername(properties.getAuditRetentionUsername());
        dataSource.setPassword(properties.getAuditRetentionPassword());
        dataSource.setMaximumPoolSize(properties.getMaximumPoolSize());
        dataSource.setMinimumIdle(properties.getMinimumIdle());
        dataSource.setConnectionTimeout(properties.getConnectionTimeoutMs());
        dataSource.setSchema("audit");
        return dataSource;
    }

    /**
     * The retention role's {@link JdbcTemplate}.
     */
    @Bean
    public JdbcTemplate auditRetentionJdbcTemplate(
            @Qualifier("auditRetentionDataSource") DataSource auditRetentionDataSource) {
        return new JdbcTemplate(auditRetentionDataSource);
    }

    /**
     * The retention policy provider.
     *
     * <p><strong>This bean is a MOCK, and it is labelled as one.</strong> See
     * {@link MockRetentionPolicyProvider} for why, and for what replaces it.
     *
     * <p>The bean is typed as the {@link RetentionPolicyProvider} PORT, so the mock can
     * be swapped for the real implementation — an API endpoint or a Kafka config event
     * — without anything else in the worker changing.
     */
    @Bean
    public RetentionPolicyProvider retentionPolicyProvider() {
        return new MockRetentionPolicyProvider();
    }

    /**
     * The retention service.
     */
    @Bean
    public AuditRetentionService auditRetentionService(
            @Qualifier("auditRetentionJdbcTemplate") JdbcTemplate jdbc,
            RetentionPolicyProvider retentionPolicyProvider) {
        return new AuditRetentionService(jdbc, retentionPolicyProvider);
    }

    /**
     * The lock that keeps one retention pass running at a time.
     *
     * <p>The lease is one hour — the same as the job's interval. That is deliberately
     * generous: the lease has to outlive a pass, and a pass that outlives its lease
     * would let a second instance start while the first is still deleting. The lease is
     * RENEWED as the pass proceeds, so the generous lease is a safety margin rather than
     * the mechanism — the renewal is what actually keeps the lock held.
     */
    @Bean
    public RedisRetentionLock redisRetentionLock(StringRedisTemplate redisTemplate) {
        return new RedisRetentionLock(redisTemplate, Duration.ofHours(1));
    }

    /**
     * The scheduled job.
     */
    @Bean
    public AuditRetentionJob auditRetentionJob(
            AuditRetentionService auditRetentionService,
            RedisRetentionLock redisRetentionLock) {
        return new AuditRetentionJob(auditRetentionService, redisRetentionLock);
    }
}
