-- 소비자 멱등 (3단계 설계 3-2, ADR-015). 같은 이벤트가 두 번 와도(릴레이는 최소 한 번 전달) 반영은 한 번.
-- 처리 결과와 같은 트랜잭션에 쓴다. 이 행이 있으면 이미 처리한 이벤트다.
CREATE TABLE processed_event (
    consumer     VARCHAR(50) NOT NULL,
    event_id     CHAR(36)    NOT NULL,
    processed_at DATETIME(6) NOT NULL,
    PRIMARY KEY (consumer, event_id)
);

-- 정산 원장 (설계 3-3). 이벤트에서만 쌓는다: OrderPaid → SALE(+), 결제 완료였던 주문의 PaymentCanceled → REFUND(−).
-- 금액은 원 단위 부호 있는 정수. REFUND는 원래 SALE의 총액·수수료·지급액을 그대로 음수로 되돌린다 (전액 환불이면 합이 0).
CREATE TABLE settlement_entry (
    id            BIGINT      NOT NULL AUTO_INCREMENT,
    event_id      CHAR(36)    NOT NULL COMMENT '이 줄을 만든 이벤트',
    order_id      BIGINT      NOT NULL,
    seller_id     BIGINT      NOT NULL,
    entry_type    VARCHAR(10) NOT NULL,
    gross_amount  BIGINT      NOT NULL COMMENT '구매자가 낸 금액 (REFUND는 음수)',
    fee_amount    BIGINT      NOT NULL COMMENT 'floor(총액 x bps / 10000), 플랫폼 몫',
    payout_amount BIGINT      NOT NULL COMMENT '판매자 몫 = 총액 - 수수료',
    fee_rate_bps  INT         NOT NULL COMMENT '결제 시점 수수료율 스냅샷',
    occurred_at   DATETIME(6) NOT NULL COMMENT '이벤트 발생 시각 (UTC)',
    business_date DATE        NOT NULL COMMENT '영업일 = 발생 시각의 한국 날짜',
    created_at    DATETIME(6) NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_settlement_entry_event UNIQUE (event_id),
    -- 주문당 SALE 1줄, REFUND 1줄. 이벤트 ID가 달라도(버그로 이벤트가 두 번 기록돼도) 원장은 두 번 쌓이지 않는다.
    CONSTRAINT uk_settlement_entry_order_type UNIQUE (order_id, entry_type),
    CONSTRAINT ck_settlement_entry_type CHECK (entry_type IN ('SALE', 'REFUND')),
    INDEX idx_settlement_entry_day (business_date, seller_id)
);
