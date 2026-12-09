package com.cutline.payment.pg;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig.SlidingWindowType;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;

/**
 * PG 승인 호출의 서킷 브레이커 (설계 3-1, ADR-017).
 *
 * <p>여는 조건은 두 가지다.
 * <ol>
 *   <li><b>끝난 호출의 실패율</b>: 최근 {@code window}번의 승인 중 응답을 못 받은 비율({@link PgTimeoutException},
 *       {@link PgUnavailableException})이 {@code failure-rate}%를 넘으면. 거절은 PG가 정상으로 답한 것이라 세지 않는다.</li>
 *   <li><b>끝나지 않은 호출의 나이</b> (3단계 8일차 추가): 진행 중인 승인 중 {@code stall-after}보다 오래된 것이
 *       {@code stall-calls}건 이상이면. 응답 없는 PG는 시간 초과(10초)가 끝나야 실패로 기록되므로, 1번만으로는
 *       장애 10초 뒤에야 열렸다. 기준은 시간 초과의 절반(5초)이다. 정상이지만 느린 PG(모든 승인 3초, 또는 긴 꼬리)에서 기준을 넘는
 *       호출이 몇 건 생기는 것은 있을 수 있으므로 한 건이 아니라 여러 건을 본다.</li>
 * </ol>
 *
 * <p>열린 뒤의 시험은 사람의 결제가 아니라 {@link PgCircuitProber}가 PG 조회로 한다 ({@code probe.enabled}).
 * 그동안 사용자의 결제는 닫힐 때까지 모두 바로 거절된다. 탐침을 끄면 열림 시간이 지난 뒤 오는 결제가 시험 호출이 된다 (7일차 방식).
 *
 * <p>열림 시간 판단은 앱의 {@link Clock}을 쓴다 (테스트가 시계를 돌려 확인). 진행 중인 호출의 나이는 실제 경과 시간(nanoTime)으로 잰다.
 */
@Component
public class PgCircuit {

    private static final Logger log = LoggerFactory.getLogger(PgCircuit.class);

    private final boolean enabled;
    private final boolean probeEnabled;
    private final Duration openFor;
    private final long stallAfterNanos;
    private final int stallCalls;
    private final CircuitBreaker breaker;
    private final ApplicationEventPublisher events;
    private final Map<Permit, Long> inFlight = new ConcurrentHashMap<>();

    PgCircuit(@Value("${cutline.pg.circuit.enabled:true}") boolean enabled,
              @Value("${cutline.pg.circuit.window:20}") int window,
              @Value("${cutline.pg.circuit.minimum-calls:10}") int minimumCalls,
              @Value("${cutline.pg.circuit.failure-rate:50}") float failureRate,
              @Value("${cutline.pg.circuit.open-for:PT3S}") Duration openFor,
              @Value("${cutline.pg.circuit.trial-calls:3}") int trialCalls,
              @Value("${cutline.pg.circuit.stall-after:PT5S}") Duration stallAfter,
              @Value("${cutline.pg.circuit.stall-calls:5}") int stallCalls,
              @Value("${cutline.pg.circuit.probe.enabled:true}") boolean probeEnabled,
              Clock clock, ApplicationEventPublisher events, MeterRegistry meters) {
        this.enabled = enabled;
        this.probeEnabled = probeEnabled;
        this.openFor = openFor;
        this.stallAfterNanos = stallAfter.toNanos();
        this.stallCalls = stallCalls;
        this.events = events;
        this.breaker = CircuitBreaker.of("pg-approve", CircuitBreakerConfig.custom()
                .slidingWindowType(SlidingWindowType.COUNT_BASED)
                .slidingWindowSize(window)
                .minimumNumberOfCalls(minimumCalls)
                .failureRateThreshold(failureRate)
                .waitDurationInOpenState(openFor)
                .permittedNumberOfCallsInHalfOpenState(trialCalls)
                .recordExceptions(PgTimeoutException.class, PgUnavailableException.class)
                .clock(clock)
                .build());
        breaker.getEventPublisher().onStateTransition(e -> onTransition(e.getStateTransition()));
        Gauge.builder("cutline.pg.circuit.open", breaker, b -> b.getState() == CircuitBreaker.State.CLOSED ? 0 : 1)
                .description("PG 승인 서킷이 닫혀 있지 않으면 1").register(meters);
        Gauge.builder("cutline.pg.approve.in-flight", inFlight, Map::size)
                .description("진행 중인 PG 승인 호출 수").register(meters);
    }

