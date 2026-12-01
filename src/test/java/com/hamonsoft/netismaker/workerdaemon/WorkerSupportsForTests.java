package com.hamonsoft.netismaker.workerdaemon;

/** 다른 패키지의 통합 시험이 실제 Java 워커의 claim `supports` 값을 그대로 쓰게 하는 시험용 통로(WorkerHttpClient.SUPPORTS는 패키지 전용). */
public final class WorkerSupportsForTests {
    public static final String SUPPORTS = WorkerHttpClient.SUPPORTS;

    private WorkerSupportsForTests() { }
}
