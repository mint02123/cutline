package com.cutline.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.cutline.consistency.ConsistencyChecker;
import com.cutline.order.OrderPlacementService;
import com.cutline.payment.pg.FakePaymentGateway;
import com.cutline.payment.pg.FakePaymentGateway.Fault;
import com.cutline.support.DatabaseCleaner;
import com.cutline.support.Fixtures;
import com.cutline.support.IntegrationTest;
import com.cutline.support.MutableClock;
import com.cutline.support.TestClockConfig;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/**
 * 3단계 9일차: PG 웹훅 (설계 3-1, ADR-018). 본문은 믿지 않고 PG를 다시 조회한 결과만 조건부 전이로 반영한다.
 * 같은 웹훅 여러 번·순서 뒤바뀜은 상태 변경 1회, 위조 웹훅은 반영 안 됨. 끝날 때마다 정합성 체커가 깨끗해야 한다.
 */
@IntegrationTest
@TestPropertySource(properties = {
        "cutline.pg.policy.inquire-timeout=PT0.2S",
        "cutline.pg.policy.retry.initial-backoff=PT0.01S",
        "cutline.pg.policy.retry.max-backoff=PT0.05S",
        "cutline.payment.webhook.retry-backoff=PT5S",
        "cutline.payment.webhook.max-attempts=2"})
class PgWebhookTest {

    static final long PRICE = 219_000;

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired MutableClock clock;
    @Autowired FakePaymentGateway pg;
    @Autowired OrderPlacementService placement;
    @Autowired PgWebhookProcessor processor;
    @Autowired PaymentReconciler reconciler;
    @Autowired ConsistencyChecker checker;

    Fixtures fx;
    long dropId;

    @BeforeEach
    void setUp() {
        DatabaseCleaner.clean(jdbc);
        pg.reset();
        clock.set(TestClockConfig.BASE_TIME);
        fx = new Fixtures(jdbc, TestClockConfig.BASE_TIME);
        dropId = fx.openDrop(PRICE, 10, 1);
    }

    @AfterEach
    void consistent() {
        pg.reset();
        reconciler.reconcile();
        assertThat(checker.check()).isEmpty();
    }

    @Test
    void 응답이_유실된_승인은_웹훅이_오면_복구_작업을_기다리지_않고_확정된다() throws Exception {
        long member = fx.member();
        long orderId = order(member);
        pg.script(Fault.LOSE_RESPONSE);
        confirm(member, orderId).andExpect(status().isAccepted());
        assertThat(states(orderId)).containsExactly("PENDING_PAYMENT", "UNKNOWN");

        webhook(orderId, "DONE", PRICE);
        PgWebhookProcessor.Report report = processor.processBatch();

        assertThat(report.inquiries()).isEqualTo(1);
        assertThat(states(orderId)).containsExactly("PAID", "APPROVED");
        assertThat(outcomes()).containsExactly("APPLIED");
    }

