package com.cutline.consistency;

import com.cutline.order.GateResync;
import com.cutline.order.GateUnavailableException;
import com.cutline.settlement.ReconciliationService;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 정합성 체커. 테스트, 부하 테스트, 장애 주입이 끝날 때마다 돌려 "돈·재고·주문이 서로 맞는가"를 확인한다.
 * 같은 SQL을 docs/consistency-checks.sql에도 두어 운영 DB에서 직접 돌릴 수 있게 한다.
 *
 * <p>각 규칙은 "위반한 행"을 찾는 SELECT라, 결과가 비어 있어야 정상이다.
 * 결제가 진행 중인 순간에는 일시적으로 어긋날 수 있는 규칙(환불 대기)이 있으므로, 트래픽이 멈춘 뒤에 돌린다.
 */
@Component
public class ConsistencyChecker {

    public record Rule(String name, String description, String sql) {
    }

    public record Violation(String rule, String detail) {
    }

    public static final List<Rule> RULES = List.of(
            new Rule("stock_conservation",
                    "드롭별 총수량 = 남은 재고 + 점유 중·결제된 주문 수량 (초과판매·재고 누수 없음)",
                    """
                    SELECT CONCAT('drop ', d.id, ': total=', d.total_qty, ' remaining=', d.remaining_qty,
                                  ' held_or_sold=', COALESCE(SUM(o.qty), 0))
                    FROM drop_event d
                    LEFT JOIN orders o ON o.drop_id = d.id AND o.status IN ('PENDING_PAYMENT', 'PAID')
                    GROUP BY d.id, d.total_qty, d.remaining_qty
                    HAVING d.total_qty <> d.remaining_qty + COALESCE(SUM(o.qty), 0)"""),
            new Rule("quota_matches_orders",
                    "회원별 사용 한도 = 그 회원의 점유 중·결제된 주문 수량",
                    """
                    SELECT CONCAT('drop ', q.drop_id, ' member ', q.member_id, ': used=', q.used_qty,
                                  ' orders=', COALESCE(SUM(o.qty), 0))
                    FROM member_drop_quota q
                    LEFT JOIN orders o ON o.drop_id = q.drop_id AND o.member_id = q.member_id
                                      AND o.status IN ('PENDING_PAYMENT', 'PAID')
                    GROUP BY q.drop_id, q.member_id, q.used_qty
                    HAVING q.used_qty <> COALESCE(SUM(o.qty), 0)"""),
            new Rule("quota_within_limit",
                    "회원별 사용 한도 ≤ 1인 구매 한도",
                    """
                    SELECT CONCAT('drop ', q.drop_id, ' member ', q.member_id, ': used=', q.used_qty,
                                  ' limit=', d.per_member_limit)
                    FROM member_drop_quota q JOIN drop_event d ON d.id = q.drop_id
                    WHERE q.used_qty > d.per_member_limit"""),
            new Rule("paid_has_approved_payment",
                    "결제 완료 주문에는 승인된 결제가 있고 금액이 같다",
                    """
                    SELECT CONCAT('order ', o.id, ': payment=', COALESCE(p.status, 'none'),
                                  ' amount=', o.amount, '/', COALESCE(p.amount, 0))
                    FROM orders o LEFT JOIN payment p ON p.order_id = o.id
                    WHERE o.status = 'PAID' AND (p.status IS NULL OR p.status <> 'APPROVED' OR p.amount <> o.amount)"""),
            new Rule("approved_payment_has_paid_order",
                    "승인된 결제는 결제 완료 주문에만 있다 (아니면 환불 누락)",
                    """
                    SELECT CONCAT('order ', o.id, ': status=', o.status, ' payment=APPROVED')
                    FROM payment p JOIN orders o ON o.id = p.order_id
                    WHERE p.status = 'APPROVED' AND o.status <> 'PAID'"""),
            new Rule("no_unresolved_payment",
                    "결과를 모르는 결제가 남아 있지 않다 (복구 작업이 처리했어야 함)",
                    """
                    SELECT CONCAT('order ', p.order_id, ': payment=', p.status)
                    FROM payment p WHERE p.status IN ('REQUESTED', 'UNKNOWN')"""),
            new Rule("order_events_recorded",
                    "주문의 상태 전이마다 아웃박스 이벤트가 정확히 1건 있다 (설계 3-2)",
                    """
                    SELECT CONCAT('order ', o.id, ' (', o.status, ', payment ', COALESCE(p.status, 'none'), '): placed=', COALESCE(e.placed, 0),
                                  ' paid=', COALESCE(e.paid, 0), ' expired=', COALESCE(e.expired, 0), ' canceled=', COALESCE(e.canceled, 0),
                                  ' refunded=', COALESCE(e.refunded, 0), ' payment_canceled=', COALESCE(e.payment_canceled, 0))
                    FROM orders o
                    LEFT JOIN payment p ON p.order_id = o.id
                    LEFT JOIN (SELECT aggregate_id,
                                      SUM(event_type = 'OrderPlaced') AS placed, SUM(event_type = 'OrderPaid') AS paid,
                                      SUM(event_type = 'OrderExpired') AS expired, SUM(event_type = 'OrderCanceled') AS canceled,
                                      SUM(event_type = 'OrderRefunded') AS refunded, SUM(event_type = 'PaymentCanceled') AS payment_canceled
                               FROM outbox_event WHERE aggregate_type = 'order' GROUP BY aggregate_id) e ON e.aggregate_id = o.id
                    WHERE COALESCE(e.placed, 0) <> 1
                       OR COALESCE(e.paid, 0) <> (o.status IN ('PAID', 'REFUNDED'))
                       OR COALESCE(e.expired, 0) <> (o.status = 'EXPIRED')
                       OR COALESCE(e.canceled, 0) <> (o.status = 'CANCELED')
                       OR COALESCE(e.refunded, 0) <> (o.status = 'REFUNDED')
                       OR COALESCE(e.payment_canceled, 0) <> (COALESCE(p.status, '') = 'CANCELED')"""));

