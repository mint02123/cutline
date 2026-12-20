package com.cutline.payment.pg;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.LongConsumer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * 장애를 마음대로 주입할 수 있는 가짜 PG.
 *
 * <p>운영 흉내(로컬, 부하 테스트)는 설정값의 확률로, 테스트는 {@link #script}로 호출마다 결과를 정한다.
 * <ul>
 *   <li>{@code DECLINE}: 거절 (카드 한도 초과 등)</li>
 *   <li>{@code LOSE_RESPONSE}: 승인은 했는데 응답이 사라짐. 돈은 나갔지만 우리 서버는 모른다</li>
 *   <li>{@code TIMEOUT}: 요청이 PG에 닿지 않음. 돈은 안 나갔지만 우리 서버는 역시 모른다</li>
 * </ul>
 * 승인은 주문 ID 기준으로 멱등이다. 실제로 돈이 나간 횟수는 {@link #chargeCount}로 확인한다.
 *
 * <p>3단계 6일차부터 PG가 느려지거나 죽은 상황도 흉내 낸다 (설계 3-1).
 * <ul>
 *   <li>응답 지연 분포 ({@link PgLatency}: 고정, 정규, 긴 꼬리). 지연이 호출별 응답 시간 초과({@link PgCallPolicy})를 넘으면
 *       그 시간만큼 기다린 뒤 {@link PgTimeoutException}. 이때 PG는 요청을 <b>처리한 것으로</b> 본다(늦게 끝났을 뿐). 실제 PG와 같다.</li>
 *   <li>전면 장애 ({@link Outage}): {@code REFUSE}는 연결 거부라 바로 {@link PgUnavailableException},
 *       {@code HANG}은 연결은 되는데 응답이 없어 응답 시간 초과만큼 기다린 뒤 {@link PgTimeoutException}. 둘 다 PG는 아무것도 처리하지 않는다.</li>
 * </ul>
 * 부하 테스트 중에는 {@code /internal/fake-pg}로 바꾼다.
 */
@Component
@ConditionalOnProperty(name = "cutline.pg.provider", havingValue = "fake", matchIfMissing = true)
public class FakePaymentGateway implements PaymentGateway {

    public enum Fault {
        NONE,
        DECLINE,
        LOSE_RESPONSE,
        TIMEOUT
    }

    public enum Outage { NONE, REFUSE, HANG }

    private record Charge(String paymentKey, long amount, boolean canceled) {
    }

    /** PG 쪽 상태 변화 (승인됨, 취소됨). 실제 PG라면 이때 웹훅을 보낸다 ({@link FakePgWebhookSender}). */
    public record StatusChange(long orderId, String paymentKey, PgResult.Status status, long amount) {
    }

    private final Map<Long, Charge> charges = new ConcurrentHashMap<>();
    private final Map<Long, AtomicInteger> chargeCounts = new ConcurrentHashMap<>();
    private final AtomicInteger cancelCalls = new AtomicInteger();
    private final AtomicInteger inquiryFailuresLeft = new AtomicInteger();
    private final AtomicInteger cancelFailuresLeft = new AtomicInteger();
    private final Queue<Fault> scripted = new ConcurrentLinkedQueue<>();
    /** PG 거래 내역 (승인, 취소). 실제 PG의 거래 조회 API에 해당한다. */
    private final Queue<PgTransaction> transactions = new ConcurrentLinkedQueue<>();
    private final Clock clock;

    private final PgCallPolicy policy;
    private final double declineRate;
    private final double lostResponseRate;
    private final double timeoutRate;
    private final PgLatency configuredLatency;
    private volatile PgLatency latency;
    private volatile Outage outage = Outage.NONE;
    private final AtomicInteger inquiryCalls = new AtomicInteger();
    private final AtomicInteger approveCalls = new AtomicInteger();
    private volatile LongConsumer beforeApprove = orderId -> { };
    private volatile boolean cancelFails;
    private volatile boolean inquiryFails;
    private volatile Consumer<StatusChange> statusListener = change -> { };

    public FakePaymentGateway(PgCallPolicy policy, Clock clock,
                              @Value("${cutline.pg.fake.delay-ms:0}") long delayMs,
                              @Value("${cutline.pg.fake.latency-model:FIXED}") PgLatency.Model latencyModel,
                              @Value("${cutline.pg.fake.latency-spread:0}") double latencySpread,
                              @Value("${cutline.pg.fake.decline-rate:0}") double declineRate,
                              @Value("${cutline.pg.fake.lost-response-rate:0}") double lostResponseRate,
                              @Value("${cutline.pg.fake.timeout-rate:0}") double timeoutRate) {
        this.policy = policy;
        this.clock = clock;
        this.configuredLatency = new PgLatency(latencyModel, delayMs, latencySpread);
        this.latency = configuredLatency;
        this.declineRate = declineRate;
        this.lostResponseRate = lostResponseRate;
        this.timeoutRate = timeoutRate;
    }

    @Override
    public PgResult approve(String paymentKey, long orderId, long amount) {
        approveCalls.incrementAndGet();
        boolean timedOut = respond(PgCallPolicy.Call.APPROVE, orderId);
        beforeApprove.accept(orderId);
        Fault fault = nextFault();
        PgResult result = switch (fault) {
            case DECLINE -> PgResult.of(PgResult.Status.DECLINED, paymentKey, amount);
            case TIMEOUT -> throw new PgTimeoutException("fake pg: request lost before approval, order " + orderId);
            case LOSE_RESPONSE -> {
                charge(paymentKey, orderId, amount);
                throw new PgTimeoutException("fake pg: approved but response lost, order " + orderId);
            }
            case NONE -> charge(paymentKey, orderId, amount);
        };
        if (timedOut) {
            throw new PgTimeoutException("fake pg: approve took longer than the response timeout, order " + orderId);
        }
        return result;
    }

    @Override
    public PgResult inquire(long orderId) {
        inquiryCalls.incrementAndGet();
        if (respond(PgCallPolicy.Call.INQUIRE, orderId)) {
            throw new PgTimeoutException("fake pg: inquiry took longer than the response timeout, order " + orderId);
        }
        if (inquiryFails) {
            throw new PgTimeoutException("fake pg: inquiry timed out, order " + orderId);
        }
        Charge charge = charges.get(orderId);
        if (charge == null) {
            return PgResult.of(PgResult.Status.NOT_FOUND, null, 0);
        }
        return PgResult.of(charge.canceled() ? PgResult.Status.CANCELED : PgResult.Status.APPROVED,
                charge.paymentKey(), charge.amount());
    }

    @Override
    public void cancel(String paymentKey, long orderId, String reason) {
        cancelCalls.incrementAndGet();
        boolean timedOut = respond(PgCallPolicy.Call.CANCEL, orderId);
        if (cancelFails || cancelFailuresLeft.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
            throw new PgTimeoutException("fake pg: cancel timed out, order " + orderId);
        }
        boolean[] changed = {false};
        Charge after = charges.computeIfPresent(orderId, (id, c) -> {
            changed[0] = !c.canceled();
            return new Charge(c.paymentKey(), c.amount(), true);
        });
        if (changed[0]) {
            record(orderId, after, PgTransaction.Type.CANCEL);
            statusListener.accept(new StatusChange(orderId, after.paymentKey(), PgResult.Status.CANCELED, after.amount()));
        }
        if (timedOut) {
            throw new PgTimeoutException("fake pg: cancel took longer than the response timeout, order " + orderId);
        }
    }

    @Override
    public List<PgTransaction> transactions(Instant from, Instant to) {
        if (outage == Outage.REFUSE) {
            throw new PgUnavailableException("fake pg: connection refused (transactions)");
        }
        return transactions.stream()
                .filter(t -> !t.at().isBefore(from) && t.at().isBefore(to))
                .sorted(Comparator.comparing(PgTransaction::at))
                .toList();
    }

    private void record(long orderId, Charge charge, PgTransaction.Type type) {
        transactions.add(new PgTransaction(orderId, charge.paymentKey(), type, charge.amount(), clock.instant()));
    }

    /** 대사 테스트용: 우리 쪽에는 남지 않는 PG 거래를 직접 넣는다 (예: 우리가 모르는 승인). */
    public void recordTransaction(PgTransaction transaction) {
        transactions.add(transaction);
    }

    /** 같은 주문의 두 번째 승인은 새로 돈을 빼지 않고 처음 결과를 돌려준다. 취소된 건은 거절한다. */
    private PgResult charge(String paymentKey, long orderId, long amount) {
        boolean[] created = {false};
        Charge charge = charges.computeIfAbsent(orderId, id -> {
            chargeCounts.computeIfAbsent(id, k -> new AtomicInteger()).incrementAndGet();
            created[0] = true;
            return new Charge(paymentKey, amount, false);
        });
        if (created[0]) {
            record(orderId, charge, PgTransaction.Type.APPROVAL);
            statusListener.accept(new StatusChange(orderId, paymentKey, PgResult.Status.APPROVED, amount));
        }
        if (charge.canceled()) {
            return PgResult.of(PgResult.Status.DECLINED, charge.paymentKey(), charge.amount());
        }
        return PgResult.of(PgResult.Status.APPROVED, charge.paymentKey(), charge.amount());
    }

    private Fault nextFault() {
        Fault next = scripted.poll();
        if (next != null) {
            return next;
        }
        double r = ThreadLocalRandom.current().nextDouble();
        if (r < declineRate) {
            return Fault.DECLINE;
        }
        if (r < declineRate + lostResponseRate) {
            return Fault.LOSE_RESPONSE;
        }
        if (r < declineRate + lostResponseRate + timeoutRate) {
            return Fault.TIMEOUT;
        }
        return Fault.NONE;
    }

    /**
     * 장애와 지연을 흉내 낸다. 응답 시간 초과를 넘는 지연이면 시간 초과만큼만 기다리고 true를 돌려준다
     * (호출한 쪽은 PG의 처리를 반영한 뒤 시간 초과를 던진다).
     */
    private boolean respond(PgCallPolicy.Call call, long orderId) {
        Duration timeout = policy.responseTimeout(call);
        switch (outage) {
            case REFUSE -> throw new PgUnavailableException("fake pg: connection refused, order " + orderId);
            case HANG -> {
                sleep(timeout);
                throw new PgTimeoutException("fake pg: no response (" + call + "), order " + orderId);
            }
            case NONE -> { }
        }
        if (inquiryFailuresLeft.get() > 0 && call == PgCallPolicy.Call.INQUIRE
                && inquiryFailuresLeft.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
            throw new PgTimeoutException("fake pg: scripted inquiry timeout, order " + orderId);
        }
        Duration d = latency.sample(ThreadLocalRandom.current());
        if (d.compareTo(timeout) > 0) {
            sleep(timeout);
            return true;
        }
        sleep(d);
        return false;
    }

    private static void sleep(Duration d) {
        if (d.isZero()) {
            return;
        }
        try {
            Thread.sleep(d);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new PgTimeoutException("fake pg: interrupted");
        }
    }

    // ---- 테스트·장애 주입용 조작 ----

    /** 다음 승인 호출들의 결과를 순서대로 정한다. 다 쓰면 설정 확률로 돌아간다. */
    public void script(Fault... faults) {
        scripted.addAll(java.util.List.of(faults));
    }

    public void setDelay(Duration delay) {
        this.latency = PgLatency.fixed(delay.toMillis());
    }

    public void setLatency(PgLatency latency) {
        this.latency = latency;
    }

    public PgLatency latency() {
        return latency;
    }

    public void setOutage(Outage outage) {
        this.outage = outage;
    }

    public Outage outage() {
        return outage;
    }

    /** 다음 조회 n번을 시간 초과로 만든다 (재시도 테스트용). */
    public void failNextInquiries(int n) {
        inquiryFailuresLeft.set(n);
    }

    /** 다음 취소 n번을 시간 초과로 만든다 (재시도 테스트용). PG는 처리하지 않는다. */
    public void failNextCancels(int n) {
        cancelFailuresLeft.set(n);
    }

    public int inquiryCalls() {
        return inquiryCalls.get();
    }

    public int approveCalls() {
        return approveCalls.get();
    }

    /** 승인 처리 직전에 끼워 넣을 동작. "PG 호출 도중 만료" 같은 경합을 순서대로 재현할 때 쓴다. */
    public void beforeApprove(LongConsumer hook) {
        this.beforeApprove = hook;
    }

    /** 상태가 바뀔 때마다 부른다 (웹훅 보내기). {@link #reset}으로 지워지지 않는다. */
    public void onStatusChange(Consumer<StatusChange> listener) {
        this.statusListener = listener;
    }

    /** 테스트용: PG 쪽에서만 취소한다 (가맹점 관리 화면에서 취소한 상황). 웹훅도 보낸다. */
    public void cancelAtPg(long orderId) {
        Charge before = charges.get(orderId);
        if (before != null && !before.canceled()) {
            charges.put(orderId, new Charge(before.paymentKey(), before.amount(), true));
            record(orderId, before, PgTransaction.Type.CANCEL);
            statusListener.accept(new StatusChange(orderId, before.paymentKey(), PgResult.Status.CANCELED, before.amount()));
        }
    }

    public void failCancels(boolean fail) {
        this.cancelFails = fail;
    }

    public void failInquiries(boolean fail) {
        this.inquiryFails = fail;
    }

    /** 이 주문으로 실제 돈이 빠져나간 횟수. 멱등성이 지켜지면 0 또는 1이다. */
    public int chargeCount(long orderId) {
        AtomicInteger count = chargeCounts.get(orderId);
        return count == null ? 0 : count.get();
    }

    /** 취소되지 않고 남아 있는 승인 건수. */
    public long activeCharges() {
        return charges.values().stream().filter(c -> !c.canceled()).count();
    }

    public boolean isCanceled(long orderId) {
        Charge charge = charges.get(orderId);
        return charge != null && charge.canceled();
    }

    public int cancelCalls() {
        return cancelCalls.get();
    }

    public void reset() {
        charges.clear();
        chargeCounts.clear();
        transactions.clear();
        scripted.clear();
        cancelCalls.set(0);
        inquiryCalls.set(0);
        approveCalls.set(0);
        inquiryFailuresLeft.set(0);
        cancelFailuresLeft.set(0);
        latency = configuredLatency;
        outage = Outage.NONE;
        beforeApprove = orderId -> { };
        cancelFails = false;
        inquiryFails = false;
    }
}
