package com.cutline.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.cutline.consistency.ConsistencyChecker;
import com.cutline.order.OrderPlacementService;
import com.cutline.payment.PaymentService;
import com.cutline.payment.pg.FakePaymentGateway;
import com.cutline.support.DatabaseCleaner;
import com.cutline.support.Fixtures;
import com.cutline.support.IntegrationTest;
import com.cutline.support.MutableClock;
import com.cutline.support.TestClockConfig;
import java.sql.Timestamp;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 3단계 3일차: 폴링 릴레이 (ADR-014). 실제 Kafka(Testcontainers)에 보내고 다시 읽어서 확인한다.
 * 같은 토픽을 다른 테스트도 쓰므로, 메시지는 이 테스트가 만든 eventId로 골라 본다.
 */
@IntegrationTest
class OutboxRelayTest {

    @Autowired JdbcTemplate jdbc;
    @Autowired JsonMapper json;
    @Autowired MutableClock clock;
    @Autowired FakePaymentGateway pg;
    @Autowired OrderPlacementService placement;
    @Autowired PaymentService payments;
    @Autowired OutboxRelay relay;
    @Autowired ConsistencyChecker checker;
    @Autowired ConsumerFactory<String, String> consumers;
    @Autowired PlatformTransactionManager txManager;
    @Value("${cutline.events.topic}") String topic;

    @BeforeEach
    void setUp() {
        DatabaseCleaner.clean(jdbc);
        pg.reset();
        clock.set(TestClockConfig.BASE_TIME);
        relay.beforeMarkPublished(() -> { });
    }

    @AfterEach
    void consistent() {
        relay.beforeMarkPublished(() -> { });
        assertThat(checker.check()).isEmpty();
        assertThat(checker.checkOutboxPublished()).isEmpty();
    }

    @Test
    void 주문과_결제_이벤트를_주문_ID_키로_보내고_발행됨으로_표시한다() {
        Fixtures fx = new Fixtures(jdbc, TestClockConfig.BASE_TIME);
        long sellerId = fx.seller();
        long dropId = fx.drop(fx.product(sellerId, 219_000), 1, 1, "OPEN", TestClockConfig.BASE_TIME.minusSeconds(1));
        long member = fx.member();
        long orderId = placement.place(member, dropId, 1, "k-1").orderId();
        payments.confirm(member, orderId, "pay-1", 219_000);
        assertThat(checker.checkOutboxPublished()).hasSize(2);

        OutboxRelay.Result result = relay.publishBatch();

        assertThat(result).isEqualTo(new OutboxRelay.Result(2, 2, 0, 0));
        List<ConsumerRecord<String, String>> records = consume(eventIds(), 2, Duration.ZERO);
        assertThat(records).extracting(ConsumerRecord::key).containsOnly(String.valueOf(orderId));
        assertThat(records).extracting(r -> envelope(r).get("eventType").asString())
                .containsExactly("OrderPlaced", "OrderPaid");
        JsonNode paid = envelope(records.get(1));
        assertThat(paid.get("aggregateId").asLong()).isEqualTo(orderId);
        assertThat(paid.get("payload").get("sellerId").asLong()).isEqualTo(sellerId);
        assertThat(paid.get("payload").get("amount").asLong()).isEqualTo(219_000);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM outbox_event WHERE published_at IS NULL", Integer.class))
                .isZero();
    }

