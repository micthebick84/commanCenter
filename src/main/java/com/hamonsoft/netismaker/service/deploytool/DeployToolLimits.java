package com.hamonsoft.netismaker.service.deploytool;

import java.time.Duration;

/**
 * 배포 작업 도구의 시간·출력 상한 (스펙 2026-10-28 §7.2). 코드 상수로 시작한다 — 설정으로 뺄 때까지 여기 한 곳.
 * 인터뷰 서비스의 API 호출 제한(45초)이 가장 긴 경로(실행 확인 10초 + 앱 HTTP 15초 + 트리 종료 여유)보다 길어야 한다.
 */
public final class DeployToolLimits {

    /** docker 명령(`status`의 inspect, `logs`) 한 번. */
    public static final Duration DOCKER_TIMEOUT = Duration.ofSeconds(20);

    /** `http_get` 앞의 실행 확인 inspect. */
    public static final Duration RUNNING_CHECK_TIMEOUT = Duration.ofSeconds(10);

    /** 앱 HTTP 요청 한 번(연결·헤더·본문 전체). */
    public static final Duration HTTP_TIMEOUT = Duration.ofSeconds(15);

    /** 결과 글 상한 — UTF-8 바이트. 로그는 끝(최신)을, HTTP는 앞을 남긴다. */
    public static final int MAX_TEXT_BYTES = 65536;

    /** 결과 글 상한 — 줄 수. */
    public static final int MAX_TEXT_LINES = 2000;

    /** 한 줄 상한(UTF-16 문자). 가린 뒤에 자른다. */
    public static final int MAX_LINE_CHARS = 4000;

    /** HTTP 본문을 읽는 상한(바이트) — 넘으면 구독을 끊는다. */
    public static final int MAX_BODY_BYTES = 262144;

    /** `logs`의 `tail` 상한. */
    public static final int MAX_TAIL = 2000;

    /** `logs`의 `tail` 기본값. */
    public static final int DEFAULT_TAIL = 200;

    /** docker 출력 한 갈래(stdout·stderr 각각)를 메모리에 두는 상한(바이트) — 넘으면 끝쪽만 남긴다. */
    public static final int MAX_STREAM_BYTES = 1024 * 1024;

    private DeployToolLimits() {
    }
}
