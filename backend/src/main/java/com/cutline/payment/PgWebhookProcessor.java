package com.cutline.payment;

import com.cutline.payment.pg.PgClient;
import com.cutline.payment.pg.PgResult;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * 받아 둔 PG 웹훅을 처리한다 (ADR-018). 본문 대신 PG를 다시 조회하고, 그 결과를 결제 확정·복구 작업과 같은 조건부 전이로 반영한다.
 *
 * <ul>
 *   <li><b>같은 주문의 웹훅은 한 번 조회로 합친다.</b> 조회는 그 주문의 웹훅을 모두 받은 뒤에 하므로 그 결과가 앞선 웹훅 모두를 대신한다.
 *       같은 웹훅이 10번 와도 PG 조회는 1번이고, 순서가 뒤바뀌어 와도 PG의 지금 상태 하나만 반영한다.</li>
 *   <li><b>좋은 소식만 반영한다.</b> PG가 승인·취소라고 답하면 반영하고, "없음·거절"이면 아무것도 바꾸지 않는다.
 *       승인이 아직 진행 중인 결제를 위조 웹훅이 실패로 만들 수 없게 하기 위해서다. 실패 확정은 복구 작업이 기다린 뒤에 한다.</li>
 *   <li><b>우리 결제가 없는 주문, 본문이 말하는 상태에 이미 와 있는 결제는 PG를 부르지 않는다.</b> 위조 웹훅으로 PG 조회를 부풀릴 수 없고,
 *       정상 결제마다 오는 "승인됨" 웹훅(대부분)에 조회를 쓰지 않는다 (9일차 측정: 오픈 직후 웹훅 800건을 모두 조회하자 처리가 4.5초 밀렸다).</li>
 *   <li>여러 일꾼(가상 스레드, {@code concurrency})이 주문 번호로 나눠 처리한다. 같은 주문은 한 일꾼이 차례로.</li>
 *   <li><b>금액이 다르면 반영하지 않는다</b> (MISMATCH, 오류 로그). PG와 우리 기록이 어긋난 것은 사람이 볼 일이다.</li>
 * </ul>
 * 조회가 실패하면 미뤘다가 다시 하고, {@code max-attempts}번 실패하면 포기한다(GAVE_UP). 결과를 모르는 결제는 어차피 복구 작업이 다시 본다.
 */
@Service
public class PgWebhookProcessor {

    private static final Logger log = LoggerFactory.getLogger(PgWebhookProcessor.class);

    public enum Outcome { APPLIED, NO_CHANGE, COALESCED, IGNORED, MISMATCH, GAVE_UP }

    public record Report(int processed, int inquiries, int retried) {
    }

    private record Claimed(long id, long orderId, int attempts, String claimedStatus) {
    }

    private record OurPayment(long amount, PaymentStatus status, String orderStatus) {
    }

    private final JdbcTemplate jdbc;
    private final PgClient gateway;
    private final PaymentTransitions transitions;
    private final PaymentService payments;
    private final Clock clock;
    private final Duration lease;
    private final Duration retryBackoff;
    private final int maxAttempts;
    private final int concurrency;
    private final int batchSize;

    PgWebhookProcessor(JdbcTemplate jdbc, PgClient gateway, PaymentTransitions transitions, PaymentService payments,
                       Clock clock,
                       @Value("${cutline.payment.webhook.lease:PT30S}") Duration lease,
                       @Value("${cutline.payment.webhook.retry-backoff:PT5S}") Duration retryBackoff,
                       @Value("${cutline.payment.webhook.max-attempts:5}") int maxAttempts,
                       @Value("${cutline.payment.webhook.concurrency:4}") int concurrency,
                       @Value("${cutline.payment.webhook.batch-size:200}") int batchSize) {
        this.jdbc = jdbc;
        this.gateway = gateway;
        this.transitions = transitions;
        this.payments = payments;
        this.clock = clock;
        this.lease = lease;
        this.retryBackoff = retryBackoff;
        this.maxAttempts = maxAttempts;
        this.concurrency = concurrency;
        this.batchSize = batchSize;
    }

