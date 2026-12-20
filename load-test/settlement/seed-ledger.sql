-- 정산 배치 측정용 합성 원장 (3단계 13일차). 실제 주문이 아니라 배치 성능을 재기 위해 만든 데이터다.
-- 사용: mysql cutline -e "SET @day='2026-11-01', @n=100000, @sellers=1000; SOURCE seed-ledger.sql"
-- 만드는 것
--   settlement_entry: @n줄. 판매자 @sellers명에 고르게(줄 번호 % 판매자 수). 10줄에 1줄은 환불(음수), 나머지는 판매.
--                     금액 10,000~59,000원, 수수료 10%(내림). 발생 시각은 그날 한국 시간 0~24시에 고르게.
--   outbox_event:     원장 한 줄마다 같은 event_id의 이벤트 한 줄 (발행 완료). 정산 전 확인(원장에 없는 이벤트 찾기)의 비용을 같이 재려고 넣는다.
-- event_id는 '날짜코드-줄번호' 꼴의 36자라 다른 날짜와 겹치지 않는다.
SET @base = (SELECT COALESCE(MAX(order_id), 0) FROM settlement_entry);
SET @code = DATE_FORMAT(@day, '%Y%m%d');
SET @day_start = TIMESTAMP(@day) - INTERVAL 9 HOUR;   -- 한국 0시 = UTC 전날 15시

DROP TEMPORARY TABLE IF EXISTS seq;
CREATE TEMPORARY TABLE seq (n INT PRIMARY KEY);
INSERT INTO seq (n)
SELECT n FROM (SELECT a.d + 10 * b.d + 100 * c.d + 1000 * d.d + 10000 * e.d + 100000 * f.d + 1 AS n
FROM (SELECT 0 d UNION ALL SELECT 1 UNION ALL SELECT 2 UNION ALL SELECT 3 UNION ALL SELECT 4 UNION ALL SELECT 5 UNION ALL SELECT 6 UNION ALL SELECT 7 UNION ALL SELECT 8 UNION ALL SELECT 9) a,
     (SELECT 0 d UNION ALL SELECT 1 UNION ALL SELECT 2 UNION ALL SELECT 3 UNION ALL SELECT 4 UNION ALL SELECT 5 UNION ALL SELECT 6 UNION ALL SELECT 7 UNION ALL SELECT 8 UNION ALL SELECT 9) b,
     (SELECT 0 d UNION ALL SELECT 1 UNION ALL SELECT 2 UNION ALL SELECT 3 UNION ALL SELECT 4 UNION ALL SELECT 5 UNION ALL SELECT 6 UNION ALL SELECT 7 UNION ALL SELECT 8 UNION ALL SELECT 9) c,
     (SELECT 0 d UNION ALL SELECT 1 UNION ALL SELECT 2 UNION ALL SELECT 3 UNION ALL SELECT 4 UNION ALL SELECT 5 UNION ALL SELECT 6 UNION ALL SELECT 7 UNION ALL SELECT 8 UNION ALL SELECT 9) d,
     (SELECT 0 d UNION ALL SELECT 1 UNION ALL SELECT 2 UNION ALL SELECT 3 UNION ALL SELECT 4 UNION ALL SELECT 5 UNION ALL SELECT 6 UNION ALL SELECT 7 UNION ALL SELECT 8 UNION ALL SELECT 9) e,
     (SELECT 0 d UNION ALL SELECT 1 UNION ALL SELECT 2 UNION ALL SELECT 3 UNION ALL SELECT 4 UNION ALL SELECT 5 UNION ALL SELECT 6 UNION ALL SELECT 7 UNION ALL SELECT 8 UNION ALL SELECT 9) f
) nums WHERE n <= @n;

INSERT INTO settlement_entry (event_id, order_id, seller_id, entry_type, gross_amount, fee_amount, payout_amount,
                              fee_rate_bps, occurred_at, business_date, created_at)
SELECT CONCAT(@code, '-0000-4000-8000-', LPAD(n, 12, '0')),
       @base + n,
       1 + n % @sellers,
       IF(n % 10 = 0, 'REFUND', 'SALE'),
       g * s, FLOOR(g / 10) * s, (g - FLOOR(g / 10)) * s,
       1000,
       @day_start + INTERVAL FLOOR(n * 86399 / @n) SECOND,
       @day,
       UTC_TIMESTAMP(6)
FROM (SELECT n, 10000 + (n % 50) * 1000 AS g, IF(n % 10 = 0, -1, 1) AS s FROM seq) x;

INSERT INTO outbox_event (event_id, aggregate_type, aggregate_id, event_type, payload, occurred_at, published_at)
SELECT event_id, 'Order', order_id, IF(entry_type = 'SALE', 'OrderPaid', 'PaymentCanceled'),
       IF(entry_type = 'SALE', '{"synthetic": true}', '{"synthetic": true, "orderStatus": "REFUNDED"}'),
       occurred_at, occurred_at
FROM settlement_entry WHERE business_date = @day;

DROP TEMPORARY TABLE seq;