    @Test
    void 다른_릴레이가_주문의_앞_이벤트를_쥐고_있으면_그_주문의_뒤_이벤트는_보내지_않는다() throws Exception {
        long blockedOrder = 900_001;
        long otherOrder = 900_002;
        long first = insertEvent(blockedOrder, 0);
        insertEvent(blockedOrder, 1);
        insertEvent(otherOrder, 0);
        insertEvent(blockedOrder, 2);

        // 다른 릴레이가 blockedOrder의 첫 이벤트를 집어 Kafka 응답을 기다리는 상황
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService other = Executors.newSingleThreadExecutor();
        Future<?> holder = other.submit(() -> new TransactionTemplate(txManager).executeWithoutResult(tx -> {
            jdbc.queryForObject("SELECT id FROM outbox_event WHERE id = ? FOR UPDATE", Long.class, first);
            locked.countDown();
            await(release);
        }));
        assertThat(locked.await(5, TimeUnit.SECONDS)).isTrue();

        OutboxRelay.Result whileHeld = relay.publishBatch();

        assertThat(whileHeld).isEqualTo(new OutboxRelay.Result(3, 1, 2, 0));
        assertThat(unpublishedSeqs(blockedOrder)).containsExactly(0, 1, 2);
        assertThat(unpublishedSeqs(otherOrder)).isEmpty();

        release.countDown();
        holder.get(5, TimeUnit.SECONDS);
        other.shutdown();

        assertThat(relay.publishBatch()).isEqualTo(new OutboxRelay.Result(3, 3, 0, 0));
        List<ConsumerRecord<String, String>> records = consume(eventIds(), 4, Duration.ZERO);
        assertThat(seqsByAggregate(records).get(blockedOrder)).containsExactly(0, 1, 2);
    }

    @Test
    void 릴레이_두_개가_동시에_돌아도_이벤트마다_한_번씩_주문별_순서대로_보낸다() throws Exception {
        // 주문 50개 x 이벤트 20개를 번갈아 넣는다. 묶음(100개)마다 모든 주문의 이벤트가 섞여 있어,
        // 두 릴레이가 동시에 집으면 한쪽은 다른 쪽이 쥔 앞 이벤트 때문에 기다려야 한다.
        int orders = 50;
        int perOrder = 20;
        List<Object[]> rows = new ArrayList<>();
        for (int seq = 0; seq < perOrder; seq++) {
            for (int o = 0; o < orders; o++) {
                rows.add(row(800_000 + o, seq));
            }
        }
        insertEvents(rows);
        // 묶음을 쥔 시간을 늘려 두 릴레이가 겹치게 한다.
        relay.beforeMarkPublished(() -> sleep(30));

        AtomicInteger deferred = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> relays = new ArrayList<>();
        for (int r = 0; r < 2; r++) {
            relays.add(pool.submit(() -> {
                await(start);
                long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
                while (System.nanoTime() < deadline) {
                    OutboxRelay.Result result = relay.publishBatch();
                    deferred.addAndGet(result.deferred());
                    if (result.picked() == 0) {
                        return;
                    }
                }
            }));
        }
        start.countDown();
        for (Future<?> f : relays) {
            f.get(90, TimeUnit.SECONDS);
        }
        pool.shutdown();

        int total = orders * perOrder;
        List<ConsumerRecord<String, String>> records = consume(eventIds(), total, Duration.ofSeconds(1));
        assertThat(records).hasSize(total);
        assertThat(records).extracting(r -> envelope(r).get("eventId").asString()).doesNotHaveDuplicates();
        Map<Long, List<Integer>> seqs = seqsByAggregate(records);
        assertThat(seqs).hasSize(orders);
        List<Integer> expected = java.util.stream.IntStream.range(0, perOrder).boxed().toList();
        seqs.forEach((aggregate, got) -> assertThat(got).as("order %d", aggregate).isEqualTo(expected));
        System.out.printf("two relays: %d events, deferred %d times%n", total, deferred.get());
    }

    @Test
    void 보낸_뒤_표시하기_전에_죽으면_다음_주기에_같은_eventId로_다시_보낸다() {
        long orderId = 700_001;
        insertEvent(orderId, 0);
        insertEvent(orderId, 1);
        relay.beforeMarkPublished(() -> {
            throw new IllegalStateException("relay killed after send");
        });

        assertThatThrownBy(relay::publishBatch).hasMessageContaining("relay killed");
        assertThat(unpublishedSeqs(orderId)).containsExactly(0, 1);

        relay.beforeMarkPublished(() -> { });
        assertThat(relay.publishBatch().published()).isEqualTo(2);

        // 최소 한 번 전달: 각 이벤트가 두 번씩, 같은 eventId로 순서대로 간다. 중복은 소비자가 막는다(4일차).
        List<ConsumerRecord<String, String>> records = consume(eventIds(), 4, Duration.ofSeconds(1));
        assertThat(records).extracting(r -> envelope(r).get("payload").get("seq").asInt())
                .containsExactly(0, 1, 0, 1);
        Map<String, Integer> perEventId = new HashMap<>();
        records.forEach(r -> perEventId.merge(envelope(r).get("eventId").asString(), 1, Integer::sum));
        assertThat(perEventId.values()).containsOnly(2);
    }

