-- 일별 정산 (3단계 설계 3-3, ADR-020). 영업일 D(한국 시간 0~24시, 원장 발생 시각 기준)의 원장을 판매자별로 합산한다.
-- 닫힌 날은 고치지 않는다. 정산이 끝난 뒤의 환불은 환불한 날의 원장(음수)으로 들어가 그날 정산에서 빠지고,
-- 그날 지급액이 음수면 지급하지 않고 다음 정산으로 넘긴다(이월).
CREATE TABLE seller_settlement (
    id               BIGINT      NOT NULL AUTO_INCREMENT,
    seller_id        BIGINT      NOT NULL,
    business_date    DATE        NOT NULL,
    sale_count       INT         NOT NULL,
    refund_count     INT         NOT NULL,
    gross_amount     BIGINT      NOT NULL COMMENT '그날 원장 총액 합 (환불은 음수)',
    fee_amount       BIGINT      NOT NULL COMMENT '그날 원장 수수료 합',
    net_amount       BIGINT      NOT NULL COMMENT '그날 원장 지급액 합 = 총액 - 수수료',
    carried_in       BIGINT      NOT NULL COMMENT '앞 정산에서 넘어온 금액 (0 또는 음수)',
    payout_amount    BIGINT      NOT NULL COMMENT '지급할 금액 = max(0, net + carried_in)',
    carried_out      BIGINT      NOT NULL COMMENT '다음 정산으로 넘기는 금액 = min(0, net + carried_in)',
    created_at       DATETIME(6) NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_seller_settlement UNIQUE (seller_id, business_date),
    CONSTRAINT ck_seller_settlement_payout CHECK (payout_amount >= 0 AND carried_out <= 0 AND carried_in <= 0),
    CONSTRAINT ck_seller_settlement_balance CHECK (payout_amount + carried_out = net_amount + carried_in)
);

-- 정산을 닫은 날. 이 행이 있으면 그날은 다시 계산하지 않는다 (같은 날을 다시 돌리면 아무것도 바뀌지 않는다).
CREATE TABLE settlement_day (
    business_date  DATE        NOT NULL,
    seller_count   INT         NOT NULL,
    entry_count    INT         NOT NULL COMMENT '그날 원장 줄 수 (정산이 읽은 것)',
    gross_amount   BIGINT      NOT NULL,
    fee_amount     BIGINT      NOT NULL,
    payout_amount  BIGINT      NOT NULL,
    carried_out    BIGINT      NOT NULL,
    closed_at      DATETIME(6) NOT NULL,
    PRIMARY KEY (business_date)
);
