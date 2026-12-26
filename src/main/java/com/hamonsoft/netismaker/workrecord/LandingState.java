package com.hamonsoft.netismaker.workrecord;

import com.hamonsoft.netismaker.entity.MrState;

/**
 * 줄 하나의 내 커밋이 올라갔는지 GitLab에 물은 답.
 *
 * @param branch 커밋이 들어간 브랜치. 들어가지 않았으면 null
 * @param mr     그 줄의 브랜치로 만든 MR. 없으면 null
 */
public record LandingState(Kind kind, String branch, Mr mr) {

    public enum Kind {
        /** 아직 push하지 않았다. */
        NOT_PUSHED,
        /** push했지만 아직 들어가지 않았다. */
        NOT_LANDED,
        LANDED,
        /** 묻지 못했다. 올라갔다고도 안 올라갔다고도 보지 않는다. */
        UNKNOWN
    }

    /** @param target MR이 향하는 브랜치 */
    public record Mr(int iid, String url, MrState state, String target, String title) {}
}
