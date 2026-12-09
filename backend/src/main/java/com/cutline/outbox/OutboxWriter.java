package com.cutline.outbox;

import java.sql.Timestamp;
import java.time.Clock;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

/**
 * 상태 변경과 같은 트랜잭션 안에서 이벤트를 {@code outbox_event}에 쓴다 (설계 3-2).
 *
 * <p>트랜잭션 밖에서 부르면 예외다({@link Propagation#MANDATORY}). 상태 변경이 롤백되면 이벤트도 함께 사라지고,
 * 커밋되면 이벤트도 반드시 남는다. Kafka에 직접 보내지 않는 이유가 이것이다: 커밋과 발행 사이에 서버가 죽거나
 * Kafka가 응답하지 않아도 이벤트는 테이블에 남아 있고, 릴레이가 나중에 보낸다.
 */
@Component
public class OutboxWriter {

    private final JdbcTemplate jdbc;
    private final JsonMapper json;
    private final Clock clock;
    private final boolean enabled;

    OutboxWriter(JdbcTemplate jdbc, JsonMapper json, Clock clock,
                 @Value("${cutline.outbox.enabled:true}") boolean enabled) {
        this.jdbc = jdbc;
        this.json = json;
        this.clock = clock;
        this.enabled = enabled;
    }

    /** 주문 이벤트 하나를 기록한다. 키는 주문 ID라 한 주문의 이벤트는 기록된 순서대로 발행된다. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void orderEvent(long orderId, String eventType, Map<String, Object> payload) {
        if (!enabled) {
            return;
        }
        jdbc.update("""
                INSERT INTO outbox_event (event_id, aggregate_type, aggregate_id, event_type, payload, occurred_at)
                VALUES (?, 'order', ?, ?, ?, ?)""",
                UUID.randomUUID().toString(), orderId, eventType, json.writeValueAsString(payload),
                Timestamp.from(clock.instant()));
    }
}
