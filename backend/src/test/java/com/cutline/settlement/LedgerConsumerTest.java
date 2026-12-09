package com.cutline.settlement;

import static org.assertj.core.api.Assertions.assertThat;

import com.cutline.consistency.ConsistencyChecker;
import com.cutline.order.OrderCancelService;
import com.cutline.order.OrderPlacementService;
import com.cutline.outbox.OutboxRelay;
import com.cutline.outbox.OutboxRelayTestHooks;
import com.cutline.payment.PaymentService;
import com.cutline.payment.pg.FakePaymentGateway;
import com.cutline.support.DatabaseCleaner;
import com.cutline.support.Fixtures;
import com.cutline.support.IntegrationTest;
import com.cutline.support.MutableClock;
import com.cutline.support.TestClockConfig;
import java.time.Duration;
import java.util.List;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.test.context.TestPropertySource;

/**
 * 3단계 4일차: 아웃박스 → 릴레이 → Kafka → 원장 소비자 → 원장 전체 경로. 다른 테스트와 토픽을 나누지 않도록 이 클래스만의 토픽을 쓴다.
 */
@IntegrationTest
@TestPropertySource(properties = {
        "cutline.settlement.ledger.enabled=true",
        "cutline.events.topic=ledger-it.order-events"})
class LedgerConsumerTest {

    @Autowired JdbcTemplate jdbc;
    @Autowired MutableClock clock;
    @Autowired FakePaymentGateway pg;
    @Autowired OrderPlacementService placement;
    @Autowired OrderCancelService cancel;
    @Autowired PaymentService payments;
    @Autowired OutboxRelay relay;
    @Autowired ConsistencyChecker checker;
    @Autowired KafkaListenerEndpointRegistry listeners;

    @BeforeEach
    void setUp() {
        DatabaseCleaner.clean(jdbc);
        pg.reset();
        clock.set(TestClockConfig.BASE_TIME);
        OutboxRelayTestHooks.reset(relay);
    }

    @AfterEach
    void consistent() {
        OutboxRelayTestHooks.reset(relay);
        assertThat(checker.check()).isEmpty();
    }

    @Test
    void 소비자가_켜져_있다() {
        assertThat(listeners.getListenerContainer("settlement-ledger")).isNotNull();
        assertThat(listeners.getListenerContainer("settlement-ledger").isRunning()).isTrue();
    }

    @Test
    void 결제와_환불이_Kafka를_거쳐_원장에_SALE과_REFUND로_쌓인다() {
        Fixtures fx = new Fixtures(jdbc, TestClockConfig.BASE_TIME);
        long seller = fx.seller();
        long dropId = fx.drop(fx.product(seller, 100_000), 3, 1, "OPEN", TestClockConfig.BASE_TIME.minusSeconds(1));
        List<Long> members = fx.members(3);
        long kept = paid(members.get(0), dropId, "a");
        long refunded = paid(members.get(1), dropId, "b");
        placement.place(members.get(2), dropId, 1, "c");
        cancel.cancel(members.get(1), refunded);

        drain();

        await(() -> count("SELECT COUNT(*) FROM settlement_entry") == 3);
        assertThat(jdbc.queryForList("SELECT entry_type FROM settlement_entry WHERE order_id = ? ORDER BY id",
                String.class, refunded)).containsExactly("SALE", "REFUND");
        assertThat(count("SELECT SUM(payout_amount) FROM settlement_entry")).isEqualTo(90_000);
        assertThat(count("SELECT COUNT(*) FROM settlement_entry WHERE order_id = " + kept)).isEqualTo(1);
    }

    @Test
    void 릴레이가_같은_이벤트를_다시_보내도_원장은_한_번만() {
        Fixtures fx = new Fixtures(jdbc, TestClockConfig.BASE_TIME);
        long dropId = fx.drop(fx.product(fx.seller(), 50_000), 1, 1, "OPEN", TestClockConfig.BASE_TIME.minusSeconds(1));
        paid(fx.member(), dropId, "a");
        // 보낸 뒤 표시 전에 죽는 릴레이 → 다음 주기에 같은 eventId로 다시 보냄 (ADR-014, 최소 한 번)
        OutboxRelayTestHooks.killAfterSend(relay);
        try {
            relay.publishBatch();
        } catch (IllegalStateException expected) {
            // 릴레이 강제 종료 재현
        }
        OutboxRelayTestHooks.reset(relay);
        drain();

        await(() -> count("SELECT COUNT(*) FROM processed_event") == 1);
        // 중복 메시지가 소비될 시간을 준 뒤에도 한 줄이어야 한다.
        sleep(1_500);
        assertThat(count("SELECT COUNT(*) FROM settlement_entry")).isEqualTo(1);
    }

    private long paid(long member, long dropId, String key) {
        long orderId = placement.place(member, dropId, 1, key).orderId();
        payments.confirm(member, orderId, "pk-" + key, jdbc.queryForObject(
                "SELECT amount FROM orders WHERE id = ?", Long.class, orderId));
        return orderId;
    }

    private void drain() {
        while (relay.publishBatch().picked() > 0) {
            // 밀린 행이 없을 때까지
        }
    }

    private long count(String sql) {
        Long n = jdbc.queryForObject(sql, Long.class);
        return n == null ? 0 : n;
    }

    private static void await(BooleanSupplier condition) {
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("condition not met within 30s");
            }
            sleep(100);
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
