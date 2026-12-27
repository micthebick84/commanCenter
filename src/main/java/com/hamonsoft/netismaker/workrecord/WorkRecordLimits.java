package com.hamonsoft.netismaker.workrecord;

import java.time.Duration;

/** 직접 작업 기록의 시간·개수 상수. */
public final class WorkRecordLimits {

    private WorkRecordLimits() {}

    /** 토큰당 받는 요청 수와 그 창. */
    public static final int REQUESTS_PER_WINDOW = 60;
    public static final Duration RATE_WINDOW = Duration.ofMinutes(1);

    /** 요청 본문의 크기(바이트). */
    public static final int BODY_MAX = 64 * 1024;

    /** 제목·요약·플러그인 버전의 길이(코드포인트). */
    public static final int TITLE_MAX = 200;
    public static final int SUMMARY_MAX = 300;
    public static final int PLUGIN_VERSION_MAX = 40;

    /** 한 번에 받는 토막, 토막당 줄, 기록을 받는지 묻는 레포 표시의 수. */
    public static final int MAX_ITEMS = 20;
    public static final int MAX_LINES = 20;
    public static final int MAX_PROBES = 10;

    /** 수신과 완료 판정이 잠금 하나를 기다리는 시간. 넘으면 그 토막이나 답을 되돌리고, 나중에 다시 한다. */
    public static final Duration INGEST_LOCK_WAIT = Duration.ofSeconds(3);

    /** 한 사용자가 하루(지난 24시간)에 새로 만드는 카드의 수. */
    public static final int NEW_CARDS_PER_DAY = 30;

    /** 올린 일을 끝내기 전에 조용해야 하는 시간과, 작업 중·답 기다림 신호를 낡았다고 보는 나이. */
    public static final Duration QUIET = Duration.ofMinutes(60);
    public static final Duration ACTIVITY_STALE = Duration.ofHours(12);

    /** 활동을 화면에 보이는 동안. 마지막 신호가 이보다 오래되면 지금 무엇을 하는지 모른다. */
    public static final Duration ACTIVITY_SHOWN = Duration.ofMinutes(30);

    /** GitLab에 물어 안 기본 브랜치를 기억하는 시간과, 없다고 하거나 묻지 못했을 때 다시 묻기까지의 시간. */
    public static final Duration DEFAULT_BRANCH_KEPT = Duration.ofHours(1);
    public static final Duration DEFAULT_BRANCH_RETRY = Duration.ofMinutes(1);

    /** 카드가 끝났는지 보는 회차의 간격, 같은 카드를 다시 보기까지의 시간, 한 회차에 보는 카드의 수. */
    public static final Duration CHECK_EVERY = Duration.ofMinutes(1);
    public static final Duration RECHECK_AFTER = Duration.ofMinutes(5);
    public static final int CHECK_BATCH = 10;

    /** 한 브랜치에서 읽는 MR의 수(GitLab이 한 번에 주는 최대)와, 병합된 MR의 대상을 따라가는 횟수. */
    public static final int LANDING_MRS_MAX = 100;
    public static final int LANDING_FOLLOW_MAX = 5;

    /** 내 커밋보다 이만큼 넘게 먼저 병합된 MR은 보지 않는다. PC와 서버의 시계가 다를 수 있어 여유를 둔다. */
    public static final Duration MERGED_BEFORE_COMMIT = Duration.ofDays(1);

    /** 아무것도 하지 않은 카드를 신호 없이 두는 시간. */
    public static final Duration EMPTY_CARD_TTL = Duration.ofDays(14);
}
