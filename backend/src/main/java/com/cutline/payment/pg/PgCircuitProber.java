package com.cutline.payment.pg;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;

/**
 * 열린 승인 서킷을 사람 대신 시험한다 (ADR-017, 3단계 8일차 추가).
 *
 * <p>7일차에는 열림 시간이 지난 뒤 처음 오는 사용자 결제가 시험 호출이었다. 그런데 입장이 멈춰 결제가 오지 않으면 시험할 수 없어서
 * 입장 멈춤 신호에 만료 시간을 두었고, 8일차 측정에서 그 만료로 열림 주기마다 약 2초치 입장자가 죽은 PG 앞으로 갔다.
 * 탐침은 PG 조회(없는 주문)로 시험한다. 조회는 돈이 움직이지 않는 읽기이고, "없는 주문"이라는 답도 PG가 살아 있다는 증거다.
 *
 * <p>주기마다 하는 일:
 * <ul>
 *   <li>진행 중인 승인이 밀렸는지 본다 (새 결제가 오지 않아도 열리도록).</li>
 *   <li>닫혀 있지 않으면 입장 멈춤 신호를 다시 적는다. 신호는 이 서버가 살아 있는 동안만 유지되고, 서버가 죽으면 만료로 사라진다.</li>
 *   <li>열림 시간이 지났으면 시험 호출을 {@code trial-calls}번까지 보낸다.</li>
 * </ul>
 */
@Component
public class PgCircuitProber {

    /** 어떤 주문 번호와도 겹치지 않는 조회 대상 */
    static final long PROBE_ORDER_ID = -1;

    private final PgCircuit circuit;
    private final PaymentGateway gateway;
    private final ApplicationEventPublisher events;

    PgCircuitProber(PgCircuit circuit, PaymentGateway gateway, ApplicationEventPublisher events) {
        this.circuit = circuit;
        this.gateway = gateway;
        this.events = events;
    }

    /** @return 이번 주기에 보낸 시험 호출 수 */
    public int probeOnce() {
        if (!circuit.probeEnabled()) {
            return 0;
        }
        circuit.openIfStalled();
        if (circuit.state() == CircuitBreaker.State.CLOSED) {
            return 0;
        }
        events.publishEvent(new PgCircuitStateChanged(true, circuit.openFor(), true));
        int sent = 0;
        PgCircuit.Permit permit;
        while (circuit.state() != CircuitBreaker.State.CLOSED && (permit = circuit.acquireProbe()) != null) {
            sent++;
            try {
                gateway.inquire(PROBE_ORDER_ID);
                permit.succeeded();
            } catch (PgTimeoutException | PgUnavailableException e) {
                permit.failed(e);
                circuit.reopen();
                break;
            } catch (RuntimeException e) {
                permit.release();
                break;
            }
        }
        return sent;
    }
}
