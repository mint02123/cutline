package com.cutline.outbox;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * 아웃박스 폴링 릴레이 (설계 3-2, ADR-014). 미발행 행을 id 순으로 집어 Kafka에 보내고, 브로커가 받은 것만 발행됨으로 표시한다.
 *
 * <p><b>여러 대가 동시에 돌아도 된다.</b> {@code FOR UPDATE SKIP LOCKED}로 서로 다른 행을 집는다. 다만 SKIP LOCKED만으로는
 * 한 주문의 이벤트 순서가 깨질 수 있다: 릴레이 A가 주문 X의 첫 이벤트를 쥐고 있는 동안 B가 X의 두 번째 이벤트를 집어 먼저 보낼 수 있다.
 * 그래서 주문마다 "그 주문의 미발행 이벤트 중 내 묶음 밖의 것보다 앞선 것"만 보내고, 나머지는 이번에는 보내지 않는다.
 * 앞선 이벤트를 쥔 릴레이가 Kafka 응답을 받고 커밋해야 그 행이 발행됨으로 보이므로, 뒤 이벤트는 항상 앞 이벤트가 브로커에 들어간 뒤에 나간다.
 *
 * <p><b>전달은 최소 한 번이다.</b> 보낸 뒤 표시하기 전에 죽으면 표시가 롤백되어 다음 주기에 다시 보낸다. 같은 {@code eventId}가
 * 두 번 갈 수 있고, 소비자가 처리 기록 테이블로 막는다(설계 3-2, 4일차).
 */
