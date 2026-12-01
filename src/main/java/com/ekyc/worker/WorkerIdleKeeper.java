package com.ekyc.worker;

import java.util.concurrent.CountDownLatch;

import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Keeps the worker JVM alive until the worker has real listeners.
 *
 * <p>Spring Boot shuts a non-web application down as soon as the context is ready and no
 * non-daemon thread remains. Right now (Stage 0) the worker has no listeners at all — the
 * outbox publisher and the Kafka consumers arrive in Stage 2 (tasks 5.1-5.13). Without this
 * keeper the worker starts, logs "Started EkycWorkerApplication", and immediately exits.
 *
 * <p>This is a scaffold. It will be removed the moment the first real long-running listener
 * (the outbox poller, task 5.3) lands, because that listener keeps the JVM alive on its own.
 *
 * <p>It is deliberately NOT an HTTP endpoint. The worker is not a web application and must
 * not become one.
 */
@Component
public class WorkerIdleKeeper {

    private final CountDownLatch shutdownLatch = new CountDownLatch(1);

    @EventListener(ApplicationReadyEvent.class)
    public void awaitShutdown() {
        try {
            shutdownLatch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Releases the keeper. Called by the context's shutdown hook so a graceful stop is not
     * held up by this latch.
     */
    @jakarta.annotation.PreDestroy
    public void release() {
        shutdownLatch.countDown();
    }
}
