package com.hamonsoft.netismaker.workrecord;

import com.hamonsoft.netismaker.entity.WorkActivity;

import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

import static com.hamonsoft.netismaker.workrecord.CardLine.later;

/** Claude Code 세션 하나. 규칙이 고치고 저장소가 옮기는 값이라 칸을 그대로 연다. */
public final class SessionState {

    public final long deviceId;
    public final String sessionId;
    /** 붙어 있는 작업. 직접 작업 카드일 수도, 심포니가 맡은 보통 작업일 수도 있다. */
    public Long taskId;
    public long seq;
    public WorkActivity activity;
    public OffsetDateTime activityAt;
    /** 신호 이름({@code SessionSignal}의 칸)마다 처리한 시각. PC는 지난 신호도 계속 보낸다. */
    public final Map<String, OffsetDateTime> handled = new HashMap<>();
    /**
     * 하던 카드를 사람이 지운 때와, 그 뒤 처음 새 일을 시작하거나 남의 계획을 이어받은 때.
     * 그 사이에 고친 것은 지운 일이라 새 카드로 만들지 않는다.
     */
    public OffsetDateTime removedAt;
    public OffsetDateTime removedLiftedAt;
    public Long removedCatalogId;
    /** 그 지운 카드. 카드로 만들지 않은 수정·커밋도 여기에 적어 두어야 다음 카드가 제 것으로 세지 않는다. */
    public Long removedTaskId;

    public SessionState(long deviceId, String sessionId) {
        this.deviceId = deviceId;
        this.sessionId = sessionId;
    }

    boolean removedIn(CardRepo repo) {
        return removedAt != null && Objects.equals(removedCatalogId, repo.catalogId());
    }

    /** 이때부터는 지운 일이 아니다. 처음 푼 때를 남긴다. */
    void liftRemoval(OffsetDateTime at) {
        if (removedAt != null && removedLiftedAt == null && later(at, removedAt)) removedLiftedAt = at;
    }
}
