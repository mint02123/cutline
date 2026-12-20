#!/usr/bin/env bash
# 1단계 기준선 측정을 처음부터 끝까지 재현한다.
#   1) MySQL(docker compose) 데이터베이스 초기화
#   2) 백엔드 jar 기동 (Flyway가 스키마 생성)
#   3) 회원 시드 (측정용 BUYERS명 + 워밍업용 WARMUP명), 워밍업 1회 (기록 안 함)
#   4) InnoDB 잠금 지표 기록 → k6 실행 → 지표 다시 기록
#   5) 정합성 체커 결과와 환경 정보를 결과 폴더에 저장
#
# 사용: BUYERS=3000 STOCK=1000 ./run-baseline.sh [결과폴더이름]
# 비교 실험: APP_ARGS='--cutline.order.sold-out-precheck=false' 처럼 앱 설정을 덧붙인다 (environment.txt에 기록)
# Kafka 장애: KAFKA_PAUSE_AT_MS=2000 KAFKA_PAUSE_MS=60000 이면 오픈 2초 뒤 Kafka 컨테이너를 60초 동안 일시 정지한다 (3단계 5일차)
# PG 장애: PG_OUTAGE_AT_MS=2000 PG_OUTAGE_MS=10000 PG_OUTAGE_MODE=HANG 이면 오픈 2초 뒤 10초 동안 가짜 PG가 응답하지 않는다 (REFUSE는 연결 거부, 3단계 6일차)
# PG 지연: APP_ARGS='--cutline.pg.fake.delay-ms=300 --cutline.pg.fake.latency-model=LONG_TAIL --cutline.pg.fake.latency-spread=1.0'
# PG 웹훅: APP_ARGS='--cutline.pg.fake.webhook.enabled=true --cutline.pg.fake.webhook.copies=10'
# Redis 장애: REDIS_PAUSE_AT_MS=2000 REDIS_PAUSE_MS=3000 이면 오픈 2초 뒤 Redis 컨테이너를 3초 동안 일시 정지한다 (ADR-010)
# Kafka: 기본은 KAFKA=on (3단계부터 Kafka가 같은 기계에서 돈다). KAFKA=off면 컨테이너를 멈추고 잰다 (2단계와 같은 조건).
# 대기열 측정: SCRIPT=drop-queue.js 이면 줄 서기 → 입장 → 주문 순서로 돌고, 도착 순서와 구매 성공의 일치율(fairness.txt)을 남긴다
# 필요: docker compose, k6, Java 21, ./gradlew bootJar 로 만든 jar
set -euo pipefail

cd "$(dirname "$0")"
ROOT=$(cd ../.. && pwd)
NAME=${1:-$(date -u +%Y%m%dT%H%M%SZ)}
OUT="$ROOT/load-test/results/$NAME"
BUYERS=${BUYERS:-3000}
STOCK=${STOCK:-1000}
HIKARI_MAX=${HIKARI_MAX:-10}
SCRIPT=${SCRIPT:-drop-rush.js}
KAFKA=${KAFKA:-on}
# drop-rush.js는 대기열 없이 주문 API로 바로 간다 (2-1, 2-2 측정과 같은 조건). drop-queue.js는 입장 토큰을 받아 주문한다.
if [ "$SCRIPT" = "drop-rush.js" ]; then QUEUE_ARGS=--cutline.queue.enforce-admission=false; else QUEUE_ARGS=; fi
JAR=$(ls "$ROOT"/backend/build/libs/cutline-backend-*-SNAPSHOT.jar | grep -v plain | head -1)
mkdir -p "$OUT"

mysql_root() { docker exec -i cutline-mysql mysql -uroot -proot --batch --skip-column-names "$@" 2>/dev/null; }

echo "== reset database"
mysql_root -e "DROP DATABASE IF EXISTS cutline; CREATE DATABASE cutline; GRANT ALL ON cutline.* TO 'cutline'@'%';"
# DB를 새로 만들면 드롭 id가 1부터 다시 시작하므로, 이전 측정의 관문 키(gate:{dropId})도 지운다.
docker exec cutline-redis redis-cli FLUSHALL >/dev/null

if [ "$KAFKA" = "on" ]; then
  echo "== kafka on (fresh topic)"
  docker start cutline-kafka >/dev/null
  for _ in $(seq 1 60); do
    docker exec cutline-kafka /opt/kafka/bin/kafka-broker-api-versions.sh --bootstrap-server localhost:9092 >/dev/null 2>&1 && break
    sleep 1
  done
  # 이전 측정의 이벤트가 남지 않게 토픽을 지운다. 앱이 뜰 때 다시 만든다 (EventTopicConfig).
  docker exec cutline-kafka /opt/kafka/bin/kafka-topics.sh --bootstrap-server localhost:9092 \
    --delete --if-exists --topic cutline.order-events >/dev/null 2>&1 || true
