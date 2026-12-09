package com.cutline.settlement;

import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.CommonErrorHandler;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.util.backoff.ExponentialBackOff;

/**
 * 소비 실패 처리. 처리 중 예외(예: 환불이 SALE보다 먼저 옴, DB 일시 장애)는 지수 백오프로 다시 시도하고, 그래도 안 되면
 * {@code <토픽>.DLT}로 옮겨 파티션이 막히지 않게 한다. DLT로 간 이벤트는 원장에 없으므로 정합성 규칙과 대사가 잡는다.
 */
@Configuration(proxyBeanMethods = false)
class LedgerConsumerConfig {

    @Bean
    NewTopic orderEventsDeadLetterTopic(@Value("${cutline.events.topic}") String topic,
                                        @Value("${cutline.events.partitions}") int partitions,
                                        @Value("${cutline.events.replicas}") short replicas) {
        // DeadLetterPublishingRecoverer는 기본으로 원래 파티션 번호에 보내므로 파티션 수를 맞춘다.
        return TopicBuilder.name(topic + ".DLT").partitions(partitions).replicas(replicas).build();
    }

    @Bean
    CommonErrorHandler kafkaErrorHandler(KafkaTemplate<String, String> kafka,
                                         @Value("${cutline.settlement.ledger.retry.max-elapsed:PT30S}")
                                         java.time.Duration maxElapsed) {
        ExponentialBackOff backOff = new ExponentialBackOff(200, 2.0);
        backOff.setMaxInterval(5_000);
        backOff.setMaxElapsedTime(maxElapsed.toMillis());
        return new DefaultErrorHandler(new DeadLetterPublishingRecoverer(kafka), backOff);
    }
}
