-- 트랜잭셔널 아웃박스 (3단계 설계 3-2). 주문·결제 상태를 바꾸는 트랜잭션 안에서 함께 쓴다.
-- 릴레이가 published_at IS NULL인 행을 id 순으로 읽어 Kafka에 발행한 뒤 published_at을 채운다.
CREATE TABLE outbox_event (
    id             BIGINT       NOT NULL AUTO_INCREMENT,
    event_id       CHAR(36)     NOT NULL COMMENT '소비자 멱등 키 (UUID). 재발행돼도 같은 값',
    aggregate_type VARCHAR(30)  NOT NULL,
    aggregate_id   BIGINT       NOT NULL COMMENT 'Kafka 메시지 키. 한 주문의 이벤트는 같은 파티션에 순서대로',
    event_type     VARCHAR(50)  NOT NULL,
    payload        JSON         NOT NULL,
    occurred_at    DATETIME(6)  NOT NULL,
    published_at   DATETIME(6)  NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_outbox_event_id UNIQUE (event_id),
    INDEX idx_outbox_unpublished (published_at, id),
    INDEX idx_outbox_aggregate (aggregate_type, aggregate_id)
);