    @Test
    void 같은_웹훅이_10번_와도_PG_조회는_한_번이고_결제_완료_이벤트도_한_번이다() throws Exception {
        long member = fx.member();
        long orderId = order(member);
        pg.script(Fault.LOSE_RESPONSE);
        confirm(member, orderId).andExpect(status().isAccepted());
        int inquiriesBefore = pg.inquiryCalls();

        for (int i = 0; i < 10; i++) {
            webhook(orderId, "DONE", PRICE);
        }
        processor.processBatch();

        assertThat(pg.inquiryCalls() - inquiriesBefore).isEqualTo(1);
        assertThat(outcomes()).containsExactly("APPLIED", "COALESCED", "COALESCED", "COALESCED", "COALESCED",
                "COALESCED", "COALESCED", "COALESCED", "COALESCED", "COALESCED");
        assertThat(states(orderId)).containsExactly("PAID", "APPROVED");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM outbox_event WHERE aggregate_id = ? AND event_type = 'OrderPaid'",
                Integer.class, orderId)).isEqualTo(1);

        // 처리가 끝난 뒤 또 오면: 이미 승인된 결제라 바뀔 것이 없으므로 PG에 묻지도 않는다
        int inquiriesAfter = pg.inquiryCalls();
        webhook(orderId, "DONE", PRICE);
        processor.processBatch();
        assertThat(outcomes()).last().isEqualTo("NO_CHANGE");
        assertThat(pg.inquiryCalls()).isEqualTo(inquiriesAfter);
    }

    @Test
    void 취소_웹훅이_승인_웹훅보다_먼저_와도_PG의_지금_상태인_취소만_남는다() throws Exception {
        long member = fx.member();
        long orderId = order(member);
        confirm(member, orderId).andExpect(status().isOk());
        mvc.perform(post("/api/orders/{id}/cancel", orderId).header("X-Member-Id", member)).andExpect(status().isOk());
        assertThat(states(orderId)).containsExactly("REFUNDED", "CANCELED");
        assertThat(pg.isCanceled(orderId)).isTrue();

        webhook(orderId, "CANCELED", PRICE);
        processor.processBatch();
        webhook(orderId, "DONE", PRICE); // 늦게 도착한 승인 웹훅
        processor.processBatch();

        assertThat(outcomes()).containsExactly("NO_CHANGE", "NO_CHANGE");
        assertThat(states(orderId)).as("늦은 승인 웹훅이 환불된 주문을 되살리지 않는다").containsExactly("REFUNDED", "CANCELED");
        assertThat(pg.cancelCalls()).isEqualTo(1);
    }

    @Test
    void 결과를_모르는_결제가_PG에서_승인_뒤_취소됐으면_뒤바뀐_순서로_와도_취소로_한_번만_끝난다() throws Exception {
        long member = fx.member();
        long orderId = order(member);
        pg.script(Fault.LOSE_RESPONSE);
        confirm(member, orderId).andExpect(status().isAccepted());
        pg.cancelAtPg(orderId);

        webhook(orderId, "CANCELED", PRICE);
        webhook(orderId, "DONE", PRICE);
        processor.processBatch();

        assertThat(outcomes()).containsExactly("APPLIED", "COALESCED");
        assertThat(states(orderId)).containsExactly("PENDING_PAYMENT", "CANCELED");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM outbox_event WHERE aggregate_id = ? AND event_type = 'OrderPaid'",
                Integer.class, orderId)).as("승인을 거치지 않았다").isZero();
    }

    @Test
    void 위조_웹훅_우리_결제가_없는_주문과_숫자가_아닌_주문번호는_PG를_부르지_않고_무시한다() throws Exception {
        long member = fx.member();
        long orderId = order(member); // 결제 전

        webhook(orderId, "DONE", PRICE);
        webhook(999_999, "DONE", PRICE);
        mvc.perform(post("/webhooks/pg").contentType(MediaType.APPLICATION_JSON).content("""
                {"eventType":"PAYMENT_STATUS_CHANGED","data":{"paymentKey":"x","orderId":"1 OR 1=1","status":"DONE","totalAmount":1}}"""))
                .andExpect(status().isOk());
        mvc.perform(post("/webhooks/pg").contentType(MediaType.APPLICATION_JSON).content("""
                {"eventType":"DEPOSIT_CALLBACK","data":{"orderId":"%d"}}""".formatted(orderId)))
                .andExpect(status().isOk());
        processor.processBatch();

        assertThat(pg.inquiryCalls()).isZero();
        assertThat(outcomes()).containsExactly("IGNORED", "IGNORED", "IGNORED", "IGNORED");
        assertThat(jdbc.queryForObject("SELECT status FROM orders WHERE id = ?", String.class, orderId))
                .isEqualTo("PENDING_PAYMENT");
    }

    @Test
    void 위조_웹훅_PG에_없는_결제를_승인됐다고_해도_반영하지_않고_실패로도_만들지_않는다() throws Exception {
        long member = fx.member();
        long orderId = order(member);
        pg.script(Fault.TIMEOUT); // 요청이 PG에 닿지 않았다: 돈은 안 나갔고 우리는 모른다
        confirm(member, orderId).andExpect(status().isAccepted());

        webhook(orderId, "DONE", 1);
        processor.processBatch();

        assertThat(outcomes()).containsExactly("NO_CHANGE");
        assertThat(states(orderId)).as("실패 확정은 복구 작업의 몫").containsExactly("PENDING_PAYMENT", "UNKNOWN");
    }

    @Test
    void PG_금액이_우리_기록과_다르면_반영하지_않는다() throws Exception {
        long member = fx.member();
        long orderId = order(member);
        pg.script(Fault.LOSE_RESPONSE);
        confirm(member, orderId).andExpect(status().isAccepted());
        jdbc.update("UPDATE payment SET amount = amount + 1 WHERE order_id = ?", orderId);

        webhook(orderId, "DONE", PRICE);
        processor.processBatch();

        assertThat(outcomes()).containsExactly("MISMATCH");
        assertThat(states(orderId)).containsExactly("PENDING_PAYMENT", "UNKNOWN");
        jdbc.update("UPDATE payment SET amount = amount - 1 WHERE order_id = ?", orderId);
    }

    @Test
    void 결제된_주문을_PG에서만_취소했으면_주문을_되돌리지_않고_MISMATCH로_남긴다() throws Exception {
        long member = fx.member();
        long orderId = order(member);
        confirm(member, orderId).andExpect(status().isOk());
        pg.cancelAtPg(orderId);

        webhook(orderId, "CANCELED", PRICE);
        processor.processBatch();

        assertThat(outcomes()).containsExactly("MISMATCH");
        assertThat(states(orderId)).containsExactly("PAID", "APPROVED");
    }

    @Test
    void 정상_결제마다_오는_승인_웹훅은_PG를_부르지_않지만_같은_주문의_취소_웹훅은_따로_조회한다() throws Exception {
        long member = fx.member();
        long orderId = order(member);
        confirm(member, orderId).andExpect(status().isOk());
        pg.cancelAtPg(orderId);

        webhook(orderId, "DONE", PRICE);
        webhook(orderId, "DONE", PRICE);
        webhook(orderId, "CANCELED", PRICE);
        processor.processBatch();

        assertThat(outcomes()).containsExactly("NO_CHANGE", "NO_CHANGE", "MISMATCH");
        assertThat(pg.inquiryCalls()).as("취소 웹훅만 조회").isEqualTo(1);
    }

    @Test
    void PG_조회가_실패하면_미뤘다가_다시_하고_계속_실패하면_포기한다() throws Exception {
        long member = fx.member();
        long orderId = order(member);
        pg.script(Fault.LOSE_RESPONSE);
        confirm(member, orderId).andExpect(status().isAccepted());
        pg.failInquiries(true);

        webhook(orderId, "DONE", PRICE);
        assertThat(processor.processBatch().retried()).isEqualTo(1);
        assertThat(processor.processBatch().inquiries()).as("5초 뒤로 미뤘으므로 바로는 다시 잡지 않는다").isZero();

        clock.advance(Duration.ofSeconds(5));
        processor.processBatch();
        assertThat(outcomes()).containsExactly("GAVE_UP");
        assertThat(states(orderId)).containsExactly("PENDING_PAYMENT", "UNKNOWN");

        // 포기한 뒤에도 같은 주문의 새 웹훅은 처리된다
        pg.failInquiries(false);
        webhook(orderId, "DONE", PRICE);
        processor.processBatch();
        assertThat(states(orderId)).containsExactly("PAID", "APPROVED");
    }

    @Test
    void 처리기가_잡은_채로_죽으면_임대가_끝난_뒤_다시_처리한다() throws Exception {
        long member = fx.member();
        long orderId = order(member);
        pg.script(Fault.LOSE_RESPONSE);
        confirm(member, orderId).andExpect(status().isAccepted());
        webhook(orderId, "DONE", PRICE);
        // 다른 서버가 잡고 죽은 상태: 임대(30초) 동안 미뤄져 있다
        jdbc.update("UPDATE pg_webhook_event SET attempts = 1, next_attempt_at = ?",
                java.sql.Timestamp.from(clock.instant().plusSeconds(30)));

        assertThat(processor.processBatch().processed()).isZero();
        clock.advance(Duration.ofSeconds(30));
        processor.processBatch();
        assertThat(states(orderId)).containsExactly("PAID", "APPROVED");
    }

    // ---- helpers ----

    private long order(long member) {
        return placement.place(member, dropId, 1, "k-" + member).orderId();
    }

    private org.springframework.test.web.servlet.ResultActions confirm(long member, long orderId) throws Exception {
        return mvc.perform(post("/api/orders/{id}/payments", orderId)
                .header("X-Member-Id", member)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"paymentKey\":\"pk-" + orderId + "\",\"amount\":" + PRICE + "}"));
    }

    private void webhook(long orderId, String status, long amount) throws Exception {
        mvc.perform(post("/webhooks/pg").contentType(MediaType.APPLICATION_JSON).content("""
                {"eventType":"PAYMENT_STATUS_CHANGED","createdAt":"2026-12-12T10:00:00.000000",
                 "data":{"paymentKey":"pk-%d","orderId":"%d","status":"%s","totalAmount":%d}}"""
                .formatted(orderId, orderId, status, amount)))
                .andExpect(status().isOk());
    }

    private List<String> outcomes() {
        return jdbc.queryForList("SELECT outcome FROM pg_webhook_event ORDER BY id", String.class);
    }

    private List<String> states(long orderId) {
        return jdbc.queryForObject("""
                SELECT o.status, p.status FROM orders o JOIN payment p ON p.order_id = o.id WHERE o.id = ?""",
                (rs, i) -> List.of(rs.getString(1), rs.getString(2)), orderId);
    }
}
