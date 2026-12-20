package com.cutline.payment;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalToJson;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.cutline.consistency.ConsistencyChecker;
import com.cutline.order.OrderPlacementService;
import com.cutline.payment.pg.PaymentGateway;
import com.cutline.payment.pg.TossPaymentGateway;
import com.cutline.support.DatabaseCleaner;
import com.cutline.support.Fixtures;
import com.cutline.support.IntegrationTest;
import com.cutline.support.MutableClock;
import com.cutline.support.TestClockConfig;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.http.Fault;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

/**
 * 토스 구현으로 앱 전체를 띄워 결제 흐름을 한 번씩 지난다 (3단계 10일차). 토스 자리에 WireMock을 두고, 앱의 다른 부분(결제 확정, 복구 작업,
 * 웹훅, 환불)이 가짜 PG 때와 똑같이 동작하는지 본다. 부하 측정은 가짜 PG로 한다 (ADR-019).
 */
@IntegrationTest
@TestPropertySource(properties = {
        "cutline.pg.provider=toss",
        "cutline.pg.toss.secret-key=test_sk_integration",
        "cutline.pg.order-id-prefix=cutline-order-",
        "cutline.pg.policy.approve-timeout=PT0.5S",
        "cutline.pg.policy.inquire-timeout=PT0.5S",
        "cutline.pg.policy.cancel-timeout=PT0.5S",
        "cutline.pg.policy.retry.initial-backoff=PT0.01S",
        "cutline.pg.policy.retry.max-backoff=PT0.02S"})
class TossIntegrationTest {

    static final long PRICE = 219_000;
    static final WireMockServer TOSS = new WireMockServer(wireMockConfig().dynamicPort());

    static {
        TOSS.start();
    }

    @DynamicPropertySource
    static void tossUrl(DynamicPropertyRegistry registry) {
        registry.add("cutline.pg.toss.base-url", () -> "http://localhost:" + TOSS.port());
    }

    @AfterAll
    static void stopToss() {
        TOSS.stop();
    }

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired MutableClock clock;
    @Autowired PaymentGateway gateway;
    @Autowired OrderPlacementService placement;
    @Autowired PaymentReconciler reconciler;
    @Autowired PgWebhookProcessor webhooks;
    @Autowired ConsistencyChecker checker;

    Fixtures fx;
    long dropId;

    @BeforeEach
    void setUp() {
        DatabaseCleaner.clean(jdbc);
        TOSS.resetAll();
        clock.set(TestClockConfig.BASE_TIME);
        fx = new Fixtures(jdbc, TestClockConfig.BASE_TIME);
        dropId = fx.openDrop(PRICE, 10, 1);
    }

    @AfterEach
    void consistent() {
        assertThat(checker.check()).isEmpty();
    }

    @Test
    void 토스_구현이_PG로_쓰인다() {
        assertThat(gateway).isInstanceOf(TossPaymentGateway.class);
    }

    @Test
    void 승인되면_결제_완료() throws Exception {
        long member = fx.member();
        long orderId = order(member);
        TOSS.stubFor(post("/v1/payments/confirm").willReturn(ok(payment(orderId, "DONE"))));

        confirm(member, orderId).andExpect(status().isOk()).andExpect(jsonPath("$.orderStatus").value("PAID"));

        TOSS.verify(postRequestedFor(urlEqualTo("/v1/payments/confirm")).withRequestBody(equalToJson(
                "{\"paymentKey\":\"pk-" + orderId + "\",\"orderId\":\"cutline-order-" + orderId + "\",\"amount\":" + PRICE + "}")));
        assertThat(states(orderId)).containsExactly("PAID", "APPROVED");
    }

    @Test
    void 카드가_거절되면_결제_실패이고_주문은_남아_다시_결제할_수_있다() throws Exception {
        long member = fx.member();
        long orderId = order(member);
        TOSS.stubFor(post("/v1/payments/confirm").willReturn(error(403, "REJECT_CARD_PAYMENT")));

        confirm(member, orderId).andExpect(status().is4xxClientError());

        assertThat(states(orderId)).containsExactly("PENDING_PAYMENT", "FAILED");
    }

