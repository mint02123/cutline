package com.cutline.settlement;

import static org.assertj.core.api.Assertions.assertThat;

import com.cutline.consistency.ConsistencyChecker;
import com.cutline.order.OrderCancelService;
import com.cutline.order.OrderPlacementService;
import com.cutline.payment.PaymentService;
import com.cutline.payment.pg.FakePaymentGateway;
import com.cutline.payment.pg.PgTransaction;
import com.cutline.settlement.ReconciliationService.DayRun;
import com.cutline.settlement.ReconciliationService.Mismatch;
import com.cutline.settlement.ReconciliationService.Type;
import com.cutline.support.DatabaseCleaner;
import com.cutline.support.Fixtures;
import com.cutline.support.IntegrationTest;
import com.cutline.support.MutableClock;
import com.cutline.support.TestClockConfig;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * 3단계 12일차: 3자 대사 (ADR-021). 실제 주문·결제 흐름과 가짜 PG의 거래 내역, 아웃박스 이벤트로 쌓은 원장을 맞춰 본다.
 * 고정 시계 2026-12-01 09:00(한국 시간)에 거래를 만들고, 하루 뒤로 옮겨 12월 1일을 대사한다.
 */
@IntegrationTest
// 원장 소비자는 끈 채(IntegrationTest) 원장을 직접 쌓으므로, 대사의 원장 비교는 따로 켠다.
@TestPropertySource(properties = "cutline.reconciliation.check-ledger=true")
class ReconciliationTest {

    static final long PRICE = 120_000;
    static final LocalDate DAY = LocalDate.of(2026, 12, 1);

    @Autowired JdbcTemplate jdbc;
    @Autowired JsonMapper json;
    @Autowired MutableClock clock;
    @Autowired FakePaymentGateway pg;
    @Autowired OrderPlacementService placement;
    @Autowired OrderCancelService cancel;
    @Autowired PaymentService payments;
    @Autowired LedgerRecorder ledger;
    @Autowired ReconciliationService reconciliation;
    @Autowired DailySettlementService settlement;
    @Autowired ConsistencyChecker checker;

    Fixtures fx;
    long dropId;

    @BeforeEach
    void setUp() {
        DatabaseCleaner.clean(jdbc);
        pg.reset();
        clock.set(TestClockConfig.BASE_TIME);
        fx = new Fixtures(jdbc, TestClockConfig.BASE_TIME);
        dropId = fx.drop(fx.product(fx.seller(), PRICE), 10, 1, "OPEN", TestClockConfig.BASE_TIME.minusSeconds(1));
    }

    @Test
    void 결제_환불_거절이_섞여도_셋이_같으면_어긋남_0건() {
        long paid = paidOrder();
        long refunded = paidOrder();
        cancel.cancel(memberOf(refunded), refunded);
        long declined = order();
        pg.script(FakePaymentGateway.Fault.DECLINE);
        tryConfirm(declined);
        feedLedger();

        DayRun run = nextDayReconcile();

        assertThat(run.mismatches()).isEmpty();
        assertThat(run.ordersChecked()).isEqualTo(3);
        assertThat(run.pgTransactions()).isEqualTo(3);           // 승인 2, 취소 1
        assertThat(jdbc.queryForObject("SELECT mismatch_count FROM reconciliation_run WHERE id = ?", Integer.class,
                run.runId())).isZero();
        assertThat(checker.checkPg()).isEmpty();
        assertThat(List.of(paid, refunded, declined)).hasSize(3);
    }

    @Test
    void PG에만_있는_승인은_결제_테이블_누락() {
        paidOrder();
        feedLedger();
        pg.recordTransaction(new PgTransaction(987_654, "pk-ghost", PgTransaction.Type.APPROVAL, 5_000, clock.instant()));

        assertThat(nextDayReconcile().mismatches())
                .containsExactly(new Mismatch(987_654, Type.MISSING_IN_PAYMENTS, "payment none, pg APPROVED"));
    }

    @Test
    void PG에서만_취소된_결제는_상태_다름() {
        long orderId = paidOrder();
        feedLedger();
        pg.cancelAtPg(orderId);          // 판매자 관리자 화면에서 취소한 경우. 웹훅은 이것을 고치지 않고 MISMATCH로 남긴다 (ADR-018)

        assertThat(nextDayReconcile().mismatches()).extracting(Mismatch::orderId, Mismatch::type)
                .containsExactly(org.assertj.core.groups.Tuple.tuple(orderId, Type.STATUS_DIFF));
    }

    @Test
    void 원장에_없는_결제_완료는_원장_누락() {
        long fed = paidOrder();
        feedLedger();
        long notFed = paidOrder();       // 이벤트가 DLT에 빠졌다고 치고 원장에 넣지 않는다

        List<Mismatch> mismatches = nextDayReconcile().mismatches();

        assertThat(mismatches).extracting(Mismatch::orderId, Mismatch::type)
                .containsExactly(org.assertj.core.groups.Tuple.tuple(notFed, Type.MISSING_IN_LEDGER));
        assertThat(fed).isNotEqualTo(notFed);
    }

