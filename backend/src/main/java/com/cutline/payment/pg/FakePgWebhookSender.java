package com.cutline.payment.pg;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

/**
 * 가짜 PG의 웹훅 발신기. 승인·취소로 PG 쪽 상태가 바뀌면 토스의 {@code PAYMENT_STATUS_CHANGED} 모양으로 우리 서버에 HTTP로 보낸다.
 * 응답이 유실된 승인에도 보낸다(PG는 승인했으므로). 실제 PG처럼 별도 연결로, 정해진 지연 뒤에, 원하면 여러 번 보낸다.
 */
@Component
@ConditionalOnProperty(name = "cutline.pg.fake.webhook.enabled", havingValue = "true")
class FakePgWebhookSender implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(FakePgWebhookSender.class);
    private static final ZoneId KST = ZoneId.of("Asia/Seoul");

    private final FakePaymentGateway pg;
    private final URI url;
    private final long delayMs;
    private final int copies;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).build();
    private final AtomicLong sent = new AtomicLong();
    private final AtomicLong failed = new AtomicLong();
    private volatile ScheduledExecutorService scheduler;

    FakePgWebhookSender(FakePaymentGateway pg,
                        @Value("${cutline.pg.fake.webhook.url}") String url,
                        @Value("${cutline.pg.fake.webhook.delay-ms:100}") long delayMs,
                        @Value("${cutline.pg.fake.webhook.copies:1}") int copies) {
        this.pg = pg;
        this.url = URI.create(url);
        this.delayMs = delayMs;
        this.copies = copies;
    }

    @Override
    public void start() {
        // 예약은 스레드 하나, 보내기는 가상 스레드. 받는 쪽이 느려도 예약이 밀리지 않는다.
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "fake-pg-webhook");
            t.setDaemon(true);
            return t;
        });
        pg.onStatusChange(change -> {
            ScheduledExecutorService current = scheduler;
            if (current == null) {
                return;
            }
            for (int i = 0; i < copies; i++) {
                current.schedule(() -> Thread.startVirtualThread(() -> send(change)), delayMs, TimeUnit.MILLISECONDS);
            }
        });
        log.info("fake pg webhooks on: {} (delay {}ms, copies {})", url, delayMs, copies);
    }

    private void send(FakePaymentGateway.StatusChange change) {
        String status = change.status() == PgResult.Status.APPROVED ? "DONE" : change.status().name();
        String body = """
                {"eventType":"PAYMENT_STATUS_CHANGED","createdAt":"%s","data":{"paymentKey":"%s","orderId":"%d","status":"%s","totalAmount":%d}}"""
                .formatted(LocalDateTime.now(KST), change.paymentKey(), change.orderId(), status, change.amount());
        HttpRequest request = HttpRequest.newBuilder(url).timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
        try {
            HttpResponse<Void> response = http.send(request, HttpResponse.BodyHandlers.discarding());
            if (response.statusCode() == 200) {
                sent.incrementAndGet();
                return;
            }
            log.warn("fake pg webhook for order {} got {}", change.orderId(), response.statusCode());
        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            log.warn("fake pg webhook for order {} failed: {}", change.orderId(), e.toString());
        }
        failed.incrementAndGet();
    }

    @Override
    public void stop() {
        pg.onStatusChange(change -> { });
        log.info("fake pg webhooks: sent {}, failed {}", sent.get(), failed.get());
        ScheduledExecutorService current = scheduler;
        scheduler = null;
        if (current != null) {
            current.shutdownNow();
        }
    }

    @Override
    public boolean isRunning() {
        return scheduler != null;
    }
}
