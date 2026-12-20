package com.cutline.settlement;

import com.cutline.common.error.CutlineException;
import com.cutline.common.error.ErrorCode;
import com.cutline.payment.pg.PaymentGateway;
import com.cutline.payment.pg.PgTransaction;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 3자 대사 (3단계 설계 3-3, ADR-021). 기간 안에 결제·원장·PG 거래 중 하나라도 움직인 주문마다 셋을 지금 상태로 맞춰 본다.
 *
 * <ul>
 *   <li><b>결제 ↔ PG</b>: 우리 결제가 APPROVED면 PG도 승인만, CANCELED면 PG도 취소까지, FAILED·없음이면 PG에도 거래가 없어야 한다. 금액이 같아야 한다.</li>
 *   <li><b>주문·결제 ↔ 원장</b>: 결제 완료였던 주문(PAID, REFUNDED)에 SALE, 그중 PG 취소까지 끝난 주문에 REFUND, 총액 합이 주문 금액과 맞아야 한다
 *       (정합성 규칙 {@code ledger_matches_payments}와 같은 기준).</li>
 *   <li>원장 ↔ 정산은 정합성 규칙 {@code settlement_matches_ledger}가 본다 (닫힌 날의 정산 합 = 원장 합).</li>
 * </ul>
 *
 * <p><b>아직 움직이는 주문은 보지 않는다.</b> 결제나 PG 거래가 유예 시간(기본 5분) 안에 바뀐 주문은 복구 작업·웹훅·원장 소비자가 아직 맞추는 중일 수 있다.
 * 결과를 모르는 결제(REQUESTED, UNKNOWN)는 유예 시간이 지나도 남아 있으면 STUCK_UNKNOWN이다.
 * 대사는 아무것도 고치지 않는다. 어긋난 주문을 남기고, 원인은 사람이 본다.
 */
@Service
public class ReconciliationService {

    public enum Type { MISSING_IN_PG, MISSING_IN_PAYMENTS, MISSING_IN_LEDGER, AMOUNT_DIFF, STATUS_DIFF, STUCK_UNKNOWN }

    public record Mismatch(long orderId, Type type, String detail) {
    }

    public record Result(int ordersChecked, int pgTransactions, List<Mismatch> mismatches) {
    }

    public record DayRun(long runId, LocalDate businessDate, int ordersChecked, int pgTransactions, List<Mismatch> mismatches) {
    }

    private static final int IN_BATCH = 1000;

    private final JdbcTemplate jdbc;
    private final NamedParameterJdbcTemplate named;
    private final PaymentGateway pg;
    private final Clock clock;
    private final Duration grace;
    private final boolean ledgerEnabled;

    ReconciliationService(JdbcTemplate jdbc, PaymentGateway pg, Clock clock,
                          @Value("${cutline.reconciliation.grace:PT5M}") Duration grace,
                          @Value("${cutline.reconciliation.check-ledger:${cutline.settlement.ledger.enabled:true}}") boolean ledgerEnabled) {
        this.jdbc = jdbc;
        this.named = new NamedParameterJdbcTemplate(jdbc);
        this.pg = pg;
        this.clock = clock;
        this.grace = grace;
        this.ledgerEnabled = ledgerEnabled;
    }

    /** 영업일 하나(한국 시간 0~24시)를 대사하고 결과를 남긴다. 같은 날을 여러 번 돌리면 실행이 여러 번 남는다(마지막 것이 지금 상태). */
    @Transactional
    public DayRun reconcile(LocalDate businessDate) {
        LocalDate today = LocalDate.ofInstant(clock.instant(), LedgerRecorder.BUSINESS_ZONE);
        if (!businessDate.isBefore(today)) {
            throw new CutlineException(ErrorCode.SETTLEMENT_DAY_NOT_OVER, businessDate + " is not over yet (today " + today + ")");
        }
        Instant startedAt = clock.instant();
        Instant from = businessDate.atStartOfDay(LedgerRecorder.BUSINESS_ZONE).toInstant();
        Instant to = businessDate.plusDays(1).atStartOfDay(LedgerRecorder.BUSINESS_ZONE).toInstant();
        Result result = findMismatches(from, to, grace);
        jdbc.update("""
                INSERT INTO reconciliation_run (business_date, orders_checked, pg_transactions, mismatch_count, started_at, finished_at)
                VALUES (?, ?, ?, ?, ?, ?)""",
                Date.valueOf(businessDate), result.ordersChecked(), result.pgTransactions(), result.mismatches().size(),
                Timestamp.from(startedAt), Timestamp.from(clock.instant()));
        long runId = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        jdbc.batchUpdate("INSERT INTO reconciliation_mismatch (run_id, order_id, type, detail) VALUES (?, ?, ?, ?)",
                result.mismatches().stream()
                        .map(m -> new Object[] {runId, m.orderId(), m.type().name(), truncate(m.detail())})
                        .toList());
        return new DayRun(runId, businessDate, result.ordersChecked(), result.pgTransactions(), result.mismatches());
    }