else
  echo "== kafka off"
  docker stop cutline-kafka >/dev/null 2>&1 || true
fi

echo "== start backend (hikari max=$HIKARI_MAX)"
java -Xms1g -Xmx1g -jar "$JAR" \
  --spring.datasource.hikari.maximum-pool-size="$HIKARI_MAX" \
  $QUEUE_ARGS \
  --logging.level.root=WARN ${APP_ARGS:-} > "$OUT/app.log" 2>&1 &
APP_PID=$!
trap 'kill $APP_PID 2>/dev/null || true' EXIT
for _ in $(seq 1 60); do
  curl -sf localhost:8080/actuator/health >/dev/null && break
  sleep 1
done

WARMUP=${WARMUP:-500}
SEED=$((BUYERS + WARMUP))
echo "== seed $SEED members ($BUYERS measured + $WARMUP warm-up)"
mysql_root cutline <<SQL
SET SESSION cte_max_recursion_depth = 1000000;
INSERT INTO member (email, password_hash, created_at)
WITH RECURSIVE seq (n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM seq WHERE n < $SEED)
SELECT CONCAT('buyer', n, '@cutline.test'), 'x', UTC_TIMESTAMP(6) FROM seq;
SQL

lock_metrics() {
  mysql_root -e "SHOW GLOBAL STATUS WHERE Variable_name IN
    ('Innodb_row_lock_waits','Innodb_row_lock_time','Innodb_row_lock_time_max','Innodb_deadlocks','Questions','Com_commit');"
}
echo "== warm-up ($WARMUP buyers on a separate drop, not recorded)"
# JIT 컴파일과 커넥션 풀이 데워지기 전의 첫 요청들이 기준선을 왜곡하지 않게 한 번 돌리고 버린다.
k6 run --quiet -e BUYERS="$WARMUP" -e STOCK=$((WARMUP / 3)) -e MEMBER_FROM=$((BUYERS + 1)) \
  -e SUMMARY_OUT="$OUT/warmup-summary.json" "$SCRIPT" > "$OUT/warmup-output.txt" 2>&1 || true

lock_metrics > "$OUT/mysql-status-before.tsv"
mysql_root -e "TRUNCATE performance_schema.events_statements_summary_by_digest;"

REDIS_PAUSE_AT_MS=${REDIS_PAUSE_AT_MS:-}
REDIS_PAUSE_MS=${REDIS_PAUSE_MS:-3000}
if [ -n "$REDIS_PAUSE_AT_MS" ]; then
  # k6 setup이 측정용 드롭을 만들면 그 오픈 시각을 읽어, 오픈 + REDIS_PAUSE_AT_MS에 Redis를 멈춘다.
  WARMUP_DROP=$(mysql_root cutline -e "SELECT COALESCE(MAX(id), 0) FROM drop_event")
  (
    for _ in $(seq 1 600); do
      OPENS=$(mysql_root cutline -e "SELECT FLOOR(UNIX_TIMESTAMP(opens_at) * 1000) FROM drop_event WHERE id > $WARMUP_DROP ORDER BY id LIMIT 1")
      [ -n "$OPENS" ] && break
      sleep 0.1
    done
    WAIT_MS=$((OPENS + REDIS_PAUSE_AT_MS - $(date +%s%3N)))
    [ "$WAIT_MS" -gt 0 ] && sleep "$(awk "BEGIN {print $WAIT_MS / 1000}")"
    docker pause cutline-redis >/dev/null
    echo "paused_at_ms_after_open: $(( $(date +%s%3N) - OPENS ))" > "$OUT/redis-pause.txt"
    sleep "$(awk "BEGIN {print $REDIS_PAUSE_MS / 1000}")"
    docker unpause cutline-redis >/dev/null
    echo "unpaused_at_ms_after_open: $(( $(date +%s%3N) - OPENS ))" >> "$OUT/redis-pause.txt"
  ) &
  PAUSER_PID=$!
fi

