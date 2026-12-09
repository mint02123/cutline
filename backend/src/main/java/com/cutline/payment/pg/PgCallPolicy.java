package com.cutline.payment.pg;

import java.time.Duration;
import java.util.concurrent.ThreadLocalRandom;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * PG 호출별 시간 초과와 재시도 (설계 3-1, ADR-016).
 *
 * <table>
 *   <tr><th>호출</th><th>시간 초과</th><th>재시도</th><th>결과를 모를 때</th></tr>
 *   <tr><td>승인</td><td>연결 1초, 응답 10초</td><td>하지 않음</td><td>UNKNOWN, 복구 작업이 조회로 확정</td></tr>
 *   <tr><td>조회</td><td>연결 1초, 응답 3초</td><td>지수 백오프 + 지터, 최대 3번 시도</td><td>다음 복구 주기에 다시</td></tr>
 *   <tr><td>취소</td><td>연결 1초, 응답 10초</td><td>같은 멱등 키로 최대 3번 시도</td><td>결제를 APPROVED로 두고 복구 작업이 다시 취소</td></tr>
 * </table>
 *
 * <p>실제 PG 구현은 이 값을 HTTP 클라이언트의 연결·응답 시간 초과로 쓰고, 가짜 PG는 지연이 이 값을 넘으면 그만큼 기다린 뒤 시간 초과를 낸다.
 */
@Component
public class PgCallPolicy {

    public enum Call { APPROVE, INQUIRE, CANCEL }

    private final Duration connectTimeout;
    private final Duration approveTimeout;
    private final Duration inquireTimeout;
    private final Duration cancelTimeout;
    private final int maxAttempts;
    private final Duration initialBackoff;
    private final Duration maxBackoff;

    public PgCallPolicy(@Value("${cutline.pg.policy.connect-timeout:PT1S}") Duration connectTimeout,
                        @Value("${cutline.pg.policy.approve-timeout:PT10S}") Duration approveTimeout,
                        @Value("${cutline.pg.policy.inquire-timeout:PT3S}") Duration inquireTimeout,
                        @Value("${cutline.pg.policy.cancel-timeout:PT10S}") Duration cancelTimeout,
                        @Value("${cutline.pg.policy.retry.max-attempts:3}") int maxAttempts,
                        @Value("${cutline.pg.policy.retry.initial-backoff:PT0.2S}") Duration initialBackoff,
                        @Value("${cutline.pg.policy.retry.max-backoff:PT2S}") Duration maxBackoff) {
        this.connectTimeout = connectTimeout;
        this.approveTimeout = approveTimeout;
        this.inquireTimeout = inquireTimeout;
        this.cancelTimeout = cancelTimeout;
        this.maxAttempts = maxAttempts;
        this.initialBackoff = initialBackoff;
        this.maxBackoff = maxBackoff;
    }

    public Duration connectTimeout() {
        return connectTimeout;
    }

    public Duration responseTimeout(Call call) {
        return switch (call) {
            case APPROVE -> approveTimeout;
            case INQUIRE -> inquireTimeout;
            case CANCEL -> cancelTimeout;
        };
    }

    /** 승인 한 번이 걸릴 수 있는 최대 시간. 복구 작업은 이보다 오래된 REQUESTED만 조회해야 한다. */
    public Duration approveBudget() {
        return connectTimeout.plus(approveTimeout);
    }

    public int maxAttempts() {
        return maxAttempts;
    }

    /** n번째 재시도(1부터) 전에 쉴 시간. 지수 백오프에 "full jitter"(0~상한 균등)를 씌워, 여러 서버가 한꺼번에 다시 두드리지 않게 한다. */
    public Duration backoff(int retry) {
        long cap = Math.min(maxBackoff.toMillis(), initialBackoff.toMillis() << Math.min(retry - 1, 20));
        return Duration.ofMillis(ThreadLocalRandom.current().nextLong(cap + 1));
    }
}