    @Test
    void 응답이_끊기면_결과_모름이고_복구_작업이_주문번호_조회로_확정한다() throws Exception {
        long member = fx.member();
        long orderId = order(member);
        TOSS.stubFor(post("/v1/payments/confirm").willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER)));

        confirm(member, orderId).andExpect(status().isAccepted());
        assertThat(states(orderId)).containsExactly("PENDING_PAYMENT", "UNKNOWN");

        TOSS.stubFor(get("/v1/payments/orders/cutline-order-" + orderId).willReturn(ok(payment(orderId, "DONE"))));
        reconciler.reconcile();
        assertThat(states(orderId)).containsExactly("PAID", "APPROVED");
    }

    @Test
    void 토스_모양의_웹훅이_오면_접두어를_떼고_재조회해_확정한다() throws Exception {
        long member = fx.member();
        long orderId = order(member);
        TOSS.stubFor(post("/v1/payments/confirm").willReturn(error(500, "FAILED_INTERNAL_SYSTEM_PROCESSING")));
        confirm(member, orderId).andExpect(status().isAccepted());

        TOSS.stubFor(get("/v1/payments/orders/cutline-order-" + orderId).willReturn(ok(payment(orderId, "DONE"))));
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/webhooks/pg").contentType(MediaType.APPLICATION_JSON).content("""
                {"eventType":"PAYMENT_STATUS_CHANGED","createdAt":"2026-12-20T22:10:15.000000",
                 "data":{"paymentKey":"pk-%d","orderId":"cutline-order-%d","status":"DONE","totalAmount":%d}}"""
                .formatted(orderId, orderId, PRICE))).andExpect(status().isOk());
        webhooks.processBatch();

        assertThat(states(orderId)).containsExactly("PAID", "APPROVED");
    }

    @Test
    void 결제된_주문을_취소하면_토스에_취소를_보내고_환불된다() throws Exception {
        long member = fx.member();
        long orderId = order(member);
        TOSS.stubFor(post("/v1/payments/confirm").willReturn(ok(payment(orderId, "DONE"))));
        TOSS.stubFor(post("/v1/payments/pk-" + orderId + "/cancel").willReturn(ok(payment(orderId, "CANCELED"))));
        confirm(member, orderId).andExpect(status().isOk());

        mvc.perform(post("/api/orders/{id}/cancel", orderId).header("X-Member-Id", member)).andExpect(status().isOk());

        TOSS.verify(postRequestedFor(urlEqualTo("/v1/payments/pk-" + orderId + "/cancel")));
        assertThat(states(orderId)).containsExactly("REFUNDED", "CANCELED");
    }

    // ---- helpers ----

    private long order(long member) {
        return placement.place(member, dropId, 1, "k-" + member).orderId();
    }

    private ResultActions confirm(long member, long orderId) throws Exception {
        return mvc.perform(post("/api/orders/{id}/payments", orderId)
                .header("X-Member-Id", member)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"paymentKey\":\"pk-" + orderId + "\",\"amount\":" + PRICE + "}"));
    }

    private List<String> states(long orderId) {
        return jdbc.queryForObject("""
                SELECT o.status, p.status FROM orders o JOIN payment p ON p.order_id = o.id WHERE o.id = ?""",
                (rs, i) -> List.of(rs.getString(1), rs.getString(2)), orderId);
    }

    private static com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder ok(String body) {
        return aResponse().withStatus(200).withHeader("Content-Type", "application/json").withBody(body);
    }

    private static com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder error(int status, String code) {
        return aResponse().withStatus(status).withHeader("Content-Type", "application/json")
                .withBody("{\"code\":\"" + code + "\",\"message\":\"" + code + "\"}");
    }

    private static String payment(long orderId, String status) {
        try (InputStream in = TossIntegrationTest.class.getResourceAsStream("/toss/payment.json")) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8)
                    .replace("{{paymentKey}}", "pk-" + orderId)
                    .replace("{{orderId}}", "cutline-order-" + orderId)
                    .replace("{{status}}", status)
                    .replace("{{amount}}", Long.toString(PRICE));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