# Kafka 장애 (3단계 5일차): KAFKA_PAUSE_AT_MS=2000 KAFKA_PAUSE_MS=60000 이면 오픈 2초 뒤 Kafka 컨테이너를 60초 동안 일시 정지한다.
# 일시 정지는 연결은 살아 있는데 응답이 없는 브로커다. 릴레이는 보내지 못하고 아웃박스에 쌓이며, 주문·결제는 MySQL만 쓰므로 그대로여야 한다.
KAFKA_PAUSE_AT_MS=${KAFKA_PAUSE_AT_MS:-}
KAFKA_PAUSE_MS=${KAFKA_PAUSE_MS:-60000}
if [ -n "$KAFKA_PAUSE_AT_MS" ]; then
  WARMUP_DROP_K=$(mysql_root cutline -e "SELECT COALESCE(MAX(id), 0) FROM drop_event")
  (
    for _ in $(seq 1 600); do
      OPENS=$(mysql_root cutline -e "SELECT FLOOR(UNIX_TIMESTAMP(opens_at) * 1000) FROM drop_event WHERE id > $WARMUP_DROP_K ORDER BY id LIMIT 1")
      [ -n "$OPENS" ] && break
      sleep 0.1
    done
    WAIT_MS=$((OPENS + KAFKA_PAUSE_AT_MS - $(date +%s%3N)))
    [ "$WAIT_MS" -gt 0 ] && sleep "$(awk "BEGIN {print $WAIT_MS / 1000}")"
    docker pause cutline-kafka >/dev/null
    echo "paused_at_ms_after_open: $(( $(date +%s%3N) - OPENS ))" > "$OUT/kafka-pause.txt"
    sleep "$(awk "BEGIN {print $KAFKA_PAUSE_MS / 1000}")"
    docker unpause cutline-kafka >/dev/null
    echo "unpaused_at_ms_after_open: $(( $(date +%s%3N) - OPENS ))" >> "$OUT/kafka-pause.txt"
  ) &
  KAFKA_PAUSER_PID=$!
fi

# PG 장애 (3단계 6일차): PG_OUTAGE_AT_MS=2000 PG_OUTAGE_MS=10000 PG_OUTAGE_MODE=HANG|REFUSE
# 가짜 PG를 /internal/fake-pg 로 장애 상태로 바꿨다가 되돌린다. HANG은 응답 없는 PG(타임아웃까지 기다림), REFUSE는 연결 거부(즉시 실패).
PG_OUTAGE_AT_MS=${PG_OUTAGE_AT_MS:-}
PG_OUTAGE_MS=${PG_OUTAGE_MS:-10000}
PG_OUTAGE_MODE=${PG_OUTAGE_MODE:-HANG}
if [ -n "$PG_OUTAGE_AT_MS" ]; then
  WARMUP_DROP_P=$(mysql_root cutline -e "SELECT COALESCE(MAX(id), 0) FROM drop_event")
  (
    for _ in $(seq 1 600); do
      OPENS=$(mysql_root cutline -e "SELECT FLOOR(UNIX_TIMESTAMP(opens_at) * 1000) FROM drop_event WHERE id > $WARMUP_DROP_P ORDER BY id LIMIT 1")
      [ -n "$OPENS" ] && break
      sleep 0.1
    done
    WAIT_MS=$((OPENS + PG_OUTAGE_AT_MS - $(date +%s%3N)))
    [ "$WAIT_MS" -gt 0 ] && sleep "$(awk "BEGIN {print $WAIT_MS / 1000}")"
    curl -sf -X PUT localhost:8080/internal/fake-pg -H 'Content-Type: application/json' \
      -d "{\"outage\":\"$PG_OUTAGE_MODE\"}" >/dev/null
    echo "outage_${PG_OUTAGE_MODE}_at_ms_after_open: $(( $(date +%s%3N) - OPENS ))" > "$OUT/pg-outage.txt"
    sleep "$(awk "BEGIN {print $PG_OUTAGE_MS / 1000}")"
    curl -sf -X PUT localhost:8080/internal/fake-pg -H 'Content-Type: application/json' -d '{"outage":"NONE"}' >/dev/null
    echo "recovered_at_ms_after_open: $(( $(date +%s%3N) - OPENS ))" >> "$OUT/pg-outage.txt"
  ) &
  PG_OUTAGE_PID=$!
fi