    /**
     * MySQL만 보는 규칙과 달리 Redis 관문을 함께 본다 (ADR-009). 토큰이 남은 재고보다 많으면 관문이 MySQL이 팔 수 있는 것보다
     * 많이 들여보낸다는 뜻이다. MySQL 조건부 UPDATE가 초과판매는 막지만, 설계의 불변 조건이 깨진 것이다.
     * 반대로 토큰이 적은 것은 진행 중인 주문이 있으면 정상이라 위반으로 보지 않는다(재동기화가 맞춘다).
     */
    public static final Rule GATE_RULE = new Rule("gate_tokens_within_stock",
            "Redis 관문 토큰 <= MySQL 남은 재고 (판매 예정·판매 중인 드롭)",
            "redis-cli HGET gate:{<dropId>} stock 와 drop_event.remaining_qty 비교");

    /**
     * 트래픽이 멈추고 릴레이가 한 주기 돈 뒤에는 미발행 행이 없어야 한다 (설계 3-2). 릴레이를 끈 설정에서는 쌓이는 것이 정상이므로 보지 않는다.
     * 남아 있으면 릴레이가 멈췄거나 Kafka에 보내지 못하고 있다는 뜻이다(이벤트는 사라지지 않고 늦어진다).
     */
    public static final Rule OUTBOX_RULE = new Rule("outbox_published",
            "트래픽이 멈춘 뒤 미발행 아웃박스 이벤트가 없다 (릴레이가 켜진 경우)",
            """
            SELECT CONCAT('outbox ', id, ' order ', aggregate_id, ' ', event_type, ': unpublished since ', occurred_at)
            FROM outbox_event WHERE published_at IS NULL ORDER BY id LIMIT 20""");

