package com.cutline.payment;

import com.cutline.common.scheduling.DedicatedThreadJob;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** 받아 둔 웹훅을 처리한다. PG 조회를 하므로 전용 스레드에서 (5일차의 교훈). */
@Component
@ConditionalOnProperty(name = {"cutline.scheduling.enabled", "cutline.payment.webhook.enabled"}, havingValue = "true",
        matchIfMissing = true)
class PgWebhookJob extends DedicatedThreadJob {

    private static final Logger log = LoggerFactory.getLogger(PgWebhookJob.class);

    private final PgWebhookProcessor processor;

    PgWebhookJob(PgWebhookProcessor processor, @Value("${cutline.payment.webhook.interval-ms:200}") long intervalMs) {
        super("pg-webhook", intervalMs);
        this.processor = processor;
    }

    @Override
    protected void runOnce() {
        PgWebhookProcessor.Report report = processor.processBatch();
        if (report.retried() > 0) {
            log.info("pg webhooks: {}", report);
        }
    }
}
