package com.ekyc.worker.config;

import com.ekyc.worker.audit.AuditChainVerificationJob;
import com.ekyc.worker.audit.AuditChainVerificationService;
import com.ekyc.worker.audit.AuditHashChain;
import com.ekyc.worker.audit.AuditService;
import com.ekyc.worker.audit.RedisRetentionLock;
import com.ekyc.worker.common.TenantContext;
import com.ekyc.worker.observability.WorkerMetrics;
import com.zaxxer.hikari.HikariDataSource;
import java.time.Duration;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * The audit chain verification job's wiring.
 *
 * <p><strong>IT HAS ITS OWN POOL, AUTHENTICATED AS THE AUDIT SCHEMA'S OWN ROLE.</strong>
 * {@code ekyc_audit_app} holds {@code SELECT, INSERT} on {@code audit.audit_events} and
 * nothing else — no {@code UPDATE}, no {@code DELETE}, no DDL rights, and it owns
 * neither the schema nor the table. That is exactly the power a verification needs, and
 * exactly the power it must not have beyond: a verifier that could modify the rows it
 * verifies would be able to make a broken chain look intact, which defeats the purpose
 * of the control entirely.
 *
 * <p><strong>IT IS NOT THE AUDIT CONSUMER'S POOL.</strong> The consumer's role also
 * holds {@code SELECT, INSERT}, so it could do the job — but the consumer's pool is
 * bound to the consumer's transaction manager, and the verification needs to run in a
 * transaction of its OWN (read-only, rolled back) so that the tenant context it sets is
 * transaction-scoped to that read and discarded with it. Sharing the pool would put two
 * different transaction scopes on one set of connections.
 *
 * <p><strong>IT IS NOT THE RETENTION ROLE EITHER.</strong> The retention role holds
 * {@code SELECT, DELETE}, and it is a deletion role — a role that exists so that the
 * role that WRITES audit rows cannot erase them. Verification is not a deletion power,
 * and the audit app role already holds everything verification needs.
 *
 * <p><strong>WHY THE VERIFIER IS BUILT HERE RATHER THAN REUSED FROM THE CONSUMER.</strong>
 * The consumer's {@link AuditService} bean is over the consumer's pool. The verifier
 * needs to be over the verification pool, and Spring would refuse to inject the same
 * type twice without a qualifier. So a second instance is built — and that is safe
 * precisely because the hash formula lives in {@link AuditHashChain}, which is a shared
 * bean. One formula, two services over two pools. A verifier that computed a DIFFERENT
 * hash than the writer wrote would report every chain as tampered.
 */
@Configuration
public class AuditChainVerificationConfig {

    /**
     * The verification pool.
     *
     * <p>Small on purpose: the job runs every five minutes and holds one connection
     * for the length of a pass. A pool sized for the audit CONSUMER's throughput would
     * hold connections the consumer needs.
     */
    @Bean
    public DataSource auditChainVerificationDataSource(SchemaDataSourceProperties properties) {
        HikariDataSource dataSource = new HikariDataSource();
        dataSource.setPoolName("ekyc-worker-audit-chain-verification-pool");
        dataSource.setJdbcUrl(properties.getUrl());
        dataSource.setUsername(properties.usernameFor("audit"));
        dataSource.setPassword(properties.getPassword());
        dataSource.setMaximumPoolSize(2);
        dataSource.setMinimumIdle(0);
        dataSource.setConnectionTimeout(properties.getConnectionTimeoutMs());
        dataSource.setSchema("audit");
        return dataSource;
    }

    /**
     * The verification pool's {@link JdbcTemplate}.
     */
    @Bean
    public JdbcTemplate auditChainVerificationJdbcTemplate(
            @Qualifier("auditChainVerificationDataSource") DataSource dataSource) {
        return new JdbcTemplate(dataSource);
    }

    /**
     * The tenant context helper the verification uses.
     *
     * <p>Over the verification pool, so the {@code set_config} it runs lands on the
     * connection the verification's own transaction uses — the one the RLS policy
     * governs.
     */
    @Bean
    public TenantContext auditChainVerificationTenantContext(
            @Qualifier("auditChainVerificationJdbcTemplate") JdbcTemplate jdbc) {
        return new TenantContext(jdbc);
    }

    /**
     * The verifier.
     *
     * <p>Over the verification pool, with the SHARED {@link AuditHashChain} bean. The
     * hash formula is the contract between the writer and the verifier, and it is one
     * bean so the two cannot drift.
     *
     * <p><strong>IT IS BUILT WITHOUT THE METRICS.</strong> The verification service calls
     * {@link AuditService#verifyQuietly}, which does not write the gauge, and the JOB
     * writes the gauge once, from the pass's own verdict. Giving this bean the metrics
     * would enable {@link AuditService#verify} — the variant that writes the gauge per
     * tenant — and a future caller reaching for it would let the last tenant decide the
     * platform's verdict.
     */
    @Bean
    public AuditService auditChainVerifier(
            @Qualifier("auditChainVerificationJdbcTemplate") JdbcTemplate jdbc,
            AuditHashChain auditHashChain) {
        return new AuditService(jdbc, auditHashChain);
    }

    /**
     * The verification service.
     */
    @Bean
    public AuditChainVerificationService auditChainVerificationService(
            @Qualifier("auditChainVerificationJdbcTemplate") JdbcTemplate jdbc,
            AuditService auditChainVerifier,
            @Qualifier("auditChainVerificationTenantContext") TenantContext tenantContext) {
        return new AuditChainVerificationService(jdbc, auditChainVerifier, tenantContext);
    }

    /**
     * The lock that keeps one verification pass running at a time.
     *
     * <p>On its OWN key, not the retention job's. A shared key would mean the
     * retention pass blocked the verification pass, and the compliance control would
     * silently stop running whenever the retention pass was in progress.
     *
     * <p>The lease is one hour and the interval is five minutes, so the lease is a
     * safety margin and the RENEWAL is the mechanism that actually keeps the lock
     * held.
     */
    @Bean
    public RedisRetentionLock redisAuditChainVerificationLock(StringRedisTemplate redisTemplate) {
        return new RedisRetentionLock(
                redisTemplate, Duration.ofHours(1), RedisRetentionLock.VERIFICATION_LOCK_KEY);
    }

    /**
     * The scheduled job.
     */
    @Bean
    public AuditChainVerificationJob auditChainVerificationJob(
            AuditChainVerificationService service,
            RedisRetentionLock redisAuditChainVerificationLock,
            WorkerMetrics metrics) {
        return new AuditChainVerificationJob(service, redisAuditChainVerificationLock, metrics);
    }
}
