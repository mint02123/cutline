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
import com.cutline.payment.pg.PgCircuitProber;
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
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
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
 * 3단계 7·8일차: 승인 서킷 브레이커와 대기열 입장 멈춤 (설계 3-1, ADR-017).
 * 서킷은 최근 4번 중 절반이 응답 없음이면, 또는 0.1초 넘게 진행 중인 승인이 2건이면 열린다.
 * 10초(테스트 시계) 뒤 탐침이 PG 조회 2번으로 시험한다. 스케줄러가 꺼져 있으므로 테스트가 탐침을 직접 돌린다.
 */
@IntegrationTest
@TestPropertySource(properties = {
        "cutline.pg.circuit.enabled=true",
        "cutline.pg.circuit.window=4",
        "cutline.pg.circuit.minimum-calls=4",
        "cutline.pg.circuit.failure-rate=50",
        "cutline.pg.circuit.open-for=PT10S",
        "cutline.pg.circuit.trial-calls=2",
        "cutline.pg.circuit.stall-after=PT0.1S",
        "cutline.pg.circuit.stall-calls=2",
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
    @Autowired PgCircuitProber prober;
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
    void 응답_없는_승인이_여러_건_밀리면_시간_초과를_기다리지_않고_연다() throws Exception {
        List<long[]> buyers = buyers(3);
        pg.setOutage(Outage.HANG); // 승인 시간 초과 0.3초
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> a = pool.submit(() -> confirm(buyers.get(0)).andReturn());
            Future<?> b = pool.submit(() -> confirm(buyers.get(1)).andReturn());
            Thread.sleep(150); // 두 승인이 0.1초 넘게 진행 중

            long started = System.nanoTime();
            confirm(buyers.get(2)).andExpect(status().isServiceUnavailable());
            assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofMillis(100));
            assertThat(circuit.state()).isEqualTo(State.OPEN);
            assertThat(pg.approveCalls()).as("세 번째 결제는 PG를 부르지 않았다").isEqualTo(2);
            a.get();
            b.get();
        } finally {
            pool.shutdown();
        }
    }

    @Test
    void 새_결제가_없어도_탐침이_밀린_승인을_보고_연다() throws Exception {
        List<long[]> buyers = buyers(2);
        pg.setOutage(Outage.HANG);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> a = pool.submit(() -> confirm(buyers.get(0)).andReturn());
            Future<?> b = pool.submit(() -> confirm(buyers.get(1)).andReturn());
            Thread.sleep(150);
            assertThat(prober.probeOnce()).as("열림 시간 전이라 시험은 아직").isZero();
            assertThat(circuit.state()).isEqualTo(State.OPEN);
            assertThat(redis.hasKey(PAUSE_KEY)).isTrue();
            a.get();
            b.get();
        } finally {
            pool.shutdown();
        }
    }

    @Test
    void 사람의_결제로는_시험하지_않고_탐침이_PG_조회로_시험해_닫는다() throws Exception {
        List<long[]> buyers = buyers(4);
        pg.setOutage(Outage.REFUSE);
        for (long[] b : buyers) {
            confirm(b).andExpect(status().isServiceUnavailable());
        }
        pg.setOutage(Outage.NONE);

        clock.advance(Duration.ofSeconds(5));
        assertThat(prober.probeOnce()).as("열림 시간 전").isZero();
        clock.advance(Duration.ofSeconds(6));
        confirm(buyers.get(0), "pk-retry-0").andExpect(status().isServiceUnavailable()); // 열림 시간이 지나도 사람은 시험하지 않는다
        assertThat(pg.approveCalls()).isEqualTo(4);

        assertThat(prober.probeOnce()).isEqualTo(2);
        assertThat(circuit.state()).isEqualTo(State.CLOSED);
        assertThat(pg.inquiryCalls()).as("시험은 조회 2번").isEqualTo(2);
        confirm(buyers.get(0), "pk-retry-0").andExpect(status().isOk());
    }

    @Test
    void 탐침_시험이_실패하면_남은_시험을_기다리지_않고_다시_연다() throws Exception {
        List<long[]> buyers = buyers(4);
        pg.setOutage(Outage.REFUSE);
        for (long[] b : buyers) {
            confirm(b).andExpect(status().isServiceUnavailable());
        }
        clock.advance(OPEN_FOR);
        assertThat(prober.probeOnce()).isEqualTo(1);
        assertThat(circuit.state()).isEqualTo(State.OPEN);
        assertThat(pg.approveCalls()).as("사람의 승인은 더 보내지 않았다").isEqualTo(4);

        clock.advance(Duration.ofSeconds(5));
        assertThat(prober.probeOnce()).as("다시 열린 뒤 열림 시간을 처음부터 센다").isZero();
    }

    @Test
    void 열린_동안_탐침이_입장_멈춤_신호를_다시_적는다() throws Exception {
        List<long[]> buyers = buyers(4);
        pg.setOutage(Outage.REFUSE);
        for (long[] b : buyers) {
            confirm(b).andExpect(status().isServiceUnavailable());
        }
        redis.expire(PAUSE_KEY, Duration.ofSeconds(1));
        prober.probeOnce();
        assertThat(redis.getExpire(PAUSE_KEY)).isGreaterThan(5L);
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
        prober.probeOnce();
        assertThat(circuit.state()).isEqualTo(State.CLOSED);
        assertThat(redis.hasKey(PAUSE_KEY)).isFalse();

        assertThat(queue.admitTick()).as("멈춘 동안의 시간을 몰아 들이지 않는다").isZero();
        clock.advance(Duration.ofMillis(100));
        assertThat(queue.admitTick()).isEqualTo(20);
        mvc.perform(get("/api/drops/{id}/queue/me", queueDrop).header("X-Member-Id", waiting.get(100)))
                .andExpect(jsonPath("$.state").value("WAITING"));
    }

    @Test
    void 신호를_다시_적을_서버가_죽으면_만료로_입장이_다시_열린다() throws Exception {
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

        // 열린 동안은 탐침이 신호를 다시 적는다. 그 서버가 죽으면 아무도 다시 적지 않으므로 만료로 사라진다.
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
