package com.hamonsoft.netismaker.workrecord;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;

class IngestRateLimiterTest {

    private static final class MovableClock extends Clock {
        Instant now = Instant.parse("2026-12-26T01:00:00Z");

        void advance(Duration d) { now = now.plus(d); }

        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
    }

    private final MovableClock clock = new MovableClock();
    private final IngestRateLimiter limiter = new IngestRateLimiter(clock);

    private void fill(long deviceId) {
        for (int i = 0; i < 60; i++) assertThat(limiter.tryAcquire(deviceId)).as("요청 %d", i + 1).isTrue();
    }

    @Test
    void 번_60_뒤에_막히고_1분_뒤에_풀린다() {
        fill(1);
        assertThat(limiter.tryAcquire(1)).isFalse();

        clock.advance(Duration.ofSeconds(59));
        assertThat(limiter.tryAcquire(1)).isFalse();

        clock.advance(Duration.ofSeconds(1));
        fill(1);
        assertThat(limiter.tryAcquire(1)).isFalse();
    }

    @Test
    void 어느_1분을_잘라도_60번을_넘지_않는다() {
        for (int i = 0; i < 30; i++) limiter.tryAcquire(1);
        clock.advance(Duration.ofSeconds(30));
        for (int i = 0; i < 30; i++) limiter.tryAcquire(1);
        clock.advance(Duration.ofSeconds(30));

        for (int i = 0; i < 30; i++) assertThat(limiter.tryAcquire(1)).isTrue();
        assertThat(limiter.tryAcquire(1)).isFalse();
    }

    @Test
    void 기기별로_따로_센다() {
        fill(1);
        assertThat(limiter.tryAcquire(1)).isFalse();
        assertThat(limiter.tryAcquire(2)).isTrue();
    }
}
