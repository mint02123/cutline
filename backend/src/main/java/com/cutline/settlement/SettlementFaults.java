package com.cutline.settlement;

import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.stereotype.Component;

/**
 * 정산 배치 재시작 테스트용 장애 주입 (가짜 PG의 장애 주입과 같은 역할). 기본은 꺼져 있다.
 * {@link #failOnChunk(int)}로 n번째 청크 쓰기를 실패시키면, 그 앞 청크까지만 커밋된 채 배치가 FAILED로 끝난다.
 */
@Component
public class SettlementFaults {

    private final AtomicInteger failOnChunk = new AtomicInteger(-1);
    private final AtomicInteger chunksWritten = new AtomicInteger();

    /** n번째(1부터) 청크 쓰기에서 예외를 던진다. 다시 부를 때까지 한 번만. */
    public void failOnChunk(int n) {
        chunksWritten.set(0);
        failOnChunk.set(n);
    }

    public void reset() {
        failOnChunk.set(-1);
        chunksWritten.set(0);
    }

    void beforeWrite() {
        int target = failOnChunk.get();
        if (target < 0) {
            return;
        }
        if (chunksWritten.incrementAndGet() == target) {
            failOnChunk.set(-1);
            throw new InjectedFailure("injected failure on chunk " + target);
        }
    }

    public static class InjectedFailure extends RuntimeException {
        InjectedFailure(String message) {
            super(message);
        }
    }
}
