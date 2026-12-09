package com.cutline.outbox;

import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;

/**
 * 주문·결제 이벤트 토픽. 키는 주문 ID라서 한 주문의 이벤트는 같은 파티션에 발행 순서대로 쌓인다.
 *
 * <p>브로커 자동 생성은 꺼 두고(docker-compose.yml) 여기서 파티션 수와 복제 계수를 정한다.
 * 앱이 뜰 때 토픽이 없으면 만들고, 있으면 그대로 둔다.
 */
@Configuration(proxyBeanMethods = false)
class EventTopicConfig {

    @Bean
    NewTopic orderEventsTopic(@Value("${cutline.events.topic}") String name,
                              @Value("${cutline.events.partitions}") int partitions,
                              @Value("${cutline.events.replicas}") short replicas) {
        return TopicBuilder.name(name).partitions(partitions).replicas(replicas).build();
    }
}
