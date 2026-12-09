package com.cutline.settlement;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

/**
 * 주문 이벤트 토픽을 읽어 원장에 반영한다. 메시지마다 DB 트랜잭션 하나({@link LedgerRecorder#record})를 커밋한 뒤 오프셋을 커밋한다
 * (자동 커밋 끔). 그래서 "반영했는데 오프셋은 못 커밋함"만 생길 수 있고, 그 중복은 처리 기록 테이블이 막는다.
 */
@Component
@ConditionalOnProperty(name = "cutline.settlement.ledger.enabled", havingValue = "true", matchIfMissing = true)
class LedgerConsumer {

    private static final Logger log = LoggerFactory.getLogger(LedgerConsumer.class);

    private final LedgerRecorder recorder;

    LedgerConsumer(LedgerRecorder recorder) {
        this.recorder = recorder;
    }

    @KafkaListener(id = "settlement-ledger", groupId = LedgerRecorder.CONSUMER, topics = "${cutline.events.topic}",
            concurrency = "${cutline.settlement.ledger.concurrency:1}")
    void onEvent(ConsumerRecord<String, String> record) {
        LedgerRecorder.Outcome outcome = recorder.record(record.value());
        if (outcome == LedgerRecorder.Outcome.DUPLICATE) {
            log.info("ledger: duplicate event skipped (partition {}, offset {})", record.partition(), record.offset());
        }
    }
}
