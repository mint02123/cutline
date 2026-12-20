#!/usr/bin/env bash
# 정산 배치 측정 (3단계 13일차). 합성 원장(seed-ledger.sql)으로 원장 크기 x 청크 크기별 정산 시간과 재시작 시간을 잰다.
#
# 사용: ./run-settlement.sh [결과폴더이름]
#   SIZES="10000 100000 1000000"  하루 원장 줄 수
#   CHUNKS="100 500 1000"         청크 크기 (판매자 수 단위)
#   RUNS=3                        조건마다 반복
#   SELLERS_PER=100               판매자 한 명당 원장 줄 수 (판매자 수 = 줄 수 / 이 값)
#   RESTART_CHUNK=500             재시작 측정 청크 크기. 청크 절반째에서 실패시키고 다시 돌린다
# 필요: docker compose (MySQL), Java 21, ./gradlew bootJar 로 만든 jar
# 데이터는 합성이다: 실제 주문 흐름 없이 원장과 아웃박스 줄만 만든다 (seed-ledger.sql 머리말).
set -euo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
ROOT=$(cd "$HERE/../.." && pwd)
NAME=${1:-p3d13-settlement}
OUT="$ROOT/load-test/results/$NAME"
SIZES=${SIZES:-"10000 100000 1000000"}
CHUNKS=${CHUNKS:-"100 500 1000"}
RUNS=${RUNS:-3}
SELLERS_PER=${SELLERS_PER:-100}
RESTART_CHUNK=${RESTART_CHUNK:-500}
DAY=2026-11-01
JAR=$(ls "$ROOT"/backend/build/libs/cutline-backend-*-SNAPSHOT.jar | grep -v plain | head -1)
mkdir -p "$OUT"

mysql_root() { docker exec -i cutline-mysql mysql -uroot -proot --batch --skip-column-names "$@" 2>/dev/null; }

APP_PID=
start_app() {
  java -Xms1g -Xmx1g -jar "$JAR" --logging.level.root=WARN \
    --cutline.settlement.batch.chunk-size="$1" \
    --cutline.settlement.batch.schedule.enabled=false \
    --cutline.settlement.ledger.enabled=false --cutline.outbox.relay.enabled=false \
    > "$OUT/app-$1.log" 2>&1 &
  APP_PID=$!
  for _ in $(seq 1 90); do curl -sf localhost:8080/actuator/health >/dev/null && return; sleep 1; done
  echo "app did not start" >&2; exit 1
}
stop_app() { kill "$APP_PID" 2>/dev/null || true; wait "$APP_PID" 2>/dev/null || true; }
trap stop_app EXIT

clear_settlement() {
  mysql_root cutline -e "SET FOREIGN_KEY_CHECKS=0; TRUNCATE seller_settlement; TRUNCATE settlement_day;
    TRUNCATE BATCH_STEP_EXECUTION_CONTEXT; TRUNCATE BATCH_JOB_EXECUTION_CONTEXT; TRUNCATE BATCH_STEP_EXECUTION;
    TRUNCATE BATCH_JOB_EXECUTION_PARAMS; TRUNCATE BATCH_JOB_EXECUTION; TRUNCATE BATCH_JOB_INSTANCE; SET FOREIGN_KEY_CHECKS=1;"
}

# 실행 하나: 전체(HTTP) 시간, 잡 시간, 단계별 시간(ms), 읽은 판매자 수, 커밋 수
run_once() {
  local t0 t1 http
  t0=$(date +%s%3N)
  http=$(curl -s -o /dev/null -w '%{http_code}' -X POST "localhost:8080/internal/settlement/run?date=$DAY")
  t1=$(date +%s%3N)
  local job steps
  job=$(mysql_root cutline -e "SELECT ROUND(TIMESTAMPDIFF(MICROSECOND, START_TIME, END_TIME) / 1000) FROM BATCH_JOB_EXECUTION
    ORDER BY JOB_EXECUTION_ID DESC LIMIT 1")
  steps=$(mysql_root cutline -e "SELECT GROUP_CONCAT(CONCAT(STEP_NAME, '=', ROUND(TIMESTAMPDIFF(MICROSECOND, START_TIME, END_TIME) / 1000),
    'ms/read', READ_COUNT, '/commit', COMMIT_COUNT) ORDER BY STEP_EXECUTION_ID SEPARATOR ' ') FROM BATCH_STEP_EXECUTION
    WHERE JOB_EXECUTION_ID = (SELECT MAX(JOB_EXECUTION_ID) FROM BATCH_JOB_EXECUTION)")
  echo -e "$http\t$((t1 - t0))\t$job\t$steps"
}

