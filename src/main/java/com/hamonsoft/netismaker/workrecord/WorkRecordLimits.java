package com.hamonsoft.netismaker.workrecord;

import java.time.Duration;

/** 직접 작업 기록의 시간·개수 상수. */
final class WorkRecordLimits {

    private WorkRecordLimits() {}

    /** 토큰당 받는 요청 수와 그 창. */
    static final int REQUESTS_PER_WINDOW = 60;
    static final Duration RATE_WINDOW = Duration.ofMinutes(1);
}
