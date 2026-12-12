-- PG 웹훅 수신함 (3단계 9일차, ADR-018). 받으면 이 표에 적고 바로 200을 돌려준다. 처리는 전용 스레드가 PG를 다시 조회해서 한다.
-- 본문(claimed_*)은 기록만 하고 믿지 않는다. 토스의 PAYMENT_STATUS_CHANGED 웹훅은 서명도 이벤트 ID도 없다.
CREATE TABLE pg_webhook_event (
    id              BIGINT       NOT NULL AUTO_INCREMENT,
    event_type      VARCHAR(50)  NOT NULL,
    order_id        BIGINT       NULL COMMENT '본문의 orderId. 숫자가 아니면 NULL (처리 없이 IGNORED)',
    payment_key     VARCHAR(200) NULL COMMENT '본문 값, 믿지 않음',
    claimed_status  VARCHAR(30)  NULL COMMENT '본문 값, 믿지 않음',
    claimed_amount  BIGINT       NULL COMMENT '본문 값, 믿지 않음',
    status          VARCHAR(10)  NOT NULL COMMENT 'RECEIVED → DONE',
    outcome         VARCHAR(20)  NULL COMMENT 'APPLIED, NO_CHANGE, COALESCED, IGNORED, MISMATCH, GAVE_UP',
    detail          VARCHAR(300) NULL,
    attempts        INT          NOT NULL DEFAULT 0,
    next_attempt_at DATETIME(6)  NOT NULL COMMENT '처리 가능 시각. 처리기가 잡으면 임대 시간만큼 미룬다',
    received_at     DATETIME(6)  NOT NULL,
    processed_at    DATETIME(6)  NULL,
    PRIMARY KEY (id),
    CONSTRAINT ck_pg_webhook_status CHECK (status IN ('RECEIVED', 'DONE')),
    INDEX idx_pg_webhook_pending (status, next_attempt_at),
    INDEX idx_pg_webhook_order (order_id, status)
);
