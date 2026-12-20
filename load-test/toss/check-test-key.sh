#!/usr/bin/env bash
# 토스 테스트 키 확인 (3단계 10일차, ADR-019). 결제위젯 없이 부를 수 있는 것만 부른다: 인증, 주문 번호 조회(없는 주문), 거래 조회.
#   TOSS_SECRET_KEY=test_sk_... ./check-test-key.sh [startDate] [endDate]
# 결과는 results/toss-check-<시각>.txt 에 남는다. 키는 기록하지 않는다.
set -euo pipefail
: "${TOSS_SECRET_KEY:?TOSS_SECRET_KEY (test_sk_...) is required}"
case "$TOSS_SECRET_KEY" in test_*) ;; *) echo "refusing: only test keys (test_...)" >&2; exit 1 ;; esac
BASE=${TOSS_BASE_URL:-https://api.tosspayments.com}
START=${1:-$(date -d '7 days ago' +%Y-%m-%dT00:00:00)}
END=${2:-$(date +%Y-%m-%dT23:59:59)}
AUTH="Authorization: Basic $(printf '%s:' "$TOSS_SECRET_KEY" | base64 | tr -d '\n')"
OUT="$(dirname "$0")/../results/toss-check-$(date +%Y%m%d-%H%M%S).txt"
mkdir -p "$(dirname "$OUT")"

call() { # name, path
  local status body
  body=$(curl -sS -w '\n%{http_code}' -H "$AUTH" "$BASE$2")
  status=$(tail -n1 <<<"$body"); body=$(sed '$d' <<<"$body")
  printf '== %s\nGET %s\nstatus: %s\n%s\n\n' "$1" "$2" "$status" "$(head -c 2000 <<<"$body")"
}

{
  echo "date_utc: $(date -u +%FT%TZ)"
  echo "key_type: $(cut -d_ -f1-2 <<<"$TOSS_SECRET_KEY")_..."
  # 없는 주문: 404 NOT_FOUND_PAYMENT를 기대 (우리 구현은 NOT_FOUND로 읽는다). 401이면 키, 403이면 결제위젯 키(test_gsk)로 부른 것.
  call "inquire unknown order" "/v1/payments/orders/cutline-order-check-$(date +%s)"
  # 거래 조회: 테스트 결제가 있으면 목록이 온다. 설계의 열린 질문 "테스트 환경 거래 조회가 값을 주는가"
  call "transactions" "/v1/transactions?startDate=$START&endDate=$END&limit=10"
} | tee "$OUT"
echo "saved: $OUT"
