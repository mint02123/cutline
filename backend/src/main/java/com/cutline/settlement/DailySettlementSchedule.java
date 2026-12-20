package com.cutline.settlement;

import java.time.Clock;
import java.time.LocalDate;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 매일 00:30(한국 시간)에 어제까지 열린 날을 닫고, 어제를 대사한다(ADR-021). 자정 직전 이벤트가 원장에 들어올 시간을 30분 둔다
 * (발행·소비 지연은 평소 1초 안쪽, 3단계 5일차). 그래도 빠진 이벤트가 있으면 정산이 거절하고 다음 날 다시 시도한다.
 *
 * <p>배치는 수십 초 넘게 돌 수 있어 공용 스케줄러 스레드에서 돌리지 않는다. 가상 스레드에서는 {@code @Scheduled} 작업이
 * 한 스레드를 나눠 써서 대기열 입장이 멈춘다 (3단계 5일차). 스케줄러는 전용 스레드에 넘기기만 한다.
 */
@Component
@ConditionalOnProperty(name = "cutline.settlement.batch.schedule.enabled", havingValue = "true", matchIfMissing = true)
class DailySettlementSchedule implements DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(DailySettlementSchedule.class);

    private final DailySettlementService settlement;
    private final ReconciliationService reconciliation;
    private final Clock clock;
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "settlement-batch");
        t.setDaemon(true);
        return t;
    });

    DailySettlementSchedule(DailySettlementService settlement, ReconciliationService reconciliation, Clock clock) {
        this.settlement = settlement;
        this.reconciliation = reconciliation;
        this.clock = clock;
    }

    @Scheduled(cron = "${cutline.settlement.batch.cron:0 30 0 * * *}", zone = "Asia/Seoul")
    void trigger() {
        executor.execute(() -> {
            try {
                var result = settlement.closeYesterday();
                log.info("daily settlement: {}", result == null ? "nothing to close" : result);
            } catch (RuntimeException e) {
                log.warn("daily settlement failed: {}", e.toString());
            }
            // 대사는 정산 성공 여부와 따로 돈다. 정산이 원장 누락으로 멈췄다면 대사가 어느 주문인지 보여 준다.
            try {
                LocalDate yesterday = LocalDate.ofInstant(clock.instant(), LedgerRecorder.BUSINESS_ZONE).minusDays(1);
                var run = reconciliation.reconcile(yesterday);
                if (run.mismatches().isEmpty()) {
                    log.info("reconciliation {}: {} orders, 0 mismatches", yesterday, run.ordersChecked());
                } else {
                    log.warn("reconciliation {}: {} orders, {} mismatches (run {})", yesterday, run.ordersChecked(),
                            run.mismatches().size(), run.runId());
                }
            } catch (RuntimeException e) {
                log.warn("reconciliation failed: {}", e.toString());
            }
        });
    }

    @Override
    public void destroy() {
        executor.shutdownNow();
    }
}
