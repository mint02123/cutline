package com.cutline.order;

import com.cutline.outbox.OutboxWriter;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 주문의 상태 변경을 이벤트로 남긴다 (설계 3-2). 반드시 상태를 바꾼 트랜잭션 안에서, 조건부 UPDATE가 1행을 바꾼 뒤에 부른다.
 * 그래야 여러 서버가 같은 주문을 동시에 처리해도 이벤트는 실제 전이 횟수만큼만 남는다.
 *
 * <p>이벤트 본문에는 정산 소비자가 MySQL을 다시 읽지 않아도 되는 값(판매자, 금액)을 넣는다.
 *
 * <table>
 *   <tr><th>이벤트</th><th>전이</th><th>기록하는 곳</th></tr>
 *   <tr><td>OrderPlaced</td><td>(새 주문) → PENDING_PAYMENT</td><td>{@link OrderPlacementService}</td></tr>
 *   <tr><td>OrderPaid</td><td>PENDING_PAYMENT → PAID</td><td>결제 확정 ({@code PaymentTransitions})</td></tr>
 *   <tr><td>OrderExpired</td><td>PENDING_PAYMENT → EXPIRED</td><td>{@link OrderExpiryService}</td></tr>
 *   <tr><td>OrderCanceled</td><td>PENDING_PAYMENT → CANCELED</td><td>{@link OrderCancelService}</td></tr>
 *   <tr><td>OrderRefunded</td><td>PAID → REFUNDED</td><td>{@link OrderCancelService}</td></tr>
 *   <tr><td>PaymentCanceled</td><td>결제 APPROVED → CANCELED (PG 취소 완료)</td><td>{@code PaymentTransitions}</td></tr>
 * </table>
 */
@Component
public class OrderEvents {

    private final JdbcTemplate jdbc;
    private final OutboxWriter outbox;

    OrderEvents(JdbcTemplate jdbc, OutboxWriter outbox) {
        this.jdbc = jdbc;
        this.outbox = outbox;
    }

    /** 주문 생성. 핫 패스라 이미 아는 값만 쓰고 다시 읽지 않는다. */
    void placed(Order order, long sellerId) {
        Map<String, Object> payload = base(order.getDropId(), sellerId, order.getMemberId(), order.getQty(),
                order.getAmount());
        payload.put("holdExpiresAt", order.getHoldExpiresAt().toString());
        outbox.orderEvent(order.getId(), "OrderPlaced", payload);
    }

    public void paid(long orderId, String paymentKey, Instant approvedAt) {
        Map<String, Object> payload = facts(orderId);
        payload.put("paymentKey", paymentKey);
        payload.put("approvedAt", approvedAt.toString());
        outbox.orderEvent(orderId, "OrderPaid", payload);
    }

    void expired(long orderId) {
        outbox.orderEvent(orderId, "OrderExpired", facts(orderId));
    }

    void canceled(long orderId) {
        outbox.orderEvent(orderId, "OrderCanceled", facts(orderId));
    }

    void refunded(long orderId) {
        outbox.orderEvent(orderId, "OrderRefunded", facts(orderId));
    }

    public void paymentCanceled(long orderId, String paymentKey, Instant canceledAt) {
        Map<String, Object> payload = facts(orderId);
        payload.put("paymentKey", paymentKey);
        payload.put("canceledAt", canceledAt.toString());
        outbox.orderEvent(orderId, "PaymentCanceled", payload);
    }

    /** 잠금 없는 읽기. 호출하는 쪽이 이미 주문 행을 바꿨거나 잠갔으므로 같은 트랜잭션 안에서 최신 값을 본다. */
    private Map<String, Object> facts(long orderId) {
        return jdbc.queryForObject("""
                SELECT o.drop_id, p.seller_id, o.member_id, o.qty, o.amount
                FROM orders o JOIN drop_event d ON d.id = o.drop_id JOIN product p ON p.id = d.product_id
                WHERE o.id = ?""",
                (rs, i) -> base(rs.getLong("drop_id"), rs.getLong("seller_id"), rs.getLong("member_id"),
                        rs.getInt("qty"), rs.getLong("amount")),
                orderId);
    }

    private static Map<String, Object> base(long dropId, long sellerId, long memberId, int qty, long amount) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("dropId", dropId);
        payload.put("sellerId", sellerId);
        payload.put("memberId", memberId);
        payload.put("qty", qty);
        payload.put("amount", amount);
        return payload;
    }
}
