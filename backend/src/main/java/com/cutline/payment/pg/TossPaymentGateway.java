package com.cutline.payment.pg;

import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 토스페이먼츠 결제 API 구현 (3단계 10일차, ADR-019). 부하 측정은 가짜 PG로 하고, 이 구현은 계약 테스트(WireMock)와 테스트 키 확인용이다.
 *
 * <p>응답을 세 가지로 나눈다. 이 구분이 ADR-006·016의 "결과 모름"과 "확실한 실패"를 가르므로 가장 중요하다.
 * <ul>
 *   <li><b>답을 받았고 결과가 분명하다</b>: 200은 결제 객체의 상태로, 카드 거절 같은 4xx는 DECLINED, 결제 없음(404)은 NOT_FOUND.</li>
 *   <li><b>결과를 모른다</b> ({@link PgTimeoutException}): 응답 시간 초과, 5xx(PG·카드사 내부 오류: 처리됐을 수 있다),
 *       {@code ALREADY_PROCESSING_REQUEST}. 승인이면 UNKNOWN이 되고 복구 작업이 조회로 확정한다.</li>
 *   <li><b>닿지 못했다</b> ({@link PgUnavailableException}): 연결 실패. 돈은 나가지 않았다.</li>
 * </ul>
 * 인증 키 오류나 잘못된 요청처럼 우리 쪽 잘못인 4xx는 승인에서는 DECLINED(돈은 안 나감) + 오류 로그, 조회·취소에서는 {@link PgRejectedException}.
 *
 * <p>멱등 키는 paymentKey로 만든다 ({@code confirm-}, {@code cancel-}). 주문 번호로 만들면, 거절된 뒤 다른 결제수단으로 다시 결제할 때
 * 토스가 15일 동안 처음 응답(거절)을 그대로 돌려준다.
 *
 * <p>토스 orderId는 6~64자(영문, 숫자, -, _, =)라 우리 주문 번호 앞에 {@code cutline.pg.order-id-prefix}를 붙인다.
 * 주문 번호로 조회하는 API는 API 개별 연동 키({@code test_sk_})로만 부를 수 있다 (결제위젯 키 {@code test_gsk_}로는 안 됨).
 */
@Component
@ConditionalOnProperty(name = "cutline.pg.provider", havingValue = "toss")
public class TossPaymentGateway implements PaymentGateway {

    private static final Logger log = LoggerFactory.getLogger(TossPaymentGateway.class);

    /** 토스가 "이미 처리됐다"고 답하는 승인: 앞선 승인 요청이 성공했다는 뜻이므로 조회로 결과를 가져온다. */
    private static final String ALREADY_PROCESSED = "ALREADY_PROCESSED_PAYMENT";
    /** 같은 결제를 처리하는 중: 결과를 아직 모른다. */
    private static final String ALREADY_PROCESSING = "ALREADY_PROCESSING_REQUEST";
    private static final Set<String> CANCEL_ALREADY_DONE = Set.of("ALREADY_CANCELED_PAYMENT", "ALREADY_REFUND_PAYMENT");
    /** 우리 쪽 설정·요청 오류. 돈은 움직이지 않았지만 사람이 봐야 한다. */
    private static final Set<String> OUR_FAULT = Set.of("UNAUTHORIZED_KEY", "INVALID_API_KEY", "INCORRECT_BASIC_AUTH_FORMAT",
            "INVALID_REQUEST", "FORBIDDEN_REQUEST", "UNAPPROVED_ORDER_ID");

