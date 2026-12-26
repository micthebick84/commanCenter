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

/** 카탈로그 레포의 기본 브랜치. 카탈로그에 적혀 있지 않으면 GitLab에 묻는다 — 트랜잭션 밖에서 부른다. */
@Component
@Profile("api")
public class DefaultBranches {

    private static final Logger log = LoggerFactory.getLogger(DefaultBranches.class);

    private record Answer(Optional<String> branch, Instant until) {}

    private final GitLabProjectClient gitlab;
    private final String gitlabBaseUrl;
    private final Clock clock;
    /** 레포 주소마다 GitLab이 한 답. 모른다는 답도 잠깐 남겨, 신호가 올 때마다 다시 묻지 않는다. */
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

    /** 알 수 없으면 빈 값. */
    public Optional<String> of(RepoCatalogEntry e) {
        String recorded = e.getDefaultBranch();
        if (recorded != null && !recorded.isBlank()) return Optional.of(recorded.strip());

        Instant now = clock.instant();
        Answer known = answers.get(e.getGitUrl());
        if (known == null || !now.isBefore(known.until())) {
            Optional<String> branch = ask(e);
            known = new Answer(branch, now.plus(branch.isPresent()
                    ? WorkRecordLimits.DEFAULT_BRANCH_KEPT : WorkRecordLimits.DEFAULT_BRANCH_RETRY));
            answers.put(e.getGitUrl(), known);
        }
        return known.branch();
    }

    private Optional<String> ask(RepoCatalogEntry e) {
        try {
            String path = RepoUrlParser.parse(e.getGitUrl(), gitlabBaseUrl).ownerRepo();
            return gitlab.findByPath(path).map(GitLabProject::defaultBranch).filter(branch -> !branch.isBlank());
        } catch (RuntimeException ex) {
            log.warn("기본 브랜치를 묻지 못했습니다: 카탈로그 {} — {}", e.getId(), ex.getMessage());
            return Optional.empty();
        }
    }
}