    /**
     * 정산 원장이 주문·결제 상태와 맞는다 (설계 3-3). 결제 완료였던 주문(PAID, REFUNDED)마다 SALE 1줄, 그중 PG 취소까지 끝난 주문마다
     * REFUND 1줄, 그 밖에는 0줄이고 금액 합이 맞는다. 소비자가 따라잡은 뒤에 본다. 소비자를 끈 설정에서는 보지 않는다.
     */
    public static final Rule LEDGER_RULE = new Rule("ledger_matches_payments",
            "결제 완료 주문마다 SALE 1줄, 환불된 결제마다 REFUND 1줄, 금액 합이 주문과 같다 (원장 소비자가 켜진 경우)",
            """
            SELECT CONCAT('order ', o.id, ' (', o.status, ', payment ', COALESCE(p.status, 'none'), '): sale=', COALESCE(s.sale, 0),
                          ' refund=', COALESCE(s.refund, 0), ' gross=', COALESCE(s.gross, 0), ' amount=', o.amount)
            FROM orders o
            LEFT JOIN payment p ON p.order_id = o.id
            LEFT JOIN (SELECT order_id, SUM(entry_type = 'SALE') AS sale, SUM(entry_type = 'REFUND') AS refund,
                              SUM(gross_amount) AS gross
                       FROM settlement_entry GROUP BY order_id) s ON s.order_id = o.id
            WHERE COALESCE(s.sale, 0) <> (o.status IN ('PAID', 'REFUNDED'))
               OR COALESCE(s.refund, 0) <> (o.status = 'REFUNDED' AND COALESCE(p.status, '') = 'CANCELED')
               OR COALESCE(s.gross, 0) <> IF(o.status = 'PAID' OR (o.status = 'REFUNDED' AND COALESCE(p.status, '') <> 'CANCELED'), o.amount, 0)
            UNION ALL
            SELECT CONCAT('settlement_entry ', e.id, ': order ', e.order_id, ' does not exist')
            FROM settlement_entry e LEFT JOIN orders o ON o.id = e.order_id WHERE o.id IS NULL""");

    /**
     * 닫힌 날의 판매자별 정산이 그날 원장 합과 같다 (ADR-020). 정산이 끝난 뒤 그날 날짜로 원장이 늘었거나(늦게 들어온 이벤트)
     * 정산 줄이 빠졌으면 잡힌다. 늦은 이벤트는 정산 전 확인(원장 완전성)이 막으므로 정상이라면 0건이다.
     */
    public static final Rule SETTLEMENT_RULE = new Rule("settlement_matches_ledger",
            "닫힌 날의 판매자별 정산(건수, 총액, 수수료, 지급액 합) = 그날 원장 합",
            """
            SELECT CONCAT('settlement ', l.business_date, ' seller ', l.seller_id, ': ledger entries=', l.c, ' net=', l.n,
                          ', settled entries=', COALESCE(s.sale_count + s.refund_count, 0), ' net=', COALESCE(s.net_amount, 0))
            FROM (SELECT e.business_date, e.seller_id, COUNT(*) AS c, SUM(e.gross_amount) AS g, SUM(e.fee_amount) AS f,
                         SUM(e.payout_amount) AS n
                  FROM settlement_entry e JOIN settlement_day d ON d.business_date = e.business_date
                  GROUP BY e.business_date, e.seller_id) l
            LEFT JOIN seller_settlement s ON s.business_date = l.business_date AND s.seller_id = l.seller_id
            WHERE s.id IS NULL OR s.sale_count + s.refund_count <> l.c OR s.gross_amount <> l.g OR s.fee_amount <> l.f
               OR s.net_amount <> l.n
            UNION ALL
            SELECT CONCAT('settlement ', s.business_date, ' seller ', s.seller_id, ': settled but no ledger entries')
            FROM seller_settlement s
            LEFT JOIN settlement_entry e ON e.business_date = s.business_date AND e.seller_id = s.seller_id
            WHERE e.id IS NULL""");

    /** PG 거래 내역과 결제 테이블, 원장이 주문 단위로 같다 (ADR-021, 대사 작업과 같은 규칙). SQL이 아니라 PG 조회가 필요하다. */
    public static final Rule PG_RULE = new Rule("pg_matches_payments",
            "PG 거래(승인·취소)와 결제 상태·금액, 원장이 주문마다 같다 (최근 하루, 결과 모르는 결제는 제외)",
            "ReconciliationService.findMismatches (PG 거래 조회 API와 비교)");

