package com.cutline.support;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;

/**
 * 실제 MySQL·Redis·Kafka(Testcontainers) + 고정 시계로 돌리는 통합 테스트.
 * 스케줄러는 꺼 두고, 테스트가 필요한 작업을 직접 호출한다.
 */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@SpringBootTest(properties = {
        "cutline.scheduling.enabled=false",
        // Redis 장애 테스트 뒤 다음 테스트가 관문을 건너뛴 상태로 시작하지 않게 짧게 둔다.
        "cutline.gate.fallback.skip-gate-for=PT0.3S",
        // 주문 테스트는 대기열 없이 주문 경로만 본다. 입장 토큰 확인은 queue 패키지 테스트가 켜고 확인한다.
        "cutline.queue.enforce-admission=false",
        // 대기열 테스트는 계산하기 쉬운 초당 200명(0.1초에 20명)으로 고정한다. 운영 기본값은 측정으로 정한 100이다.
        "cutline.queue.admit-per-second=200",
        // 릴레이 스케줄러가 없으므로 미발행 행이 남는 것이 정상이다. 릴레이 테스트는 publishBatch()를 직접 부르고 규칙을 따로 본다.
        "cutline.outbox.relay.enabled=false",
        // 원장 소비자도 끈다. 테스트끼리 같은 토픽을 쓰므로 다른 테스트의 이벤트를 소비하지 않게 한다.
        // 원장 테스트는 LedgerRecorder를 직접 부르거나, 자기 토픽으로 소비자를 켠다 (LedgerConsumerTest).
        "cutline.settlement.ledger.enabled=false",
        // 승인 서킷은 테스트끼리 공유되는 빈이라, 장애를 주입하는 테스트가 다른 테스트의 결제를 막을 수 있다. 서킷 테스트만 켠다.
        "cutline.pg.circuit.enabled=false",
        // 가짜 PG는 테스트끼리 공유되는 빈이고, 장애를 일부러 남기는 테스트가 있다. PG 대사 규칙은 대사 테스트만 켠다.
        "cutline.reconciliation.check-pg=false"})
@AutoConfigureMockMvc
@Import({MySqlTestContainer.class, RedisTestContainer.class, KafkaTestContainer.class, TestClockConfig.class})
public @interface IntegrationTest {
}
