package com.cutline.outbox;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 주기마다 미발행 행이 없을 때까지 묶음을 발행한다. 묶음이 가득 찼으면 쉬지 않고 다음 묶음을 집어, 밀린 행을 빨리 비운다.
 * 보내지 못한 행이 있으면(Kafka 장애) 그 주기는 멈추고 다음 주기에 다시 시도한다.
 */
@Component
@ConditionalOnProperty(name = "cutline.outbox.relay.enabled", havingValue = "true", matchIfMissing = true)
class OutboxRelayJob {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelayJob.class);

    private final OutboxRelay relay;

    OutboxRelayJob(OutboxRelay relay) {
        this.relay = relay;
    }

    @Scheduled(fixedDelayString = "${cutline.outbox.relay.interval-ms:100}")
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
}
