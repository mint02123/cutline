package com.cutline.payment;

import java.sql.Timestamp;
import java.time.Clock;
import com.cutline.payment.pg.TossPaymentGateway;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * PG 웹훅을 받아 적기만 한다 (ADR-018). PG 호출도 상태 전이도 하지 않으므로 행 하나 INSERT하는 시간 안에 200을 돌려줄 수 있다.
 *
 * <p>본문은 믿지 않는다. 토스의 {@code PAYMENT_STATUS_CHANGED}에는 서명도 이벤트 ID도 없어, 누구나 같은 모양의 요청을 보낼 수 있다.
 * 본문에서 쓰는 것은 "어느 주문을 다시 조회할지"(orderId) 하나뿐이고, 나머지는 기록으로만 남긴다.
 */
@Service
public class PgWebhookInbox {

    public static final String PAYMENT_STATUS_CHANGED = "PAYMENT_STATUS_CHANGED";

    public record Webhook(String eventType, String createdAt, Data data) {
    }

    public record Data(String paymentKey, String orderId, String status, Long totalAmount) {
    }

    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final String orderIdPrefix;

    PgWebhookInbox(JdbcTemplate jdbc, Clock clock, @Value("${cutline.pg.order-id-prefix:}") String orderIdPrefix) {
        this.jdbc = jdbc;
        this.clock = clock;
        this.orderIdPrefix = orderIdPrefix;
    }

    /** 처리할 웹훅이면 RECEIVED로, 처리할 수 없는 웹훅(다른 종류, 주문 번호 없음)이면 바로 DONE·IGNORED로 적는다. */
    public void record(Webhook webhook) {
        Timestamp now = Timestamp.from(clock.instant());
        String eventType = webhook.eventType() == null ? "" : truncate(webhook.eventType(), 50);
        Data data = webhook.data();
        Long orderId = data == null ? null : TossPaymentGateway.parseOrderId(data.orderId(), orderIdPrefix);
        String ignored = null;
        if (!PAYMENT_STATUS_CHANGED.equals(eventType)) {
            ignored = "unsupported event type";
        } else if (orderId == null) {
            ignored = "orderId missing or not ours";
        }
        jdbc.update("""
                INSERT INTO pg_webhook_event (event_type, order_id, payment_key, claimed_status, claimed_amount,
                    status, outcome, detail, next_attempt_at, received_at, processed_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                eventType, orderId,
                data == null ? null : truncate(data.paymentKey(), 200),
                data == null ? null : truncate(data.status(), 30),
                data == null ? null : data.totalAmount(),
                ignored == null ? "RECEIVED" : "DONE",
                ignored == null ? null : "IGNORED",
                ignored, now, now, ignored == null ? null : now);
    }

    private static String truncate(String value, int max) {
        return value == null || value.length() <= max ? value : value.substring(0, max);
    }
}
