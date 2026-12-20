# 3단계 11일차: 일별 정산 배치

설계 문서 3-3의 "일별 정산 배치 (수수료, 이월, 재실행 멱등, 재시작)". 결정과 대안은 [ADR-020](../adr/0020-daily-settlement-batch.md).
이 날은 동작을 테스트로 고정했다. 원장 1만·10만·100만 줄에서 청크 크기별로 재는 것은 13일차다.

## 무엇을 만들었나
| 구성 | 내용 |
| --- | --- |
| `V5__spring_batch_schema.sql` | Spring Batch 6.0.6의 `schema-mysql.sql` 그대로 |
| `V6__seller_settlement.sql` | `seller_settlement` (판매자 x 영업일, 이월 CHECK), `settlement_day` (닫힌 날) |
| `dailySettlementJob` | `settleSellers` 청크 단계(원장을 판매자별로 묶어 읽고 이월 반영해 씀) → `closeDay` 태스클릿(정산 합 = 원장 합 확인 후 닫음) |
| `DailySettlementService` | 닫기 전 확인 4가지, 밀린 날 따라잡기(`closeThrough`) |
| `DailySettlementSchedule` | 매일 00:30 한국 시간, 전용 스레드 `settlement-batch` |
| `POST /internal/settlement/run?date=`, `GET /internal/settlement/days/{date}` | 손으로 실행, 닫힌 날 합계 |
| `SettlementFaults` | 재시작 테스트용: n번째 청크 쓰기를 실패시킨다 |

## 계산 규칙 (예시는 수수료 10%)
| 날 | 원장 | 그날 지급액 합(net) | 넘어온 금액 | 지급 | 넘김 |
| --- | --- | --- | --- | --- | --- |
| 11/27 | 판매 300,000 | 270,000 | 0 | 270,000 | 0 |
| 11/28 | 판매 50,000, 27일 판매 환불 | 45,000 − 270,000 = −225,000 | 0 | 0 | −225,000 |
| 11/29 | 없음 | (정산 줄 없음) | | | −225,000 그대로 |
| 11/30 | 판매 400,000 | 360,000 | −225,000 | 135,000 | 0 |

이 표가 `닫힌_날의_환불은_환불한_날에_빠지고_모자라면_다음_정산으로_넘긴다` 테스트다. 27일 정산은 28일 환불 뒤에도 270,000 그대로다.

## 재시작 확인
판매자 5명, 청크 2명(청크 3개), 두 번째 청크 쓰기에서 예외를 넣었다.

| 실행 | 결과 | `settleSellers` 읽음/씀 | `seller_settlement` |
| --- | --- | --- | --- |
| 1 | FAILED (`SETTLEMENT_FAILED`) | 첫 청크만 커밋 | 101, 102 |
| 2 (같은 날 다시) | COMPLETED | 3 / 3 | 101~105, 값은 한 번에 돈 것과 같음 |

잡 인스턴스는 그날 하나, 실행은 둘이다. 같은 날을 세 번째로 돌리면 배치를 띄우지 않고 닫힌 합계를 돌려준다(실행 수 그대로).

## 재현
```bash
cd backend && ./gradlew test --tests '*DailySettlementTest'
```

## 남은 것
- 13일차: 합성 원장 1만·10만·100만 줄(시드 스크립트 공개, 합성임을 표시) x 청크 100·500·1000 시간, 그리고 닫기 전 확인 ④(아웃박스 전체 조회)의 비용.
- 12일차: 정산 ↔ 원장 ↔ PG 거래 내역 3자 대사.