@Component
public class OutboxRelay {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);

    private final JdbcTemplate jdbc;
    private final NamedParameterJdbcTemplate named;
    private final KafkaTemplate<String, String> kafka;
    private final JsonMapper json;
    private final Clock clock;
    private final String topic;
    private final int batchSize;
    private final Duration sendTimeout;

    /** 테스트용: 보낸 뒤 발행 표시 직전에 부른다. 여기서 예외를 던지면 "보냈는데 표시 전에 죽음"이 재현된다. */
    private volatile Runnable beforeMarkPublished = () -> { };

    OutboxRelay(JdbcTemplate jdbc, KafkaTemplate<String, String> kafka, JsonMapper json, Clock clock,
                @Value("${cutline.events.topic}") String topic,
                @Value("${cutline.outbox.relay.batch-size:100}") int batchSize,
                @Value("${cutline.outbox.relay.send-timeout:PT10S}") Duration sendTimeout) {
        this.jdbc = jdbc;
        this.named = new NamedParameterJdbcTemplate(jdbc);
        this.kafka = kafka;
        this.json = json;
        this.clock = clock;
        this.topic = topic;
        this.batchSize = batchSize;
        this.sendTimeout = sendTimeout;
    }

    public record Result(int picked, int published, int deferred, int failed) {
    }

    private record Row(long id, String eventId, String aggregateType, long aggregateId, String eventType,
                       String payload, Timestamp occurredAt) {
    }

    /**
     * 한 묶음을 발행한다. READ COMMITTED로 돌리는 이유: 앞선 이벤트가 다른 릴레이에서 막 발행됐는지를 매번 최신 커밋 기준으로 봐야 하고,
     * 범위 잠금(갭 락)으로 주문 트랜잭션의 아웃박스 INSERT를 막지 않아야 한다.
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Result publishBatch() {
        List<Row> picked = jdbc.query("""
                SELECT id, event_id, aggregate_type, aggregate_id, event_type, payload, occurred_at
                FROM outbox_event
                WHERE published_at IS NULL
                ORDER BY id
                LIMIT ?
                FOR UPDATE SKIP LOCKED""",
                (rs, i) -> new Row(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getLong(4), rs.getString(5),
                        rs.getString(6), rs.getTimestamp(7)),
                batchSize);
        if (picked.isEmpty()) {
            return new Result(0, 0, 0, 0);
        }

        List<Row> sendable = withoutBlockedAggregates(picked);

        // 모두 보내 놓고 순서대로 기다린다. 멱등 프로듀서라 같은 파티션 안에서는 보낸 순서가 유지된다.
        List<CompletableFuture<SendResult<String, String>>> futures = new ArrayList<>(sendable.size());
        for (Row row : sendable) {
            futures.add(kafka.send(topic, String.valueOf(row.aggregateId()), envelope(row)));
        }
        List<Long> sent = new ArrayList<>(sendable.size());
        Set<Long> failedAggregates = new HashSet<>();
        int failed = 0;
        for (int i = 0; i < sendable.size(); i++) {
            Row row = sendable.get(i);
            if (failedAggregates.contains(row.aggregateId())) {
                // 같은 주문의 앞 이벤트가 실패했으면 뒤 이벤트가 브로커에 들어갔더라도 표시하지 않는다. 다음 주기에 순서대로 다시 보낸다.
                failed++;
                continue;
            }
            try {
                futures.get(i).get(sendTimeout.toMillis(), TimeUnit.MILLISECONDS);
                sent.add(row.id());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("outbox relay interrupted", e);
            } catch (Exception e) {
                failedAggregates.add(row.aggregateId());
                failed++;
                if (failed == 1) {
                    log.warn("outbox relay: send failed for event {} ({}): {}", row.eventId(), row.eventType(), e.toString());
                }
            }
        }

        beforeMarkPublished.run();
        if (!sent.isEmpty()) {
            named.update("UPDATE outbox_event SET published_at = :now WHERE id IN (:ids)",
                    new MapSqlParameterSource("now", Timestamp.from(clock.instant())).addValue("ids", sent));
        }
        return new Result(picked.size(), sent.size(), picked.size() - sendable.size(), failed);
    }

    /**
     * 주문마다, 그 주문의 미발행 이벤트를 id 순으로 늘어놓았을 때 맨 앞부터 이어지는 만큼만 보낸다.
     * 내 묶음 밖의 미발행 이벤트(다른 릴레이가 쥐고 있거나 아직 커밋 전에 집지 못한 것)가 앞이나 중간에 끼어 있으면 거기서 멈춘다.
     * 앞에 끼면 그 주문은 이번에 하나도 보내지 않고, 중간에 끼면 그 앞까지만 보낸다(3일차 테스트가 찾은 경우: 묶음이 [1, 3]이고 2를 다른 릴레이가 쥠).
     * 주문 하나의 이벤트는 그 주문 행을 잠근 트랜잭션에서만 쓰이므로, 한 주문 안에서는 id 순서가 커밋 순서와 같다.
     */
    private List<Row> withoutBlockedAggregates(List<Row> picked) {
        Map<Long, List<Long>> pickedByAggregate = new LinkedHashMap<>();
        for (Row row : picked) {
            pickedByAggregate.computeIfAbsent(row.aggregateId(), k -> new ArrayList<>()).add(row.id());
        }
        long maxPicked = picked.getLast().id();
        Map<Long, List<Long>> unpublishedByAggregate = new HashMap<>();
        named.query("""
                SELECT aggregate_id, id FROM outbox_event
                WHERE aggregate_type = 'order' AND aggregate_id IN (:aggregates) AND published_at IS NULL AND id <= :max
                ORDER BY aggregate_id, id""",
                new MapSqlParameterSource("aggregates", pickedByAggregate.keySet()).addValue("max", maxPicked),
                rs -> {
                    unpublishedByAggregate.computeIfAbsent(rs.getLong(1), k -> new ArrayList<>()).add(rs.getLong(2));
                });
        Set<Long> sendable = new HashSet<>();
        pickedByAggregate.forEach((aggregateId, mine) -> {
            List<Long> all = unpublishedByAggregate.getOrDefault(aggregateId, List.of());
            for (int i = 0; i < mine.size() && i < all.size() && mine.get(i).equals(all.get(i)); i++) {
                sendable.add(mine.get(i));
            }
        });
        if (sendable.size() == picked.size()) {
            return picked;
        }
        return picked.stream().filter(row -> sendable.contains(row.id())).toList();
    }

    private String envelope(Row row) {
        ObjectNode node = json.createObjectNode();
        node.put("eventId", row.eventId());
        node.put("eventType", row.eventType());
        node.put("aggregateType", row.aggregateType());
        node.put("aggregateId", row.aggregateId());
        node.put("occurredAt", row.occurredAt().toInstant().toString());
        node.set("payload", json.readTree(row.payload()));
        return json.writeValueAsString(node);
    }

    /** 미발행 행 수와 가장 오래된 미발행 행의 나이. 측정 스크립트와 지표가 쓴다. */
    public Backlog backlog() {
        return jdbc.queryForObject("""
                SELECT COUNT(*), MIN(occurred_at) FROM outbox_event WHERE published_at IS NULL""",
                (rs, i) -> {
                    Timestamp oldest = rs.getTimestamp(2);
                    Duration age = oldest == null ? Duration.ZERO
                            : Duration.between(oldest.toInstant(), clock.instant());
                    return new Backlog(rs.getLong(1), age.isNegative() ? Duration.ZERO : age);
                });
    }

    public record Backlog(long unpublished, Duration oldestAge) {
    }

    void beforeMarkPublished(Runnable hook) {
        this.beforeMarkPublished = hook;
    }
}