# 1초마다 미발행 아웃박스 수, 가장 오래된 미발행 이벤트의 나이, 원장 줄 수를 기록한다 (오픈 기준 ms). 원장 소비가 끝날 때까지 돈다.
(
  while [ ! -f "$OUT/.sampler-stop" ]; do
    mysql_root cutline -e "
      SELECT FLOOR(UNIX_TIMESTAMP(NOW(3)) * 1000) - COALESCE((SELECT FLOOR(UNIX_TIMESTAMP(opens_at) * 1000) FROM drop_event ORDER BY id DESC LIMIT 1), 0),
             (SELECT COUNT(*) FROM outbox_event WHERE published_at IS NULL),
             COALESCE((SELECT TIMESTAMPDIFF(MICROSECOND, MIN(occurred_at), UTC_TIMESTAMP(6)) DIV 1000 FROM outbox_event WHERE published_at IS NULL), 0),
             (SELECT COUNT(*) FROM settlement_entry)" 2>/dev/null >> "$OUT/.backlog-raw" || true
    # 커넥션 풀: 쓰는 중 / 커넥션을 기다리는 스레드 수 (3단계 8일차: PG 지연이 결제 경로의 커넥션 점유를 늘리는지)
    printf "%s\t%s\t%s\n" "$(date +%s%3N)" \
      "$(curl -s localhost:8080/actuator/metrics/hikaricp.connections.active | jq -r '.measurements[0].value // empty' 2>/dev/null)" \
      "$(curl -s localhost:8080/actuator/metrics/hikaricp.connections.pending | jq -r '.measurements[0].value // empty' 2>/dev/null)" \
      >> "$OUT/.pool-raw" || true
    sleep 1
  done
) &
SAMPLER_PID=$!

# 컨테이너별 누적 CPU 시간(초). cgroup v1(cpuacct)과 v2(cpu.stat)를 모두 읽는다. k6 실행 전후 차이가 측정 중 쓴 CPU다.
container_cpu_seconds() {
  local id; id=$(docker inspect -f '{{.Id}}' "$1" 2>/dev/null) || { echo 0; return; }
  if [ -r "/sys/fs/cgroup/cpuacct/docker/$id/cpuacct.usage" ]; then
    awk '{printf "%.2f", $1 / 1e9}' "/sys/fs/cgroup/cpuacct/docker/$id/cpuacct.usage"
  else
    local f; f=$(ls /sys/fs/cgroup/system.slice/docker-"$id".scope/cpu.stat /sys/fs/cgroup/docker/"$id"/cpu.stat 2>/dev/null | head -1)
    [ -n "$f" ] && awk '/usage_usec/ {printf "%.2f", $2 / 1e6}' "$f" || echo 0
  fi
}
CPU_CONTAINERS="cutline-mysql cutline-redis cutline-kafka"
for c in $CPU_CONTAINERS; do echo "$c $(container_cpu_seconds "$c")"; done > "$OUT/.cpu-before"
K6_START=$(date +%s%3N)

echo "== run k6"
k6 run --quiet -e BUYERS="$BUYERS" -e STOCK="$STOCK" -e SUMMARY_OUT="$OUT/k6-summary.json" \
  "$SCRIPT" 2>&1 | tee "$OUT/k6-output.txt" \
  || echo "== k6 thresholds crossed (see k6-output.txt); collecting the rest anyway"

if [ -n "${PAUSER_PID:-}" ]; then
  wait "$PAUSER_PID" || true
  docker unpause cutline-redis >/dev/null 2>&1 || true
  echo "gate_skip_windows: $(grep -c 'stock gate unavailable' "$OUT/app.log" || true)" >> "$OUT/redis-pause.txt"
  cat "$OUT/redis-pause.txt"
fi

if [ -n "${KAFKA_PAUSER_PID:-}" ]; then
  wait "$KAFKA_PAUSER_PID" || true
  docker unpause cutline-kafka >/dev/null 2>&1 || true
  cat "$OUT/kafka-pause.txt"
fi

if [ -n "${PG_OUTAGE_PID:-}" ]; then
  wait "$PG_OUTAGE_PID" || true
  curl -sf -X PUT localhost:8080/internal/fake-pg -H 'Content-Type: application/json' -d '{"outage":"NONE"}' >/dev/null || true
  # k6가 끝난 직후의 측정 드롭 결제 상태 (UNKNOWN은 이후 복구 작업이 조회로 확정한다)
  mysql_root cutline -e "SELECT CONCAT('payment_', p.status), COUNT(*) FROM payment p JOIN orders o ON o.id = p.order_id
    WHERE o.drop_id = (SELECT MAX(id) FROM drop_event) GROUP BY p.status" >> "$OUT/pg-outage.txt"
  # 서킷 열림·닫힘과 입장 멈춤·재개 시각 (오픈 기준 ms, ADR-017)
  OPENS_P=$(mysql_root cutline -e "SELECT FLOOR(UNIX_TIMESTAMP(opens_at) * 1000) FROM drop_event ORDER BY id DESC LIMIT 1")
  grep -E 'pg approve circuit|queue admission (paused|resumed)' "$OUT/app.log" | while read -r ts rest; do
    echo "$(( $(date -d "$ts" +%s%3N) - OPENS_P ))ms $(echo "$rest" | grep -oE 'circuit State transition from [A-Z_]+ to [A-Z_]+|queue admission [a-z]+')"
  done >> "$OUT/pg-outage.txt" || true
  cat "$OUT/pg-outage.txt"
