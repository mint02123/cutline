package com.cutline.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import com.cutline.payment.pg.PgCallPolicy;
import com.cutline.payment.pg.PgClient;
import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.jdbc.core.JdbcTemplate;

/** 3단계 6일차: 복구 작업의 설정 검증과 전용 스레드. */
class PaymentReconcilerSetupTest {

    private static PgCallPolicy policy() {
        return new PgCallPolicy(Duration.ofSeconds(1), Duration.ofSeconds(10), Duration.ofSeconds(3),
                Duration.ofSeconds(10), 3, Duration.ofMillis(200), Duration.ofSeconds(2));
    }

    private static PaymentReconciler reconciler(Duration staleAfter) {
        return new PaymentReconciler(mock(JdbcTemplate.class), mock(PgClient.class), mock(PaymentTransitions.class),
                mock(PaymentService.class), Clock.systemUTC(), policy(), staleAfter);
    }

    @Test
    void REQUESTED_기준_시간이_승인_한_번의_최대_시간보다_짧으면_앱이_뜨지_않는다() {
        assertThatThrownBy(() -> reconciler(Duration.ofSeconds(11)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("stale-requested-after");
        assertThat(reconciler(Duration.ofSeconds(30))).isNotNull();
    }

    @Test
    void 복구_작업은_전용_스레드에서_돌아_PG가_막혀도_다른_작업의_스레드를_붙잡지_않는다() throws Exception {
        PaymentReconciler reconciler = mock(PaymentReconciler.class);
        AtomicReference<String> thread = new AtomicReference<>();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Mockito.when(reconciler.reconcile()).thenAnswer(inv -> {
            thread.set(Thread.currentThread().getName());
            entered.countDown();
            release.await(5, TimeUnit.SECONDS);
            return new PaymentReconciler.Report(0, 0, 0);
        });
        PaymentReconcileJob job = new PaymentReconcileJob(reconciler, 10);

        job.start();
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(thread.get()).isEqualTo(PaymentReconcileJob.THREAD_NAME);
        release.countDown();
        job.stop();
    }
}
