package com.cutline.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.cutline.consistency.ConsistencyChecker;
import com.cutline.order.OrderPlacementService;
import com.cutline.payment.pg.FakePaymentGateway;
import com.cutline.payment.pg.FakePaymentGateway.Outage;
import com.cutline.payment.pg.PgCircuit;
import com.cutline.queue.QueueService;
import com.cutline.support.DatabaseCleaner;
import com.cutline.support.Fixtures;
import com.cutline.support.IntegrationTest;
import com.cutline.support.MutableClock;
import com.cutline.support.TestClockConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreaker.State;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

/**
 * 3단계 7일차: 승인 서킷 브레이커와 대기열 입장 멈춤 (설계 3-1, ADR-017).
 * 서킷은 최근 4번 중 절반이 응답 없음이면 열리고, 10초(테스트 시계) 뒤 결제 2건으로 시험한다.
 */
@IntegrationTest
@TestPropertySource(properties = {
        "cutline.pg.circuit.enabled=true",
        "cutline.pg.circuit.window=4",
        "cutline.pg.circuit.minimum-calls=4",
        "cutline.pg.circuit.failure-rate=50",
        "cutline.pg.circuit.open-for=PT10S",
        "cutline.pg.circuit.trial-calls=2",
        "cutline.pg.policy.connect-timeout=PT0.05S",
        "cutline.pg.policy.approve-timeout=PT0.3S",
        "cutline.pg.policy.inquire-timeout=PT0.2S",
        "cutline.pg.policy.cancel-timeout=PT0.3S",
        "cutline.pg.policy.retry.initial-backoff=PT0.01S",
        "cutline.pg.policy.retry.max-backoff=PT0.05S"})
class PgCircuitTest {

    static final long PRICE = 219_000;
    static final String PAUSE_KEY = "pg:circuit-open";
    /** 열림 시간(10초)이 "지난" 시각. 정확히 10초 뒤는 아직 열림이다. */
    static final Duration OPEN_FOR = Duration.ofSeconds(10).plusMillis(1);

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired StringRedisTemplate redis;
    @Autowired MutableClock clock;
    @Autowired FakePaymentGateway pg;
    @Autowired PgCircuit circuit;
    @Autowired OrderPlacementService placement;
    @Autowired PaymentReconciler reconciler;
    @Autowired QueueService queue;
    @Autowired ConsistencyChecker checker;

    Fixtures fx;
    long dropId;

    @BeforeEach
    void setUp() {
        DatabaseCleaner.clean(jdbc);
        pg.reset();
        circuit.reset();
        redis.delete(PAUSE_KEY);
        redis.delete("queue:active");
        clock.set(TestClockConfig.BASE_TIME);
        fx = new Fixtures(jdbc, TestClockConfig.BASE_TIME);
        dropId = fx.openDrop(PRICE, 50, 1);
    }

    @AfterEach
    void recoversConsistently() {
        pg.reset();
        circuit.reset();
        redis.delete(PAUSE_KEY);
        reconciler.reconcile();
        assertThat(checker.check()).isEmpty();
    }

