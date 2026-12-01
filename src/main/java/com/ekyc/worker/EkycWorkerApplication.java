package com.ekyc.worker;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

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
 */
@SpringBootApplication
public class EkycWorkerApplication {

    public static void main(String[] args) {
        SpringApplication.run(EkycWorkerApplication.class, args);
    }
}