fi

if [ "$SCRIPT" = "drop-queue.js" ]; then
  # 공정성: 처음 누른 시각 순으로 앞에서 STOCK명 중 실제로 산 사람의 비율. 1.0이면 먼저 온 사람이 정확히 산 것이다.
  grep -o 'FAIR [0-9]* [a-z_0-9]*' "$OUT/k6-output.txt" | sort -k2,2n \
    | awk -v stock="$STOCK" '{n++; if ($3=="bought") {b++; if (n<=stock) e++}}
        END {printf "buyers_logged: %d\nbought: %d\nbought_among_first_%d_clicks: %d\nfairness: %.3f\n", n, b, stock, e, e/stock}' \
    > "$OUT/fairness.txt"
  cat "$OUT/fairness.txt"
fi

# k6 실행 동안 컨테이너가 쓴 CPU (코어·초, 평균 코어 수). 같은 4 vCPU를 나눠 쓰는 다른 프로세스의 몫을 남긴다.
K6_SECONDS=$(awk "BEGIN {print ($(date +%s%3N) - $K6_START) / 1000}")
{
  printf "container\tcpu_seconds\tavg_cores (k6 %.1fs)\n" "$K6_SECONDS"
  for c in $CPU_CONTAINERS; do
    before=$(awk -v c="$c" '$1 == c {print $2}' "$OUT/.cpu-before")
    after=$(container_cpu_seconds "$c")
    awk -v c="$c" -v b="$before" -v a="$after" -v t="$K6_SECONDS" 'BEGIN {printf "%s\t%.1f\t%.2f\n", c, a - b, (a - b) / t}'
  done
} > "$OUT/container-cpu.tsv"
rm -f "$OUT/.cpu-before"
cat "$OUT/container-cpu.tsv"

lock_metrics > "$OUT/mysql-status-after.tsv"
# 문장별 실행 횟수, 평균·최대 시간(ms), 잠금 대기 합계(ms). 핫 로우를 쥔 동안 무엇이 실행되는지 본다.
mysql_root -e "
  SELECT COUNT_STAR, ROUND(AVG_TIMER_WAIT/1e9, 2), ROUND(MAX_TIMER_WAIT/1e9, 2), ROUND(SUM_LOCK_TIME/1e9, 1),
         LEFT(REPLACE(DIGEST_TEXT, '\n', ' '), 140)
  FROM performance_schema.events_statements_summary_by_digest
  WHERE SCHEMA_NAME = 'cutline' ORDER BY SUM_TIMER_WAIT DESC LIMIT 12" > "$OUT/statement-digest.tsv"
# 아웃박스 릴레이가 밀린 이벤트를 다 보낼 때까지 기다린다 (최대 60초). 체커 규칙 outbox_published는 미발행 행이 없어야 통과한다.
DRAIN_START=$(date +%s%3N)
# 릴레이를 끈 비교 측정에서는 기다려도 줄지 않으므로 건너뛴다.
case "${APP_ARGS:-}" in *outbox.relay.enabled=false*) DRAIN_TRIES=1 ;; *) DRAIN_TRIES=120 ;; esac
for _ in $(seq 1 "$DRAIN_TRIES"); do
  UNPUBLISHED=$(mysql_root cutline -e "SELECT COUNT(*) FROM outbox_event WHERE published_at IS NULL" 2>/dev/null || echo 0)
  [ "${UNPUBLISHED:-0}" = "0" ] && break
  sleep 0.5
done
# 커밋부터 발행 표시까지 걸린 시간 (측정 대상 드롭). 소비까지의 지연은 5일차에 소비자 쪽에서 잰다.
mysql_root cutline -e "
  SELECT COUNT(*), ROUND(AVG(lag_ms)), MAX(lag_ms) FROM (
    SELECT TIMESTAMPDIFF(MICROSECOND, e.occurred_at, e.published_at) / 1000 AS lag_ms
    FROM outbox_event e JOIN orders o ON o.id = e.aggregate_id AND e.aggregate_type = 'order'
    WHERE o.drop_id = (SELECT MAX(id) FROM drop_event) AND e.published_at IS NOT NULL) t" 2>/dev/null \
  | awk -v u="${UNPUBLISHED:-0}" -v w="$(( $(date +%s%3N) - DRAIN_START ))" \
      '{printf "published: %s\navg_publish_lag_ms: %s\nmax_publish_lag_ms: %s\nunpublished_after_wait: %s\ndrain_wait_ms: %s\n", $1, $2, $3, u, w}' \
  > "$OUT/outbox-relay.txt" || true
