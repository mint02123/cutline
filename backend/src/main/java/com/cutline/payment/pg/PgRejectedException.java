package com.cutline.payment.pg;

/**
 * PG가 분명히 답했지만 요청을 처리하지 않았다 (잘못된 요청, 취소할 수 없는 결제, 인증 키 오류 등).
 * 응답을 받았으므로 재시도하지 않고 서킷 실패로도 세지 않는다. 대부분 우리 쪽 버그나 설정 오류라 오류 로그로 남긴다.
 */
public class PgRejectedException extends RuntimeException {

    private final String code;

    public PgRejectedException(String code, String message) {
        super(code + ": " + message);
        this.code = code;
    }

    public String code() {
        return code;
    }
}
