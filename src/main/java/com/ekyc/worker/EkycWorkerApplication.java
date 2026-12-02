package com.ekyc.worker;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * Deployable #2 of 3 — the background worker.
 *
 * <p>Runs the outbox publisher, the Kafka consumers, the audit-chain writer, the projections,
 * the notification dispatcher and the webhook delivery engine.
 *
 * <p><strong>This is not a web application.</strong> There is no {@code spring-boot-starter-web}
 * on this classpath and no HTTP endpoint is exposed here. The worker talks to Postgres and
 * Kafka, and to nothing else. If you need to reach it from another service, that is an event,
 * not an HTTP call.
 *
 * <p><strong>{@code @EnableScheduling}</strong> is what makes the {@code @Scheduled} jobs
 * run — the outbox publisher (task 5.3), the audit retention job (task 5.10) and the others
 * to come. It is absent by default in Spring Boot: without it, a {@code @Scheduled} method is
 * registered and silently never called. That failure mode is quiet — the worker starts, looks
 * healthy, publishes nothing, and the outbox grows without anyone noticing.
 */
@SpringBootApplication
@EnableScheduling
public class EkycWorkerApplication {

    public static void main(String[] args) {
        SpringApplication.run(EkycWorkerApplication.class, args);
    }
}