{
  echo "date_utc: $(date -u +%FT%TZ)"
  echo "cpu: $(nproc) x $(grep -m1 'model name' /proc/cpuinfo | cut -d: -f2 | xargs)"
  echo "memory_gb: $(free -g | awk '/Mem:/{print $2}')"
  echo "java: $(java -version 2>&1 | grep -m1 version)"
  echo "mysql: $(mysql_root -e 'SELECT VERSION()')"
  echo "innodb_buffer_pool_mb: $(( $(mysql_root -e 'SELECT @@innodb_buffer_pool_size') / 1024 / 1024 ))"
  echo "sizes: $SIZES  chunks: $CHUNKS  runs: $RUNS  sellers_per: $SELLERS_PER"
  echo "data: synthetic ledger + outbox rows (load-test/settlement/seed-ledger.sql)"
} > "$OUT/environment.txt"

echo -e "entries\tsellers\tchunk\trun\thttp\ttotal_ms\tjob_ms\tsteps" > "$OUT/results.tsv"
echo -e "entries\tsellers\tchunk\tfail_on_chunk\tfirst_http\tfirst_ms\trestart_ms\trestart_steps" > "$OUT/restart.tsv"

for n in $SIZES; do
  sellers=$((n / SELLERS_PER))
  echo "== $n entries, $sellers sellers: reset and seed"
  mysql_root -e "DROP DATABASE IF EXISTS cutline; CREATE DATABASE cutline; GRANT ALL ON cutline.* TO 'cutline'@'%';"
  start_app 500; stop_app        # Flyway로 스키마만 만든다
  s0=$(date +%s)
  { echo "SET @day='$DAY', @n=$n, @sellers=$sellers;"; cat "$HERE/seed-ledger.sql"; } \
    | docker exec -i cutline-mysql mysql -uroot -proot cutline 2>&1 | grep -v "Using a password" || true
  seeded=$(mysql_root cutline -e "SELECT COUNT(*) FROM settlement_entry")
  [ "$seeded" = "$n" ] || { echo "seed failed: $seeded rows" >&2; exit 1; }
  echo "seed_${n}_s: $(( $(date +%s) - s0 ))" >> "$OUT/environment.txt"
  mysql_root cutline -e "ANALYZE TABLE settlement_entry, outbox_event" >/dev/null

  for c in $CHUNKS; do
    start_app "$c"
    clear_settlement; run_once >/dev/null   # 워밍업 (기록 안 함)
    for r in $(seq 1 "$RUNS"); do
      clear_settlement
      line=$(run_once)
      echo -e "$n\t$sellers\t$c\t$r\t$line" | tee -a "$OUT/results.tsv"
    done
    if [ "$c" = "$RESTART_CHUNK" ]; then
      chunks=$(( (sellers + c - 1) / c )); fail=$(( chunks / 2 > 0 ? chunks / 2 + 1 : 1 ))
      clear_settlement
      curl -sf -X PUT "localhost:8080/internal/settlement/faults?failOnChunk=$fail" >/dev/null
      first=$(run_once); second=$(run_once)
      echo -e "$n\t$sellers\t$c\t$fail\t$(cut -f1,2 <<<"$first")\t$(cut -f2 <<<"$second")\t$(cut -f4 <<<"$second")" | tee -a "$OUT/restart.tsv"
    fi
    stop_app
  done
done
echo "== results in $OUT"
