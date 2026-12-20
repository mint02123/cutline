package com.cutline.payment.pg;

import java.time.Instant;

/**
 * PG가 기록한 거래 한 건 (3단계 12일차 대사). 승인 한 번은 APPROVAL 한 줄, 그 결제의 취소는 CANCEL 한 줄이다.
 * 금액은 둘 다 양수이고, 취소는 승인 금액 전체를 되돌린다(부분 취소는 쓰지 않는다).
 */
public record PgTransaction(long orderId, String paymentKey, Type type, long amount, Instant at) {

    public enum Type { APPROVAL, CANCEL }
}
