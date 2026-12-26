package com.hamonsoft.netismaker.workrecord.wire;

import com.hamonsoft.netismaker.entity.WorkActivity;

import java.time.OffsetDateTime;
import java.util.List;

/**
 * PC가 보내는 한 번의 전송(형식 1). 칸 이름이 곧 JSON 이름이고, 플러그인과의 약속은
 * claude-plugin/symphony-record/contract/snapshot-v1.json이 고정한다. 시각은 epoch 밀리초로 받는다.
 *
 * @param probe 카탈로그에 있는지만 묻는 레포 표시
 */
public record Snapshot(int format, String plugin, List<Item> items, List<String> probe) {

    /** 한 세션의 한 토막. */
    public record Item(long seq, SessionSignal session, List<LineSignal> lines) {}

    /** 세션 값. id 말고는 없을 수 있다 — 레포를 셀 수 없는 폴더에서는 repo도 비어 온다. */
    public record SessionSignal(String id, String repo, WorkActivity activity, OffsetDateTime activityAt,
                                OffsetDateTime interviewAt, OffsetDateTime planWrittenAt,
                                OffsetDateTime planExecAt, OffsetDateTime designAt,
                                OffsetDateTime planApprovedAt, OffsetDateTime reportAt, OffsetDateTime newJobAt,
                                String docTitle, String reportTitle, String reportSummary) {}

    /** 줄(체크아웃 + 브랜치)의 값. session은 이 줄을 마지막으로 고친 세션이다. */
    public record LineSignal(long seq, String repo, String checkout, String branch, String session,
                             OffsetDateTime editedAt, boolean dirty, String ownSha, OffsetDateTime ownAt,
                             String ownTitle, Integer stepsDone, Integer stepsTotal, OffsetDateTime stepsAt) {}
}
