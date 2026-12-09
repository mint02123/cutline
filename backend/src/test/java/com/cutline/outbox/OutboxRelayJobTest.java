package com.cutline.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * 릴레이는 전용 스레드에서 돈다 (5일차 Kafka 다운 측정이 찾은 문제). Kafka 응답을 기다리며 멈춰 있어도
 * 다른 백그라운드 작업(대기열 입장 등)이 쓰는 Spring 스케줄러 스레드를 붙잡지 않는다.
 */
class OutboxRelayJobTest {

    @Test
    void 릴레이는_전용_스레드에서_돌고_막혀_있어도_호출한_쪽을_붙잡지_않는다() throws Exception {
        OutboxRelay relay = mock(OutboxRelay.class);
        AtomicReference<String> thread = new AtomicReference<>();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(relay.publishBatch()).thenAnswer(inv -> {
            thread.set(Thread.currentThread().getName());
            entered.countDown();
            release.await(5, TimeUnit.SECONDS); // Kafka가 응답하지 않는 상황
            return new OutboxRelay.Result(0, 0, 0, 0);
        });
        OutboxRelayJob job = new OutboxRelayJob(relay, 10);

        long started = System.nanoTime();
        job.start();
        assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)).isLessThan(500);
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(thread.get()).isEqualTo(OutboxRelayJob.THREAD_NAME);

        release.countDown();
        job.stop();
        assertThat(job.isRunning()).isFalse();
    }
}
