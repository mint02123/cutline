package com.cutline.payment.pg;

import java.time.Duration;
import java.util.random.RandomGenerator;

/**
 * 가짜 PG의 응답 지연 분포 (설계 3-1). 실제 PG가 느려질 때의 모양을 흉내 낸다.
 * <ul>
 *   <li>{@code FIXED}: 항상 {@code millis}</li>
 *   <li>{@code NORMAL}: 평균 {@code millis}, 표준편차 {@code spread} x {@code millis} (0 미만은 0)</li>
 *   <li>{@code LONG_TAIL}: 로그정규. 중앙값 {@code millis}, 로그 표준편차 {@code spread}. spread 1.0이면 p99가 중앙값의 약 10배</li>
 * </ul>
 */
public record PgLatency(Model model, long millis, double spread) {

    public enum Model { FIXED, NORMAL, LONG_TAIL }

    public static final PgLatency NONE = new PgLatency(Model.FIXED, 0, 0);

    public static PgLatency fixed(long millis) {
        return new PgLatency(Model.FIXED, millis, 0);
    }

    public Duration sample(RandomGenerator random) {
        if (millis <= 0) {
            return Duration.ZERO;
        }
        double ms = switch (model) {
            case FIXED -> millis;
            case NORMAL -> millis + random.nextGaussian() * spread * millis;
            case LONG_TAIL -> millis * Math.exp(random.nextGaussian() * spread);
        };
        return Duration.ofMillis(Math.max(0, Math.round(ms)));
    }
}
