package com.hamonsoft.netismaker.workrecord;

import com.hamonsoft.netismaker.entity.MrState;
import com.hamonsoft.netismaker.workrecord.LandingState.Kind;
import com.hamonsoft.netismaker.workrecord.LandingState.Mr;

import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** 하루 흐름 시험의 GitLab. 기본 브랜치에 들어간 커밋과 브랜치마다의 MR 하나를 안다. */
final class FakeGitLab {

    private record MergeRequest(Mr mr, Set<String> commits) {}

    private final CardRepo repo;
    private final Set<String> onBase = new HashSet<>();
    private final Map<String, MergeRequest> mergeRequests = new HashMap<>();

    FakeGitLab(CardRepo repo) {
        this.repo = repo;
    }

    void push(Collection<String> commits) {
        onBase.addAll(commits);
    }

    /** @param commits 지금 그 브랜치에 있는 커밋. 병합하면 이것까지 들어간다 */
    void mergeRequest(String branch, MrState state, Collection<String> commits) {
        MergeRequest before = mergeRequests.get(branch);
        int iid = before == null ? mergeRequests.size() + 1 : before.mr().iid();
        mergeRequests.put(branch, new MergeRequest(new Mr(iid, "https://git.example.com/" + repo.ownerRepo()
                + "/-/merge_requests/" + iid, state, repo.defaultBranch(), branch + "의 MR"), Set.copyOf(commits)));
    }

    /**
     * 그 줄의 내 커밋이 지금 어디까지 갔는지. 열린 MR이 있으면 올린 것보다 먼저 본다.
     *
     * @param recordedMr 카드에 적혀 있는 MR의 번호. 없으면 null
     */
    LandingState landing(CardLine line, Integer recordedMr) {
        MergeRequest request = mergeRequests.get(line.key.branch());
        Mr mr = request == null ? null : request.mr();
        if (mr != null && mr.state() == MrState.OPEN) return new LandingState(Kind.NOT_LANDED, null, mr);
        boolean merged = mr != null && mr.state() == MrState.MERGED && request.commits().contains(line.ownSha);
        // 이름을 다시 쓴 브랜치에 남은 앞일의 MR은 이 카드의 것이 아니다
        if (!merged && mr != null && !Objects.equals(mr.iid(), recordedMr)) mr = null;
        if (merged || onBase.contains(line.ownSha)) return new LandingState(Kind.LANDED, repo.defaultBranch(), mr);
        return new LandingState(Kind.NOT_PUSHED, null, mr);
    }
}
