# 컷라인 (CUTLINE)

한정판 스니커즈·피규어 드롭 커머스 백엔드입니다. 오픈 순간 몰리는 주문 속에서도
**초과판매 0건, 중복결제 0건**을 지키고, 장애 상황에서도 그 약속이 유지된다는 것을 측정으로 증명하는 것이 목표입니다.

## 이 프로젝트가 증명하려는 것
1. **장애 중 정합성**: 서버가 죽거나, Redis가 넘어가거나, 결제 응답이 늦어도 초과판매·중복결제 0건
2. **수평 확장**: 서버를 늘릴 때 처리량이 얼마나 늘어나는지 곡선으로 제시
3. **운영 자동화**: 나쁜 배포는 자동 롤백, 인프라는 코드로 재생성

모든 수치는 `load-test/k6/`의 스크립트와 측정 환경을 함께 공개합니다.

## 현재 단계
| 단계 | 내용 | 상태 |
| --- | --- | --- |
| 1 | 도메인 코어 (MySQL만으로 정합성 증명, 기준선 측정) | **완료** |
| 2 | 대기열과 성능 개선 (Redis) | **완료** |
| 3 | 결제 안정성과 정산 (PG, Kafka, Spring Batch) | **완료** |
| 4 | 프론트엔드 (Next.js) | 예정 |
| 5 | 클라우드 인프라 (Terraform, EKS, ArgoCD, 관측) | 예정 |
| 6 | 수평 확장과 장애 주입 | 예정 |
| 7 | 배포 자동화와 재해 복구 | 예정 |

## 1단계 결과 한눈에 보기
MySQL 하나만으로 드롭 오픈을 받아 낸 기준선입니다. 자세한 분석은 [1단계 성능 기준선](docs/reports/phase1-baseline.md)에 있습니다.

| 구매자 (재고 1,000개) | 매진까지 | 처리량 | 주문 성공 p95 | 품절 응답 p95 | 5xx | 초과판매·중복결제 |
| --- | --- | --- | --- | --- | --- | --- |
| 1,000 | 5.66초 | 177건/초 | 4.35초 | - | 0 | 0 |
| 3,000 | 5.19초 | 193건/초 | 4.93초 | 7.26초 | 0 | 0 |
| 5,000 | 4.82초 | 208건/초 | 4.82초 | 9.17초 | 0 | 0 |

- **정합성은 완벽했습니다.** 모든 실행에서 주문은 정확히 1,000건이었고, 끝난 뒤 정합성 체커 6개 규칙이 모두 통과했습니다.
- **속도는 재고 행 하나가 정했습니다.** 주문 한 건이 `drop_event` 행을 약 5ms 쥐므로 초당 200건 안팎이 상한입니다.
  커넥션 풀을 10→50으로 늘려도, fsync를 꺼도 매진 시간은 그대로였고 행 잠금 대기만 52초→456초로 늘었습니다.
- **품절된 사람도 같은 줄에 섭니다.** 조건이 거짓인 UPDATE도 행을 잠그기 때문에 품절 응답이 성공 응답보다 느립니다.
  2단계의 첫 개선은 이 줄을 잠금 없이 걸러 내는 것입니다.

측정 환경(4 vCPU 한 대에 k6·앱·MySQL 동거)과 원자료는 `load-test/results/`에 함께 있습니다. 이 수치는 같은 환경에서 전후를 비교하는 용도입니다.

## 2단계 결과 한눈에 보기
같은 환경에서 품절 선판정 → Redis 관문 → 대기열을 차례로 넣었습니다. 목표 대비 정리와 남은 한계는 [2단계 종합](docs/reports/phase2-summary.md)에 있습니다.

| 구매자 3,000명, 재고 1,000개 | 1단계 기준선 | 2단계 최종 (대기열, 입장 100명/초) | 2단계 목표 |
| --- | --- | --- | --- |
| 주문 성공 p95 (입장 후부터) | 4.93초 | **0.46초** | 1초 이하 |
| 결제 p95 | 5.49초 | **0.17초** | 500ms 이하 |
| 품절 응답 p95 | 7.26초 | 관문 0.94초 / 대기열에서는 매진 안내까지 15.74초 | 100ms 이하 (미달) |
| 매진까지 | 5.19초 | 11.41초 | 1차 목표 아님 |
| 5xx, 초과판매·중복결제 | 0 | 0 (Redis 3초 정지 중에도) | 0 |

