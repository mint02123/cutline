package com.cutline.settlement;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.cutline.common.error.CutlineException;
import com.cutline.common.error.ErrorCode;
import com.cutline.settlement.DailySettlementService.DayResult;
import com.cutline.settlement.DailySettlementService.Outcome;
import com.cutline.support.DatabaseCleaner;
import com.cutline.support.IntegrationTest;
import com.cutline.support.MutableClock;
import com.cutline.support.TestClockConfig;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;

/**
 * 3단계 11일차: 일별 정산 배치 (설계 3-3, ADR-020). 배치의 입력은 원장뿐이라 원장 줄을 직접 넣고 돌린다.
 * 청크를 2명으로 줄여 판매자 몇 명으로도 청크 경계와 재시작을 볼 수 있게 한다.
 */
@IntegrationTest
@TestPropertySource(properties = "cutline.settlement.batch.chunk-size=2")
class DailySettlementTest {

    /** 고정 시계는 2026-12-01 09:00 한국 시간. 11월 말 날짜는 모두 끝난 날이다. */
    static final LocalDate D1 = LocalDate.of(2026, 11, 27);
    static final LocalDate D2 = D1.plusDays(1);
    static final LocalDate D3 = D1.plusDays(2);
    static final LocalDate D4 = D1.plusDays(3);
    static final int BPS = 1000;

    @Autowired JdbcTemplate jdbc;
    @Autowired MutableClock clock;
    @Autowired DailySettlementService settlement;
    @Autowired SettlementFaults faults;

    final AtomicLong nextOrder = new AtomicLong(1);

    @BeforeEach
    void setUp() {
        DatabaseCleaner.clean(jdbc);
        clock.set(TestClockConfig.BASE_TIME);
        faults.reset();
    }

    @AfterEach
    void tearDown() {
        faults.reset();
    }

    @Test
    void 판매자별로_원장을_합치고_수수료를_뺀_금액을_지급한다() {
        long a1 = sale(101, 219_999, D1);   // 수수료 21,999 (내림), 지급 198,000
        sale(101, 100_000, D1);             // 수수료 10,000, 지급 90,000
        sale(102, 50_000, D1);              // 수수료 5,000, 지급 45,000
        sale(101, 70_000, D2);              // 다음 날 원장은 섞이지 않는다
        refund(a1, D1);                     // 같은 날 환불: 그날 합에서 바로 빠진다

        DayResult day = settlement.close(D1);

        assertThat(day.outcome()).isEqualTo(Outcome.CLOSED);
        assertThat(row(101, D1)).containsEntry("sale_count", 2).containsEntry("refund_count", 1)
                .containsEntry("gross_amount", 100_000L).containsEntry("fee_amount", 10_000L)
                .containsEntry("net_amount", 90_000L).containsEntry("carried_in", 0L)
                .containsEntry("payout_amount", 90_000L).containsEntry("carried_out", 0L);
        assertThat(row(102, D1)).containsEntry("payout_amount", 45_000L);
        assertThat(day).isEqualTo(new DayResult(D1, Outcome.CLOSED, 2, 4, 150_000, 15_000, 135_000, 0));
    }

