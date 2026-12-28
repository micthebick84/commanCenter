package com.hamonsoft.netismaker.workrecord.wire;

import java.util.List;

/**
 * 수신 응답. 작업 내용은 담지 않는다 — 토막마다의 받음 여부와, 기록을 받지 않는 레포 표시뿐이다.
 *
 * @param unknownRepos 카탈로그에 없거나, 기본 브랜치가 없다고 GitLab이 답한 레포
 */
public record IngestReply(List<Result> results, List<String> unknownRepos) {

    public record Result(long seq, Code code) {}

    /** OK·BAD_ITEM이면 PC가 그 토막을 지우고, CARD_LIMIT·RETRY면 남겨 둔다. */
    public enum Code { OK, BAD_ITEM, CARD_LIMIT, RETRY }
}
