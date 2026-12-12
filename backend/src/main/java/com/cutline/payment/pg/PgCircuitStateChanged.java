package com.cutline.payment.pg;

import java.time.Duration;

/**
 * 승인 서킷 상태가 바뀌었다. 대기열이 이것을 듣고 입장을 멈추거나 다시 연다 (ADR-017).
 *
 * @param open    PG를 부르지 않는 상태(OPEN)로 들어갔으면 true, 다시 부르는 상태(CLOSED)로 돌아왔으면 false.
 *                HALF_OPEN(시험 호출 중)은 알리지 않는다
 * @param openFor 열려 있을 최소 시간. 이 시간이 지나면 시험 호출을 한다
 * @param renewal 상태가 바뀐 것이 아니라, 열려 있는 동안 탐침이 주기마다 다시 알리는 것이면 true
 */
public record PgCircuitStateChanged(boolean open, Duration openFor, boolean renewal) {
}
