# 3단계 10일차: 토스 테스트 연동

이번 날은 측정이 아니라 **연동의 뜻을 고정**하는 날이다. 부하 측정은 계속 가짜 PG로 한다 (ADR-019).

## 무엇을 확인했나

| 확인 | 방법 | 결과 |
| --- | --- | --- |
| 요청 모양: Basic 인증(`시크릿 키:` base64), `Idempotency-Key`, 접두어 붙인 orderId, 본문 | WireMock 계약 테스트 | 통과 |
| 승인 응답 해석: DONE → 승인, 카드 거절·결제 시간 만료·키 오류 → 거절 | 계약 테스트 (오류 코드 6종) | 통과 |
| 결과 모름: 5xx 3종, `ALREADY_PROCESSING_REQUEST`, 응답 시간 초과, 연결 뒤 끊김 | 계약 테스트 | 통과. 시간 초과는 정한 시간(0.4초) 안에 끊음 |
| 닿지 못함: 연결 거부 | 계약 테스트 (닫힌 포트) | 통과 |
| `ALREADY_PROCESSED_PAYMENT` → 조회로 결과 가져옴 | 계약 테스트 | 통과 |
| 조회 상태 7종(DONE, CANCELED, PARTIAL_CANCELED, ABORTED, EXPIRED, IN_PROGRESS, READY)과 404 | 계약 테스트 | 통과 |
| 취소: paymentKey 경로, 사유, 이미 취소 = 성공, 취소 불가 = 재시도 안 함 | 계약 테스트 | 통과 |
| 토스 구현으로 앱 전체: 승인 → PAID, 거절 → FAILED 후 재결제 가능, 끊김 → UNKNOWN → 복구 작업 조회 → PAID, 토스 모양 웹훅 → PAID, 주문 취소 → 토스 취소 → REFUNDED | `TossIntegrationTest` (WireMock + MySQL·Redis·Kafka) | 6개 통과, 정합성 체커 깨끗 |
| **토스 테스트 서버 실제 호출** | `load-test/toss/check-test-key.sh` | **아직 못 함** (아래) |

## 실제 토스 서버 확인이 남은 이유
이 작업 환경의 네트워크가 `api.tosspayments.com`을 막고 있다. 이 저장소용 환경(`cutline`, 토스 주소 허용)을 만들었지만 이미 돌고 있는 세션은 옮길 수 없어,
다음 세션에서 그 환경으로 확인한다. 테스트 시크릿 키(API 개별 연동 키 `test_sk_…`)가 필요하다. 키는 저장소에 넣지 않는다.

```bash
TOSS_SECRET_KEY=test_sk_... load-test/toss/check-test-key.sh
```
확인할 것:
1. 없는 주문 조회 → 404 `NOT_FOUND_PAYMENT` (우리 구현의 NOT_FOUND 해석이 맞는지, 키 종류가 맞는지)
2. 거래 조회(`/v1/transactions`) → 설계의 열린 질문 "테스트 환경 거래 조회가 테스트 결제에도 값을 주는가". 안 주면 12일차 PG 대사는 주문마다 조회로 대신한다.

결제위젯이 만든 `paymentKey`가 있어야 하는 승인 E2E(승인, 조회, 취소, 응답 유실 후 조회)는 4단계 화면 작업 때 한다.

## 응답 예시에 대해
`backend/src/test/resources/toss/payment.json`은 토스 문서의 결제 객체 필드 이름을 따랐고 값은 지어냈다. 우리 코드가 읽는 필드는 `status`, `paymentKey`, `orderId`, `totalAmount`뿐이다.
토스가 문서와 다르게 답하는 부분은 계약 테스트로 못 잡으므로, 위의 실제 호출 확인으로 보완한다.
