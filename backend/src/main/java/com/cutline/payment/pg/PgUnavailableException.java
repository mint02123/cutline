package com.cutline.payment.pg;

/**
 * PG에 요청이 닿지 않았다 (연결 거부, 연결 시간 초과). {@link PgTimeoutException}과 달리 PG가 처리하지 않은 것이 확실하므로,
 * 승인이라면 실패로 확정해도 된다. 사용자는 다시 결제할 수 있다.
 */
public class PgUnavailableException extends RuntimeException {

    public PgUnavailableException(String message) {
        super(message);
    }
}
