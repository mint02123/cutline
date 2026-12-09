package com.cutline.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.cutline.consistency.ConsistencyChecker;
import com.cutline.order.OrderExpiryService;
import com.cutline.order.OrderPlacementService;
import com.cutline.payment.pg.FakePaymentGateway;
import com.cutline.payment.pg.FakePaymentGateway.Outage;
import com.cutline.payment.pg.PgLatency;
import com.cutline.support.DatabaseCleaner;
import com.cutline.support.Fixtures;
import com.cutline.support.IntegrationTest;
import com.cutline.support.MutableClock;
import com.cutline.support.TestClockConfig;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

/**
 * 3단계 6일차: PG가 느리거나 죽었을 때의 호출별 정책 (설계 3-1, ADR-016). 시간 초과는 운영값(10초·3초)을 줄여 같은 비율로 잰다.
 * 끝날 때마다 PG를 되살리고 복구 작업을 돌린 뒤 정합성 체커가 깨끗해야 한다 ("늦게 반영"은 괜찮고 "틀리게 반영"은 안 된다).
 */
@IntegrationTest
@TestPropertySource(properties = {
        "cutline.pg.policy.connect-timeout=PT0.05S",
        "cutline.pg.policy.approve-timeout=PT0.3S",
        "cutline.pg.policy.inquire-timeout=PT0.2S",
        "cutline.pg.policy.cancel-timeout=PT0.3S",
        "cutline.pg.policy.retry.initial-backoff=PT0.01S",
        "cutline.pg.policy.retry.max-backoff=PT0.05S"})
class PgResilienceTest {

    static final long PRICE = 219_000;

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired MutableClock clock;
    @Autowired FakePaymentGateway pg;
    @Autowired OrderPlacementService placement;
    @Autowired PaymentService payments;
    @Autowired PaymentReconciler reconciler;
    @Autowired OrderExpiryService expiry;
    @Autowired ConsistencyChecker checker;

    Fixtures fx;
    long dropId;

    @BeforeEach
    void setUp() {
        DatabaseCleaner.clean(jdbc);
        pg.reset();
        clock.set(TestClockConfig.BASE_TIME);
        fx = new Fixtures(jdbc, TestClockConfig.BASE_TIME);
        dropId = fx.openDrop(PRICE, 10, 1);
    }

    @AfterEach
    void recoversConsistently() {
        pg.reset();
        reconciler.reconcile();
        assertThat(checker.check()).isEmpty();
    }

    @Test
    void 승인이_응답_시간_초과보다_느리면_UNKNOWN이고_PG는_처리했으므로_복구_작업이_PAID로_확정한다() throws Exception {
        long member = fx.member();
        long orderId = order(member);
        pg.setLatency(PgLatency.fixed(500));

        long started = System.nanoTime();
        confirm(member, orderId).andExpect(status().isAccepted()).andExpect(jsonPath("$.paymentStatus").value("UNKNOWN"));
        long tookMs = (System.nanoTime() - started) / 1_000_000;

        assertThat(tookMs).as("응답 시간 초과(0.3초)에서 끊는다, 0.5초를 다 기다리지 않는다").isBetween(250L, 480L);
        assertThat(pg.approveCalls()).as("승인은 재시도하지 않는다").isEqualTo(1);
        assertThat(pg.chargeCount(orderId)).isEqualTo(1);

        pg.setLatency(PgLatency.NONE);
        reconciler.reconcile();
        assertThat(states(orderId)).containsExactly("PAID", "APPROVED");
    }

    @Test
    void PG가_연결을_거부하면_바로_503이고_결제는_실패로_끝나_다시_결제할_수_있다() throws Exception {
        long member = fx.member();
        long orderId = order(member);
        pg.setOutage(Outage.REFUSE);

        long started = System.nanoTime();
        confirm(member, orderId).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("PAYMENT_UNAVAILABLE"));
        assertThat((System.nanoTime() - started) / 1_000_000).isLessThan(200);
        assertThat(states(orderId)).containsExactly("PENDING_PAYMENT", "FAILED");
        assertThat(pg.chargeCount(orderId)).isZero();

