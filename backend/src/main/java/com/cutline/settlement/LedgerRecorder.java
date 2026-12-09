package com.cutline.settlement;

import java.sql.Date;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 주문 이벤트 하나를 원장에 반영한다 (설계 3-3, ADR-015).
 *
 * <ul>
 *   <li>{@code OrderPaid} → SALE 한 줄. 수수료 = floor(총액 x bps / 10000), 지급액 = 총액 - 수수료.</li>
 *   <li>{@code PaymentCanceled}이고 전이 뒤 주문이 REFUNDED → REFUND 한 줄. 원래 SALE을 그대로 음수로 되돌린다.</li>
 *   <li>{@code PaymentCanceled}이고 주문이 EXPIRED·CANCELED → 판 적 없는 결제의 보상 취소라 원장에 쓸 것이 없다.</li>
 *   <li>그 밖의 이벤트 → 원장과 무관.</li>
 * </ul>
 *
 * <p><b>멱등</b>: {@code processed_event}에 (소비자, eventId)를 원장 반영과 같은 트랜잭션에서 먼저 넣는다. 이미 있으면 이번 것은 중복이다.
 * 반영 뒤 오프셋 커밋 전에 죽으면 Kafka가 같은 메시지를 다시 주고, 그때 여기서 걸러진다.
 */
@Component
public class LedgerRecorder {

    static final String CONSUMER = "settlement-ledger";
    static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Seoul");

    public enum Outcome { SALE, REFUND, NOT_LEDGER_EVENT, DUPLICATE }

    private final JdbcTemplate jdbc;
    private final JsonMapper json;
    private final Clock clock;

    LedgerRecorder(JdbcTemplate jdbc, JsonMapper json, Clock clock) {
        this.jdbc = jdbc;
        this.json = json;
        this.clock = clock;
    }

    /**
     * @throws SaleNotRecordedException 환불 이벤트인데 원래 SALE이 아직 없을 때. 주문 하나의 이벤트는 순서대로 오므로 정상이라면 없는 일이고,
     *                                  예외로 롤백해 재시도하게 한다 (재시도가 다 실패하면 DLT로 가고 대사가 잡는다).
     */
    @Transactional
    public Outcome record(String envelope) {
        JsonNode event = json.readTree(envelope);
        String eventType = event.path("eventType").asString();
        JsonNode payload = event.path("payload");
        boolean refundOfSale = "PaymentCanceled".equals(eventType)
                && "REFUNDED".equals(payload.path("orderStatus").asString());
        if (!"OrderPaid".equals(eventType) && !refundOfSale) {
            return Outcome.NOT_LEDGER_EVENT;
        }

        String eventId = event.path("eventId").asString();
        try {
            jdbc.update("INSERT INTO processed_event (consumer, event_id, processed_at) VALUES (?, ?, ?)",
                    CONSUMER, eventId, Timestamp.from(clock.instant()));
        } catch (DuplicateKeyException e) {
            return Outcome.DUPLICATE;
        }

        long orderId = event.path("aggregateId").asLong();
        Instant occurredAt = Instant.parse(event.path("occurredAt").asString());
        if (refundOfSale) {
            refund(eventId, orderId, occurredAt);
            return Outcome.REFUND;
        }
        long gross = payload.path("amount").asLong();
        int bps = payload.path("feeRateBps").asInt();
        long fee = fee(gross, bps);
        insert(eventId, orderId, payload.path("sellerId").asLong(), "SALE", gross, fee, gross - fee, bps, occurredAt);
        return Outcome.SALE;
    }

    private void refund(String eventId, long orderId, Instant occurredAt) {
        var sale = jdbc.query("""
                SELECT seller_id, gross_amount, fee_amount, payout_amount, fee_rate_bps
                FROM settlement_entry WHERE order_id = ? AND entry_type = 'SALE'""",
                (rs, i) -> new long[] {rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getLong(4), rs.getLong(5)},
                orderId);
        if (sale.isEmpty()) {
            throw new SaleNotRecordedException(orderId, eventId);
        }
        long[] s = sale.getFirst();
        insert(eventId, orderId, s[0], "REFUND", -s[1], -s[2], -s[3], (int) s[4], occurredAt);
    }

    /** 주문 단위 내림. 1원 미만은 플랫폼이 갖지 않고 판매자 몫으로 남는다(수수료를 내림하므로). */
    static long fee(long gross, int bps) {
        return Math.floorDiv(gross * bps, 10_000L);
    }

    static LocalDate businessDate(Instant occurredAt) {
        return occurredAt.atZone(BUSINESS_ZONE).toLocalDate();
    }

    private void insert(String eventId, long orderId, long sellerId, String type, long gross, long fee, long payout,
                        int bps, Instant occurredAt) {
        jdbc.update("""
                INSERT INTO settlement_entry (event_id, order_id, seller_id, entry_type, gross_amount, fee_amount,
                                              payout_amount, fee_rate_bps, occurred_at, business_date, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                eventId, orderId, sellerId, type, gross, fee, payout, bps, Timestamp.from(occurredAt),
                Date.valueOf(businessDate(occurredAt)), Timestamp.from(clock.instant()));
    }

    public static class SaleNotRecordedException extends RuntimeException {
        SaleNotRecordedException(long orderId, String eventId) {
            super("refund event " + eventId + " for order " + orderId + " arrived before its SALE");
        }
    }
}
