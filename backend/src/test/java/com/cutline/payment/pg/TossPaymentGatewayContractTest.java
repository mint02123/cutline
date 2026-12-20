package com.cutline.payment.pg;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.equalToJson;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.absent;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.http.Fault;
import java.io.IOException;
import java.io.InputStream;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.Base64;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * 토스 결제 API 계약 테스트 (3단계 10일차, ADR-019). 토스가 문서대로 답할 때 우리가 보내는 요청과 응답 해석을 고정한다.
 * 가장 중요한 것은 "결과 모름(시간 초과·5xx)"과 "확실한 실패(거절)"와 "닿지 못함(연결 실패)"을 가르는 것이다.
 * 오류 코드와 HTTP 상태는 토스 문서의 오류 코드 표(https://docs.tosspayments.com/reference/error-codes)를 따른다.
 */
class TossPaymentGatewayContractTest {

    static final String SECRET = "test_sk_contract";
    static final String PREFIX = "cutline-order-";
    static WireMockServer toss;

    TossPaymentGateway gateway;

    @BeforeAll
    static void startToss() {
        toss = new WireMockServer(wireMockConfig().dynamicPort());
        toss.start();
    }

    @AfterAll
    static void stopToss() {
        toss.stop();
    }

    @BeforeEach
    void setUp() {
        toss.resetAll();
        gateway = gateway("http://localhost:" + toss.port());
    }

    // ---- 승인 ----

    @Test
    void 승인_요청은_Basic_인증_멱등_키_접두어_붙인_주문번호로_보내고_DONE이면_승인이다() {
        toss.stubFor(post("/v1/payments/confirm").willReturn(ok(payment("pk-1", 42, "DONE", 219_000))));

        PgResult result = gateway.approve("pk-1", 42, 219_000);

        assertThat(result).isEqualTo(PgResult.of(PgResult.Status.APPROVED, "pk-1", 219_000));
        toss.verify(postRequestedFor(urlEqualTo("/v1/payments/confirm"))
                .withHeader("Authorization", equalTo("Basic " + Base64.getEncoder()
                        .encodeToString((SECRET + ":").getBytes(StandardCharsets.UTF_8))))
                .withHeader("Idempotency-Key", equalTo("confirm-pk-1"))
                .withHeader("Content-Type", equalTo("application/json"))
                .withRequestBody(equalToJson("{\"paymentKey\":\"pk-1\",\"orderId\":\"cutline-order-42\",\"amount\":219000}")));
    }

    @ParameterizedTest(name = "{0} {1} → 거절 (돈은 나가지 않음)")
    @CsvSource({
            "403, REJECT_CARD_PAYMENT",
            "403, REJECT_CARD_COMPANY",
            "400, EXCEED_MAX_DAILY_PAYMENT_COUNT",
            "400, INVALID_STOPPED_CARD",
            "404, NOT_FOUND_PAYMENT_SESSION",
            "401, UNAUTHORIZED_KEY"})
    void 카드_거절과_결제_시간_만료와_우리_쪽_오류는_거절이다(int status, String code) {
        toss.stubFor(post("/v1/payments/confirm").willReturn(error(status, code)));

        assertThat(gateway.approve("pk-1", 42, 219_000).status()).isEqualTo(PgResult.Status.DECLINED);
    }

    @ParameterizedTest(name = "{0} {1} → 결과 모름")
    @CsvSource({
            "500, FAILED_INTERNAL_SYSTEM_PROCESSING",
            "500, FAILED_CARD_COMPANY_RESPONSE",
            "500, UNKNOWN_PAYMENT_ERROR",
            "400, ALREADY_PROCESSING_REQUEST"})
    void PG_내부_오류와_처리_중은_결과를_모른다(int status, String code) {
        toss.stubFor(post("/v1/payments/confirm").willReturn(error(status, code)));

        assertThatThrownBy(() -> gateway.approve("pk-1", 42, 219_000)).isInstanceOf(PgTimeoutException.class);
    }

    @Test
    void 이미_승인된_결제면_주문번호로_조회해_결과를_가져온다() {
        toss.stubFor(post("/v1/payments/confirm").willReturn(error(400, "ALREADY_PROCESSED_PAYMENT")));
        toss.stubFor(get("/v1/payments/orders/cutline-order-42").willReturn(ok(payment("pk-1", 42, "DONE", 219_000))));

        assertThat(gateway.approve("pk-1", 42, 219_000).status()).isEqualTo(PgResult.Status.APPROVED);
    }

    @Test
    void 응답이_승인_시간_초과보다_늦으면_기다리지_않고_결과_모름() {
        toss.stubFor(post("/v1/payments/confirm").willReturn(ok(payment("pk-1", 42, "DONE", 219_000)).withFixedDelay(1_000)));

        long started = System.nanoTime();
        assertThatThrownBy(() -> gateway.approve("pk-1", 42, 219_000)).isInstanceOf(PgTimeoutException.class);
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofMillis(800));
    }

    @Test
    void 연결된_뒤_끊기면_요청이_닿았을_수_있으므로_결과_모름() {
        toss.stubFor(post("/v1/payments/confirm").willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER)));

        assertThatThrownBy(() -> gateway.approve("pk-1", 42, 219_000)).isInstanceOf(PgTimeoutException.class);
    }

    @Test
    void 연결이_거부되면_닿지_못한_것이다() throws IOException {
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }
        TossPaymentGateway unreachable = gateway("http://localhost:" + closedPort);

        assertThatThrownBy(() -> unreachable.approve("pk-1", 42, 219_000)).isInstanceOf(PgUnavailableException.class);
    }

    // ---- 조회 ----

    @ParameterizedTest(name = "{0} → {1}")
    @CsvSource({
            "DONE, APPROVED",
            "CANCELED, CANCELED",
            "PARTIAL_CANCELED, CANCELED",
            "ABORTED, DECLINED",
            "EXPIRED, DECLINED",
            "IN_PROGRESS, NOT_FOUND",
            "READY, NOT_FOUND"})
    void 주문번호로_조회한_결제_상태를_우리_상태로_옮긴다(String tossStatus, PgResult.Status expected) {
        toss.stubFor(get("/v1/payments/orders/cutline-order-42").willReturn(ok(payment("pk-1", 42, tossStatus, 219_000))));

        PgResult result = gateway.inquire(42);

        assertThat(result.status()).isEqualTo(expected);
        assertThat(result.amount()).isEqualTo(219_000);
        toss.verify(getRequestedFor(urlEqualTo("/v1/payments/orders/cutline-order-42"))
                .withHeader("Authorization", equalTo("Basic " + Base64.getEncoder()
                        .encodeToString((SECRET + ":").getBytes(StandardCharsets.UTF_8)))));
    }

    @Test
    void 결제가_없으면_NOT_FOUND() {
        toss.stubFor(get("/v1/payments/orders/cutline-order-42").willReturn(error(404, "NOT_FOUND_PAYMENT")));

        assertThat(gateway.inquire(42).status()).isEqualTo(PgResult.Status.NOT_FOUND);
    }

    @Test
    void 조회_5xx와_연속_요청_제한은_다시_물을_수_있는_실패이고_키_오류는_재시도하지_않는_실패다() {
        toss.stubFor(get("/v1/payments/orders/cutline-order-1").willReturn(error(500, "FAILED_PAYMENT_INTERNAL_SYSTEM_PROCESSING")));
        toss.stubFor(get("/v1/payments/orders/cutline-order-2").willReturn(error(403, "FORBIDDEN_CONSECUTIVE_REQUEST")));
        toss.stubFor(get("/v1/payments/orders/cutline-order-3").willReturn(error(401, "UNAUTHORIZED_KEY")));

        assertThatThrownBy(() -> gateway.inquire(1)).isInstanceOf(PgTimeoutException.class);
        assertThatThrownBy(() -> gateway.inquire(2)).isInstanceOf(PgTimeoutException.class);
        assertThatThrownBy(() -> gateway.inquire(3)).isInstanceOf(PgRejectedException.class);
    }

    // ---- 취소 ----

    @Test
    void 취소는_paymentKey_경로와_취소_사유와_멱등_키로_보낸다() {
        toss.stubFor(post("/v1/payments/pk-1/cancel").willReturn(ok(payment("pk-1", 42, "CANCELED", 219_000))));

        gateway.cancel("pk-1", 42, "order is no longer payable (expired or canceled)");

        toss.verify(postRequestedFor(urlEqualTo("/v1/payments/pk-1/cancel"))
                .withHeader("Idempotency-Key", equalTo("cancel-pk-1"))
                .withRequestBody(equalToJson("{\"cancelReason\":\"order is no longer payable (expired or canceled)\"}")));
    }

    @Test
    void 이미_취소된_결제를_다시_취소하면_성공으로_본다() {
        toss.stubFor(post("/v1/payments/pk-1/cancel").willReturn(error(400, "ALREADY_CANCELED_PAYMENT")));

        gateway.cancel("pk-1", 42, "retry");
    }

    @Test
    void 취소할_수_없는_결제는_재시도하지_않는_실패이고_5xx는_다시_시도할_실패다() {
        toss.stubFor(post("/v1/payments/pk-1/cancel").willReturn(error(403, "NOT_CANCELABLE_PAYMENT")));
        toss.stubFor(post("/v1/payments/pk-2/cancel").willReturn(error(500, "FAILED_REFUND_PROCESS")));

        assertThatThrownBy(() -> gateway.cancel("pk-1", 42, "r"))
                .isInstanceOf(PgRejectedException.class).hasMessageContaining("NOT_CANCELABLE_PAYMENT");
        assertThatThrownBy(() -> gateway.cancel("pk-2", 43, "r")).isInstanceOf(PgTimeoutException.class);
    }

    // ---- 주문 번호 ----

    @Test
    void 토스_주문번호에서_접두어를_떼어_우리_주문번호를_읽는다() {
        assertThat(TossPaymentGateway.parseOrderId("cutline-order-42", PREFIX)).isEqualTo(42L);
        assertThat(TossPaymentGateway.parseOrderId("42", "")).isEqualTo(42L);
        assertThat(TossPaymentGateway.parseOrderId("other-42", PREFIX)).isNull();
        assertThat(TossPaymentGateway.parseOrderId("cutline-order-", PREFIX)).isNull();
        assertThat(TossPaymentGateway.parseOrderId("cutline-order-4x2", PREFIX)).isNull();
    }

    @Test
    void 접두어가_짧아_토스_주문번호_6자를_못_맞추면_뜨지_않는다() {
        assertThatThrownBy(() -> new TossPaymentGateway(policy(), "http://localhost", SECRET, "ord-"))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new TossPaymentGateway(policy(), "http://localhost", " ", PREFIX))
                .isInstanceOf(IllegalStateException.class);
    }

    // ---- helpers ----

    static TossPaymentGateway gateway(String baseUrl) {
        return new TossPaymentGateway(policy(), baseUrl, SECRET, PREFIX);
    }

    static PgCallPolicy policy() {
        return new PgCallPolicy(Duration.ofMillis(300), Duration.ofMillis(400), Duration.ofMillis(400), Duration.ofMillis(400),
                1, Duration.ofMillis(10), Duration.ofMillis(10));
    }

    static com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder ok(String body) {
        return aResponse().withStatus(200).withHeader("Content-Type", "application/json").withBody(body);
    }

    static com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder error(int status, String code) {
        return aResponse().withStatus(status).withHeader("Content-Type", "application/json")
                .withBody("{\"code\":\"" + code + "\",\"message\":\"message for " + code + "\"}");
    }

    // ---- 거래 조회 (12일차 대사) ----

    @Test
    void 거래_조회는_한국_시간으로_기간을_보내고_승인과_취소를_나누며_남의_주문은_뺀다() {
        toss.stubFor(get(urlPathEqualTo("/v1/transactions")).willReturn(okJson("[" + String.join(",",
                transaction("tx-1", "pk-1", PREFIX + 42, "DONE", 219_000, "2026-12-01T09:00:01+09:00"),
                transaction("tx-2", "pk-1", PREFIX + 42, "CANCELED", 219_000, "2026-12-01T10:00:00+09:00"),
                transaction("tx-3", "pk-9", "other-shop-7", "DONE", 1_000, "2026-12-01T11:00:00+09:00"),
                transaction("tx-4", "pk-2", PREFIX + 43, "WAITING_FOR_DEPOSIT", 5_000, "2026-12-01T12:00:00+09:00")) + "]")));

        List<PgTransaction> result = gateway.transactions(Instant.parse("2026-11-30T15:00:00Z"), Instant.parse("2026-12-01T15:00:00Z"));

        assertThat(result).containsExactly(
                new PgTransaction(42, "pk-1", PgTransaction.Type.APPROVAL, 219_000, Instant.parse("2026-12-01T00:00:01Z")),
                new PgTransaction(42, "pk-1", PgTransaction.Type.CANCEL, 219_000, Instant.parse("2026-12-01T01:00:00Z")));
        toss.verify(getRequestedFor(urlPathEqualTo("/v1/transactions"))
                .withQueryParam("startDate", equalTo("2026-12-01T00:00:00"))
                .withQueryParam("endDate", equalTo("2026-12-01T23:59:59"))
                .withQueryParam("limit", equalTo(Integer.toString(TossPaymentGateway.TRANSACTION_PAGE)))
                .withQueryParam("startingAfter", absent()));
    }

    @Test
    void 거래_조회는_한_페이지가_가득_차면_마지막_거래_키로_이어_읽는다() {
        int page = TossPaymentGateway.TRANSACTION_PAGE;
        String full = IntStream.range(0, page)
                .mapToObj(i -> transaction("tx-" + i, "pk-" + i, PREFIX + i, "DONE", 100, "2026-12-01T09:00:00+09:00"))
                .collect(Collectors.joining(",", "[", "]"));
        toss.stubFor(get(urlPathEqualTo("/v1/transactions")).withQueryParam("startingAfter", absent()).willReturn(okJson(full)));
        toss.stubFor(get(urlPathEqualTo("/v1/transactions")).withQueryParam("startingAfter", equalTo("tx-" + (page - 1)))
                .willReturn(okJson("[" + transaction("tx-last", "pk-last", PREFIX + 999_999, "DONE", 100,
                        "2026-12-01T09:00:00+09:00") + "]")));

        List<PgTransaction> result = gateway.transactions(Instant.parse("2026-11-30T15:00:00Z"), Instant.parse("2026-12-01T15:00:00Z"));

        assertThat(result).hasSize(page + 1);
        assertThat(result.getLast().orderId()).isEqualTo(999_999);
    }

    @Test
    void 거래_조회의_5xx는_다시_물을_수_있는_실패다() {
        toss.stubFor(get(urlPathEqualTo("/v1/transactions")).willReturn(aResponse().withStatus(500)
                .withBody("{\"code\":\"FAILED_INTERNAL_SYSTEM_PROCESSING\",\"message\":\"x\"}")));

        assertThatThrownBy(() -> gateway.transactions(Instant.EPOCH, Instant.EPOCH.plusSeconds(60)))
                .isInstanceOf(PgTimeoutException.class);
    }

    static String transaction(String key, String paymentKey, String orderId, String status, long amount, String at) {
        return """
                {"mId":"tvivarepublica","transactionKey":"%s","paymentKey":"%s","orderId":"%s","method":"카드",
                 "customerKey":null,"useEscrow":false,"receiptUrl":"https://example.invalid","status":"%s",
                 "transactionAt":"%s","currency":"KRW","amount":%d}""".formatted(key, paymentKey, orderId, status, at, amount);
    }

    static String payment(String paymentKey, long orderId, String status, long amount) {
        try (InputStream in = TossPaymentGatewayContractTest.class.getResourceAsStream("/toss/payment.json")) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8)
                    .replace("{{paymentKey}}", paymentKey)
                    .replace("{{orderId}}", PREFIX + orderId)
                    .replace("{{status}}", status)
                    .replace("{{amount}}", Long.toString(amount));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