    /**
     * [from, to) 사이에 움직인 주문을 지금 상태로 맞춰 본다. 정합성 체커는 트래픽이 멈춘 뒤 유예 0으로 부른다
     * (그때는 결과 모르는 결제를 STUCK으로 보지 않고 건너뛴다. 복구 작업이 아직 도는 중일 수 있어서다).
     */
    public Result findMismatches(Instant from, Instant to, Duration grace) {
        Instant now = clock.instant();
        Instant settledBefore = now.minus(grace);
        // PG 쪽: 기간 시작부터 지금까지. 기간 안에 승인하고 그 뒤에 취소한 주문도 지금 상태(취소)로 본다.
        List<PgTransaction> transactions = pg.transactions(from, now.plusMillis(1));
        Map<Long, PgView> pgByOrder = new HashMap<>();
        Set<Long> scope = new TreeSet<>();
        for (PgTransaction t : transactions) {
            pgByOrder.computeIfAbsent(t.orderId(), id -> new PgView()).add(t);
            if (t.at().isBefore(to)) {
                scope.add(t.orderId());
            }
        }
        Timestamp f = Timestamp.from(from);
        Timestamp t = Timestamp.from(to);
        scope.addAll(jdbc.queryForList("""
                SELECT order_id FROM payment WHERE (created_at >= ? AND created_at < ?) OR (updated_at >= ? AND updated_at < ?)""",
                Long.class, f, t, f, t));
        scope.addAll(jdbc.queryForList("SELECT order_id FROM settlement_entry WHERE occurred_at >= ? AND occurred_at < ?",
                Long.class, f, t));

        List<Mismatch> mismatches = new ArrayList<>();
        int checked = 0;
        List<Long> ids = new ArrayList<>(scope);
        for (int i = 0; i < ids.size(); i += IN_BATCH) {
            List<Long> batch = ids.subList(i, Math.min(ids.size(), i + IN_BATCH));
            for (OurView ours : load(batch)) {
                PgView theirs = pgByOrder.getOrDefault(ours.orderId, PgView.NONE);
                boolean moving = (ours.updatedAt != null && !ours.updatedAt.isBefore(settledBefore))
                        || (theirs.lastAt != null && !theirs.lastAt.isBefore(settledBefore));
                if (moving && !grace.isZero()) {
                    continue;
                }
                checked++;
                compare(ours, theirs, grace, mismatches);
            }
        }
        return new Result(checked, transactions.size(), mismatches);
    }

