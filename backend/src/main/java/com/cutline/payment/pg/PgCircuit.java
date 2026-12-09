package com.cutline.payment.pg;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig.SlidingWindowType;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;

/**
 * PG 승인 호출의 서킷 브레이커 (설계 3-1, ADR-017).
 *
 * <p>최근 {@code window}번의 승인 중 실패 비율이 {@code failure-rate}%를 넘으면 열린다. 실패는 "응답을 못 받음"
 * ({@link PgTimeoutException}, {@link PgUnavailableException})뿐이다. 거절은 PG가 정상으로 답한 것이라 세지 않는다.
 * 열린 동안은 PG를 부르지 않고 바로 거절하며, {@code open-for}가 지난 뒤 오는 결제 {@code trial-calls}건으로 시험해
 * 모두 성공하면 닫힌다.
 *
 * <p>시간은 앱의 {@link Clock}을 쓴다. 테스트가 시계를 돌려 열림 → 시험 → 닫힘을 기다림 없이 확인하기 위해서다.
 * 열림·닫힘은 {@link PgCircuitStateChanged} 이벤트로 알린다 (대기열 입장 멈춤).
 */
@Component
public class PgCircuit {

    private static final Logger log = LoggerFactory.getLogger(PgCircuit.class);

    private final boolean enabled;
    private final Duration openFor;
    private final CircuitBreaker breaker;
    private final ApplicationEventPublisher events;

    PgCircuit(@Value("${cutline.pg.circuit.enabled:true}") boolean enabled,
              @Value("${cutline.pg.circuit.window:20}") int window,
              @Value("${cutline.pg.circuit.minimum-calls:10}") int minimumCalls,
              @Value("${cutline.pg.circuit.failure-rate:50}") float failureRate,
              @Value("${cutline.pg.circuit.open-for:PT10S}") Duration openFor,
              @Value("${cutline.pg.circuit.trial-calls:3}") int trialCalls,
              Clock clock, ApplicationEventPublisher events, MeterRegistry meters) {
        this.enabled = enabled;
        this.openFor = openFor;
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
        Gauge.builder("cutline.pg.circuit.open", breaker, b -> b.getState() == CircuitBreaker.State.OPEN ? 1 : 0)
                .description("PG 승인 서킷이 열려 있으면 1").register(meters);
    }

    /**
     * 승인 한 번을 시작한다. 열려 있으면 {@link PgCircuitOpenException}. 받은 허가는 반드시 결과를 기록하거나
     * ({@link Permit#succeeded}, {@link Permit#failed}) 돌려줘야({@link Permit#release}) 한다.
     */
    public Permit acquire() {
        if (!enabled) {
            return Permit.NOOP;
        }
        if (!breaker.tryAcquirePermission()) {
            throw new PgCircuitOpenException();
        }
        return new Permit(breaker, breaker.getCurrentTimestamp());
    }

    public CircuitBreaker.State state() {
        return breaker.getState();
    }

    /** 테스트용: 닫힌 상태로 되돌리고 기록을 지운다. */
    public void reset() {
        breaker.reset();
    }

    private void onTransition(CircuitBreaker.StateTransition transition) {
        log.warn("pg approve circuit {} (failure rate {}%)", transition, breaker.getMetrics().getFailureRate());
        switch (transition.getToState()) {
            case OPEN, FORCED_OPEN -> events.publishEvent(new PgCircuitStateChanged(true, openFor));
            case CLOSED -> events.publishEvent(new PgCircuitStateChanged(false, openFor));
            default -> { }
        }
    }

    public static final class Permit {

        static final Permit NOOP = new Permit(null, 0);

        private final CircuitBreaker breaker;
        private final long startedAt;
        private boolean done;

        private Permit(CircuitBreaker breaker, long startedAt) {
            this.breaker = breaker;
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

        /** PG를 부르지 않았다 (주문 검증 실패 등). 반쪽 열림의 시험 호출 자리를 돌려준다. */
        public void release() {
            finish(CircuitBreaker::releasePermission);
        }

        private void finish(java.util.function.Consumer<CircuitBreaker> action) {
            if (breaker == null || done) {
                return;
            }
            done = true;
            action.accept(breaker);
        }
    }

}