    @Test
    void 연결_거부가_쌓이면_서킷이_열리고_그_뒤_결제는_PG를_부르지_않고_결제_행도_만들지_않는다() throws Exception {
        List<long[]> buyers = buyers(5);
        pg.setOutage(Outage.REFUSE);
        for (int i = 0; i < 4; i++) {
            confirm(buyers.get(i)).andExpect(status().isServiceUnavailable());
        }
        assertThat(circuit.state()).isEqualTo(State.OPEN);
        assertThat(pg.approveCalls()).isEqualTo(4);

        long[] late = buyers.get(4);
        long started = System.nanoTime();
        confirm(late).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("PAYMENT_UNAVAILABLE"));
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofMillis(100));
        assertThat(pg.approveCalls()).as("열린 동안은 PG를 부르지 않는다").isEqualTo(4);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM payment WHERE order_id = ?", Long.class, late[1]))
                .as("결제 행을 만들지 않으므로 닫힌 뒤 그대로 다시 결제할 수 있다").isZero();
    }

    @Test
    void 응답_시간_초과도_실패로_세어_서킷을_연다() throws Exception {
        List<long[]> buyers = buyers(4);
        pg.setOutage(Outage.HANG);
        for (long[] b : buyers) {
            confirm(b).andExpect(status().isAccepted()); // 결과를 모름 → UNKNOWN
        }
        assertThat(circuit.state()).isEqualTo(State.OPEN);
    }

    @Test
    void 거절은_PG가_정상으로_답한_것이라_서킷을_열지_않는다() throws Exception {
        List<long[]> buyers = buyers(4);
        for (int i = 0; i < 4; i++) {
            pg.script(FakePaymentGateway.Fault.DECLINE);
        }
        for (long[] b : buyers) {
            confirm(b).andExpect(status().isUnprocessableContent());
        }
        assertThat(circuit.state()).isEqualTo(State.CLOSED);
    }

    @Test
    void 열린_뒤_시간이_지나면_다음_결제로_시험하고_성공하면_닫힌다() throws Exception {
        List<long[]> buyers = buyers(4);
        pg.setOutage(Outage.REFUSE);
        for (long[] b : buyers) {
            confirm(b).andExpect(status().isServiceUnavailable());
        }
        pg.setOutage(Outage.NONE);

        clock.advance(Duration.ofSeconds(5));
        confirm(buyers.get(0), "pk-retry-0").andExpect(status().isServiceUnavailable()); // 아직 열림
        clock.advance(Duration.ofSeconds(6));
        confirm(buyers.get(0), "pk-retry-0").andExpect(status().isOk()); // 시험 1
        assertThat(circuit.state()).isEqualTo(State.HALF_OPEN);
        confirm(buyers.get(1), "pk-retry-1").andExpect(status().isOk()); // 시험 2
        assertThat(circuit.state()).isEqualTo(State.CLOSED);
    }

    @Test
    void 시험_결제가_실패하면_다시_열린다() throws Exception {
        List<long[]> buyers = buyers(4);
        pg.setOutage(Outage.REFUSE);
        for (long[] b : buyers) {
            confirm(b).andExpect(status().isServiceUnavailable());
        }
        clock.advance(OPEN_FOR);
        confirm(buyers.get(0), "pk-retry-0").andExpect(status().isServiceUnavailable());
        confirm(buyers.get(1), "pk-retry-1").andExpect(status().isServiceUnavailable());
        assertThat(circuit.state()).isEqualTo(State.OPEN);
        assertThat(pg.approveCalls()).isEqualTo(6);
    }

    @Test
    void 주문_검증에서_막힌_결제는_시험_자리를_차지하지_않는다() throws Exception {
        List<long[]> buyers = buyers(4);
        pg.setOutage(Outage.REFUSE);
        for (long[] b : buyers) {
            confirm(b).andExpect(status().isServiceUnavailable());
        }
        pg.setOutage(Outage.NONE);
        clock.advance(OPEN_FOR);

        // 남의 주문 결제 시도 → 404. PG를 부르지 않았으므로 시험 자리를 돌려줘야 한다
        long[] wrong = {buyers.get(1)[0], buyers.get(0)[1]};
        confirm(wrong, "pk-wrong").andExpect(status().isNotFound());
        confirm(wrong, "pk-wrong").andExpect(status().isNotFound());
        confirm(buyers.get(0), "pk-retry-0").andExpect(status().isOk());
        confirm(buyers.get(1), "pk-retry-1").andExpect(status().isOk());
        assertThat(circuit.state()).isEqualTo(State.CLOSED);
    }

    @Test
    void 서킷이_열리면_대기열_입장이_멈추고_닫히면_밀린_시간만큼_몰아_들이지_않고_다시_연다() throws Exception {
        long queueDrop = fx.openDrop(PRICE, 1000, 1);
        List<Long> waiting = fx.members(300);
        for (Long m : waiting) {
            mvc.perform(post("/api/drops/{id}/queue", queueDrop).header("X-Member-Id", m));
        }
        queue.admitTick();
        clock.advance(Duration.ofMillis(100));
        assertThat(queue.admitTick()).isEqualTo(20);

        List<long[]> buyers = buyers(4);
        pg.setOutage(Outage.REFUSE);
        for (long[] b : buyers) {
            confirm(b).andExpect(status().isServiceUnavailable());
        }
        assertThat(redis.hasKey(PAUSE_KEY)).isTrue();
        assertThat(redis.getExpire(PAUSE_KEY)).as("신호는 열림 시간 뒤 저절로 사라진다").isBetween(1L, 10L);

        for (int i = 0; i < 30; i++) { // 서킷이 열린 3초 동안 입장 0
            clock.advance(Duration.ofMillis(100));
            assertThat(queue.admitTick()).isZero();
        }
        mvc.perform(get("/api/drops/{id}/queue/me", queueDrop).header("X-Member-Id", waiting.get(100)))
                .andExpect(jsonPath("$.state").value("PAUSED"))
                .andExpect(jsonPath("$.ahead").value(80))
                .andExpect(jsonPath("$.estimatedWaitSeconds").doesNotExist());

        pg.setOutage(Outage.NONE);
        clock.advance(OPEN_FOR);
        assertThat(queue.admitTick()).as("열린 동안 스케줄러는 계속 돈다").isZero();
        confirm(buyers.get(0), "pk-retry-0").andExpect(status().isOk());
        confirm(buyers.get(1), "pk-retry-1").andExpect(status().isOk());
        assertThat(circuit.state()).isEqualTo(State.CLOSED);
        assertThat(redis.hasKey(PAUSE_KEY)).isFalse();

        assertThat(queue.admitTick()).as("멈춘 동안의 시간을 몰아 들이지 않는다").isZero();
        clock.advance(Duration.ofMillis(100));
        assertThat(queue.admitTick()).isEqualTo(20);
        mvc.perform(get("/api/drops/{id}/queue/me", queueDrop).header("X-Member-Id", waiting.get(100)))
                .andExpect(jsonPath("$.state").value("WAITING"));
    }

    @Test
    void 결제가_들어오지_않아도_신호가_만료되면_입장이_다시_열린다() throws Exception {
        long queueDrop = fx.openDrop(PRICE, 1000, 1);
        for (Long m : fx.members(50)) {
            mvc.perform(post("/api/drops/{id}/queue", queueDrop).header("X-Member-Id", m));
        }
        queue.admitTick();
        List<long[]> buyers = buyers(4);
        pg.setOutage(Outage.REFUSE);
        for (long[] b : buyers) {
            confirm(b).andExpect(status().isServiceUnavailable());
        }
        clock.advance(Duration.ofMillis(100));
        assertThat(queue.admitTick()).isZero();

        // 서킷은 결제가 와야 시험 호출을 한다. 입장이 멈춰 결제가 오지 않는 교착을 신호의 만료 시간이 푼다.
        redis.expire(PAUSE_KEY, Duration.ofMillis(1));
        Thread.sleep(20);
        queue.admitTick();
        clock.advance(Duration.ofMillis(100));
        assertThat(queue.admitTick()).isEqualTo(20);
    }

    // ---- helpers ----

    /** {memberId, orderId} */
    private List<long[]> buyers(int n) {
        List<long[]> out = new ArrayList<>();
        for (long m : fx.members(n)) {
            out.add(new long[] {m, placement.place(m, dropId, 1, "k-" + m).orderId()});
        }
        return out;
    }

    private ResultActions confirm(long[] buyer) throws Exception {
        return confirm(buyer, "pk-" + buyer[1]);
    }

    private ResultActions confirm(long[] buyer, String paymentKey) throws Exception {
        return mvc.perform(post("/api/orders/{id}/payments", buyer[1])
                .header("X-Member-Id", buyer[0])
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"paymentKey\":\"" + paymentKey + "\",\"amount\":" + PRICE + "}"));
    }
}
