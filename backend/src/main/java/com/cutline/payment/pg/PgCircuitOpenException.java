package com.cutline.payment.pg;

/** 승인 서킷이 열려 있어 PG를 부르지 않았다 (ADR-017). 결제 행도 만들지 않았으므로 사용자는 서킷이 닫힌 뒤 다시 결제하면 된다. */
public class PgCircuitOpenException extends RuntimeException {

    public PgCircuitOpenException() {
        super("pg approve circuit is open");
    }
}