    public Report processBatch() {
        Timestamp now = Timestamp.from(clock.instant());
        // 대부분은 정상 결제마다 오는 "승인됨" 웹훅이고, 그 결제는 이미 승인돼 있다. 바뀔 것이 없으므로 문장 하나로 한꺼번에 닫는다.
        // (9일차 측정: 하나씩 잡아 처리하면 오픈 직후 주문 몰림 때 커넥션을 기다리느라 초당 10~40건밖에 못 닫아 4초 넘게 밀렸다.)
        int closedInBulk = jdbc.update("""
                UPDATE pg_webhook_event w JOIN payment p ON p.order_id = w.order_id
                SET w.status = 'DONE', w.outcome = 'NO_CHANGE', w.detail = CONCAT('already ', p.status), w.processed_at = ?
                WHERE w.status = 'RECEIVED'
                  AND ((w.claimed_status = 'DONE' AND p.status = 'APPROVED') OR (w.claimed_status = 'CANCELED' AND p.status = 'CANCELED'))""",
                now);
        // 주문마다 가장 오래된 웹훅 하나만 고른다. 나머지 중복은 그 처리가 함께 닫으므로 따로 잡으러 가지 않는다
        // (9일차 측정: 같은 웹훅 10번이면 행 8,000개를 하나씩 잡느라 처리가 6.7초 밀렸다).
        List<long[]> candidates = jdbc.query("""
                SELECT MIN(id), order_id FROM pg_webhook_event WHERE status = 'RECEIVED' AND next_attempt_at <= ?
                GROUP BY order_id ORDER BY MIN(id) LIMIT ?""", (rs, i) -> new long[] {rs.getLong(1), rs.getLong(2)}, now, batchSize);
        if (candidates.isEmpty()) {
            return new Report(closedInBulk, 0, 0);
        }
        // 같은 주문은 같은 일꾼이 차례로 처리한다 (앞 행이 뒤 중복들을 합쳐 닫으므로 PG 조회가 한 번으로 끝난다).
        Map<Integer, List<Long>> lanes = new HashMap<>();
        for (long[] c : candidates) {
            lanes.computeIfAbsent((int) Math.floorMod(c[1], (long) concurrency), k -> new ArrayList<>()).add(c[0]);
        }
        AtomicInteger processed = new AtomicInteger();
        AtomicInteger inquiries = new AtomicInteger();
        AtomicInteger retried = new AtomicInteger();
        try (ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor()) {
            for (List<Long> lane : lanes.values()) {
                workers.submit(() -> {
                    for (Long id : lane) {
                        Claimed claimed = claim(id);
                        if (claimed == null) {
                            continue; // 다른 서버가 잡았거나, 앞서 같은 주문을 처리하며 합쳐졌다
                        }
                        try {
                            switch (process(claimed)) {
                                case INQUIRED -> {
                                    processed.incrementAndGet();
                                    inquiries.incrementAndGet();
                                }
                                case DONE_WITHOUT_PG -> processed.incrementAndGet();
                                case RETRY_LATER -> {
                                    inquiries.incrementAndGet();
                                    retried.incrementAndGet();
                                }
                            }
                        } catch (RuntimeException e) {
                            // 임대가 끝나면 다시 잡힌다
                            log.warn("pg webhook {} failed, will retry after the lease: {}", id, e.toString());
                        }
                    }
                });
            }
        }
        return new Report(closedInBulk + processed.get(), inquiries.get(), retried.get());
    }

    private enum Step { INQUIRED, DONE_WITHOUT_PG, RETRY_LATER }

    /** 처리 가능한 행을 임대 시간만큼 내 것으로 잡는다. 서버가 처리 도중 죽으면 임대가 끝난 뒤 다른 서버가 다시 잡는다. */
    private Claimed claim(long id) {
        Instant now = clock.instant();
        int updated = jdbc.update("""
                UPDATE pg_webhook_event SET next_attempt_at = ?, attempts = attempts + 1
                WHERE id = ? AND status = 'RECEIVED' AND next_attempt_at <= ?""",
                Timestamp.from(now.plus(lease)), id, Timestamp.from(now));
        if (updated == 0) {
            return null;
        }
        return jdbc.queryForObject("SELECT order_id, attempts, claimed_status FROM pg_webhook_event WHERE id = ?",
                (rs, i) -> new Claimed(id, rs.getLong("order_id"), rs.getInt("attempts"), rs.getString("claimed_status")), id);
    }

