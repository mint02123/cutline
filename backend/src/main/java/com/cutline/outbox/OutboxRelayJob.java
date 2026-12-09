package com.cutline.outbox;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

/**
 * 주기마다 미발행 행이 없을 때까지 묶음을 발행한다. 묶음이 가득 찼으면 쉬지 않고 다음 묶음을 집어, 밀린 행을 빨리 비운다.
 * 보내지 못한 행이 있으면(Kafka 장애) 그 주기는 멈추고 다음 주기에 다시 시도한다.
 *
 * <p><b>전용 스레드에서 돈다.</b> 처음에는 다른 작업처럼 {@code @Scheduled}였는데, 가상 스레드를 켜면 Spring의 고정 지연 작업은
 * 스케줄러 스레드 하나에서 차례로 돈다. Kafka가 응답하지 않으면 릴레이가 보낼 때마다 최대 3초(max.block.ms)를 붙잡았고,
 * 같은 스레드의 대기열 입장 작업(100ms 주기)이 그동안 멈춰 매진이 11초에서 37초로 늘었다 (5일차 Kafka 다운 측정).
 * 느린 외부 호출을 하는 작업은 지연에 민감한 작업과 스레드를 나누지 않는다.
 */
@Component
@ConditionalOnProperty(name = {"cutline.scheduling.enabled", "cutline.outbox.relay.enabled"}, havingValue = "true",
        matchIfMissing = true)
class OutboxRelayJob implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelayJob.class);
    static final String THREAD_NAME = "outbox-relay";

    private final OutboxRelay relay;
    private final long intervalMs;
    private volatile ScheduledExecutorService executor;

    OutboxRelayJob(OutboxRelay relay, @Value("${cutline.outbox.relay.interval-ms:500}") long intervalMs) {
        this.relay = relay;
        this.intervalMs = intervalMs;
    }

    void run() {
        OutboxRelay.Result result;
        do {
            try {
                result = relay.publishBatch();
            } catch (RuntimeException e) {
                log.warn("outbox relay batch failed: {}", e.toString());
                return;
            }
            if (result.failed() > 0) {
                log.warn("outbox relay: {}", result);
                return;
            }
        } while (result.published() > 0 && result.picked() == result.published());
    }

    @Override
    public void start() {
        executor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, THREAD_NAME);
            t.setDaemon(true);
            return t;
        });
        executor.scheduleWithFixedDelay(this::run, intervalMs, intervalMs, TimeUnit.MILLISECONDS);
    }

    @Override
    public void stop() {
        ScheduledExecutorService current = executor;
        if (current != null) {
            current.shutdown();
            try {
                current.awaitTermination(15, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            executor = null;
        }
    }

    @Override
    public boolean isRunning() {
        return executor != null;
    }
}