cat "$OUT/outbox-relay.txt" 2>/dev/null || true
# 원장 소비자가 따라잡을 때까지 정합성 체커를 다시 돌린다 (최대 60초). ledger_matches_payments는 소비가 끝나야 통과한다.
LEDGER_START=$(date +%s%3N)
for _ in $(seq 1 60); do
  curl -s localhost:8080/internal/consistency > "$OUT/consistency.json"
  grep -q '"consistent":true' "$OUT/consistency.json" && break
  sleep 1
done
# 원장 (3단계 4일차): 종류별 줄 수와 금액 합, 이벤트 발생부터 원장 반영까지의 평균·최대 (측정 대상 드롭)
mysql_root cutline -e "
  SELECT e.entry_type, COUNT(*), SUM(e.gross_amount), SUM(e.fee_amount), SUM(e.payout_amount),
         ROUND(AVG(TIMESTAMPDIFF(MICROSECOND, e.occurred_at, e.created_at)) / 1000),
         ROUND(MAX(TIMESTAMPDIFF(MICROSECOND, e.occurred_at, e.created_at)) / 1000)
  FROM settlement_entry e JOIN orders o ON o.id = e.order_id
  WHERE o.drop_id = (SELECT MAX(id) FROM drop_event) GROUP BY e.entry_type" 2>/dev/null \
  | awk -v w="$(( $(date +%s%3N) - LEDGER_START ))" 'BEGIN {print "type\tcount\tgross\tfee\tpayout\tavg_lag_ms\tmax_lag_ms"} {print} END {print "# consistency_wait_ms: " w}' \
  > "$OUT/ledger.tsv" || true
cat "$OUT/ledger.tsv" 2>/dev/null || true
touch "$OUT/.sampler-stop"; wait "$SAMPLER_PID" 2>/dev/null || true; rm -f "$OUT/.sampler-stop"
{ printf "ms_after_open\tunpublished\toldest_unpublished_age_ms\tledger_entries\n"; cat "$OUT/.backlog-raw" 2>/dev/null; } > "$OUT/outbox-backlog.tsv"
rm -f "$OUT/.backlog-raw"
OPENS_M=$(mysql_root cutline -e "SELECT FLOOR(UNIX_TIMESTAMP(opens_at) * 1000) FROM drop_event ORDER BY id DESC LIMIT 1")
awk -v o="$OPENS_M" 'BEGIN {print "ms_after_open\tactive\tpending"} $2 != "" {print $1 - o "\t" $2 "\t" $3}' "$OUT/.pool-raw" > "$OUT/pool.tsv" 2>/dev/null || true
rm -f "$OUT/.pool-raw"
# 커넥션을 얻기까지 걸린 시간 (앱 기동 후 누적: 워밍업 포함). max는 최근 구간의 최대값
curl -s localhost:8080/actuator/metrics/hikaricp.connections.acquire \
  | jq -r '.measurements[] | "acquire_\(.statistic | ascii_downcase): \(.value)"' > "$OUT/pool-acquire.txt" 2>/dev/null || true
echo "pool_pending_max: $(awk 'NR > 1 && $3 > m {m = $3} END {print m + 0}' "$OUT/pool.tsv")" >> "$OUT/pool-acquire.txt"
# 결제 요청 → 결제 완료(OrderPaid 발생)까지 (3단계 8일차). 응답이 유실돼 결과를 모름(UNKNOWN)이었던 결제는 복구 작업이 확정하므로 길다.
# 1초를 넘은 결제만 따로 세어, "결과 모름 → 확정"에 걸린 시간을 본다.
mysql_root cutline -e "
  SELECT TIMESTAMPDIFF(MICROSECOND, p.created_at, e.occurred_at) / 1000
  FROM payment p JOIN orders o ON o.id = p.order_id
  JOIN outbox_event e ON e.aggregate_type = 'order' AND e.aggregate_id = p.order_id AND e.event_type = 'OrderPaid'
  WHERE o.drop_id = (SELECT MAX(id) FROM drop_event)" 2>/dev/null | sort -n \
  | awk '{a[NR] = $1; if ($1 > 1000) {s[++k] = $1}}
         function p(arr, n, q) { return n ? arr[int((n - 1) * q) + 1] : 0 }
         END {printf "paid n=%d p50=%.0f p99=%.0f max=%.0f\n", NR, p(a, NR, .5), p(a, NR, .99), a[NR];
              printf "over_1s n=%d p50=%.0f max=%.0f\n", k, p(s, k, .5), s[k]}' > "$OUT/payment-settle.txt" || true
