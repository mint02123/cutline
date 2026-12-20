package com.cutline.settlement;

import java.sql.Date;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.batch.infrastructure.item.Chunk;
import org.springframework.batch.infrastructure.item.ItemWriter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

/**
 * 청크 하나(판매자 n명)의 정산을 쓴다. 이월 금액은 청크 단위로 한 번에 읽는다 (판매자마다 한 번씩 읽지 않게).
 *
 * <p>평범한 INSERT다. 청크의 쓰기와 리더 위치 저장은 한 트랜잭션이라, 재시작은 마지막으로 커밋한 청크 다음부터 읽고
 * 같은 판매자를 두 번 쓰지 않는다. 그래도 두 번 쓰려 하면 (seller_id, business_date) 유일 키가 막고 배치는 실패한다.
 */
class SellerSettlementWriter implements ItemWriter<SellerDayTotals> {

    private final JdbcTemplate jdbc;
    private final NamedParameterJdbcTemplate named;
    private final Clock clock;
    private final SettlementFaults faults;
    private final LocalDate businessDate;

    SellerSettlementWriter(JdbcTemplate jdbc, Clock clock, SettlementFaults faults, LocalDate businessDate) {
        this.jdbc = jdbc;
        this.named = new NamedParameterJdbcTemplate(jdbc);
        this.clock = clock;
        this.faults = faults;
        this.businessDate = businessDate;
    }

    @Override
    public void write(Chunk<? extends SellerDayTotals> chunk) {
        faults.beforeWrite();
        List<? extends SellerDayTotals> items = chunk.getItems();
        Map<Long, Long> carries = carriedIn(items.stream().map(SellerDayTotals::sellerId).toList());
        Timestamp now = Timestamp.from(clock.instant());
        Date day = Date.valueOf(businessDate);
        List<Object[]> rows = items.stream().map(t -> {
            SellerSettlement s = SellerSettlement.settle(t, carries.getOrDefault(t.sellerId(), 0L));
            return new Object[] {t.sellerId(), day, t.saleCount(), t.refundCount(), t.gross(), t.fee(), t.net(),
                    s.carriedIn(), s.payout(), s.carriedOut(), now};
        }).toList();
        jdbc.batchUpdate("""
                INSERT INTO seller_settlement (seller_id, business_date, sale_count, refund_count, gross_amount, fee_amount,
                                               net_amount, carried_in, payout_amount, carried_out, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""", rows);
    }

    /** 판매자별로 이 날 앞의 마지막 정산에서 넘긴 금액. 앞선 날은 모두 닫혀 있으므로(실행 전 확인) 바뀌지 않는다. */
    private Map<Long, Long> carriedIn(List<Long> sellerIds) {
        Map<Long, Long> carries = new HashMap<>();
        if (sellerIds.isEmpty()) {
            return carries;
        }
        named.query("""
                SELECT s.seller_id, s.carried_out
                FROM seller_settlement s
                JOIN (SELECT seller_id, MAX(business_date) AS last_date
                      FROM seller_settlement
                      WHERE seller_id IN (:ids) AND business_date < :day
                      GROUP BY seller_id) last ON last.seller_id = s.seller_id AND last.last_date = s.business_date""",
                new MapSqlParameterSource().addValue("ids", sellerIds).addValue("day", Date.valueOf(businessDate)),
                rs -> {
                    carries.put(rs.getLong(1), rs.getLong(2));
                });
        return carries;
    }
}
