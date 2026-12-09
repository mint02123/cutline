package com.cutline.common.scheduling;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;

/**
 * 자기 스레드 하나에서 고정 지연으로 도는 백그라운드 작업.
 *
 * <p>가상 스레드를 켜면 Spring은 {@code @Scheduled} 고정 지연 작업을 스케줄러 스레드 하나에서 차례로 돌린다. 그래서 외부 시스템(Kafka, PG)을
 * 부르다 막히는 작업이 같은 스레드의 대기열 입장(100ms 주기)을 멈춘다. 3단계 5일차 Kafka 다운 측정에서 매진이 11초에서 37초로 늘었다.
 * 느린 외부 호출을 하는 작업은 이 클래스를 상속해 스레드를 따로 쓴다.
 */
public abstract class DedicatedThreadJob implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(DedicatedThreadJob.class);

    private final String threadName;
    private final long intervalMs;
    private volatile ScheduledExecutorService executor;

    protected DedicatedThreadJob(String threadName, long intervalMs) {
        this.threadName = threadName;
        this.intervalMs = intervalMs;
    }

    /** 한 주기. 예외는 기록하고 다음 주기에 다시 돈다. */
    protected abstract void runOnce();

    private void safeRun() {
        try {
            runOnce();
        } catch (RuntimeException e) {
            log.warn("{} failed: {}", threadName, e.toString());
        }
    }

    @Override
    public void start() {
        executor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, threadName);
            t.setDaemon(true);
            return t;
        });
        executor.scheduleWithFixedDelay(this::safeRun, intervalMs, intervalMs, TimeUnit.MILLISECONDS);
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

    public String threadName() {
        return threadName;
    }
}