        pg.setOutage(Outage.NONE);
        confirm(member, orderId, "pk-again").andExpect(status().isOk());
        assertThat(states(orderId)).containsExactly("PAID", "APPROVED");
    }

    @Test
    void PG가_응답하지_않으면_시간_초과_뒤_UNKNOWN_되살아난_뒤_조회하면_돈이_안_나갔으므로_FAILED() throws Exception {
        long member = fx.member();
        long orderId = order(member);
        pg.setOutage(Outage.HANG);

        confirm(member, orderId).andExpect(status().isAccepted());
        assertThat(pg.chargeCount(orderId)).isZero();

        // 죽어 있는 동안 복구 작업: 조회를 3번 시도하고 포기, 결제는 UNKNOWN 그대로 (실패로 단정하지 않는다)
        PaymentReconciler.Report whileDown = reconciler.reconcile();
        assertThat(whileDown.stillUnknown()).isEqualTo(1);
        assertThat(pg.inquiryCalls()).isEqualTo(3);
        assertThat(states(orderId)).containsExactly("PENDING_PAYMENT", "UNKNOWN");

        pg.setOutage(Outage.NONE);
        reconciler.reconcile();
        assertThat(states(orderId)).containsExactly("PENDING_PAYMENT", "FAILED");
    }

    @Test
    void 조회가_두_번_시간_초과여도_한_주기_안에서_재시도로_확정한다() throws Exception {
        long member = fx.member();
        long orderId = order(member);
        pg.script(FakePaymentGateway.Fault.LOSE_RESPONSE);
        confirm(member, orderId).andExpect(status().isAccepted());
        pg.failNextInquiries(2);

        PaymentReconciler.Report report = reconciler.reconcile();

        assertThat(report.resolved()).isEqualTo(1);
        assertThat(pg.inquiryCalls()).isEqualTo(3);
        assertThat(states(orderId)).containsExactly("PAID", "APPROVED");
    }

    @Test
    void 보상_취소가_두_번_실패해도_같은_멱등_키로_다시_보내_한_번에_끝낸다() throws Exception {
        long member = fx.member();
        long orderId = order(member);
        pg.beforeApprove(id -> { // 승인 도중 주문 보류 시간이 끝나 만료된다 -> 승인 후 보상 취소
            clock.advance(Duration.ofMinutes(10));
            expiry.expireDue();
        });
        pg.failNextCancels(2);

        confirm(member, orderId).andExpect(status().isConflict());

        assertThat(pg.cancelCalls()).as("실패 2번 + 성공 1번, 모두 같은 요청").isEqualTo(3);
        assertThat(pg.isCanceled(orderId)).isTrue();
        assertThat(states(orderId)).containsExactly("EXPIRED", "CANCELED");
    }

    @Test
    void PG가_죽어_있으면_복구_작업은_연달아_3건_실패한_뒤_그_주기를_멈춘다() throws Exception {
        List<Long> members = fx.members(6);
        List<Long> orders = new ArrayList<>();
        for (long member : members) {
            long orderId = order(member);
            orders.add(orderId);
            pg.script(FakePaymentGateway.Fault.TIMEOUT);
            confirm(member, orderId).andExpect(status().isAccepted());
        }
        pg.setOutage(Outage.HANG);

        PaymentReconciler.Report report = reconciler.reconcile();

        assertThat(pg.inquiryCalls()).as("3건 x 3번 시도에서 멈춤, 6건 x 3번이 아님").isEqualTo(9);
        assertThat(report.stillUnknown()).isEqualTo(6);
        assertThat(report.resolved()).isZero();
    }

    // ---- helpers ----

    private long order(long member) {
        return placement.place(member, dropId, 1, "k-" + member).orderId();
    }

    private ResultActions confirm(long member, long orderId) throws Exception {
        return confirm(member, orderId, "pk-" + orderId);
    }

    private ResultActions confirm(long member, long orderId, String paymentKey) throws Exception {
        return mvc.perform(post("/api/orders/{id}/payments", orderId)
                .header("X-Member-Id", member)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"paymentKey\":\"" + paymentKey + "\",\"amount\":" + PRICE + "}"));
    }

    private List<String> states(long orderId) {
        return jdbc.queryForObject("""
                SELECT o.status, p.status FROM orders o JOIN payment p ON p.order_id = o.id WHERE o.id = ?""",
                (rs, i) -> List.of(rs.getString(1), rs.getString(2)), orderId);
    }
}
