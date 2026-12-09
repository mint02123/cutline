# k6 부하 테스트

## 드롭 오픈 기준선 (`drop-rush.js`)
구매자 N명이 오픈 순간에 몰려 주문하고 일부가 결제하는 상황을 재현한다. 끝에 정합성 체커를 돌린다.

```bash
docker compose up -d mysql                 # 저장소 루트에서
(cd backend && ./gradlew bootJar)
cd load-test/k6
BUYERS=3000 STOCK=1000 ./run-baseline.sh b3000-s1000-pool10
```

`run-baseline.sh`는 DB 초기화 → 앱 기동 → 회원 시드 → 워밍업 → 측정 → 정합성 확인 → 환경 기록을 한 번에 한다.
결과는 `load-test/results/<이름>/`에 남는다.

| 변수 | 기본값 | 설명 |
| --- | --- | --- |
| `BUYERS` | 3000 | 구매자 수 (가상 사용자 수) |
| `STOCK` | 1000 | 드롭 재고 |
| `HIKARI_MAX` | 10 | 앱 커넥션 풀 크기 |
| `WARMUP` | 500 | 워밍업 구매자 수 (기록 안 함) |
| `APP_ARGS` | 없음 | 앱에 덧붙일 설정 (예: `--cutline.order.sold-out-precheck=false`). `environment.txt`에 기록된다 |
| `REDIS_PAUSE_AT_MS` | 없음 | 정하면 오픈 뒤 이 시각에 Redis 컨테이너를 일시 정지한다 (`docker pause`, ADR-010). `redis-pause.txt`에 실제 정지 시각과 관문 건너뛰기 횟수를 남긴다 |
| `REDIS_PAUSE_MS` | 3000 | Redis 일시 정지 시간 |
| `KAFKA` | on | `on`이면 Kafka 컨테이너를 켜고 이벤트 토픽을 비운 뒤 잰다 (3단계부터). `off`면 컨테이너를 멈춘다 (2단계와 같은 조건) |
| `KAFKA_PAUSE_AT_MS`, `KAFKA_PAUSE_MS` | (없음), 60000 | 오픈 뒤 AT_MS에 Kafka 컨테이너를 MS 동안 일시 정지 (3단계 5일차). `kafka-pause.txt`에 실제 시각 |
| `PG_OUTAGE_AT_MS`, `PG_OUTAGE_MS`, `PG_OUTAGE_MODE` | (없음), 10000, HANG | 오픈 뒤 AT_MS에 가짜 PG를 MS 동안 장애 상태로 (3단계 6일차). HANG은 응답 없음(시간 초과까지 대기), REFUSE는 연결 거부. `pg-outage.txt`에 시각과 결제 상태 |
| `PAY_RATIO` | 0.8 | 주문 성공 후 결제 비율 (k6 `-e`로 전달) |
| `PAY_RETRIES`, `PAY_RETRY_SEC` | 0, 3 | `drop-queue.js`: 결제가 503(결제사 장애)이면 몇 초 뒤 몇 번 다시 누를지 (3단계 7일차) |
| `ARRIVAL_MS` | 1000 | 오픈 시각 전후 도착 폭 (k6 `-e`로 전달) |

측정이 끝나면 `container-cpu.tsv`에 k6가 도는 동안 MySQL·Redis·Kafka 컨테이너가 쓴 CPU(코어·초, 평균 코어 수)를 남긴다.
k6·앱과 같은 4 vCPU를 나눠 쓰는 몫을 보기 위해서다.

3단계 3일차부터는 정합성 체커를 돌리기 전에 아웃박스 릴레이가 밀린 이벤트를 다 보낼 때까지 최대 30초 기다리고, `outbox-relay.txt`에 발행 건수, 커밋부터 발행 표시까지의 평균·최대 지연, 남은 미발행 행 수, 기다린 시간을 남긴다 (릴레이를 끈 측정은 기다리지 않는다).
4일차부터는 원장 소비자가 따라잡을 때까지 체커를 최대 30초 다시 돌리고, `ledger.tsv`에 원장 종류별 줄 수·금액 합과 이벤트 발생부터 원장 반영까지의 평균·최대 지연을 남긴다.
5일차부터는 `event-lag.txt`(이벤트별 발행·원장 지연 p50/p95/p99/최대)와 `outbox-backlog.tsv`(1초마다 미발행 수, 가장 오래된 미발행 이벤트의 나이, 원장 줄 수, 오픈 기준 ms)를 남긴다.

`drop-rush.js`는 대기열을 거치지 않으므로 `run-baseline.sh`가 앱을 `--cutline.queue.enforce-admission=false`로 띄운다
(주문 API가 입장 토큰을 요구하지 않음). 2-1, 2-2 측정과 같은 조건이다.

필요한 것: Docker Compose (MySQL, Redis), k6 v1.x, Java 21. 결과 해석은 `docs/reports/phase1-baseline.md`를 본다.
