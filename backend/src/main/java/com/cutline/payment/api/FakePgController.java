package com.cutline.payment.api;

import com.cutline.payment.pg.FakePaymentGateway;
import com.cutline.payment.pg.PgLatency;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * 부하 테스트 중에 가짜 PG의 지연 분포와 전면 장애를 바꾼다 (3단계 6일차). 내부용이라 외부에 열지 않는다(ConsistencyController와 같은 조건).
 * 예: {@code curl -X PUT localhost:8080/internal/fake-pg -H 'Content-Type: application/json' -d '{"outage":"HANG"}'}
 */
@RestController
@ConditionalOnProperty(name = "cutline.internal.enabled", havingValue = "true", matchIfMissing = true)
@ConditionalOnBean(FakePaymentGateway.class)
class FakePgController {

    private final FakePaymentGateway pg;

    FakePgController(FakePaymentGateway pg) {
        this.pg = pg;
    }

    @GetMapping("/internal/fake-pg")
    State get() {
        return state();
    }

    /** 보낸 항목만 바꾼다. latency는 model·millis·spread를 함께 보낸다. */
    @PutMapping("/internal/fake-pg")
    State put(@RequestBody Change change) {
        if (change.outage() != null) {
            pg.setOutage(change.outage());
        }
        if (change.latency() != null) {
            pg.setLatency(change.latency());
        }
        return state();
    }

    private State state() {
        return new State(pg.outage(), pg.latency());
    }

    record Change(FakePaymentGateway.Outage outage, PgLatency latency) {
    }

    record State(FakePaymentGateway.Outage outage, PgLatency latency) {
    }
}
