package com.cutline.payment.pg;

import java.time.Duration;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 결제 코드가 PG를 부르는 유일한 입구. 호출별 재시도 정책({@link PgCallPolicy}, ADR-016)을 여기서 건다.
 *
 * <ul>
 *   <li><b>승인은 재시도하지 않는다.</b> 사용자가 기다리는 요청 안에서 재시도하면 응답 시간이 시간 초과의 배수로 늘어난다.
 *       결과를 모르면 UNKNOWN으로 두고 복구 작업이 조회로 확정한다(ADR-006).</li>
 *   <li>조회는 읽기라 몇 번이든 안전하다. 시간 초과·연결 실패면 지수 백오프 + 지터로 다시 묻는다.</li>
 *   <li>취소는 주문 ID를 멱등 키로 같은 요청을 다시 보낸다. 이미 취소된 결제를 다시 취소해도 성공이다.</li>
 * </ul>
 * 거절·없음 같은 PG의 정상 응답은 재시도하지 않는다. 재시도 대상은 "응답을 못 받았다"뿐이다.
 */
@Component
public class PgClient {

    private static final Logger log = LoggerFactory.getLogger(PgClient.class);

    private final PaymentGateway gateway;
    private final PgCallPolicy policy;

    PgClient(PaymentGateway gateway, PgCallPolicy policy) {
        this.gateway = gateway;
        this.policy = policy;
    }

    /** 한 번만 보낸다. {@link PgTimeoutException}이면 결과를 모르고, {@link PgUnavailableException}이면 PG가 받지 못했다. */
    public PgResult approve(String paymentKey, long orderId, long amount) {
        return gateway.approve(paymentKey, orderId, amount);
    }

    public PgResult inquire(long orderId) {
        return withRetry("inquire", orderId, () -> gateway.inquire(orderId));
    }

    public void cancel(String paymentKey, long orderId, String reason) {
        withRetry("cancel", orderId, () -> {
            gateway.cancel(paymentKey, orderId, reason);
            return null;
        });
    }

    private <T> T withRetry(String call, long orderId, Supplier<T> attempt) {
        RuntimeException last = null;
        for (int i = 1; i <= policy.maxAttempts(); i++) {
            if (i > 1) {
                Duration wait = policy.backoff(i - 1);
                try {
                    Thread.sleep(wait);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw last;
                }
            }
            try {
                return attempt.get();
            } catch (PgTimeoutException | PgUnavailableException e) {
                last = e;
                log.debug("pg {} for order {} failed (attempt {}/{}): {}", call, orderId, i, policy.maxAttempts(),
                        e.getMessage());
            }
        }
        throw last;
    }
}
