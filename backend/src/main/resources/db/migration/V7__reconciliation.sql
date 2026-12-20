-- 3자 대사 (3단계 설계 3-3, ADR-021). 영업일 D에 결제·원장·PG 거래 중 하나라도 움직인 주문을 셋이 같은 답을 내는지 주문 단위로 본다.
-- 대사는 고치지 않는다. 어긋난 주문을 남기고, 원인은 사람이 본다 (이미 복구 작업·웹훅이 자동으로 고치는 것은 유예 시간 안에 끝난다).
CREATE TABLE reconciliation_run (
    id              BIGINT      NOT NULL AUTO_INCREMENT,
    business_date   DATE        NOT NULL,
    orders_checked  INT         NOT NULL,
    pg_transactions INT         NOT NULL,
    mismatch_count  INT         NOT NULL,
    started_at      DATETIME(6) NOT NULL,
    finished_at     DATETIME(6) NOT NULL,
    PRIMARY KEY (id),
    INDEX idx_reconciliation_run_day (business_date, id)
);

CREATE TABLE reconciliation_mismatch (
    id         BIGINT       NOT NULL AUTO_INCREMENT,
    run_id     BIGINT       NOT NULL,
    order_id   BIGINT       NOT NULL,
    type       VARCHAR(30)  NOT NULL,
    detail     VARCHAR(500) NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT fk_reconciliation_mismatch_run FOREIGN KEY (run_id) REFERENCES reconciliation_run (id),
    CONSTRAINT ck_reconciliation_mismatch_type CHECK (type IN ('MISSING_IN_PG', 'MISSING_IN_PAYMENTS', 'MISSING_IN_LEDGER',
                                                                'AMOUNT_DIFF', 'STATUS_DIFF', 'STUCK_UNKNOWN'))
);
