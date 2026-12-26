package com.hamonsoft.netismaker.workrecord;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.Map;

/**
 * 기기별 분당 요청 한도 — 어느 1분을 잘라도 60번을 넘지 않는다. 기록은 메모리에만 있고(재기동하면 비움),
 * 창 안에 요청이 없는 기기의 기록은 지운다. 막힌 요청은 세지 않는다.
 */
public class IngestRateLimiter {

    private final Clock clock;
    private final Map<Long, Deque<Instant>> accepted = new HashMap<>();

    public IngestRateLimiter(Clock clock) {
        this.clock = clock;
    }

    public synchronized boolean tryAcquire(long deviceId) {
        Instant now = clock.instant();
        Instant windowStart = now.minus(WorkRecordLimits.RATE_WINDOW);
        accepted.values().removeIf(times -> {
            while (!times.isEmpty() && !times.peekFirst().isAfter(windowStart)) times.pollFirst();
            return times.isEmpty();
        });
        Deque<Instant> times = accepted.computeIfAbsent(deviceId, id -> new ArrayDeque<>());
        if (times.size() >= WorkRecordLimits.REQUESTS_PER_WINDOW) return false;
        times.addLast(now);
        return true;
    }
}
