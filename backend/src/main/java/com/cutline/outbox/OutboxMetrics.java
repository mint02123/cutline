package com.cutline.outbox;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 아웃박스 적체 지표 (설계 3-2). Kafka가 죽어도 주문은 멈추지 않고 이벤트가 아웃박스에 쌓이기만 하므로,
 * 쌓인 수와 가장 오래된 미발행 이벤트의 나이가 "이벤트 경로가 얼마나 늦었나"를 보여 주는 지표다. 5단계 Grafana 경보에 그대로 쓴다.
 *
 * <p>스크레이프마다 DB를 읽지 않도록 1초마다 한 번 읽어 둔 값을 내보낸다.
 */
@Component
@ConditionalOnProperty(name = "cutline.outbox.relay.enabled", havingValue = "true", matchIfMissing = true)
class OutboxMetrics {

    private final OutboxRelay relay;
    private final AtomicReference<OutboxRelay.Backlog> last =
            new AtomicReference<>(new OutboxRelay.Backlog(0, Duration.ZERO));

    OutboxMetrics(OutboxRelay relay, MeterRegistry registry) {
        this.relay = relay;
        Gauge.builder("cutline.outbox.backlog", last, ref -> ref.get().unpublished())
                .description("미발행 아웃박스 이벤트 수").register(registry);
        Gauge.builder("cutline.outbox.oldest.age", last, ref -> ref.get().oldestAge().toMillis() / 1000.0)
                .description("가장 오래된 미발행 이벤트의 나이").baseUnit("seconds").register(registry);
    }

    @Scheduled(fixedDelayString = "${cutline.outbox.metrics.interval-ms:1000}")
    void refresh() {
        last.set(relay.backlog());
    }
}
