package com.hamonsoft.netismaker.workrecord;

import com.hamonsoft.netismaker.entity.MrState;
import com.hamonsoft.netismaker.entity.RemovedReason;
import com.hamonsoft.netismaker.entity.TaskStatus;
import com.hamonsoft.netismaker.entity.TitleSource;

import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

import static com.hamonsoft.netismaker.workrecord.CardLine.later;

/** 직접 작업 카드 한 장. 규칙이 고치고 저장소가 옮기는 값이라 칸을 그대로 연다. */
public final class Card {

    private static final String SESSION_KEY = "s:";

    public Long taskId;
    public final String userId;
    public final CardRepo repo;
    /** 다음 신호가 이 카드를 찾아오는 이름. 한 사용자의 한 레포에서 열린 카드끼리 겹치지 않는다. */
    public String key;
    public TaskStatus status;
    public boolean removed;
    public RemovedReason removedReason;
    public Long mergedInto;
    public Long continuedFrom;
    /** 이 카드가 세기 시작한 때. 여기까지의 수정과 커밋은 앞 카드의 것이다. */
    public OffsetDateTime baseAt;
    /** 새 일이라고 알렸거나 다른 세션이 계획을 이어받은 때. 그 전에 고친 것은 이 카드로 오지 않는다. */
    public OffsetDateTime signalAt;
    public OffsetDateTime planWrittenAt;
    public OffsetDateTime closedAt;
    public OffsetDateTime lastSignalAt;
    public boolean designed;
    public boolean stagePinned;
    public boolean handAdjusted;
    public String title;
    public String description;
    public TitleSource titleSource;
    public Integer mrIid;
    public String mrUrl;
    public String mrTarget;
    public MrState mrState;
    public final Map<LineKey, CardLine> lines = new LinkedHashMap<>();

    public Card(String userId, CardRepo repo) {
        this.userId = userId;
        this.repo = repo;
    }

    /** 아직 아무것도 고치지 않은 일의 열쇠. */
    static String sessionKey(SessionState session) {
        return SESSION_KEY + session.deviceId + ":" + session.sessionId;
    }

    /** 고치기 시작한 일의 열쇠. 기본 브랜치는 폴더마다 다른 일이고, 그 밖의 브랜치는 어느 PC에서 고치든 한 일이다. */
    static String lineKey(CardRepo repo, LineKey line) {
        return line.branch().equals(repo.defaultBranch())
                ? "c:" + line.deviceId() + ":" + line.checkoutId()
                : "b:" + line.branch();
    }

    public boolean open() {
        return !removed && status != TaskStatus.CLOSED;
    }

    /** 다음 일에 자리를 내주어 더는 찾아올 수 없는 열린 카드. 올린 일이 기준 브랜치에 들어가기만 기다린다. */
    public boolean released() {
        return open() && key == null;
    }

    /** 한 일이 없는 카드. 사람이 손댄 카드는 줄이 붙어 있기만 해도 비었다고 보지 않는다. */
    public boolean empty() {
        return handAdjusted ? lines.isEmpty() : !hasWork();
    }

    boolean hasWork() {
        return hasUncommittedEdits() || lines.values().stream().anyMatch(this::hasOwnCommit);
    }

    boolean hasUncommittedEdits() {
        return lines.values().stream().anyMatch(line -> line.dirty);
    }

    /** 내 커밋이 있는 줄만 준다. */
    public Optional<CardLine> ownLine(LineKey k) {
        return Optional.ofNullable(lines.get(k)).filter(this::hasOwnCommit);
    }

    private boolean hasOwnCommit(CardLine line) {
        return later(line.ownAt, baseAt) && later(line.ownAt, line.baseAt);
    }

    boolean hasSessionKey() {
        return key != null && key.startsWith(SESSION_KEY);
    }

    /** 이 세션이 붙어 있지만 다른 세션이 계획을 이어받아 하고 있는 카드. */
    boolean takenOverFrom(SessionState session) {
        return hasSessionKey() && !key.equals(sessionKey(session));
    }

    /** 더 낮은 출처의 제목은 받지 않는다. */
    void titleFrom(TitleSource source, String text) {
        if (text == null || source.compareTo(titleSource) < 0) return;
        title = text;
        titleSource = source;
    }
}