- **산 사람의 대기를 멈춘 화면에서 "내 앞에 N명" 화면으로 옮겼습니다.** 서버가 요청을 쥐고 기다리지 않고 순번을 주고 돌려보내며, 입장 속도는 측정으로 정했습니다 (ADR-012).
- **병목을 하나 풀 때마다 줄이 어디로 옮겨 가는지 쟀습니다.** Redis 관문으로 품절자를 MySQL 앞에서 돌려보냈지만, 줄이 Tomcat 스레드 앞으로 옮겨 가서 가상 스레드를 켜고서야 품절 응답이 빨라졌습니다 (ADR-011).
- **측정이 버그 4개를 찾았습니다.** Redis 복구 직후 토큰이 MySQL 재고보다 많아지는 문제 2개, 관문과 MySQL의 오픈 판정 불일치, 재고보다 많이 입장시키는 문제입니다. 모두 고친 뒤 같은 조건으로 다시 쟀습니다.
- **하지 않은 것도 근거와 함께 남겼습니다.** 재고 행 분할은 지금 병목이 아니어서 6단계로 미뤘고 (ADR-013), 품절 100ms 목표는 대기열에서 의미가 바뀌어 미달로 적었습니다.

## 3단계 결과 한눈에 보기
결제사(PG)·Kafka 장애 속에서도 돈이 새지 않는지, 그 돈이 판매자 정산까지 맞는지를 다뤘습니다. 목표 대비와 면접 예상 질문은 [3단계 종합](docs/reports/phase3-summary.md)에 있습니다.

| 상황 | 결과 |
| --- | --- |
| PG 응답 5% 유실 | 결과 모름 결제를 웹훅·재조회로 약 1초 안에 확정, 중복결제 0 |
| PG 10초 무응답 / 연결 거부 | 대기열·주문은 그대로, 서킷이 5초 / 0.2초 안에 열려 입장을 멈춤 |
| Kafka 60초 정지 | 주문·매진 시간 그대로, 복구 3초 안에 원장까지 따라잡음, 유실 0 |
| 합성 원장 100만 줄 정산 | 136초 → 12초 (측정으로 페이징 리더 문제를 찾아 수정) |
| 결제 ↔ 원장 ↔ PG 대사 | 부하 2회에서 정합성 규칙 12개 위반 0 |

- **이벤트는 상태 변경과 같은 트랜잭션에 남깁니다** (아웃박스, ADR-014·015). 대가로 주문 p95가 27% 늘었고 목표(10%)는 미달로 적었습니다.
- **결과를 모르는 결제를 실패로 단정하지 않습니다.** 승인은 재시도하지 않고 조회로 확정하며, 서명 없는 웹훅은 "다시 물어볼 신호"로만 씁니다 (ADR-016·018).
- **측정이 설계 문제 3개를 찾았습니다.** 가상 스레드의 스케줄러 스레드 공유로 Kafka 정지가 대기열을 멈춘 것, 응답 없는 PG를 서킷이 늦게 감지한 것, 정산 리더가 페이지마다 원장을 다시 묶은 것입니다.

## 핵심 설계 원칙
- **최종 판단은 MySQL** ([ADR-001](docs/adr/0001-mysql-is-the-source-of-truth.md)): 재고·한도·주문 상태는 조건부 UPDATE 한 번으로 바꾸고, 영향 행이 0이면 실패로 본다.
- **DB 제약이 마지막 방어선**: `CHECK (remaining_qty >= 0)`, 유니크 키로 코드 버그도 막는다.
- **잠금 순서를 하나로 고정**: 주문은 재고 행부터, 결제는 주문 행부터 잠그고, 없는 행은 `FOR UPDATE`하지 않는다. 데드락 두 건을 재현하고 고친 기록이 트러블슈팅 002, 003이다.
- **결제 응답 유실 대비** ([ADR-006](docs/adr/0006-unknown-payment-and-reconcile.md)): PG 응답이 없으면 UNKNOWN으로 두고 조회로 확정하며, 그동안 주문을 만료시키지 않는다. 이미 끝난 주문에 승인이 오면 환불로 보상한다.
- **정합성을 코드로 검사**: [`docs/consistency-checks.sql`](docs/consistency-checks.sql)의 12개 규칙(Redis 토큰 ≤ MySQL 재고, 원장 ↔ 결제, 정산 ↔ 원장, PG ↔ 결제 포함)을 동시성 테스트와 부하 테스트가 끝날 때마다 돌린다.

