package com.cutline.settlement.api;

import com.cutline.settlement.DailySettlementService;
import com.cutline.settlement.DailySettlementService.DayResult;
import com.cutline.settlement.ReconciliationService;
import com.cutline.settlement.SettlementFaults;
import java.time.LocalDate;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 정산을 손으로 돌리는 내부용 API (3단계 11일차). 실패한 날을 다시 돌리거나 측정(13일차)에 쓴다. 외부에 열지 않는다.
 * 예: {@code curl -X POST 'localhost:8080/internal/settlement/run?date=2026-12-19'}
 */
@RestController
@ConditionalOnProperty(name = "cutline.internal.enabled", havingValue = "true", matchIfMissing = true)
class SettlementController {

    private final DailySettlementService settlement;
    private final ReconciliationService reconciliation;
    private final SettlementFaults faults;

    SettlementController(DailySettlementService settlement, ReconciliationService reconciliation, SettlementFaults faults) {
        this.settlement = settlement;
        this.reconciliation = reconciliation;
        this.faults = faults;
    }

    /** 재시작 측정용 (13일차): 다음 실행의 n번째 청크 쓰기를 한 번 실패시킨다. 0 이하면 해제. */
    @PutMapping("/internal/settlement/faults")
    void faults(@RequestParam int failOnChunk) {
        if (failOnChunk > 0) {
            faults.failOnChunk(failOnChunk);
        } else {
            faults.reset();
        }
    }

    /** 그날을 대사하고 결과를 남긴다 (ADR-021). 어긋난 주문 목록을 돌려준다. 정산 여부와 상관없이 돌릴 수 있다. */
    @PostMapping("/internal/reconciliation/run")
    ReconciliationService.DayRun reconcile(@RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
        return reconciliation.reconcile(date);
    }

    /** 동기 실행. 끝나면 그날 합계를 준다. 이미 닫힌 날이면 다시 계산하지 않고 outcome=ALREADY_CLOSED. */
    @PostMapping("/internal/settlement/run")
    DayResult run(@RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
        return settlement.close(date);
    }

    @GetMapping("/internal/settlement/days/{date}")
    ResponseEntity<DayResult> day(@PathVariable @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
        DayResult day = settlement.closedDay(date);
        return day == null ? ResponseEntity.notFound().build() : ResponseEntity.ok(day);
    }
}