cat "$OUT/payment-settle.txt" 2>/dev/null || true
# PG 웹훅 (3단계 9일차, ADR-018): 측정 대상 드롭 주문의 웹훅 처리 결과별 수, 받음 → 처리 지연,
# 웹훅이 확정한 결제(APPLIED = 응답을 못 받은 결제)의 결제 요청 → 결제 완료 시간
pct2() { sort -n | awk '{v[NR]=$1} END {if (NR==0) {print "n=0"; exit} printf "n=%d p50=%.0f p95=%.0f max=%.0f\n", NR, v[int((NR-1)*0.5)+1], v[int((NR-1)*0.95)+1], v[NR]}'; }
{
  mysql_root cutline -e "
    SELECT CONCAT('outcome_', COALESCE(w.outcome, w.status)), COUNT(*) FROM pg_webhook_event w JOIN orders o ON o.id = w.order_id
    WHERE o.drop_id = (SELECT MAX(id) FROM drop_event) GROUP BY 1 ORDER BY 1" 2>/dev/null | tr '\t' ' '
  echo "process_lag_ms $(mysql_root cutline -e "
    SELECT TIMESTAMPDIFF(MICROSECOND, w.received_at, w.processed_at) / 1000 FROM pg_webhook_event w JOIN orders o ON o.id = w.order_id
    WHERE o.drop_id = (SELECT MAX(id) FROM drop_event) AND w.processed_at IS NOT NULL" 2>/dev/null | pct2)"
  echo "applied_settle_ms $(mysql_root cutline -e "
    SELECT TIMESTAMPDIFF(MICROSECOND, p.created_at, e.occurred_at) / 1000
    FROM pg_webhook_event w JOIN payment p ON p.order_id = w.order_id
    JOIN outbox_event e ON e.aggregate_id = p.order_id AND e.aggregate_type = 'order' AND e.event_type = 'OrderPaid'
    JOIN orders o ON o.id = p.order_id
    WHERE o.drop_id = (SELECT MAX(id) FROM drop_event) AND w.outcome = 'APPLIED'" 2>/dev/null | pct2)"
} > "$OUT/webhook.txt"
cat "$OUT/webhook.txt"
# 이벤트별 지연 (측정 대상 드롭): 발생 → 발행 표시, 발생 → 원장 반영(OrderPaid만). p50·p95·p99·최대를 낸다.
mysql_root cutline -e "
  SELECT TIMESTAMPDIFF(MICROSECOND, e.occurred_at, e.published_at) / 1000,
         COALESCE(TIMESTAMPDIFF(MICROSECOND, s.occurred_at, s.created_at) / 1000, '')
  FROM outbox_event e JOIN orders o ON o.id = e.aggregate_id AND e.aggregate_type = 'order'
  LEFT JOIN settlement_entry s ON s.event_id = e.event_id
  WHERE o.drop_id = (SELECT MAX(id) FROM drop_event) AND e.published_at IS NOT NULL" 2>/dev/null > "$OUT/.lags" || true
pct() { sort -n | awk '{v[NR]=$1} END {if (NR==0) {print "n=0"; exit} printf "n=%d p50=%.0f p95=%.0f p99=%.0f max=%.0f\n", NR, v[int(NR*0.50)+(NR*0.50>int(NR*0.50))], v[int(NR*0.95)+(NR*0.95>int(NR*0.95))], v[int(NR*0.99)+(NR*0.99>int(NR*0.99))], v[NR]}'; }
{
  echo "publish_lag_ms $(cut -f1 "$OUT/.lags" | grep -v '^$' | pct)"
  echo "ledger_lag_ms $(cut -f2 "$OUT/.lags" | grep -v '^$' | pct)"
} > "$OUT/event-lag.txt"
rm -f "$OUT/.lags"
cat "$OUT/event-lag.txt"
# 측정 대상 드롭의 아웃박스 이벤트 수 (3단계). 상태 전이마다 1건이어야 한다 (체커 규칙 order_events_recorded).
mysql_root cutline -e "
  SELECT e.event_type, COUNT(*) FROM outbox_event e JOIN orders o ON o.id = e.aggregate_id AND e.aggregate_type = 'order'
  WHERE o.drop_id = (SELECT MAX(id) FROM drop_event) GROUP BY e.event_type ORDER BY e.event_type" > "$OUT/outbox-events.tsv" 2>/dev/null || true