    @Test
    void 금액이_다르면_금액_다름() {
        long orderId = paidOrder();
        feedLedger();
        jdbc.update("UPDATE payment SET amount = amount - 1 WHERE order_id = ?", orderId);

        assertThat(nextDayReconcile().mismatches()).extracting(Mismatch::type).containsExactly(Type.AMOUNT_DIFF);
    }

    @Test
    void 결과_모르는_결제가_유예_뒤에도_남아_있으면_STUCK_체커는_건너뛴다() {
        long orderId = order();
        pg.script(FakePaymentGateway.Fault.LOSE_RESPONSE);   // PG는 승인했는데 응답이 사라짐 → 결제 UNKNOWN
        tryConfirm(orderId);

        assertThat(checker.checkPg()).isEmpty();             // 복구 작업이 아직 돌 수 있는 상태: 체커는 보지 않는다
        assertThat(nextDayReconcile().mismatches()).extracting(Mismatch::orderId, Mismatch::type)
                .containsExactly(org.assertj.core.groups.Tuple.tuple(orderId, Type.STUCK_UNKNOWN));
    }

    @Test
    void 유예_시간_안에_움직인_주문은_대사하지_않는다() {
        paidOrder();                      // 원장 반영 전 (소비자가 따라잡는 중)
        var from = DAY.atStartOfDay(LedgerRecorder.BUSINESS_ZONE).toInstant();

        clock.advance(Duration.ofMinutes(4));
        assertThat(reconciliation.findMismatches(from, from.plus(Duration.ofDays(1)), Duration.ofMinutes(5)).ordersChecked())
                .isZero();
        clock.advance(Duration.ofMinutes(2));
        assertThat(reconciliation.findMismatches(from, from.plus(Duration.ofDays(1)), Duration.ofMinutes(5)).mismatches())
                .extracting(Mismatch::type).containsExactly(Type.MISSING_IN_LEDGER);
    }

    @Test
    void 닫힌_날에_원장이_늘면_정산_규칙이_잡는다() {
        paidOrder();
        feedLedger();
        clock.advance(Duration.ofDays(1));
        settlement.close(DAY);
        assertThat(checker.checkSettlement()).isEmpty();

        long sellerId = jdbc.queryForObject("SELECT seller_id FROM settlement_entry LIMIT 1", Long.class);
        jdbc.update("""
                INSERT INTO settlement_entry (event_id, order_id, seller_id, entry_type, gross_amount, fee_amount, payout_amount,
                                              fee_rate_bps, occurred_at, business_date, created_at)
                VALUES (?, 424242, ?, 'SALE', 1000, 100, 900, 1000, ?, ?, ?)""",
                UUID.randomUUID().toString(), sellerId, Timestamp.from(TestClockConfig.BASE_TIME), Date.valueOf(DAY),
                Timestamp.from(clock.instant()));

        assertThat(checker.checkSettlement()).singleElement()
                .satisfies(v -> assertThat(v.detail()).contains("ledger entries=2").contains("settled entries=1"));
    }

    // --- 흐름 ---

    private long order() {
        long member = fx.member();
        return placement.place(member, dropId, 1, "k-" + member).orderId();
    }

    private long paidOrder() {
        long orderId = order();
        payments.confirm(memberOf(orderId), orderId, "pk-" + orderId, PRICE);
        return orderId;
    }

    private void tryConfirm(long orderId) {
        try {
            payments.confirm(memberOf(orderId), orderId, "pk-" + orderId, PRICE);
        } catch (RuntimeException expected) {
            // 거절·결과 모름
        }
    }

    private long memberOf(long orderId) {
        return jdbc.queryForObject("SELECT member_id FROM orders WHERE id = ?", Long.class, orderId);
    }

    private DayRun nextDayReconcile() {
        clock.advance(Duration.ofDays(1));
        return reconciliation.reconcile(DAY);
    }

    /** 아웃박스 이벤트를 기록 순서대로 원장에 넣는다 (릴레이·소비자가 하는 일). */
    private void feedLedger() {
        jdbc.query("SELECT event_id, aggregate_type, aggregate_id, event_type, payload, occurred_at FROM outbox_event ORDER BY id",
                rs -> {
                    ObjectNode node = json.createObjectNode();
                    node.put("eventId", rs.getString(1));
                    node.put("aggregateType", rs.getString(2));
                    node.put("aggregateId", rs.getLong(3));
                    node.put("eventType", rs.getString(4));
                    node.set("payload", json.readTree(rs.getString(5)));
                    node.put("occurredAt", rs.getTimestamp(6).toInstant().toString());
                    ledger.record(json.writeValueAsString(node));
                });
    }
}
