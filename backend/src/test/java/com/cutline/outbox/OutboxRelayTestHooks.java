package com.cutline.outbox;

/** 다른 패키지의 테스트가 릴레이 강제 종료를 재현할 때 쓴다. */
public final class OutboxRelayTestHooks {

    private OutboxRelayTestHooks() {
    }

    public static void killAfterSend(OutboxRelay relay) {
        relay.beforeMarkPublished(() -> {
            throw new IllegalStateException("relay killed after send");
        });
    }

    public static void reset(OutboxRelay relay) {
        relay.beforeMarkPublished(() -> { });
    }
}
