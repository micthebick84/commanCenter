package com.hamonsoft.netismaker.workrecord;

import com.hamonsoft.netismaker.entity.RepoCatalogEntry;
import com.hamonsoft.netismaker.service.GitLabProjectClient;
import com.hamonsoft.netismaker.service.GitLabProjectClient.GitLabProject;
import com.hamonsoft.netismaker.util.RepoUrlParser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 카탈로그 레포의 기본 브랜치. 카탈로그에 적혀 있지 않으면 GitLab에 묻는다 — 트랜잭션 밖에서 부른다.
 *
 * <p>"없다는 답"과 "묻지 못함"은 다르다. 없다는 레포는 기다려도 풀리지 않으므로 건너뛰어야 하고,
 * 묻지 못한 레포를 건너뛰면 GitLab이 잠깐 멈춘 동안의 기록을 잃는다.
 */
@Component
@Profile("api")
public class DefaultBranches {

    private static final Logger log = LoggerFactory.getLogger(DefaultBranches.class);

    /** GitLab에 묻지 못했고 앞서 들은 답도 없다. */
    public static class Unanswered extends RuntimeException {}

    /** @param heard GitLab의 답을 들은 적이 있다. 거짓이면 빈 branch는 "없다"가 아니라 "모른다"이다 */
    private record Answer(boolean heard, Optional<String> branch, Instant until) {}

    private final GitLabProjectClient gitlab;
    private final String gitlabBaseUrl;
    private final Clock clock;
    /** 레포 주소마다 GitLab이 한 답. 없다는 답과 묻지 못한 것도 잠깐 남겨, 신호가 올 때마다 다시 묻지 않는다. */
    private final Map<String, Answer> answers = new ConcurrentHashMap<>();

    @Autowired
    public DefaultBranches(GitLabProjectClient gitlab, @Value("${app.gitlab.base-url:}") String gitlabBaseUrl) {
        this(gitlab, gitlabBaseUrl, Clock.systemUTC());
    }

    DefaultBranches(GitLabProjectClient gitlab, String gitlabBaseUrl, Clock clock) {
        this.gitlab = gitlab;
        this.gitlabBaseUrl = gitlabBaseUrl;
        this.clock = clock;
    }

    /**
     * GitLab에 프로젝트나 기본 브랜치가 없으면 빈 값. 묻지 못하면 앞서 들은 답을 준다.
     *
     * @throws Unanswered 묻지 못했고 앞서 들은 답도 없다
     */
    public Optional<String> of(RepoCatalogEntry e) {
        String recorded = e.getDefaultBranch();
        if (recorded != null && !recorded.isBlank()) return Optional.of(recorded.strip());

        Instant now = clock.instant();
        Answer answer = answers.get(e.getGitUrl());
        if (answer == null || !now.isBefore(answer.until())) answer = ask(e, now);
        if (!answer.heard()) throw new Unanswered();
        return answer.branch();
    }

    private Answer ask(RepoCatalogEntry e, Instant now) {
        Instant soon = now.plus(WorkRecordLimits.DEFAULT_BRANCH_RETRY);
        try {
            String path = RepoUrlParser.parse(e.getGitUrl(), gitlabBaseUrl).ownerRepo();
            Optional<String> branch = gitlab.findByPath(path).map(GitLabProject::defaultBranch).filter(b -> !b.isBlank());
            if (branch.isEmpty()) {
                // 기다려도 풀리지 않는다. 카탈로그에 기본 브랜치를 적을 사람이 어느 레포인지 알아야 한다
                log.warn("GitLab에 프로젝트나 기본 브랜치가 없어 직접 작업 기록을 건너뜁니다: 카탈로그 {}", e.getId());
            }
            Answer answer = new Answer(true, branch, branch.isPresent() ? now.plus(WorkRecordLimits.DEFAULT_BRANCH_KEPT) : soon);
            answers.put(e.getGitUrl(), answer);
            return answer;
        } catch (RuntimeException ex) {
            log.warn("기본 브랜치를 묻지 못했습니다: 카탈로그 {} — {}", e.getId(), ex.getMessage());
            return answers.compute(e.getGitUrl(), (url, before) -> before == null
                    ? new Answer(false, Optional.empty(), soon) : new Answer(before.heard(), before.branch(), soon));
        }
    }
}