    private Step process(Claimed claimed) {
        long orderId = claimed.orderId();
        // 조회 전에 이 주문의 마지막 웹훅을 정해 둔다. 조회 결과는 여기까지 받은 웹훅을 모두 대신한다.
        Long upTo = jdbc.queryForObject(
                "SELECT MAX(id) FROM pg_webhook_event WHERE order_id = ? AND status = 'RECEIVED'", Long.class, orderId);
        long lastId = upTo == null ? claimed.id() : Math.max(upTo, claimed.id());

        List<OurPayment> ours = jdbc.query("""
                SELECT p.amount, p.status, o.status AS order_status
                FROM payment p JOIN orders o ON o.id = p.order_id WHERE p.order_id = ?""",
                (rs, i) -> new OurPayment(rs.getLong("amount"), PaymentStatus.valueOf(rs.getString("status")),
                        rs.getString("order_status")), orderId);
        if (ours.isEmpty()) {
            finish(claimed, lastId, Outcome.IGNORED, "no payment for this order");
            return Step.DONE_WITHOUT_PG;
        }
        OurPayment payment = ours.getFirst();
        if (alreadyAsClaimed(claimed.claimedStatus(), payment.status())) {
            // 본문이 말하는 상태에 이미 와 있으면 이 웹훅으로 바뀔 것이 없다. 거짓이어도 바꾸지 않으니 PG에 묻지 않는다.
            // PG의 실제 상태가 다르다면 그 상태의 웹훅이 따로 오고, 그것은 우리 상태와 달라 조회된다.
            finishSameClaims(claimed, lastId, "already " + payment.status());
            return Step.DONE_WITHOUT_PG;
        }

        PgResult result;
        try {
            result = gateway.inquire(orderId);
        } catch (RuntimeException e) {
            if (claimed.attempts() >= maxAttempts) {
                finish(claimed, lastId, Outcome.GAVE_UP, truncate("pg inquiry failed: " + e.getMessage()));
                log.warn("pg webhook for order {} gave up after {} attempts: {}", orderId, claimed.attempts(), e.getMessage());
                return Step.DONE_WITHOUT_PG;
            }
            jdbc.update("UPDATE pg_webhook_event SET next_attempt_at = ? WHERE id = ? AND status = 'RECEIVED'",
                    Timestamp.from(clock.instant().plus(retryBackoff.multipliedBy(claimed.attempts()))), claimed.id());
            return Step.RETRY_LATER;
        }

        Outcome outcome;
        String detail = "pg " + result.status();
        boolean pgHoldsMoney = result.status() == PgResult.Status.APPROVED || result.status() == PgResult.Status.CANCELED;
        if (pgHoldsMoney && result.amount() != payment.amount()) {
            outcome = Outcome.MISMATCH;
            detail = "pg amount " + result.amount() + " != ours " + payment.amount();
            log.error("pg webhook for order {}: {}, not applied", orderId, detail);
        } else {
            switch (result.status()) {
                case APPROVED -> {
                    PaymentTransitions.Settlement settled = transitions.settleApproved(orderId, result.paymentKey());
                    if (settled == PaymentTransitions.Settlement.NEEDS_REFUND) {
                        payments.refund(orderId, result.paymentKey());
                    }
                    outcome = settled == PaymentTransitions.Settlement.ALREADY_SETTLED ? Outcome.NO_CHANGE : Outcome.APPLIED;
                }
                case CANCELED -> {
                    if (payment.status() == PaymentStatus.APPROVED && "PAID".equals(payment.orderStatus())) {
                        // 우리는 환불한 적이 없는데 PG에서 취소됐다 (PG 관리 화면 등). 주문을 자동으로 되돌리지 않고 대사(3자 대조)에 맡긴다.
                        outcome = Outcome.MISMATCH;
                        detail = "pg canceled a payment of a PAID order";
                        log.error("pg webhook for order {}: {}, not applied", orderId, detail);
                    } else {
                        outcome = transitions.markRefunded(orderId) ? Outcome.APPLIED : Outcome.NO_CHANGE;
                    }
                }
                // 없음·거절은 반영하지 않는다. 승인이 진행 중일 수 있고, 실패 확정은 복구 작업의 몫이다.
                case DECLINED, NOT_FOUND -> outcome = Outcome.NO_CHANGE;
                default -> throw new IllegalStateException("unknown pg status " + result.status());
            }
        }
        finish(claimed, lastId, outcome, detail);
        return Step.INQUIRED;
    }

    /** 잡은 행은 결과로, 같은 주문의 그 앞 웹훅들은 COALESCED로 닫는다. */
    private void finish(Claimed claimed, long lastId, Outcome outcome, String detail) {
        Timestamp now = Timestamp.from(clock.instant());
        jdbc.update("""
                UPDATE pg_webhook_event SET status = 'DONE', outcome = ?, detail = ?, processed_at = ?
                WHERE id = ?""", outcome.name(), detail, now, claimed.id());
        jdbc.update("""
                UPDATE pg_webhook_event SET status = 'DONE', outcome = 'COALESCED', detail = ?, processed_at = ?
                WHERE order_id = ? AND status = 'RECEIVED' AND id <= ?""",
                "covered by webhook " + claimed.id(), now, claimed.orderId(), lastId);
    }

    private static boolean alreadyAsClaimed(String claimedStatus, PaymentStatus ours) {
        return ("DONE".equals(claimedStatus) && ours == PaymentStatus.APPROVED)
                || ("CANCELED".equals(claimedStatus) && ours == PaymentStatus.CANCELED);
    }

    /** 조회 없이 닫을 때는 같은 주장을 한 중복만 함께 닫는다. 다른 주장(예: 취소)은 따로 판단해야 한다. */
    private void finishSameClaims(Claimed claimed, long lastId, String detail) {
        Timestamp now = Timestamp.from(clock.instant());
        jdbc.update("""
                UPDATE pg_webhook_event SET status = 'DONE', outcome = 'NO_CHANGE', detail = ?, processed_at = ?
                WHERE id = ?""", detail, now, claimed.id());
        jdbc.update("""
                UPDATE pg_webhook_event SET status = 'DONE', outcome = 'COALESCED', detail = ?, processed_at = ?
                WHERE order_id = ? AND status = 'RECEIVED' AND id <= ? AND claimed_status = ?""",
                "covered by webhook " + claimed.id(), now, claimed.orderId(), lastId, claimed.claimedStatus());
    }

    private static String truncate(String s) {
        return s == null || s.length() <= 300 ? s : s.substring(0, 300);
    }
}
