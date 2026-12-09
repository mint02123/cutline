package com.cutline.outbox;

import com.cutline.common.scheduling.DedicatedThreadJob;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * 주기마다 미발행 행이 없을 때까지 묶음을 발행한다. 묶음이 가득 찼으면 쉬지 않고 다음 묶음을 집어, 밀린 행을 빨리 비운다.
 * 보내지 못한 행이 있으면(Kafka 장애) 그 주기는 멈추고 다음 주기에 다시 시도한다.
 *
 * <p><b>전용 스레드에서 돈다</b> ({@link DedicatedThreadJob}). 처음에는 다른 작업처럼 {@code @Scheduled}였는데, Kafka가 응답하지 않으면
 * 릴레이가 보낼 때마다 최대 3초(max.block.ms)를 붙잡았고, 같은 스레드의 대기열 입장 작업이 그동안 멈춰 매진이 11초에서 37초로 늘었다
 * (5일차 Kafka 다운 측정).
 */
@Component
@ConditionalOnProperty(name = {"cutline.scheduling.enabled", "cutline.outbox.relay.enabled"}, havingValue = "true",
        matchIfMissing = true)
class OutboxRelayJob extends DedicatedThreadJob {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelayJob.class);
    static final String THREAD_NAME = "outbox-relay";

    private final OutboxRelay relay;

    OutboxRelayJob(OutboxRelay relay, @Value("${cutline.outbox.relay.interval-ms:500}") long intervalMs) {
        super(THREAD_NAME, intervalMs);
        this.relay = relay;
    }

    @Override
    protected void runOnce() {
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
}
