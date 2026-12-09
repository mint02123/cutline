package com.cutline.payment.pg;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.SplittableRandom;
import org.junit.jupiter.api.Test;

/** 가짜 PG 지연 분포와 재시도 백오프가 설계대로의 모양인지 (스프링 없이). */
class PgPolicyUnitTest {

    private static final int N = 20_000;

    private long[] samples(PgLatency latency) {
        SplittableRandom random = new SplittableRandom(42);
        long[] out = new long[N];
        for (int i = 0; i < N; i++) {
            out[i] = latency.sample(random).toMillis();
        }
        Arrays.sort(out);
        return out;
    }

    private long percentile(long[] sorted, double p) {
        return sorted[(int) Math.ceil(p * sorted.length) - 1];
    }

    @Test
    void fixedIsAlwaysTheSame() {
        long[] s = samples(PgLatency.fixed(300));
        assertThat(s[0]).isEqualTo(300);
        assertThat(s[N - 1]).isEqualTo(300);
        assertThat(PgLatency.NONE.sample(new SplittableRandom(1))).isEqualTo(Duration.ZERO);
    }

    @Test
    void normalHasMeanAndSpread() {
        long[] s = samples(new PgLatency(PgLatency.Model.NORMAL, 300, 0.2));
        double mean = Arrays.stream(s).average().orElseThrow();
        assertThat(mean).isBetween(290.0, 310.0);
        // 평균 + 2.33σ = 300 + 2.33 x 60 ≈ 440
        assertThat(percentile(s, 0.99)).isBetween(410L, 470L);
    }

    @Test
    void longTailHasMedianAndHeavyP99() {
        long[] s = samples(new PgLatency(PgLatency.Model.LONG_TAIL, 300, 1.0));
        assertThat(percentile(s, 0.5)).isBetween(280L, 320L);
        // 300 x e^2.33 ≈ 3,080: 중앙값의 약 10배
        assertThat(percentile(s, 0.99)).isBetween(2_600L, 3_700L);
    }

    @Test
    void backoffIsBoundedAndJittered() {
        PgCallPolicy policy = new PgCallPolicy(Duration.ofSeconds(1), Duration.ofSeconds(10), Duration.ofSeconds(3),
                Duration.ofSeconds(10), 3, Duration.ofMillis(200), Duration.ofSeconds(2));
        assertThat(policy.approveBudget()).isEqualTo(Duration.ofSeconds(11));
        Set<Long> seen = new HashSet<>();
        for (int i = 0; i < 2_000; i++) {
            long first = policy.backoff(1).toMillis();
            assertThat(first).isBetween(0L, 200L);
            seen.add(first);
            assertThat(policy.backoff(2).toMillis()).isBetween(0L, 400L);
            assertThat(policy.backoff(10).toMillis()).isBetween(0L, 2_000L);
        }
        assertThat(seen.size()).as("jitter가 있어야 한다").isGreaterThan(50);
    }
}
