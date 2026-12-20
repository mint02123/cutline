# ADR-019: 토스 연동은 응답을 "결과 모름 / 거절 / 닿지 못함"으로 나누고, 계약 테스트로 고정한다. 부하는 가짜 PG로

- 상태: 채택
- 날짜: 2026-12-20

## 맥락
1~9일차는 모두 가짜 PG로 만들고 쟀다. 실제 PG(토스페이먼츠)를 붙일 때 틀리기 쉬운 것은 HTTP 호출 자체가 아니라 **응답의 뜻**이다.
ADR-006·016은 PG 응답을 세 가지로 다룬다: 결과 모름(UNKNOWN → 조회로 확정), 확실한 실패(FAILED, 다시 결제 가능), 닿지 못함(503, 돈은 안 나감).
토스의 오류 응답은 HTTP 상태와 `code`로 오고(오류 코드 표: https://docs.tosspayments.com/reference/error-codes), 같은 4xx 안에도 뜻이 다른 것이 섞여 있다.
- `ALREADY_PROCESSED_PAYMENT`(400): 앞선 승인 요청이 이미 성공했다. 실패로 읽으면 돈은 나갔는데 우리는 실패로 둔다.
- `ALREADY_PROCESSING_REQUEST`(400): 아직 처리 중. 결과를 모른다.
- 5xx(`FAILED_INTERNAL_SYSTEM_PROCESSING`, `FAILED_CARD_COMPANY_RESPONSE` 등): PG나 카드사 안에서 처리됐을 수 있다.

또 남의 테스트 서버에 초당 수백 건을 보내는 것은 측정도 예의도 아니고, 실제 승인에는 결제위젯이 만든 `paymentKey`가 필요하다 (3단계 설계).

## 고려한 대안
| 대안 | 장점 | 단점 |
| --- | --- | --- |
| **JDK HttpClient로 직접 구현 + WireMock 계약 테스트 + 토스 구현으로 앱 전체 흐름 테스트** | 응답 해석이 코드 한 곳에 보임. 오류 코드별 기대 동작이 테스트로 남음 | 토스가 문서와 다르게 답하면 계약 테스트는 못 잡음 (테스트 키 확인으로 보완) |
| 토스 테스트 서버로 통합 테스트 | 실제 응답 | 네트워크·키가 필요해 CI에서 못 돌림. 장애 응답(5xx, 끊김)을 만들 수 없음 |
| 4xx는 모두 실패, 5xx만 결과 모름 | 단순 | `ALREADY_PROCESSED_PAYMENT`를 실패로 읽어 이중 결제·누락이 생김 |

## 결정
- `TossPaymentGateway` (`cutline.pg.provider=toss`, 프로필 `toss`). 가짜 PG와 같은 `PaymentGateway` 뒤에 둬서 결제 확정·복구 작업·웹훅·환불 코드는 그대로다.
- **승인** (`POST /v1/payments/confirm`): 200이면 결제 객체 상태로, `ALREADY_PROCESSED_PAYMENT`면 주문 번호로 조회해 그 결과로,
  5xx·`ALREADY_PROCESSING_REQUEST`·응답 시간 초과·연결 뒤 끊김은 결과 모름, 연결 실패는 닿지 못함, 나머지 4xx(카드 거절, 결제 시간 만료 등)는 거절.
  인증 키 오류 같은 우리 쪽 잘못도 돈은 움직이지 않았으므로 거절로 두되 오류 로그를 남긴다.
- **조회** (`GET /v1/payments/orders/{orderId}`): DONE → 승인, CANCELED·PARTIAL_CANCELED → 취소, ABORTED·EXPIRED → 거절, READY·IN_PROGRESS → 없음(승인 전), 404 → 없음.
  5xx와 연속 요청 제한은 다시 물을 수 있는 실패, 키 오류는 재시도하지 않는 실패(`PgRejectedException`).
- **취소** (`POST /v1/payments/{paymentKey}/cancel`): 이미 취소·환불된 결제는 성공으로 본다(인터페이스 약속). 취소할 수 없는 결제는 재시도하지 않는 실패.
- **멱등 키는 paymentKey로** (`confirm-{paymentKey}`, `cancel-{paymentKey}`). 토스 멱등 키는 15일 유효해서, 주문 번호로 만들면 거절된 뒤 다른 카드로 다시 결제할 때 처음 거절을 그대로 돌려받는다.
- **주문 번호**: 토스 orderId는 6~64자라 우리 주문 번호 앞에 `cutline.pg.order-id-prefix`(토스 프로필 `cutline-order-`)를 붙인다. 웹훅도 이 접두어를 떼고 읽는다.
  주문 번호 조회 API는 API 개별 연동 키(`test_sk_`)로만 부를 수 있어서 그 키를 쓴다.
- 부하 측정은 계속 가짜 PG로 한다. 토스 테스트 서버에는 키 확인용 호출만 보낸다.

## 결과와 포기한 것
- 계약 테스트 29개(`TossPaymentGatewayContractTest`)와 토스 구현으로 앱을 띄운 흐름 테스트 6개(`TossIntegrationTest`: 승인, 거절, 응답 끊김 후 조회, 웹훅, 환불).
- 응답 예시(`src/test/resources/toss/payment.json`)는 문서의 필드 이름을 따랐고 값은 지어냈다. 토스가 실제로 문서와 다르게 답하는 부분은 이 테스트로 못 잡는다.
  테스트 키로 실제 서버를 부르는 확인은 리포트에 따로 적는다. 결제위젯이 필요한 승인 E2E는 4단계 화면 작업 때 한다.
- 부분 취소는 쓰지 않는다(한 주문 = 상품 1개 전액). PARTIAL_CANCELED는 취소로 읽는다.
