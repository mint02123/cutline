package com.cutline.payment;

import com.cutline.common.scheduling.DedicatedThreadJob;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * 결제 복구 작업. PG 조회·취소를 부르므로, PG가 느리거나 죽으면 한 주기가 수십 초 걸릴 수 있다.
 * 대기열 입장과 같은 스케줄러 스레드를 막지 않도록 전용 스레드에서 돈다 ({@link DedicatedThreadJob}, 5일차의 교훈).
 */
@Component
@ConditionalOnProperty(name = {"cutline.scheduling.enabled", "cutline.payment.reconciler.enabled"}, havingValue = "true",
        matchIfMissing = true)
class PaymentReconcileJob extends DedicatedThreadJob {

    private static final Logger log = LoggerFactory.getLogger(PaymentReconcileJob.class);
    static final String THREAD_NAME = "payment-reconciler";

    private final PaymentReconciler reconciler;

    PaymentReconcileJob(PaymentReconciler reconciler,
                        @Value("${cutline.payment.reconciler.interval-ms:5000}") long intervalMs) {
        super(THREAD_NAME, intervalMs);
        this.reconciler = reconciler;
    }

    @Override
    protected void runOnce() {
        PaymentReconciler.Report report = reconciler.reconcile();
        if (report.resolved() + report.refunded() + report.stillUnknown() > 0) {
            log.info("payment reconcile: {}", report);
        }
    }
}
