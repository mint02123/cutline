package com.cutline.settlement;

import com.cutline.common.error.CutlineException;
import com.cutline.common.error.ErrorCode;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.job.JobExecution;
import org.springframework.batch.core.job.parameters.JobParameters;
import org.springframework.batch.core.job.parameters.JobParametersBuilder;
import org.springframework.batch.core.launch.JobExecutionAlreadyRunningException;
import org.springframework.batch.core.launch.JobInstanceAlreadyCompleteException;
import org.springframework.batch.core.launch.JobOperator;
import org.springframework.batch.core.launch.JobRestartException;
import org.springframework.batch.core.job.parameters.InvalidJobParametersException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * 영업일 하나를 닫는다 (ADR-020). 배치를 띄우기 전에 닫아도 되는 날인지 확인한다.
 *
 * <ul>
 *   <li>이미 닫힌 날이면 배치를 띄우지 않고 닫힌 결과를 그대로 돌려준다. 같은 날을 몇 번 실행해도 결과는 같다.</li>
 *   <li>오늘(한국 시간) 이후는 아직 원장이 쌓이는 중이라 닫지 않는다.</li>
 *   <li>원장이 있는 앞선 날이 열려 있으면 닫지 않는다. 그날의 이월 금액이 아직 정해지지 않았기 때문이다.</li>
 *   <li>그날 끝(한국 시간 24시)까지 생긴 결제·환불 이벤트 중 원장에 없는 것이 있으면 닫지 않는다 (발행·소비 지연, DLT).</li>
 * </ul>
 */
@Service
public class DailySettlementService {

    private static final Logger log = LoggerFactory.getLogger(DailySettlementService.class);

    public enum Outcome { CLOSED, ALREADY_CLOSED }

    public record DayResult(LocalDate businessDate, Outcome outcome, int sellerCount, int entryCount, long gross,
                            long fee, long payout, long carriedOut) {
    }

    private final JdbcTemplate jdbc;
    private final JobOperator jobOperator;
    private final Job job;
    private final Clock clock;
    private final boolean requireCompleteLedger;

    DailySettlementService(JdbcTemplate jdbc, JobOperator jobOperator, Job dailySettlementJob, Clock clock,
                           @Value("${cutline.settlement.batch.require-complete-ledger:true}") boolean requireCompleteLedger) {
        this.jdbc = jdbc;
        this.jobOperator = jobOperator;
        this.job = dailySettlementJob;
        this.clock = clock;
        this.requireCompleteLedger = requireCompleteLedger;
    }

    /** 하루를 닫는다. 실패한 적 있는 날이면 Spring Batch가 같은 잡 인스턴스를 재시작해 마지막으로 커밋한 청크 뒤부터 이어 간다. */
    public DayResult close(LocalDate businessDate) {
        DayResult closed = closedDay(businessDate);
        if (closed != null) {
            return closed;
        }
        LocalDate today = LocalDate.ofInstant(clock.instant(), LedgerRecorder.BUSINESS_ZONE);
        if (!businessDate.isBefore(today)) {
            throw new CutlineException(ErrorCode.SETTLEMENT_DAY_NOT_OVER, businessDate + " is not over yet (today " + today + ")");
        }
        LocalDate openEarlier = jdbc.query("""
                SELECT MIN(e.business_date) FROM settlement_entry e
                LEFT JOIN settlement_day d ON d.business_date = e.business_date
                WHERE e.business_date < ? AND d.business_date IS NULL""",
                rs -> rs.next() && rs.getDate(1) != null ? rs.getDate(1).toLocalDate() : null, Date.valueOf(businessDate));
        if (openEarlier != null) {
            throw new CutlineException(ErrorCode.SETTLEMENT_EARLIER_DAY_OPEN, "close " + openEarlier + " first");
        }
        if (requireCompleteLedger) {
            String missing = missingLedgerEvent(businessDate);
            if (missing != null) {
                throw new CutlineException(ErrorCode.SETTLEMENT_LEDGER_INCOMPLETE, "event " + missing + " is not in the ledger yet");
            }
        }
        run(businessDate);
        DayResult result = closedDay(businessDate);
        return new DayResult(businessDate, Outcome.CLOSED, result.sellerCount(), result.entryCount(), result.gross(),
                result.fee(), result.payout(), result.carriedOut());
    }