## API
| 메서드 | 경로 | 설명 |
| --- | --- | --- |
| POST | `/api/sellers/{sellerId}/products` | 상품 등록 |
| POST | `/api/sellers/{sellerId}/drops` | 드롭 생성 (오픈 시각, 재고, 1인 한도, 결제 대기 시간) |
| GET | `/api/drops/{dropId}` | 드롭 조회 (남은 재고, 상태) |
| POST | `/api/drops/{dropId}/queue` | 대기열 줄 서기 (다시 눌러도 자리는 하나) |
| GET | `/api/drops/{dropId}/queue/me` | 내 순번, 예상 대기, 다음 조회 간격. 입장하면 입장 토큰 |
| POST | `/api/drops/{dropId}/orders` | 주문 (`Idempotency-Key`, `X-Admission-Token` 헤더 필수, 재고와 한도를 결제 대기 시간 동안 점유) |
| GET | `/api/orders/{orderId}` | 주문 조회 |
| POST | `/api/orders/{orderId}/payments` | 결제 확정 (200 승인, 202 결과 확인 중) |
| POST | `/api/orders/{orderId}/cancel` | 취소 (결제 전 취소, 결제 후 환불) |
| GET | `/api/me/orders?cursor=&size=` | 내 주문 목록 (커서 페이지) |
| GET | `/internal/consistency` | 정합성 체커 실행 결과 |

오류 코드는 [`docs/errors.md`](docs/errors.md)에 정리했습니다.

## 로컬 실행
```bash
docker compose up -d          # MySQL 8.4, Redis 7.4, Kafka 4.1 (KRaft)
cd backend
./gradlew bootRun             # http://localhost:8080/actuator/health
./gradlew test                # Testcontainers로 실제 MySQL에서 테스트 (Docker 필요)
```

부하 테스트 (k6 필요, 자세한 내용은 [`load-test/k6/README.md`](load-test/k6/README.md)):
```bash
cd backend && ./gradlew bootJar && cd ../load-test/k6
BUYERS=3000 STOCK=1000 ./run-baseline.sh   # DB 초기화 → 앱 기동 → 시드 → 워밍업 → 측정 → 정합성 확인
```

## 기술 스택
Java 21 (가상 스레드) · Spring Boot 4.1 · Spring Data JPA · MySQL 8.4 · Redis 7.4 (Lua) · Kafka 4.1 · Flyway · JUnit 5 · Testcontainers · k6 · GitHub Actions

## 문서 지도
**설계 결정 (ADR)**: 고려한 대안, 결정, 포기한 것
- [001 최종 판단은 MySQL이 한다](docs/adr/0001-mysql-is-the-source-of-truth.md)
- [002 재고 차감은 조건부 UPDATE 한 번으로](docs/adr/0002-conditional-update-for-stock.md)
- [003 1인 구매 한도는 별도 테이블의 조건부 upsert로](docs/adr/0003-purchase-limit-upsert.md)
- [004 멱등 키는 주문과 같은 DB 트랜잭션에 저장](docs/adr/0004-idempotency-key-in-db.md)
- [005 점유 만료는 스케줄러 + 조건부 상태 전이로](docs/adr/0005-hold-expiry-scheduler.md)
- [006 결제 응답 유실은 UNKNOWN 상태와 PG 조회로 확정](docs/adr/0006-unknown-payment-and-reconcile.md)
- [007 도메인별 패키지 모놀리스로 시작](docs/adr/0007-modular-monolith.md)
- [008 품절 선판정은 잠금 없는 읽기로](docs/adr/0008-sold-out-precheck.md)
- [009 Redis는 1차 관문, 어긋나면 덜 파는 쪽으로](docs/adr/0009-redis-gate-undersell-only.md)
- [010 Redis 장애 시 MySQL 경로로 폴백](docs/adr/0010-redis-down-fallback-to-mysql.md)
- [011 요청 처리는 가상 스레드로](docs/adr/0011-virtual-threads-for-request-handling.md)
- [012 대기열은 sorted set, 입장은 서명 토큰, Redis 장애 시 줄을 건너뜀](docs/adr/0012-queue-sorted-set-and-signed-admission.md)
- [013 재고 행 분할은 하지 않고 6단계로 미룸](docs/adr/0013-defer-stock-row-split.md)
- [014 아웃박스 릴레이는 폴링으로, 여러 대는 SKIP LOCKED + 주문별 앞선 이벤트 확인으로](docs/adr/0014-outbox-polling-relay.md)
- [015 소비자 멱등은 처리 기록 테이블로, 원장 반영과 같은 트랜잭션에](docs/adr/0015-consumer-idempotency-table.md)
- [016 PG 호출은 종류마다 시간 초과를 따로 두고, 재시도는 조회·취소만](docs/adr/0016-pg-timeouts-and-retries.md)
- [017 PG 승인에 서킷 브레이커를 걸고, 열리면 대기열 입장을 멈춘다](docs/adr/0017-pg-circuit-pauses-queue.md)
- [018 PG 웹훅은 적어 두고 바로 200, 처리는 PG 재조회로만 한다](docs/adr/0018-pg-webhook-reinquire.md)
- [019 토스 연동은 응답을 결과 모름 / 거절 / 닿지 못함으로 나누고, 계약 테스트로 고정한다](docs/adr/0019-toss-gateway-contract.md)
- [020 일별 정산은 원장만 읽는 Spring Batch 잡으로, 닫힌 날은 고치지 않고 모자란 금액은 다음 정산으로 넘긴다](docs/adr/0020-daily-settlement-batch.md)
- [021 대사는 주문 단위로 지금 상태를 맞춰 보고, 아직 움직이는 주문은 건너뛰며, 고치지 않고 남기기만 한다](docs/adr/0021-three-way-reconciliation.md)

