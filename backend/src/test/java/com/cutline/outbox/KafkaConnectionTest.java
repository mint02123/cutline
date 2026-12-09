package com.cutline.outbox;

import static org.assertj.core.api.Assertions.assertThat;

import com.cutline.support.IntegrationTest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.TopicDescription;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.KafkaAdmin;
import org.springframework.kafka.core.KafkaTemplate;

/** 3단계 1일차: 앱이 Kafka에 붙고, 이벤트 토픽이 정한 파티션 수로 만들어지며, 키별로 발행·소비된다. */
@IntegrationTest
class KafkaConnectionTest {

    @Autowired KafkaTemplate<String, String> kafka;
    @Autowired ConsumerFactory<String, String> consumers;
    @Autowired KafkaAdmin admin;
    @Value("${cutline.events.topic}") String topic;

    @Test
    void 이벤트_토픽은_파티션_6개로_만들어진다() throws Exception {
        try (AdminClient client = AdminClient.create(admin.getConfigurationProperties())) {
            TopicDescription description = client.describeTopics(List.of(topic)).allTopicNames().get().get(topic);
            assertThat(description.partitions()).hasSize(6);
        }
    }

    @Test
    void 같은_키의_메시지는_같은_파티션에_보낸_순서대로_쌓인다() throws Exception {
        String key = "order-" + UUID.randomUUID();
        for (int i = 0; i < 5; i++) {
            kafka.send(topic, key, "event-" + i).get();
        }

        Properties overrides = new Properties();
        overrides.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        try (Consumer<String, String> consumer = consumers.createConsumer(
                "kafka-connection-test-" + UUID.randomUUID(), null, null, overrides)) {
            consumer.subscribe(List.of(topic));
            List<ConsumerRecord<String, String>> mine = new ArrayList<>();
            long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
            while (mine.size() < 5 && System.nanoTime() < deadline) {
                ConsumerRecords<String, String> records = consumer.poll(Duration.ofMillis(500));
                records.forEach(r -> {
                    if (key.equals(r.key())) {
                        mine.add(r);
                    }
                });
            }
            assertThat(mine).extracting(ConsumerRecord::value)
                    .containsExactly("event-0", "event-1", "event-2", "event-3", "event-4");
            assertThat(mine).extracting(ConsumerRecord::partition).containsOnly(mine.getFirst().partition());
        }
    }
}
