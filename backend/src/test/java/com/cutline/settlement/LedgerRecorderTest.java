package com.cutline.settlement;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.cutline.common.error.CutlineException;
import com.cutline.consistency.ConsistencyChecker;
import com.cutline.order.OrderCancelService;
import com.cutline.order.OrderExpiryService;
import com.cutline.order.OrderPlacementService;
import com.cutline.payment.PaymentService;
import com.cutline.payment.pg.FakePaymentGateway;
import com.cutline.settlement.LedgerRecorder.Outcome;
import com.cutline.support.DatabaseCleaner;
import com.cutline.support.Fixtures;
import com.cutline.support.IntegrationTest;
import com.cutline.support.MutableClock;
import com.cutline.support.TestClockConfig;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * 3단계 4일차: 원장 반영과 소비자 멱등 (설계 3-3, ADR-015). 실제 주문·결제 흐름이 남긴 아웃박스 이벤트를
 * 릴레이가 보내는 것과 같은 봉투로 만들어 {@link LedgerRecorder}에 직접 넣는다. Kafka를 거치는 경로는 {@code LedgerConsumerTest}가 본다.
 */
@IntegrationTest
class LedgerRecorderTest {

    /** 10% 수수료에서 내림이 보이도록 10원 단위가 아닌 가격. 수수료 21,999.9원 → 21,999원. */
    static final long PRICE = 219_999;

    @Autowired JdbcTemplate jdbc;
    @Autowired JsonMapper json;
    @Autowired MutableClock clock;
    @Autowired FakePaymentGateway pg;
    @Autowired OrderPlacementService placement;
    @Autowired OrderCancelService cancel;
    @Autowired OrderExpiryService expiry;
    @Autowired PaymentService payments;
    @Autowired LedgerRecorder ledger;
    @Autowired ConsistencyChecker checker;

    long sellerId;
    long dropId;
    long member;

    @BeforeEach
    void setUp() {
        DatabaseCleaner.clean(jdbc);
        pg.reset();
        clock.set(TestClockConfig.BASE_TIME);
        Fixtures fx = new Fixtures(jdbc, TestClockConfig.BASE_TIME);
        sellerId = fx.seller();
        dropId = fx.drop(fx.product(sellerId, PRICE), 1, 1, "OPEN", TestClockConfig.BASE_TIME.minusSeconds(1));
        member = fx.member();
    }

    @AfterEach
    void consistent() {
        assertThat(checker.check()).isEmpty();
        assertThat(checker.checkLedger()).isEmpty();
    }

    @Test
    void 결제_완료는_SALE_한_줄_수수료는_주문_단위로_내림() {
        long orderId = paidOrder();

        assertThat(feedAll(orderId)).containsExactly(Outcome.NOT_LEDGER_EVENT, Outcome.SALE);

        Map<String, Object> sale = entry(orderId, "SALE");
        assertThat(sale).containsEntry("seller_id", sellerId).containsEntry("gross_amount", PRICE)
                .containsEntry("fee_amount", 21_999L).containsEntry("payout_amount", 198_000L)
                .containsEntry("fee_rate_bps", 1000);
    }

    @Test
    void 같은_이벤트가_두_번_오면_두_번째는_중복으로_버린다() {
        long orderId = paidOrder();
        String paid = envelope(orderId, "OrderPaid");

        assertThat(ledger.record(paid)).isEqualTo(Outcome.SALE);
        assertThat(ledger.record(paid)).isEqualTo(Outcome.DUPLICATE);

        assertThat(count("SELECT COUNT(*) FROM settlement_entry")).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM processed_event")).isEqualTo(1);
    }

    @Test
    void 결제_후_취소는_SALE을_그대로_되돌리는_REFUND_합은_0원() {
        long orderId = paidOrder();
        cancel.cancel(member, orderId);

        assertThat(feedAll(orderId)).containsExactly(
                Outcome.NOT_LEDGER_EVENT, Outcome.SALE, Outcome.NOT_LEDGER_EVENT, Outcome.REFUND);

        Map<String, Object> refund = entry(orderId, "REFUND");
        assertThat(refund).containsEntry("gross_amount", -PRICE).containsEntry("fee_amount", -21_999L)
                .containsEntry("payout_amount", -198_000L);
        assertThat(count("SELECT SUM(gross_amount) + SUM(fee_amount) + SUM(payout_amount) FROM settlement_entry"))
                .isZero();
    }