    /** 이 날짜까지 원장이 있는데 닫히지 않은 날을 오래된 순서로 모두 닫는다 (매일 새벽 작업, 며칠 밀렸을 때도). */
    public List<DayResult> closeThrough(LocalDate lastDate) {
        List<LocalDate> open = jdbc.queryForList("""
                SELECT DISTINCT e.business_date FROM settlement_entry e
                LEFT JOIN settlement_day d ON d.business_date = e.business_date
                WHERE e.business_date <= ? AND d.business_date IS NULL
                ORDER BY e.business_date""", Date.class, Date.valueOf(lastDate))
                .stream().map(Date::toLocalDate).toList();
        List<DayResult> results = new ArrayList<>();
        for (LocalDate day : open) {
            results.add(close(day));
        }
        return results;
    }

    public DayResult closeYesterday() {
        LocalDate yesterday = LocalDate.ofInstant(clock.instant(), LedgerRecorder.BUSINESS_ZONE).minusDays(1);
        List<DayResult> results = closeThrough(yesterday);
        return results.isEmpty() ? null : results.getLast();
    }

    private void run(LocalDate businessDate) {
        JobParameters params = new JobParametersBuilder()
                .addLocalDate(DailySettlementJobConfig.BUSINESS_DATE, businessDate)
                .toJobParameters();
        JobExecution execution;
        try {
            execution = jobOperator.start(job, params);
        } catch (JobInstanceAlreadyCompleteException e) {
            // 배치는 끝났는데 settlement_day가 없다: closeDay 단계가 마지막이라 정상이라면 없는 일
            throw new IllegalStateException("settlement job of " + businessDate + " completed but the day is not closed", e);
        } catch (JobExecutionAlreadyRunningException e) {
            throw new CutlineException(ErrorCode.SETTLEMENT_FAILED, businessDate + " is already being settled");
        } catch (JobRestartException | InvalidJobParametersException e) {
            throw new IllegalStateException(e);
        }
        if (execution.getStatus() != BatchStatus.COMPLETED) {
            String reason = execution.getAllFailureExceptions().stream().map(Throwable::toString).findFirst()
                    .orElse(execution.getExitStatus().getExitDescription());
            log.warn("settlement of {} ended {}: {}", businessDate, execution.getStatus(), reason);
            throw new CutlineException(ErrorCode.SETTLEMENT_FAILED, businessDate + " settlement " + execution.getStatus() + ": " + reason);
        }
    }

    private String missingLedgerEvent(LocalDate businessDate) {
        Timestamp dayEnd = Timestamp.from(businessDate.plusDays(1).atStartOfDay(LedgerRecorder.BUSINESS_ZONE).toInstant());
        List<String> missing = jdbc.queryForList("""
                SELECT o.event_id FROM outbox_event o
                LEFT JOIN settlement_entry e ON e.event_id = o.event_id
                WHERE o.occurred_at < ? AND e.id IS NULL
                  AND (o.event_type = 'OrderPaid'
                       OR (o.event_type = 'PaymentCanceled' AND o.payload ->> '$.orderStatus' = 'REFUNDED'))
                LIMIT 1""", String.class, dayEnd);
        return missing.isEmpty() ? null : missing.getFirst();
    }

    /** 닫힌 날의 합계. 닫히지 않았으면 null. */
    public DayResult closedDay(LocalDate businessDate) {
        List<DayResult> rows = jdbc.query("""
                SELECT seller_count, entry_count, gross_amount, fee_amount, payout_amount, carried_out
                FROM settlement_day WHERE business_date = ?""",
                (rs, i) -> new DayResult(businessDate, Outcome.ALREADY_CLOSED, rs.getInt(1), rs.getInt(2), rs.getLong(3),
                        rs.getLong(4), rs.getLong(5), rs.getLong(6)),
                Date.valueOf(businessDate));
        return rows.isEmpty() ? null : rows.getFirst();
    }
}
