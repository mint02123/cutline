package com.cutline.settlement;

import java.sql.Date;
import java.time.Clock;
import java.time.LocalDate;
import java.util.Map;
import javax.sql.DataSource;
import org.springframework.batch.core.configuration.annotation.StepScope;
import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.job.builder.JobBuilder;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.core.step.Step;
import org.springframework.batch.core.step.builder.StepBuilder;
import org.springframework.batch.infrastructure.item.database.JdbcPagingItemReader;
import org.springframework.batch.infrastructure.item.database.Order;
import org.springframework.batch.infrastructure.item.database.builder.JdbcPagingItemReaderBuilder;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * 일별 정산 배치 (3단계 설계 3-3, ADR-020). 파라미터는 영업일 하나(businessDate)이고, 같은 날은 같은 잡 인스턴스다.
 *
 * <ol>
 *   <li>{@code settleSellers}: 그날 원장이 있는 판매자 번호를 읽고(리더), 청크마다 그 판매자들의 원장 합과 이월을 한 번에 읽어 {@code seller_settlement}에 쓴다.</li>
 *   <li>{@code closeDay}: 정산 합 = 원장 합을 확인하고 {@code settlement_day}를 써서 그날을 닫는다.</li>
 * </ol>
 *
 * <p>실패하면 같은 날로 다시 실행한다. 리더는 마지막으로 커밋한 청크의 마지막 판매자 번호를 실행 문맥에 남기므로
 * 재시작은 그 다음 판매자부터 읽는다 (페이징 리더의 정렬 키 = seller_id).
 */
@Configuration(proxyBeanMethods = false)
class DailySettlementJobConfig {

    static final String JOB_NAME = "dailySettlementJob";
    static final String BUSINESS_DATE = "businessDate";

    @Bean
    Job dailySettlementJob(JobRepository jobs, Step settleSellers, Step closeDay) {
        return new JobBuilder(JOB_NAME, jobs).start(settleSellers).next(closeDay).build();
    }

    @Bean
    Step settleSellers(JobRepository jobs, PlatformTransactionManager tx,
                       JdbcPagingItemReader<Long> sellerDayReader, SellerSettlementWriter sellerSettlementWriter,
                       @Value("${cutline.settlement.batch.chunk-size:500}") int chunkSize) {
        return new StepBuilder("settleSellers", jobs)
                .<Long, Long>chunk(chunkSize)
                .reader(sellerDayReader)
                .writer(sellerSettlementWriter)
                .transactionManager(tx)
                .build();
    }

    @Bean
    Step closeDay(JobRepository jobs, PlatformTransactionManager tx, CloseDayTasklet closeDayTasklet) {
        return new StepBuilder("closeDay", jobs).tasklet(closeDayTasklet, tx).build();
    }

    @Bean
    @StepScope
    JdbcPagingItemReader<Long> sellerDayReader(
            DataSource dataSource,
            @Value("#{jobParameters['" + BUSINESS_DATE + "']}") LocalDate businessDate,
            @Value("${cutline.settlement.batch.chunk-size:500}") int chunkSize) throws Exception {
        // 판매자 번호만 읽는다. DISTINCT + seller_id > 마지막 값 + LIMIT은 인덱스 (business_date, seller_id)를 따라가다 멈춘다.
        // GROUP BY로 합계까지 읽으면 페이징 리더가 파생 테이블로 감싸 페이지마다 그날 원장 전체를 묶는다 (13일차 측정).
        return new JdbcPagingItemReaderBuilder<Long>()
                .name("sellerDayReader")
                .dataSource(dataSource)
                .selectClause("SELECT DISTINCT seller_id")
                .fromClause("FROM settlement_entry")
                .whereClause("WHERE business_date = :businessDate")
                .sortKeys(Map.of("seller_id", Order.ASCENDING))
                .parameterValues(Map.of("businessDate", Date.valueOf(businessDate)))
                .pageSize(chunkSize)
                .rowMapper((rs, i) -> rs.getLong("seller_id"))
                .build();
    }

    @Bean
    @StepScope
    SellerSettlementWriter sellerSettlementWriter(JdbcTemplate jdbc, Clock clock, SettlementFaults faults,
            @Value("#{jobParameters['" + BUSINESS_DATE + "']}") LocalDate businessDate) {
        return new SellerSettlementWriter(jdbc, clock, faults, businessDate);
    }

    @Bean
    @StepScope
    CloseDayTasklet closeDayTasklet(JdbcTemplate jdbc, Clock clock,
            @Value("#{jobParameters['" + BUSINESS_DATE + "']}") LocalDate businessDate) {
        return new CloseDayTasklet(jdbc, clock, businessDate);
    }
}
