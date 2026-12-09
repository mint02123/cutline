/**
 * 이벤트 발행: 주문·결제 상태 변경을 트랜잭셔널 아웃박스로 기록하고 Kafka로 옮긴다 (3단계 설계 3-2).
 *
 * <p>주문·결제 모듈과는 {@code outbox_event} 테이블과 Kafka 토픽으로만 만난다. 5단계에서 릴레이를
 * 따로 배포할 수 있게 하기 위해서다 (ADR-007).
 */
package com.cutline.outbox;
