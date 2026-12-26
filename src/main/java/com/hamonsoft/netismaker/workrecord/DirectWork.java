package com.hamonsoft.netismaker.workrecord;

import com.hamonsoft.netismaker.entity.Task;
import com.hamonsoft.netismaker.service.TaskException;

/**
 * 직접 작업 카드는 사람이 자기 PC에서 한 일의 기록일 뿐이다 — 워커·배포·수정·종료가 다루는 작업이 아니다
 * (설계 2026-12-26 §5.9). DB CHECK를 어기면 500이 되므로 서비스가 먼저 막는다.
 */
public final class DirectWork {

    private DirectWork() {}

    public static void reject(Task t) {
        if (t.isRecordOnly()) {
            throw TaskException.conflict("직접 작업 기록에는 쓸 수 없는 기능입니다");
        }
    }
}