    @Test
    void 결제_뒤_수수료율이_바뀌어도_환불은_결제_때_수수료를_되돌린다() {
        long orderId = paidOrder();
        jdbc.update("UPDATE seller SET fee_rate_bps = 500 WHERE id = ?", sellerId);
        cancel.cancel(member, orderId);

        feedAll(orderId);

        assertThat(entry(orderId, "REFUND")).containsEntry("fee_amount", -21_999L).containsEntry("fee_rate_bps", 1000);
    }

    @Test
    void 판_적_없는_결제의_보상_취소는_원장에_쓰지_않는다() {
        long orderId = placement.place(member, dropId, 1, "k-1").orderId();
        pg.beforeApprove(id -> {
            clock.advance(Duration.ofMinutes(11));
            expiry.expireDue();
        });
        assertThatThrownBy(() -> payments.confirm(member, orderId, "pk-1", PRICE)).isInstanceOf(CutlineException.class);

        assertThat(feedAll(orderId)).containsOnly(Outcome.NOT_LEDGER_EVENT);
        assertThat(count("SELECT COUNT(*) FROM settlement_entry")).isZero();
    }

    @Test
    void 환불이_SALE보다_먼저_오면_실패하고_롤백되어_나중에_다시_받으면_반영된다() {
        long orderId = paidOrder();
        cancel.cancel(member, orderId);
        String paid = envelope(orderId, "OrderPaid");
        String canceled = envelope(orderId, "PaymentCanceled");

        assertThatThrownBy(() -> ledger.record(canceled)).isInstanceOf(LedgerRecorder.SaleNotRecordedException.class);
        assertThat(count("SELECT COUNT(*) FROM processed_event")).as("처리 기록도 함께 롤백").isZero();

        assertThat(ledger.record(paid)).isEqualTo(Outcome.SALE);
        assertThat(ledger.record(canceled)).isEqualTo(Outcome.REFUND);
    }

    @Test
    void 영업일은_발생_시각의_한국_날짜() {
        assertThat(LedgerRecorder.businessDate(Instant.parse("2026-12-09T14:59:59Z"))).isEqualTo(LocalDate.of(2026, 12, 9));
        assertThat(LedgerRecorder.businessDate(Instant.parse("2026-12-09T15:00:00Z"))).isEqualTo(LocalDate.of(2026, 12, 10));
    }

    @Test
    void 수수료는_내림이라_1원_미만은_판매자_몫() {
        assertThat(LedgerRecorder.fee(219_999, 1000)).isEqualTo(21_999);
        assertThat(LedgerRecorder.fee(9, 1000)).isZero();
        assertThat(LedgerRecorder.fee(10_000, 0)).isZero();
        assertThat(LedgerRecorder.fee(10_000, 10_000)).isEqualTo(10_000);
    }

    // ---- helpers ----

    private long paidOrder() {
        long orderId = placement.place(member, dropId, 1, "k-1").orderId();
        payments.confirm(member, orderId, "pk-1", PRICE);
        return orderId;
    }

    /** 그 주문의 아웃박스 이벤트를 기록 순서대로 원장에 넣는다 (릴레이·소비자가 하는 일). */
    private List<Outcome> feedAll(long orderId) {
        return jdbc.queryForList("SELECT event_type FROM outbox_event WHERE aggregate_id = ? ORDER BY id",
                String.class, orderId).stream().map(type -> ledger.record(envelope(orderId, type))).toList();
    }

    /** 릴레이({@code OutboxRelay})가 Kafka에 싣는 것과 같은 봉투. */
    private String envelope(long orderId, String type) {
        return jdbc.queryForObject("""
                SELECT event_id, aggregate_type, aggregate_id, event_type, payload, occurred_at
                FROM outbox_event WHERE aggregate_id = ? AND event_type = ?""",
                (rs, i) -> {
                    ObjectNode node = json.createObjectNode();
                    node.put("eventId", rs.getString(1));
                    node.put("eventType", rs.getString(4));
                    node.put("aggregateType", rs.getString(2));
                    node.put("aggregateId", rs.getLong(3));
                    node.put("occurredAt", rs.getTimestamp(6).toInstant().toString());
                    node.set("payload", json.readTree(rs.getString(5)));
                    return json.writeValueAsString(node);
                },
                orderId, type);
    }

    private Map<String, Object> entry(long orderId, String type) {
        return jdbc.queryForMap("""
                SELECT seller_id, gross_amount, fee_amount, payout_amount, fee_rate_bps, business_date
                FROM settlement_entry WHERE order_id = ? AND entry_type = ?""", orderId, type);
    }

    private long count(String sql) {
        Long n = jdbc.queryForObject(sql, Long.class);
        return n == null ? 0 : n;
    }
}
