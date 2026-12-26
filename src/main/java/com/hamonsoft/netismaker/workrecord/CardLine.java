package com.hamonsoft.netismaker.workrecord;

import com.hamonsoft.netismaker.workrecord.wire.Snapshot;

import java.time.OffsetDateTime;
import java.util.Objects;

/** 카드에 적힌 줄 하나. 규칙이 고치고 저장소가 옮기는 값이라 칸을 그대로 연다. */
public final class CardLine {

    public final LineKey key;

    // PC가 마지막으로 본 값
    public long seq;
    public String sessionId;
    public OffsetDateTime editedAt;
    public boolean dirty;
    public String ownSha;
    public OffsetDateTime ownAt;
    public String ownTitle;
    public Integer stepsDone;
    public Integer stepsTotal;
    public OffsetDateTime stepsAt;

    // 이 카드가 그 줄에서 세기 시작한 때와, 기준 브랜치에 들어간 때
    public OffsetDateTime baseAt;
    public OffsetDateTime stepsBaseAt;
    public OffsetDateTime landedAt;
    public String landedBranch;

    public CardLine(LineKey key) {
        this.key = key;
    }

    static CardLine of(long deviceId, Snapshot.LineSignal signal) {
        CardLine line = new CardLine(new LineKey(deviceId, signal.checkout(), signal.branch()));
        line.seq = signal.seq();
        line.sessionId = signal.session();
        line.editedAt = signal.editedAt();
        line.dirty = signal.dirty();
        line.ownSha = signal.ownSha();
        line.ownAt = signal.ownAt();
        line.ownTitle = signal.ownTitle();
        line.stepsDone = signal.stepsDone();
        line.stepsTotal = signal.stepsTotal();
        line.stepsAt = signal.stepsAt();
        return line;
    }

    /** PC가 모르는 칸은 카드에 적혀 있던 것을 이어 쓴다. */
    void keepCardValues(CardLine old) {
        baseAt = old.baseAt;
        stepsBaseAt = old.stepsBaseAt;
        // 올라간 표시는 그 커밋의 것이라 새 커밋에는 옮기지 않는다
        if (Objects.equals(ownSha, old.ownSha)) {
            landedAt = old.landedAt;
            landedBranch = old.landedBranch;
        }
    }

    /** 새로 한 일 없이 다시 본 값에서 순번과 진행 수만 옮긴다. 수정과 커밋은 그대로 둬, 버린 커밋도 셈한 것으로 남는다. */
    void takeSteps(CardLine seen) {
        seq = seen.seq;
        stepsDone = seen.stepsDone;
        stepsTotal = seen.stepsTotal;
        stepsAt = seen.stepsAt;
    }

    /** 이 줄에서 일한 마지막 때 — 수정과 내 커밋 가운데 늦은 쪽. 둘 다 없으면 null. */
    public OffsetDateTime evidenceAt() {
        return latest(editedAt, ownAt);
    }

    /** a가 b보다 뒤인가. 같은 시각은 뒤가 아니고, 비어 있으면 맨 처음이다. */
    static boolean later(OffsetDateTime a, OffsetDateTime b) {
        return a != null && (b == null || a.isAfter(b));
    }

    static OffsetDateTime latest(OffsetDateTime a, OffsetDateTime b) {
        return later(a, b) ? a : b;
    }
}