    @Test
    void 닫힌_날의_환불은_환불한_날에_빠지고_모자라면_다음_정산으로_넘긴다() {
        long big = sale(101, 300_000, D1);
        settlement.close(D1);
        assertThat(row(101, D1)).containsEntry("payout_amount", 270_000L);

        // D2: 판매 50,000(지급 45,000) + D1 판매 환불(-270,000) = -225,000 → 지급 0, 이월 -225,000
        sale(101, 50_000, D2);
        refund(big, D2);
        settlement.close(D2);
        assertThat(row(101, D1)).containsEntry("payout_amount", 270_000L);   // 닫힌 날은 그대로
        assertThat(row(101, D2)).containsEntry("net_amount", -225_000L).containsEntry("payout_amount", 0L)
                .containsEntry("carried_out", -225_000L);

        // D3: 원장 없음 → 정산 줄도 없고 이월은 남는다. D4: 지급 360,000 - 225,000 = 135,000
        sale(101, 400_000, D4);
        assertThat(settlement.closeThrough(D4)).extracting(DayResult::businessDate).containsExactly(D4);
        assertThat(row(101, D4)).containsEntry("carried_in", -225_000L).containsEntry("payout_amount", 135_000L)
                .containsEntry("carried_out", 0L);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM seller_settlement WHERE business_date = ?", Integer.class,
                Date.valueOf(D3))).isZero();
    }

    @Test
    void 이월이_다_갚아지지_않으면_계속_넘긴다() {
        long big = sale(101, 100_000, D1);
        settlement.close(D1);
        refund(big, D2);                    // -90,000
        settlement.close(D2);
        sale(101, 50_000, D3);              // 45,000 - 90,000 = -45,000
        settlement.close(D3);

        assertThat(row(101, D3)).containsEntry("carried_in", -90_000L).containsEntry("payout_amount", 0L)
                .containsEntry("carried_out", -45_000L);
    }

    @Test
    void 같은_날을_다시_돌리면_아무것도_바뀌지_않는다() {
        sale(101, 100_000, D1);
        DayResult first = settlement.close(D1);
        List<Map<String, Object>> before = jdbc.queryForList("SELECT * FROM seller_settlement ORDER BY id");

        DayResult again = settlement.close(D1);
        clock.advance(java.time.Duration.ofDays(1));
        assertThat(settlement.closeThrough(D2)).isEmpty();

        assertThat(again.outcome()).isEqualTo(Outcome.ALREADY_CLOSED);
        assertThat(again).usingRecursiveComparison().ignoringFields("outcome").isEqualTo(first);
        assertThat(jdbc.queryForList("SELECT * FROM seller_settlement ORDER BY id")).isEqualTo(before);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM BATCH_JOB_EXECUTION", Integer.class)).isEqualTo(1);
    }

    @Test
    void 청크_중간에_실패하면_다시_돌릴_때_커밋된_청크_다음부터_이어서_같은_결과를_낸다() {
        // 판매자 5명, 청크 2명 → 청크 3개. 판매자 104는 앞날 판매의 환불이 있어 이월이 생긴다.
        long refundLater = sale(104, 200_000, D1);
        settlement.close(D1);
        refund(refundLater, D2);
        for (long seller = 101; seller <= 105; seller++) {
            sale(seller, seller * 1_000, D2);
        }

        faults.failOnChunk(2);
        assertThatThrownBy(() -> settlement.close(D2)).isInstanceOf(CutlineException.class)
                .extracting(e -> ((CutlineException) e).code()).isEqualTo(ErrorCode.SETTLEMENT_FAILED);
        assertThat(sellersSettled(D2)).containsExactly(101L, 102L);     // 첫 청크만 커밋
        assertThat(settlement.closedDay(D2)).isNull();

        DayResult day = settlement.close(D2);

        assertThat(day.outcome()).isEqualTo(Outcome.CLOSED);
        assertThat(sellersSettled(D2)).containsExactly(101L, 102L, 103L, 104L, 105L);
        // 재시작은 같은 잡 인스턴스의 두 번째 실행이고, 남은 판매자 3명만 읽었다
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM BATCH_JOB_INSTANCE", Integer.class)).isEqualTo(2);  // D1, D2
        List<Map<String, Object>> steps = jdbc.queryForList("""
                SELECT s.READ_COUNT, s.WRITE_COUNT, s.STATUS FROM BATCH_STEP_EXECUTION s
                JOIN BATCH_JOB_EXECUTION j ON j.JOB_EXECUTION_ID = s.JOB_EXECUTION_ID
                JOIN BATCH_JOB_EXECUTION_PARAMS p ON p.JOB_EXECUTION_ID = j.JOB_EXECUTION_ID
                WHERE s.STEP_NAME = 'settleSellers' AND p.PARAMETER_VALUE = ? ORDER BY s.STEP_EXECUTION_ID""",
                D2.toString());
        assertThat(steps).extracting(m -> m.get("STATUS")).containsExactly("FAILED", "COMPLETED");
        assertThat(steps.get(1)).containsEntry("READ_COUNT", 3L).containsEntry("WRITE_COUNT", 3L);

        // 결과는 한 번에 끝까지 돌린 것과 같다
        for (long seller = 101; seller <= 105; seller++) {
            long net = seller * 1_000 - seller * 100;
            if (seller == 104) {
                net -= 180_000;            // D1 판매의 환불
            }
            assertThat(row(seller, D2)).as("seller %d", seller).containsEntry("net_amount", net)
                    .containsEntry("payout_amount", Math.max(0, net)).containsEntry("carried_out", Math.min(0, net));
        }
        assertThat(day.entryCount()).isEqualTo(6);
    }

    @Test
    void 끝나지_않은_날은_닫지_않는다() {
        LocalDate today = LocalDate.of(2026, 12, 1);
        sale(101, 10_000, today);

        assertThatThrownBy(() -> settlement.close(today))
                .extracting(e -> ((CutlineException) e).code()).isEqualTo(ErrorCode.SETTLEMENT_DAY_NOT_OVER);
        assertThat(settlement.closeYesterday()).isNull();       // 어제(11/30)까지는 원장이 없다
    }

    @Test
    void 앞선_날이_열려_있으면_닫지_않고_차례로_닫으면_된다() {
        sale(101, 10_000, D1);
        sale(101, 20_000, D3);

        assertThatThrownBy(() -> settlement.close(D3))
                .isInstanceOf(CutlineException.class)
                .hasMessageContaining(D1.toString())
                .extracting(e -> ((CutlineException) e).code()).isEqualTo(ErrorCode.SETTLEMENT_EARLIER_DAY_OPEN);

        assertThat(settlement.closeThrough(D3)).extracting(DayResult::businessDate).containsExactly(D1, D3);
    }

    @Test
    void 그날까지의_결제_이벤트가_원장에_없으면_닫지_않는다() {
        sale(101, 10_000, D1);
        Instant late = D1.atTime(LocalTime.of(23, 59, 59)).atZone(LedgerRecorder.BUSINESS_ZONE).toInstant();
        String eventId = outboxEvent("OrderPaid", "{}", late);

        assertThatThrownBy(() -> settlement.close(D1))
                .hasMessageContaining(eventId)
                .extracting(e -> ((CutlineException) e).code()).isEqualTo(ErrorCode.SETTLEMENT_LEDGER_INCOMPLETE);

        // 원래 주문이 결제 전 만료돼 생긴 보상 취소는 원장 대상이 아니다. 다음 날 이벤트도 상관없다.
        jdbc.update("DELETE FROM outbox_event");
        outboxEvent("PaymentCanceled", "{\"orderStatus\": \"EXPIRED\"}", late);
        outboxEvent("OrderPaid", "{}", late.plusSeconds(1));
        assertThat(settlement.close(D1).outcome()).isEqualTo(Outcome.CLOSED);
    }

    // --- 원장 줄 만들기 (LedgerRecorder가 쓰는 것과 같은 모양) ---

    private long sale(long sellerId, long gross, LocalDate day) {
        long orderId = nextOrder.getAndIncrement();
        long fee = LedgerRecorder.fee(gross, BPS);
        insertEntry(orderId, sellerId, "SALE", gross, fee, gross - fee, day);
        return orderId;
    }

    private void refund(long orderId, LocalDate day) {
        Map<String, Object> s = jdbc.queryForMap(
                "SELECT seller_id, gross_amount, fee_amount, payout_amount FROM settlement_entry WHERE order_id = ? AND entry_type = 'SALE'",
                orderId);
        insertEntry(orderId, (Long) s.get("seller_id"), "REFUND", -(Long) s.get("gross_amount"),
                -(Long) s.get("fee_amount"), -(Long) s.get("payout_amount"), day);
    }

    private void insertEntry(long orderId, long sellerId, String type, long gross, long fee, long payout, LocalDate day) {
        Instant at = day.atTime(LocalTime.NOON).atZone(LedgerRecorder.BUSINESS_ZONE).toInstant();
        jdbc.update("""
                INSERT INTO settlement_entry (event_id, order_id, seller_id, entry_type, gross_amount, fee_amount,
                                              payout_amount, fee_rate_bps, occurred_at, business_date, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                UUID.randomUUID().toString(), orderId, sellerId, type, gross, fee, payout, BPS, Timestamp.from(at),
                Date.valueOf(day), Timestamp.from(at));
    }

    private String outboxEvent(String type, String payload, Instant occurredAt) {
        String eventId = UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO outbox_event (event_id, aggregate_type, aggregate_id, event_type, payload, occurred_at)
                VALUES (?, 'Order', 999, ?, ?, ?)""", eventId, type, payload, Timestamp.from(occurredAt));
        return eventId;
    }

    private Map<String, Object> row(long sellerId, LocalDate day) {
        return jdbc.queryForMap("SELECT * FROM seller_settlement WHERE seller_id = ? AND business_date = ?",
                sellerId, Date.valueOf(day));
    }

    private List<Long> sellersSettled(LocalDate day) {
        return jdbc.queryForList("SELECT seller_id FROM seller_settlement WHERE business_date = ? ORDER BY seller_id",
                Long.class, Date.valueOf(day));
    }
}