    private void compare(OurView ours, PgView theirs, Duration grace, List<Mismatch> out) {
        long id = ours.orderId;
        String payment = ours.paymentStatus == null ? "none" : ours.paymentStatus;
        if ("REQUESTED".equals(payment) || "UNKNOWN".equals(payment)) {
            if (!grace.isZero()) {
                out.add(new Mismatch(id, Type.STUCK_UNKNOWN, "payment " + payment + " since " + ours.updatedAt + ", pg " + theirs.state()));
            }
            return;
        }
        String expectedPg = switch (payment) {
            case "APPROVED" -> "APPROVED";
            case "CANCELED" -> "CANCELED";
            default -> "NONE";
        };
        String actualPg = theirs.state();
        if (!expectedPg.equals(actualPg)) {
            Type type = "NONE".equals(actualPg) ? Type.MISSING_IN_PG
                    : "NONE".equals(expectedPg) ? Type.MISSING_IN_PAYMENTS : Type.STATUS_DIFF;
            out.add(new Mismatch(id, type, "payment " + payment + ", pg " + actualPg));
        } else if (!"NONE".equals(actualPg) && theirs.amount != ours.paymentAmount) {
            out.add(new Mismatch(id, Type.AMOUNT_DIFF, "payment amount " + ours.paymentAmount + ", pg amount " + theirs.amount));
        }

        if (!ledgerEnabled || ours.orderStatus == null) {
            return;
        }
        boolean sold = "PAID".equals(ours.orderStatus) || "REFUNDED".equals(ours.orderStatus);
        boolean refunded = "REFUNDED".equals(ours.orderStatus) && "CANCELED".equals(payment);
        long expectedGross = sold && !refunded ? ours.orderAmount : 0;
        String ledger = "order " + ours.orderStatus + ", payment " + payment + ", ledger sale=" + ours.sales + " refund=" + ours.refunds;
        if (ours.sales < (sold ? 1 : 0) || ours.refunds < (refunded ? 1 : 0)) {
            out.add(new Mismatch(id, Type.MISSING_IN_LEDGER, ledger));
        } else if (ours.sales != (sold ? 1 : 0) || ours.refunds != (refunded ? 1 : 0)) {
            out.add(new Mismatch(id, Type.STATUS_DIFF, ledger));
        } else if (ours.gross != expectedGross) {
            out.add(new Mismatch(id, Type.AMOUNT_DIFF, ledger + ", ledger gross " + ours.gross + ", expected " + expectedGross));
        }
    }

    /** 주문 번호마다 우리 쪽(주문, 결제, 원장) 상태. PG에만 있고 우리 DB에 흔적이 없는 주문도 빈 상태로 돌려준다. */
    private List<OurView> load(List<Long> orderIds) {
        Map<Long, OurView> found = new HashMap<>();
        named.query("""
                SELECT k.id, o.status AS order_status, o.amount AS order_amount,
                       p.status AS payment_status, p.amount AS payment_amount, p.updated_at,
                       COALESCE(l.sale, 0) AS sale, COALESCE(l.refund, 0) AS refund, COALESCE(l.gross, 0) AS gross
                FROM (SELECT id FROM orders WHERE id IN (:ids)
                      UNION SELECT order_id FROM settlement_entry WHERE order_id IN (:ids)) k
                LEFT JOIN orders o ON o.id = k.id
                LEFT JOIN payment p ON p.order_id = k.id
                LEFT JOIN (SELECT order_id, SUM(entry_type = 'SALE') AS sale, SUM(entry_type = 'REFUND') AS refund,
                                  SUM(gross_amount) AS gross
                           FROM settlement_entry WHERE order_id IN (:ids) GROUP BY order_id) l ON l.order_id = k.id""",
                new MapSqlParameterSource("ids", orderIds),
                rs -> {
                    Timestamp updated = rs.getTimestamp("updated_at");
                    long id = rs.getLong(1);
                    found.put(id, new OurView(id, rs.getString("order_status"), rs.getLong("order_amount"),
                            rs.getString("payment_status"), rs.getLong("payment_amount"),
                            updated == null ? null : updated.toInstant(),
                            rs.getInt("sale"), rs.getInt("refund"), rs.getLong("gross")));
                });
        return orderIds.stream()
                .map(id -> found.getOrDefault(id, new OurView(id, null, 0, null, 0, null, 0, 0, 0)))
                .toList();
    }

    private static String truncate(String s) {
        return s.length() <= 500 ? s : s.substring(0, 500);
    }

    private record OurView(long orderId, String orderStatus, long orderAmount, String paymentStatus, long paymentAmount,
                           Instant updatedAt, int sales, int refunds, long gross) {
    }

    /** 한 주문의 PG 거래를 모은 것. 취소가 하나라도 있으면 취소, 승인만 있으면 승인. */
    private static final class PgView {
        static final PgView NONE = new PgView();
        boolean approved;
        boolean canceled;
        long amount;
        Instant lastAt;

        void add(PgTransaction t) {
            if (t.type() == PgTransaction.Type.APPROVAL) {
                approved = true;
            } else {
                canceled = true;
            }
            amount = t.amount();
            if (lastAt == null || t.at().isAfter(lastAt)) {
                lastAt = t.at();
            }
        }

        String state() {
            return canceled ? "CANCELED" : approved ? "APPROVED" : "NONE";
        }
    }
}
