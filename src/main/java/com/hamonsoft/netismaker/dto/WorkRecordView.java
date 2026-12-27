package com.hamonsoft.netismaker.dto;

import java.time.OffsetDateTime;
import java.util.List;

/**
 * 직접 작업의 화면용 묶음 (설계 2026-12-26 §5.10). 보통 작업에 세션이 붙었으면 {@code recordOnly=false}이고
 * 활동·PC·마지막 신호(상세면 세션)만 있다.
 *
 * @param activity {@code WORKING}·{@code ASKING}·{@code IDLE}. 지금 무엇을 하는지 모르면 null
 * @param pcs      가장 최근에 쓴 PC가 먼저
 * @param landed   내 커밋이 있는 줄이 모두 올라갔는가
 * @param sessions 상세에서만 채운다. 목록은 빈 목록
 */
public record WorkRecordView(boolean recordOnly, String activity, OffsetDateTime lastSignalAt, List<String> pcs,
                             String branch, String commitSha, String commitTitle, Integer stepsDone, Integer stepsTotal,
                             boolean planWritten, boolean designed, boolean landed, String landedBranch, Mr mr,
                             Long continuedFromTaskId, boolean stagePinned, String checkError,
                             List<Session> sessions) {

    public record Mr(int iid, String url, String state, String target) {}

    public record Session(String pcName, String activity, OffsetDateTime lastSignalAt) {}
}