    public static final int RULE_COUNT = RULES.size() + 5;

    private final JdbcTemplate jdbc;
    private final GateResync gate;
    private final boolean relayEnabled;
    private final boolean ledgerEnabled;

    private final ReconciliationService reconciliation;
    private final Clock clock;
    private final boolean pgCheckEnabled;

    ConsistencyChecker(JdbcTemplate jdbc, GateResync gate, ReconciliationService reconciliation, Clock clock,
                       @Value("${cutline.outbox.relay.enabled:true}") boolean relayEnabled,
                       @Value("${cutline.settlement.ledger.enabled:true}") boolean ledgerEnabled,
                       @Value("${cutline.reconciliation.check-pg:true}") boolean pgCheckEnabled) {
        this.jdbc = jdbc;
        this.gate = gate;
        this.reconciliation = reconciliation;
        this.clock = clock;
        this.pgCheckEnabled = pgCheckEnabled;
        this.relayEnabled = relayEnabled;
        this.ledgerEnabled = ledgerEnabled;
    }

    /** {@link #LEDGER_RULE}만 돌린다. 원장 소비자를 끈 통합 테스트에서 원장을 직접 쌓은 뒤 확인할 때 쓴다. */
    public List<Violation> checkLedger() {
        return run(LEDGER_RULE);
    }

    private List<Violation> run(Rule rule) {
        return jdbc.queryForList(rule.sql(), String.class).stream()
                .map(detail -> new Violation(rule.name(), detail))
                .toList();
    }

    /** {@link #SETTLEMENT_RULE}만 돌린다. */
    public List<Violation> checkSettlement() {
        return run(SETTLEMENT_RULE);
    }

    /**
     * {@link #PG_RULE}만 돌린다. 최근 하루 동안 움직인 주문을 유예 없이 본다(트래픽이 멈춘 뒤 부르므로).
     * PG에 닿지 못하면 위반 한 건으로 알린다.
     */
    public List<Violation> checkPg() {
        Instant now = clock.instant();
        try {
            return reconciliation.findMismatches(now.minus(Duration.ofDays(1)), now.plusMillis(1), Duration.ZERO).mismatches()
                    .stream()
                    .map(m -> new Violation(PG_RULE.name(), "order " + m.orderId() + " " + m.type() + ": " + m.detail()))
                    .toList();
        } catch (RuntimeException e) {
            return List.of(new Violation(PG_RULE.name(), "PG 거래 조회 불가: " + e.getMessage()));
        }
    }

    /** {@link #OUTBOX_RULE}만 돌린다. 릴레이를 끈 통합 테스트에서 릴레이를 직접 부른 뒤 확인할 때 쓴다. */
    public List<Violation> checkOutboxPublished() {
        return jdbc.queryForList(OUTBOX_RULE.sql(), String.class).stream()
                .map(detail -> new Violation(OUTBOX_RULE.name(), detail))
                .toList();
    }

    public List<Violation> check() {
        List<Violation> violations = new ArrayList<>();
        for (Rule rule : RULES) {
            for (String detail : jdbc.queryForList(rule.sql(), String.class)) {
                violations.add(new Violation(rule.name(), detail));
            }
        }
        if (relayEnabled) {
            violations.addAll(checkOutboxPublished());
        }
        if (ledgerEnabled) {
            violations.addAll(checkLedger());
        }
        violations.addAll(checkSettlement());
        if (pgCheckEnabled) {
            violations.addAll(checkPg());
        }
        try {
            gate.tokensAboveStock().forEach(detail -> violations.add(new Violation(GATE_RULE.name(), detail)));
        } catch (GateUnavailableException e) {
            violations.add(new Violation(GATE_RULE.name(), "Redis 확인 불가: " + e.getMessage()));
        }
        return violations;
    }
}
