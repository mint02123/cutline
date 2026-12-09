package com.cutline.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.cutline.common.error.CutlineException;
import com.cutline.consistency.ConsistencyChecker;
import com.cutline.order.OrderCancelService;
import com.cutline.order.OrderExpiryService;
import com.cutline.order.OrderPlacementService;
import com.cutline.payment.PaymentReconciler;
import com.cutline.payment.PaymentService;
import com.cutline.payment.pg.FakePaymentGateway;
import com.cutline.payment.pg.FakePaymentGateway.Fault;
import com.cutline.support.DatabaseCleaner;
import com.cutline.support.Fixtures;
import com.cutline.support.IntegrationTest;
import com.cutline.support.MutableClock;
import com.cutline.support.TestClockConfig;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.IllegalTransactionStateException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 3단계 2일차: 주문의 상태 전이마다 아웃박스 이벤트가 같은 트랜잭션 안에서 정확히 한 번 기록된다 (설계 3-2).
 * 롤백되면 이벤트도 없다. 끝날 때마다 정합성 체커(order_events_recorded 포함)를 돌린다.
 */
@IntegrationTest
class OutboxRecordingTest {

    static final long PRICE = 219_000;

    @Autowired JdbcTemplate jdbc;
    @Autowired JsonMapper json;
    @Autowired MutableClock clock;
    @Autowired FakePaymentGateway pg;
    @Autowired OrderPlacementService placement;
    @Autowired OrderCancelService cancel;
    @Autowired OrderExpiryService expiry;
    @Autowired PaymentService payments;
    @Autowired OutboxWriter outbox;
    @Autowired ConsistencyChecker checker;
    @Autowired PaymentReconciler reconciler;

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
    }

    @Test
    void 주문을_만들면_OrderPlaced_1건이_판매자와_금액을_담아_남는다() {
        long orderId = placement.place(member, dropId, 1, "k-1").orderId();

        assertThat(types(orderId)).containsExactly("OrderPlaced");
        JsonNode payload = payload(orderId, "OrderPlaced");
        assertThat(payload.get("sellerId").asLong()).isEqualTo(sellerId);
        assertThat(payload.get("dropId").asLong()).isEqualTo(dropId);
        assertThat(payload.get("amount").asLong()).isEqualTo(PRICE);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM outbox_event WHERE published_at IS NULL", Integer.class))
                .as("릴레이가 아직 없으므로 발행 전").isEqualTo(1);
    }

    @Test
    void 같은_멱등_키로_다시_보내도_이벤트는_1건() {
        long orderId = placement.place(member, dropId, 1, "k-1").orderId();
        placement.place(member, dropId, 1, "k-1");

        assertThat(types(orderId)).containsExactly("OrderPlaced");
    }

    @Test
    void 주문이_실패해_롤백되면_이벤트도_남지_않는다() {
        placement.place(member, dropId, 1, "k-1");
        long other = new Fixtures(jdbc, TestClockConfig.BASE_TIME).member();

        assertThatThrownBy(() -> placement.place(other, dropId, 1, "k-2")).isInstanceOf(CutlineException.class);

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM outbox_event", Integer.class)).isEqualTo(1);
    }

    @Test
    void 결제하면_OrderPaid_결제_후_취소하면_OrderRefunded와_PG_취소_완료_PaymentCanceled() {
        long orderId = placement.place(member, dropId, 1, "k-1").orderId();
        payments.confirm(member, orderId, "pk-1", PRICE);
        assertThat(payload(orderId, "OrderPaid").get("paymentKey").asString()).isEqualTo("pk-1");

        cancel.cancel(member, orderId);

        assertThat(types(orderId)).containsExactly("OrderPlaced", "OrderPaid", "OrderRefunded", "PaymentCanceled");
    }

    @Test
    void 결제_전_취소는_OrderCanceled_한_번_다시_취소해도_그대로() {
        long orderId = placement.place(member, dropId, 1, "k-1").orderId();

        cancel.cancel(member, orderId);
        cancel.cancel(member, orderId);

        assertThat(types(orderId)).containsExactly("OrderPlaced", "OrderCanceled");
    }

    @Test
    void 점유_시간이_지나면_OrderExpired_만료를_두_번_돌려도_1건() {
        long orderId = placement.place(member, dropId, 1, "k-1").orderId();
        clock.advance(Duration.ofMinutes(11));

        expiry.expireDue();
        expiry.expireDue();

        assertThat(types(orderId)).containsExactly("OrderPlaced", "OrderExpired");
    }

    @Test
    void 승인_도중_만료되어_보상_취소된_결제는_OrderPaid_없이_PaymentCanceled만() {
        long orderId = placement.place(member, dropId, 1, "k-1").orderId();
        pg.beforeApprove(id -> {
            clock.advance(Duration.ofMinutes(11));
            expiry.expireDue();
        });

        assertThatThrownBy(() -> payments.confirm(member, orderId, "pk-1", PRICE)).isInstanceOf(CutlineException.class);

        assertThat(types(orderId)).containsExactly("OrderPlaced", "OrderExpired", "PaymentCanceled");
    }

    @Test
    void 승인_응답이_사라져도_복구_작업이_확정할_때_OrderPaid가_한_번_남는다() {
        long orderId = placement.place(member, dropId, 1, "k-1").orderId();
        pg.script(Fault.LOSE_RESPONSE);
        payments.confirm(member, orderId, "pk-1", PRICE);
        assertThat(types(orderId)).containsExactly("OrderPlaced");

        reconciler.reconcile();
        reconciler.reconcile();

        assertThat(types(orderId)).containsExactly("OrderPlaced", "OrderPaid");
    }

    @Test
    void 트랜잭션_밖에서는_기록할_수_없다() {
        assertThatThrownBy(() -> outbox.orderEvent(1L, "OrderPlaced", Map.of()))
                .isInstanceOf(IllegalTransactionStateException.class);
    }

    private List<String> types(long orderId) {
        return jdbc.queryForList("""
                SELECT event_type FROM outbox_event WHERE aggregate_type = 'order' AND aggregate_id = ? ORDER BY id""",
                String.class, orderId);
    }

    private JsonNode payload(long orderId, String type) {
        return json.readTree(jdbc.queryForObject("""
                SELECT payload FROM outbox_event WHERE aggregate_id = ? AND event_type = ?""",
                String.class, orderId, type));
    }
}