**트러블슈팅**: 재현 → 원인 → 해결 → 검증
- [001 MySQL CHECK 제약 위반이 DataIntegrityViolationException으로 잡히지 않음](docs/troubleshooting/001-mysql-check-constraint-not-translated.md)
- [002 1,000명 동시 주문에서 82%가 데드락으로 실패 (FK 공유 잠금)](docs/troubleshooting/002-fk-shared-lock-deadlock-on-hot-row.md)
- [003 결제 동시 요청에서 INSERT끼리 데드락 (갭 잠금)](docs/troubleshooting/003-gap-lock-deadlock-on-payment-insert.md)

**보고서**
- [1단계 성능 기준선](docs/reports/phase1-baseline.md)
- [2단계 2-1: 품절 선판정 측정](docs/reports/phase2-1-sold-out-precheck.md)
- [2단계 2-2: Redis 관문 측정](docs/reports/phase2-2-redis-gate.md)
- [2단계 2-3: 대기열 측정](docs/reports/phase2-queue.md)
- [2단계 종합: 목표 대비, 측정이 찾은 버그, 남은 한계](docs/reports/phase2-summary.md)
- [3단계 기준선: Kafka를 같은 기계에 띄운 뒤](docs/reports/phase3-baseline.md)
- [3단계 2일차: 아웃박스 기록 비용](docs/reports/phase3-outbox-cost.md)
- [3단계 3일차: 폴링 릴레이 (순서 버그, 발행 지연)](docs/reports/phase3-relay.md)
- [3단계 4일차: 소비자 멱등과 정산 원장](docs/reports/phase3-ledger.md)
- [3단계 5일차: 이벤트 지연과 Kafka 60초 다운 (스케줄러 스레드 공유 문제)](docs/reports/phase3-event-lag.md)
- [3단계 6일차: PG 호출 시간 초과와 재시도 (PG 10초 장애)](docs/reports/phase3-pg-timeouts.md)
- [3단계 7일차: PG 서킷 브레이커와 입장 멈춤 (결제 성공 158 → 650건)](docs/reports/phase3-pg-circuit.md)
- [3단계 8일차: PG 지연·응답 유실·다운 측정, 응답 없는 PG 감지 10초 → 5초](docs/reports/phase3-pg-measure.md)
- [3단계 9일차: PG 웹훅, 결과 모르는 결제 확정 최대 5초 → 1초](docs/reports/phase3-pg-webhook.md)
- [3단계 10일차: 토스 테스트 연동 (계약 테스트 35개, 실제 서버 확인은 남음)](docs/reports/phase3-toss.md)
- [3단계 11일차: 일별 정산 배치 (이월, 재실행 멱등, 청크 재시작)](docs/reports/phase3-settlement.md)
- [3단계 12일차: 3자 대사 (결제, 원장, PG 거래 내역)](docs/reports/phase3-reconciliation.md)
- [3단계 13일차: 정산 배치 측정 (합성 원장 100만 줄 136초 → 12초, 리더 구조 수정)](docs/reports/phase3-settlement-measure.md)
- [3단계 종합: 목표 대비, 찾은 문제, 면접 예상 질문](docs/reports/phase3-summary.md)