    /**
     * 사용자의 승인 한 번을 시작한다. 열려 있으면 {@link PgCircuitOpenException}. 받은 허가는 반드시 결과를 기록하거나
     * ({@link Permit#succeeded}, {@link Permit#failed}) 돌려줘야({@link Permit#release}) 한다.
     */
    public Permit acquire() {
        if (!enabled) {
            return Permit.NOOP;
        }
        openIfStalled();
        if (probeEnabled && breaker.getState() != CircuitBreaker.State.CLOSED) {
            // 사람은 시험하지 않는다. 반쯤 열린 동안의 시험은 탐침이 한다.
            throw new PgCircuitOpenException();
        }
        return track(breaker.tryAcquirePermission());
    }

    /** 탐침의 시험 호출 허가. 열림 시간이 지났으면 반쯤 열린 상태로 넘어가며 허가를 준다. 아직이면 null. */
    Permit acquireProbe() {
        if (!enabled || breaker.getState() == CircuitBreaker.State.CLOSED) {
            return null;
        }
        return breaker.tryAcquirePermission() ? register() : null;
    }

    /**
     * 진행 중인 승인 중 {@code stall-after}보다 오래된 것이 {@code stall-calls}건 이상이면 연다.
     * 새 승인이 올 때와 탐침 주기마다 부른다. 진행 중인 호출은 몇백 건 이하라 훑어도 싸다.
     */
    void openIfStalled() {
        if (stallCalls <= 0 || breaker.getState() == CircuitBreaker.State.OPEN) {
            return;
        }
        long now = System.nanoTime();
        int stalled = 0;
        for (long startedAt : inFlight.values()) {
            if (now - startedAt > stallAfterNanos && ++stalled >= stallCalls) {
                log.warn("{} pg approvals in flight for more than {} ms, opening circuit", stalled,
                        stallAfterNanos / 1_000_000);
                breaker.transitionToOpenState();
                return;
            }
        }
    }

    /** 탐침 시험이 실패했다. 남은 시험을 기다리지 않고 다시 연다 (응답 없는 PG에 시험을 더 보내면 탐침 스레드가 그만큼 막힌다). */
    void reopen() {
        if (breaker.getState() == CircuitBreaker.State.HALF_OPEN) {
            breaker.transitionToOpenState();
        }
    }

    public CircuitBreaker.State state() {
        return breaker.getState();
    }

    boolean probeEnabled() {
        return enabled && probeEnabled;
    }

    Duration openFor() {
        return openFor;
    }

    /** 테스트용: 닫힌 상태로 되돌리고 기록을 지운다. */
    public void reset() {
        breaker.reset();
        inFlight.clear();
    }

    private Permit track(boolean permitted) {
        if (!permitted) {
            throw new PgCircuitOpenException();
        }
        return register();
    }

    private Permit register() {
        Permit permit = new Permit(this, breaker.getCurrentTimestamp());
        inFlight.put(permit, System.nanoTime());
        return permit;
    }

    private void onTransition(CircuitBreaker.StateTransition transition) {
        log.warn("pg approve circuit {} (failure rate {}%)", transition, breaker.getMetrics().getFailureRate());
        switch (transition.getToState()) {
            case OPEN, FORCED_OPEN -> events.publishEvent(new PgCircuitStateChanged(true, openFor, false));
            case CLOSED -> events.publishEvent(new PgCircuitStateChanged(false, openFor, false));
            default -> { }
        }
    }

    public static final class Permit {

        static final Permit NOOP = new Permit(null, 0);

        private final PgCircuit circuit;
        private final long startedAt;
        private boolean done;

        private Permit(PgCircuit circuit, long startedAt) {
            this.circuit = circuit;
            this.startedAt = startedAt;
        }

        /** PG가 답했다 (승인이든 거절이든). */
        public void succeeded() {
            finish(b -> b.onSuccess(b.getCurrentTimestamp() - startedAt, b.getTimestampUnit()));
        }

        /** PG의 답을 받지 못했다. 시간 초과·연결 실패만 실패로 세고, 그 밖의 예외는 세지 않는다. */
        public void failed(Throwable error) {
            finish(b -> b.onError(b.getCurrentTimestamp() - startedAt, b.getTimestampUnit(), error));
        }

        /** PG를 부르지 않았다 (주문 검증 실패 등). 반쯤 열린 상태의 시험 자리를 돌려준다. */
        public void release() {
            finish(CircuitBreaker::releasePermission);
        }

        private void finish(Consumer<CircuitBreaker> action) {
            if (circuit == null || done) {
                return;
            }
            done = true;
            circuit.inFlight.remove(this);
            action.accept(circuit.breaker);
        }
    }
}