# 관문 토큰과 MySQL 남은 재고 (ADR-009: 토큰 <= 남은 재고여야 한다)
LAST_DROP=$(mysql_root cutline -e "SELECT MAX(id) FROM drop_event")
echo "drop_id=$LAST_DROP redis_tokens=$(docker exec cutline-redis redis-cli HGET "gate:{$LAST_DROP}" stock) mysql_remaining=$(mysql_root cutline -e "SELECT remaining_qty FROM drop_event WHERE id = $LAST_DROP")" > "$OUT/gate.txt"
# 오픈 시각부터 마지막 재고가 팔릴 때까지 걸린 시간 (측정 대상 드롭 = 가장 최근 드롭)
mysql_root cutline -e "
  SELECT d.id, d.total_qty, COUNT(o.id),
         TIMESTAMPDIFF(MICROSECOND, d.opens_at, MIN(o.created_at)) DIV 1000,
         TIMESTAMPDIFF(MICROSECOND, d.opens_at, MAX(o.created_at)) DIV 1000
  FROM drop_event d JOIN orders o ON o.drop_id = d.id
  WHERE d.id = (SELECT MAX(id) FROM drop_event)
  GROUP BY d.id, d.total_qty, d.opens_at" \
  | awk '{print "drop_id: "$1"\ntotal_qty: "$2"\norders: "$3"\nfirst_order_after_open_ms: "$4"\nsold_out_after_open_ms: "$5}' \
  > "$OUT/sellout.txt"
cat "$OUT/sellout.txt"

{
  echo "date_utc: $(date -u +%FT%TZ)"
  echo "cpu: $(nproc) x $(grep -m1 'model name' /proc/cpuinfo | cut -d: -f2 | xargs)"
  echo "memory_gb: $(free -g | awk '/Mem:/ {print $2}')"
  echo "os: $(uname -sr)"
  echo "java: $(java -version 2>&1 | grep -m1 version)"
  echo "jvm_heap: 1g"
  echo "k6: $(k6 version | head -1)"
  echo "mysql: $(mysql_root -e 'SELECT @@version')"
  echo "redis: $(docker exec cutline-redis redis-server --version | cut -d' ' -f3)"
  echo "innodb_buffer_pool_mb: $(mysql_root -e 'SELECT @@innodb_buffer_pool_size DIV 1048576')"
  if [ "$KAFKA" = "on" ]; then
    echo "kafka: $(docker inspect --format '{{.Config.Image}}' cutline-kafka) (KRaft single broker, heap 512m)"
  else
    echo "kafka: (stopped)"
  fi
  echo "hikari_max_pool: $HIKARI_MAX"
  echo "tomcat_max_threads: 200 (default)"
  echo "buyers: $BUYERS"
  echo "stock: $STOCK"
  echo "script: $SCRIPT"
  echo "app_args: ${QUEUE_ARGS:+$QUEUE_ARGS }${APP_ARGS:-(none)}"
  if [ -n "$KAFKA_PAUSE_AT_MS" ]; then
    echo "kafka_pause: at ${KAFKA_PAUSE_AT_MS}ms after open for ${KAFKA_PAUSE_MS}ms"
  fi
  if [ -n "$PG_OUTAGE_AT_MS" ]; then
    echo "pg_outage: $PG_OUTAGE_MODE at ${PG_OUTAGE_AT_MS}ms after open for ${PG_OUTAGE_MS}ms"
  fi
  if [ -n "$REDIS_PAUSE_AT_MS" ]; then
    echo "redis_pause: at ${REDIS_PAUSE_AT_MS}ms after open for ${REDIS_PAUSE_MS}ms"
  else
    echo "redis_pause: (none)"
  fi
  echo "git_commit: $(git -C "$ROOT" rev-parse --short HEAD)$(git -C "$ROOT" diff --quiet -- backend || echo "-dirty")"
  echo "topology: k6, backend, MySQL, Redis$( [ "$KAFKA" = "on" ] && echo ", Kafka") all on one host (docker for MySQL, Redis, Kafka)"
} > "$OUT/environment.txt"

echo "== results in $OUT"
cat "$OUT/consistency.json"; echo
