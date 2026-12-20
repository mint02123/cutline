-- 컷라인 정합성 체크. 결과가 한 줄이라도 나오면 위반이다.
-- 트래픽이 멈춘 뒤 실행한다 (결제 진행 중에는 환불 대기가 잠깐 보일 수 있다).
-- 원본: backend/src/main/java/com/cutline/consistency/ConsistencyChecker.java
-- 애플리케이션에서는 GET /internal/consistency 로도 실행할 수 있다.

-- [stock_conservation] 드롭별 총수량 = 남은 재고 + 점유 중·결제된 주문 수량 (초과판매·재고 누수 없음)
SELECT CONCAT('drop ', d.id, ': total=', d.total_qty, ' remaining=', d.remaining_qty,
              ' held_or_sold=', COALESCE(SUM(o.qty), 0))
FROM drop_event d
LEFT JOIN orders o ON o.drop_id = d.id AND o.status IN ('PENDING_PAYMENT', 'PAID')
GROUP BY d.id, d.total_qty, d.remaining_qty
HAVING d.total_qty <> d.remaining_qty + COALESCE(SUM(o.qty), 0);

-- [quota_matches_orders] 회원별 사용 한도 = 그 회원의 점유 중·결제된 주문 수량
SELECT CONCAT('drop ', q.drop_id, ' member ', q.member_id, ': used=', q.used_qty,
              ' orders=', COALESCE(SUM(o.qty), 0))
FROM member_drop_quota q
LEFT JOIN orders o ON o.drop_id = q.drop_id AND o.member_id = q.member_id
                  AND o.status IN ('PENDING_PAYMENT', 'PAID')
GROUP BY q.drop_id, q.member_id, q.used_qty
HAVING q.used_qty <> COALESCE(SUM(o.qty), 0);

-- [quota_within_limit] 회원별 사용 한도 ≤ 1인 구매 한도
SELECT CONCAT('drop ', q.drop_id, ' member ', q.member_id, ': used=', q.used_qty,
              ' limit=', d.per_member_limit)
FROM member_drop_quota q JOIN drop_event d ON d.id = q.drop_id
WHERE q.used_qty > d.per_member_limit;

-- [paid_has_approved_payment] 결제 완료 주문에는 승인된 결제가 있고 금액이 같다
SELECT CONCAT('order ', o.id, ': payment=', COALESCE(p.status, 'none'),
              ' amount=', o.amount, '/', COALESCE(p.amount, 0))
FROM orders o LEFT JOIN payment p ON p.order_id = o.id
WHERE o.status = 'PAID' AND (p.status IS NULL OR p.status <> 'APPROVED' OR p.amount <> o.amount);

-- [approved_payment_has_paid_order] 승인된 결제는 결제 완료 주문에만 있다 (아니면 환불 누락)
SELECT CONCAT('order ', o.id, ': status=', o.status, ' payment=APPROVED')
FROM payment p JOIN orders o ON o.id = p.order_id
WHERE p.status = 'APPROVED' AND o.status <> 'PAID';

-- [no_unresolved_payment] 결과를 모르는 결제가 남아 있지 않다 (복구 작업이 처리했어야 함)
SELECT CONCAT('order ', p.order_id, ': payment=', p.status)
FROM payment p WHERE p.status IN ('REQUESTED', 'UNKNOWN');

-- [order_events_recorded] 주문의 상태 전이마다 아웃박스 이벤트가 정확히 1건 있다 (3단계 설계 3-2)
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
   OR COALESCE(e.payment_canceled, 0) <> (COALESCE(p.status, '') = 'CANCELED');

-- [outbox_published] 트래픽이 멈춘 뒤 미발행 아웃박스 이벤트가 없다 (릴레이가 켜진 경우, ADR-014).
SELECT CONCAT('outbox ', id, ' order ', aggregate_id, ' ', event_type, ': unpublished since ', occurred_at)
FROM outbox_event WHERE published_at IS NULL ORDER BY id LIMIT 20;

-- [ledger_matches_payments] 결제 완료 주문마다 SALE 1줄, 환불된 결제마다 REFUND 1줄, 금액 합이 주문과 같다 (원장 소비자가 따라잡은 뒤).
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
FROM settlement_entry e LEFT JOIN orders o ON o.id = e.order_id WHERE o.id IS NULL;

-- [settlement_matches_ledger] 닫힌 날의 판매자별 정산 = 그날 원장 합 (ADR-020).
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
WHERE e.id IS NULL;

-- [pg_matches_payments] PG 거래 내역과 결제·원장이 주문마다 같다 (ADR-021). SQL이 아니라 PG 거래 조회와 비교한다:
-- POST /internal/reconciliation/run?date=YYYY-MM-DD 또는 GET /internal/consistency.

-- [gate_tokens_within_stock] Redis 관문 토큰 <= MySQL 남은 재고 (ADR-009). SQL이 아니라 Redis와 비교한다.
-- 판매 예정·판매 중인 드롭 목록을 뽑은 뒤, 각 드롭에 대해 redis-cli HGET 'gate:{<id>}' stock 값이 remaining_qty 이하인지 본다.
SELECT id, remaining_qty FROM drop_event WHERE status IN ('SCHEDULED', 'OPEN');
