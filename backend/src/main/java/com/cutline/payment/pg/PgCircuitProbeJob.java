package com.cutline.payment.pg;

import com.cutline.common.scheduling.DedicatedThreadJob;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** {@link PgCircuitProber}를 1초마다 돌린다. PG 조회가 막힐 수 있으므로 전용 스레드에서 (5일차의 교훈). */
@Component
@ConditionalOnProperty(name = "cutline.scheduling.enabled", havingValue = "true", matchIfMissing = true)
class PgCircuitProbeJob extends DedicatedThreadJob {

    private final PgCircuitProber prober;

    PgCircuitProbeJob(PgCircuitProber prober, @Value("${cutline.pg.circuit.probe.interval-ms:1000}") long intervalMs) {
        super("pg-circuit-probe", intervalMs);
        this.prober = prober;
    }

    @Override
    protected void runOnce() {
        prober.probeOnce();
    }
}
