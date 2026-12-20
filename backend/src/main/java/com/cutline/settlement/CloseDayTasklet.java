package com.cutline.settlement;

import java.sql.Date;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.LocalDate;
import java.util.Map;
import java.util.Objects;
import org.springframework.batch.core.step.StepContribution;
import org.springframework.batch.core.scope.context.ChunkContext;
import org.springframework.batch.core.step.tasklet.Tasklet;
import org.springframework.batch.infrastructure.repeat.RepeatStatus;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 정산 배치의 마지막 단계: 판매자별 정산 합이 그날 원장 합과 같은지 보고, 같으면 {@code settlement_day}를 써서 그날을 닫는다.
 * 다르면(정산 도중 그날 원장이 늘었거나 쓰기가 빠졌으면) 닫지 않고 실패한다. 닫힌 날은 다시 계산하지 않는다.
 */
class CloseDayTasklet implements Tasklet {

    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final LocalDate businessDate;

    CloseDayTasklet(JdbcTemplate jdbc, Clock clock, LocalDate businessDate) {
        this.jdbc = jdbc;
        this.clock = clock;
        this.businessDate = businessDate;
    }

    @Override
    public RepeatStatus execute(StepContribution contribution, ChunkContext chunkContext) {
        Date day = Date.valueOf(businessDate);
        Map<String, Object> settled = jdbc.queryForMap("""
                SELECT COUNT(*) AS sellers, COALESCE(SUM(sale_count + refund_count), 0) AS entries,
                       COALESCE(SUM(gross_amount), 0) AS gross, COALESCE(SUM(fee_amount), 0) AS fee,
                       COALESCE(SUM(net_amount), 0) AS net, COALESCE(SUM(payout_amount), 0) AS payout,
                       COALESCE(SUM(carried_out), 0) AS carried_out
                FROM seller_settlement WHERE business_date = ?""", day);
        Map<String, Object> ledger = jdbc.queryForMap("""
                SELECT COUNT(DISTINCT seller_id) AS sellers, COUNT(*) AS entries, COALESCE(SUM(gross_amount), 0) AS gross,
                       COALESCE(SUM(fee_amount), 0) AS fee, COALESCE(SUM(payout_amount), 0) AS net
                FROM settlement_entry WHERE business_date = ?""", day);
        for (String key : new String[] {"sellers", "entries", "gross", "fee", "net"}) {
            if (num(settled, key) != num(ledger, key)) {
                throw new IllegalStateException("settlement of " + businessDate + " does not match ledger: " + key
                        + " settled=" + num(settled, key) + " ledger=" + num(ledger, key));
            }
        }
        jdbc.update("""
                INSERT INTO settlement_day (business_date, seller_count, entry_count, gross_amount, fee_amount,
                                            payout_amount, carried_out, closed_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)""",
                day, num(settled, "sellers"), num(settled, "entries"), num(settled, "gross"), num(settled, "fee"),
                num(settled, "payout"), num(settled, "carried_out"), Timestamp.from(clock.instant()));
        return RepeatStatus.FINISHED;
    }

    private static long num(Map<String, Object> row, String key) {
        return ((Number) Objects.requireNonNull(row.get(key), key)).longValue();
    }
}
