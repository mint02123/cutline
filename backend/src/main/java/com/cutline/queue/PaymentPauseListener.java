package com.cutline.queue;

import com.cutline.payment.pg.PgCircuitStateChanged;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * PG 승인 서킷이 열리면 대기열 입장을 멈추고, 닫히면 다시 연다 (설계 3-1, ADR-017).
 * 결제할 수 없는 사람을 더 들여보내면 주문만 하고 결제에서 막혀, 재고가 결제 대기 시간 동안 묶이기 때문이다.
 *
 * <p>신호는 Redis에 둔다. 서킷은 서버마다 따로 있으므로 한 서버의 서킷이 열려도 모든 서버의 입장 스케줄러가 멈춰야 한다.
 * 열려 있는 동안은 탐침이 1초마다 신호를 다시 적어 만료 시간을 늘린다. 서버가 죽으면 신호는 만료로 사라진다.
 */
@Component
class PaymentPauseListener {

    private static final Logger log = LoggerFactory.getLogger(PaymentPauseListener.class);

    private final QueueStore store;

    PaymentPauseListener(QueueStore store) {
        this.store = store;
    }

    @EventListener
    void on(PgCircuitStateChanged event) {
        try {
            store.setPaymentsPaused(event.open(), event.openFor());
            if (event.renewal()) {
                return;
            }
            log.warn("queue admission {} (pg approve circuit {})", event.open() ? "paused" : "resumed",
                    event.open() ? "open" : "closed");
        } catch (QueueUnavailableException e) {
            // Redis 장애 중에는 대기열 자체를 건너뛰므로(ADR-012) 멈출 입장이 없다.
            log.warn("could not record payment pause in redis: {}", e.getMessage());
        }
    }
}
