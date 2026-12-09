package com.cutline.support;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.testcontainers.kafka.KafkaContainer;

/** 주문·결제 이벤트(3단계)용. 로컬 docker-compose.yml과 같은 이미지의 KRaft 단일 브로커. */
@TestConfiguration(proxyBeanMethods = false)
public class KafkaTestContainer {

    @Bean
    @ServiceConnection
    KafkaContainer kafkaContainer() {
        return new KafkaContainer("apache/kafka:4.1.1");
    }
}
