# 3단계 12일차: 3자 대사

설계 문서 3-3의 "대사 작업, 체커 규칙 `settlement_matches_ledger`, `pg_matches_payments`". 결정과 대안은 [ADR-021](../adr/0021-three-way-reconciliation.md).

## 세 기록과 비교
| 비교 | 어디서 | 어긋남 유형 |
| --- | --- | --- |
| 결제 테이블 ↔ PG 거래 내역 | 대사 작업, 체커 `pg_matches_payments` | `MISSING_IN_PG`, `MISSING_IN_PAYMENTS`, `STATUS_DIFF`, `AMOUNT_DIFF`, `STUCK_UNKNOWN` |
| 주문·결제 ↔ 원장 | 대사 작업, 체커 `ledger_matches_payments`(4일차) | `MISSING_IN_LEDGER`, `STATUS_DIFF`, `AMOUNT_DIFF` |
| 원장 ↔ 일별 정산 | 체커 `settlement_matches_ledger` | 닫힌 날의 판매자별 건수·총액·수수료·지급액 합이 다름 |

## 테스트로 만든 어긋남
| 상황 | 어떻게 만들었나 | 잡힌 유형 |
| --- | --- | --- |
| 정상 (결제, 환불, 거절) | 실제 주문·결제·취소 흐름, 아웃박스 이벤트로 원장 | 0건 (주문 3, PG 거래 3) |
| 우리가 모르는 승인 | 가짜 PG 거래 내역에 직접 한 줄 | `MISSING_IN_PAYMENTS` |
| PG 관리자 화면에서 취소 | `cancelAtPg` (웹훅은 고치지 않고 MISMATCH로 남김, ADR-018) | `STATUS_DIFF` |
| 원장 이벤트 유실 | 결제 완료 주문 하나를 원장에 넣지 않음 | `MISSING_IN_LEDGER` |
| 금액 버그 | 결제 금액을 1원 바꿈 | `AMOUNT_DIFF` |
| 결과 모르는 결제가 남음 | PG 승인 후 응답 유실, 복구 작업 안 돌림 | 대사 `STUCK_UNKNOWN`, 체커는 건너뜀 |
| 아직 움직이는 주문 | 원장 반영 전 4분 뒤 / 6분 뒤 | 건너뜀 / `MISSING_IN_LEDGER` |
| 닫힌 날에 늦은 원장 | 정산 뒤 같은 날짜로 원장 한 줄 | `settlement_matches_ledger` |

## 부하 테스트에서 새 규칙
정합성 체커가 12개 규칙(`settlement_matches_ledger`, `pg_matches_payments` 추가)을 보고, 두 번 모두 위반 0건이었다.
같은 기계·같은 스크립트(`drop-queue.js`, 구매자 3,000명, 재고 1,000)로 돌렸다.

| 실행 | 조건 | 결제 완료 | 체커 |
| --- | --- | --- | --- |
| `p3d12-recon-normal` | 기본 | 매진 11.5초 | 12개 규칙, 위반 0 |
| `p3d12-recon-loss5` | 승인 응답 5% 유실 + 웹훅 10배 중복 (9일차와 같은 조건) | 782건, 응답 유실 32건은 웹훅으로 최대 3.3초 안에 확정 | 12개 규칙, 위반 0 |

응답을 잃은 결제는 PG에 승인이 있고 우리 쪽은 잠깐 UNKNOWN이다. 웹훅·복구 작업이 확정한 뒤 체커가 돌았으므로 PG 규칙도 0건이다.
가짜 어긋남(맞는데 다르다고 하는 것)이 부하 아래에서 나오지 않는다는 확인이다.

## 재현
```bash
cd backend && ./gradlew test --tests '*ReconciliationTest' --tests '*TossPaymentGatewayContractTest'
curl -X POST 'localhost:8080/internal/reconciliation/run?date=2026-12-19'
```

## 남은 것
- 13일차: 원장 1만·10만·100만 줄에서 정산 배치와 대사 시간.
- 토스 거래 조회 실제 응답 확인 ([나중에 할 일](https://claude.ai/artifact/WPBSK2mGgQkkM4DJDUEicv) 1번).