    private final URI baseUrl;
    private final String authorization;
    static final int TRANSACTION_PAGE = 5000;
    private static final DateTimeFormatter TOSS_TIME =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneId.of("Asia/Seoul"));

    private final String orderIdPrefix;
    private final PgCallPolicy policy;
    private final HttpClient http;
    private final JsonMapper json = JsonMapper.builder().build();

    public TossPaymentGateway(PgCallPolicy policy,
                              @Value("${cutline.pg.toss.base-url:https://api.tosspayments.com}") String baseUrl,
                              @Value("${cutline.pg.toss.secret-key}") String secretKey,
                              @Value("${cutline.pg.order-id-prefix:}") String orderIdPrefix) {
        if (secretKey == null || secretKey.isBlank()) {
            throw new IllegalStateException("cutline.pg.toss.secret-key is required when cutline.pg.provider=toss");
        }
        if (orderIdPrefix.length() < 5) {
            throw new IllegalStateException("cutline.pg.order-id-prefix must be at least 5 characters for Toss "
                    + "(orderId must be 6-64 characters), got '" + orderIdPrefix + "'");
        }
        this.policy = policy;
        this.baseUrl = URI.create(baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl);
        this.authorization = "Basic " + Base64.getEncoder().encodeToString((secretKey + ":").getBytes(StandardCharsets.UTF_8));
        this.orderIdPrefix = orderIdPrefix;
        this.http = HttpClient.newBuilder().connectTimeout(policy.connectTimeout()).build();
    }

    @Override
    public PgResult approve(String paymentKey, long orderId, long amount) {
        String body = json.writeValueAsString(Map.of("paymentKey", paymentKey, "orderId", tossOrderId(orderId), "amount", amount));
        Response response = send(PgCallPolicy.Call.APPROVE, orderId,
                post("/v1/payments/confirm", body, "confirm-" + paymentKey));
        if (response.ok()) {
            return toResult(response.body());
        }
        String code = response.errorCode();
        if (ALREADY_PROCESSED.equals(code)) {
            log.info("toss: payment for order {} was already confirmed, reading it back", orderId);
            return inquire(orderId);
        }
        if (ALREADY_PROCESSING.equals(code) || response.status() >= 500) {
            throw new PgTimeoutException("toss confirm for order " + orderId + ": " + response.status() + " " + code);
        }
        if (OUR_FAULT.contains(code)) {
            log.error("toss confirm for order {} rejected as our fault: {} {}", orderId, code, response.errorMessage());
        }
        // 카드 거절, 한도 초과, 결제 시간 만료(NOT_FOUND_PAYMENT_SESSION) 등: 돈은 나가지 않았다.
        return PgResult.of(PgResult.Status.DECLINED, paymentKey, amount);
    }

    @Override
    public PgResult inquire(long orderId) {
        Response response = send(PgCallPolicy.Call.INQUIRE, orderId, get("/v1/payments/orders/" + encode(tossOrderId(orderId))));
        if (response.ok()) {
            return toResult(response.body());
        }
        if (response.status() == 404) {
            return PgResult.of(PgResult.Status.NOT_FOUND, null, 0);
        }
        if (response.status() >= 500 || "FORBIDDEN_CONSECUTIVE_REQUEST".equals(response.errorCode())) {
            throw new PgTimeoutException("toss inquiry for order " + orderId + ": " + response.status() + " " + response.errorCode());
        }
        log.error("toss inquiry for order {} rejected: {} {}", orderId, response.errorCode(), response.errorMessage());
        throw new PgRejectedException(response.errorCode(), response.errorMessage());
    }

    @Override
    public void cancel(String paymentKey, long orderId, String reason) {
        String body = json.writeValueAsString(Map.of("cancelReason", truncate(reason, 200)));
        Response response = send(PgCallPolicy.Call.CANCEL, orderId,
                post("/v1/payments/" + encode(paymentKey) + "/cancel", body, "cancel-" + paymentKey));
        if (response.ok() || CANCEL_ALREADY_DONE.contains(response.errorCode())) {
            return;
        }
        if (response.status() >= 500 || "FORBIDDEN_CONSECUTIVE_REQUEST".equals(response.errorCode())) {
            throw new PgTimeoutException("toss cancel for order " + orderId + ": " + response.status() + " " + response.errorCode());
        }
        log.error("toss cancel for order {} rejected: {} {}", orderId, response.errorCode(), response.errorMessage());
        throw new PgRejectedException(response.errorCode(), response.errorMessage());
    }

    /** 토스 orderId → 우리 주문 번호. 접두어가 없거나 숫자가 아니면 null (웹훅 수신에서 쓴다). */
    /**
     * 거래 조회 ({@code GET /v1/transactions}). 기간은 한국 시간 문자열로 보내고, 한 번에 최대 {@value #TRANSACTION_PAGE}건씩
     * 마지막 거래 키({@code startingAfter})로 이어 읽는다. 상태 DONE은 승인, CANCELED·PARTIAL_CANCELED는 취소로 본다.
     * 우리 주문 번호 형식(접두어 + 숫자)이 아닌 거래는 이 서비스의 것이 아니므로 뺀다.
     */
    @Override
    public List<PgTransaction> transactions(Instant from, Instant to) {
        List<PgTransaction> result = new ArrayList<>();
        String after = null;
        while (true) {
            String query = "/v1/transactions?startDate=" + encode(TOSS_TIME.format(from)) + "&endDate="
                    + encode(TOSS_TIME.format(to.minusMillis(1))) + "&limit=" + TRANSACTION_PAGE
                    + (after == null ? "" : "&startingAfter=" + encode(after));
            Response response = send(PgCallPolicy.Call.INQUIRE, 0, get(query));
            if (!response.ok()) {
                if (response.status() >= 500 || "FORBIDDEN_CONSECUTIVE_REQUEST".equals(response.errorCode())) {
                    throw new PgTimeoutException("toss transactions: " + response.status() + " " + response.errorCode());
                }
                throw new PgRejectedException(response.errorCode(), response.errorMessage());
            }
            JsonNode page = response.body();
            for (JsonNode t : page) {
                Long orderId = parseOrderId(t.path("orderId").asString(""), orderIdPrefix);
                if (orderId == null) {
                    continue;
                }
                PgTransaction.Type type = switch (t.path("status").asString("")) {
                    case "DONE" -> PgTransaction.Type.APPROVAL;
                    case "CANCELED", "PARTIAL_CANCELED" -> PgTransaction.Type.CANCEL;
                    default -> null;
                };
                if (type != null) {
                    result.add(new PgTransaction(orderId, t.path("paymentKey").asString(null), type,
                            Math.abs(t.path("amount").asLong(0)), OffsetDateTime.parse(t.path("transactionAt").asString()).toInstant()));
                }
            }
            if (!page.isArray() || page.size() < TRANSACTION_PAGE) {
                return result;
            }
            after = page.get(page.size() - 1).path("transactionKey").asString();
        }
    }

    public static Long parseOrderId(String tossOrderId, String prefix) {
        if (tossOrderId == null || !tossOrderId.startsWith(prefix)) {
            return null;
        }
        String digits = tossOrderId.substring(prefix.length());
        if (digits.isEmpty() || digits.length() > 18 || !digits.chars().allMatch(Character::isDigit)) {
            return null;
        }
        return Long.parseLong(digits);
    }

    String tossOrderId(long orderId) {
        return orderIdPrefix + orderId;
    }

    private PgResult toResult(JsonNode payment) {
        String status = payment.path("status").asString("");
        PgResult.Status mapped = switch (status) {
            case "DONE" -> PgResult.Status.APPROVED;
            case "CANCELED", "PARTIAL_CANCELED" -> PgResult.Status.CANCELED;
            case "ABORTED", "EXPIRED" -> PgResult.Status.DECLINED;
            // READY, IN_PROGRESS: 인증만 됐고 승인 전. WAITING_FOR_DEPOSIT은 가상계좌라 쓰지 않는다. 모두 "돈이 나가지 않았다".
            default -> PgResult.Status.NOT_FOUND;
        };
        return PgResult.of(mapped, payment.path("paymentKey").asString(null), payment.path("totalAmount").asLong(0));
    }

    private HttpRequest.Builder post(String path, String body, String idempotencyKey) {
        return HttpRequest.newBuilder(baseUrl.resolve(path))
                .header("Content-Type", "application/json")
                .header("Idempotency-Key", idempotencyKey)
                .POST(HttpRequest.BodyPublishers.ofString(body));
    }

    private HttpRequest.Builder get(String path) {
        return HttpRequest.newBuilder(baseUrl.resolve(path)).GET();
    }

    private Response send(PgCallPolicy.Call call, long orderId, HttpRequest.Builder request) {
        HttpRequest built = request.header("Authorization", authorization).timeout(policy.responseTimeout(call)).build();
        try {
            HttpResponse<String> response = http.send(built, HttpResponse.BodyHandlers.ofString());
            return new Response(response.statusCode(), parse(response.body()));
        } catch (HttpConnectTimeoutException | ConnectException e) {
            throw new PgUnavailableException("toss " + call + " for order " + orderId + ": cannot connect (" + e + ")");
        } catch (HttpTimeoutException e) {
            throw new PgTimeoutException("toss " + call + " for order " + orderId + ": no response within "
                    + policy.responseTimeout(call));
        } catch (IOException e) {
            // 연결 뒤 끊김: 요청이 닿았는지 알 수 없다
            throw new PgTimeoutException("toss " + call + " for order " + orderId + ": " + e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new PgTimeoutException("toss " + call + " for order " + orderId + ": interrupted");
        }
    }

    private JsonNode parse(String body) {
        if (body == null || body.isBlank()) {
            return json.createObjectNode();
        }
        try {
            return json.readTree(body);
        } catch (RuntimeException e) {
            return json.createObjectNode();
        }
    }

    private static String encode(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static String truncate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }

    private record Response(int status, JsonNode body) {
        boolean ok() {
            return status == 200;
        }

        String errorCode() {
            return body.path("code").asString("");
        }

        String errorMessage() {
            return body.path("message").asString("");
        }
    }
}