    @Test
    void 미발행_행은_밀린_수와_가장_오래된_나이로_보인다() {
        insertEvent(600_001, 0);
        clock.advance(Duration.ofSeconds(7));
        insertEvent(600_001, 1);

        OutboxRelay.Backlog backlog = relay.backlog();

        assertThat(backlog.unpublished()).isEqualTo(2);
        assertThat(backlog.oldestAge()).isEqualTo(Duration.ofSeconds(7));
        relay.publishBatch();
        assertThat(relay.backlog()).isEqualTo(new OutboxRelay.Backlog(0, Duration.ZERO));
    }

    // ---- helpers ----

    private Object[] row(long aggregateId, int seq) {
        return new Object[] {UUID.randomUUID().toString(), aggregateId, "{\"seq\":" + seq + "}",
                Timestamp.from(clock.instant())};
    }

    private void insertEvents(List<Object[]> rows) {
        jdbc.batchUpdate("""
                INSERT INTO outbox_event (event_id, aggregate_type, aggregate_id, event_type, payload, occurred_at)
                VALUES (?, 'order', ?, 'TestEvent', ?, ?)""", rows);
    }

    private long insertEvent(long aggregateId, int seq) {
        insertEvents(List.<Object[]>of(row(aggregateId, seq)));
        return jdbc.queryForObject("SELECT MAX(id) FROM outbox_event", Long.class);
    }

    private List<Integer> unpublishedSeqs(long aggregateId) {
        return jdbc.queryForList("""
                SELECT JSON_EXTRACT(payload, '$.seq') FROM outbox_event
                WHERE aggregate_id = ? AND published_at IS NULL ORDER BY id""", Integer.class, aggregateId);
    }

    private Set<String> eventIds() {
        return new HashSet<>(jdbc.queryForList("SELECT event_id FROM outbox_event", String.class));
    }

    private JsonNode envelope(ConsumerRecord<String, String> record) {
        return json.readTree(record.value());
    }

    /** 키별로 받은 순서대로 seq를 모은다. 같은 키는 같은 파티션이라 받은 순서가 곧 발행 순서다. */
    private Map<Long, List<Integer>> seqsByAggregate(List<ConsumerRecord<String, String>> records) {
        Map<Long, List<Integer>> seqs = new HashMap<>();
        for (ConsumerRecord<String, String> r : records) {
            JsonNode e = envelope(r);
            seqs.computeIfAbsent(e.get("aggregateId").asLong(), k -> new ArrayList<>())
                    .add(e.get("payload").get("seq").asInt());
        }
        return seqs;
    }

    /** 이 테스트의 eventId만 골라 expected개가 올 때까지 읽고, 중복을 보려면 그 뒤로 linger만큼 더 읽는다. */
    private List<ConsumerRecord<String, String>> consume(Set<String> mine, int expected, Duration linger) {
        Properties overrides = new Properties();
        overrides.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        List<ConsumerRecord<String, String>> got = new ArrayList<>();
        try (Consumer<String, String> consumer = consumers.createConsumer(
                "outbox-relay-test-" + UUID.randomUUID(), null, null, overrides)) {
            consumer.subscribe(List.of(topic));
            long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
            long lingerUntil = Long.MAX_VALUE;
            while (System.nanoTime() < Math.min(deadline, lingerUntil)) {
                consumer.poll(Duration.ofMillis(300)).forEach(r -> {
                    // 같은 토픽에 KafkaConnectionTest가 보낸 평문 메시지도 있다.
                    if (r.value().startsWith("{") && mine.contains(json.readTree(r.value()).path("eventId").asString())) {
                        got.add(r);
                    }
                });
                if (got.size() >= expected && lingerUntil == Long.MAX_VALUE) {
                    lingerUntil = System.nanoTime() + linger.toNanos();
                }
            }
        }
        // 파티션이 여러 개라 키가 다른 메시지끼리는 순서가 섞일 수 있다. 같은 키 안의 순서는 그대로다.
        return got;
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(30, TimeUnit.SECONDS)) {
                throw new IllegalStateException("latch timeout");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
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
