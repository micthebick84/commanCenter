package com.hamonsoft.netismaker.workrecord;

import java.time.Duration;

/** 직접 작업 기록의 시간·개수 상수. */
public final class WorkRecordLimits {

    private WorkRecordLimits() {}

    /** 토큰당 받는 요청 수와 그 창. */
    public static final int REQUESTS_PER_WINDOW = 60;
    public static final Duration RATE_WINDOW = Duration.ofMinutes(1);

    /** 제목·요약의 길이(코드포인트). */
    public static final int TITLE_MAX = 200;
    public static final int SUMMARY_MAX = 300;

    /** 한 번에 받는 토막, 토막당 줄, 카탈로그에 있는지 묻는 레포 표시의 수. */
    public static final int MAX_ITEMS = 20;
    public static final int MAX_LINES = 20;
    public static final int MAX_PROBES = 10;
}
