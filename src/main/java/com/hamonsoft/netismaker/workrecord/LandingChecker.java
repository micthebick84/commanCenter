package com.hamonsoft.netismaker.workrecord;

import com.fasterxml.jackson.databind.JsonNode;
import com.hamonsoft.netismaker.entity.MrState;
import com.hamonsoft.netismaker.entity.RepoCatalogEntry;
import com.hamonsoft.netismaker.repository.RepoCatalogRepository;
import com.hamonsoft.netismaker.service.GitLabProjectClient;
import com.hamonsoft.netismaker.service.GitLabProjectClient.Raw;
import com.hamonsoft.netismaker.util.RepoUrlParser;
import com.hamonsoft.netismaker.workrecord.LandingState.Kind;
import com.hamonsoft.netismaker.workrecord.LandingState.Mr;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 줄마다 내 커밋이 어디까지 들어갔는지 GitLab에 묻는다. 읽기만 하고, 묻는 곳은 카탈로그에 적힌 프로젝트뿐이다.
 * GitLab을 기다리므로 트랜잭션 밖에서 부르고, 받은 답은 카드를 잠근 뒤 물은 값이 그대로일 때만 쓴다.
 */
@Component
@Profile("api")
public class LandingChecker {

    private static final Pattern SHA = Pattern.compile("[0-9a-f]{40}");

    /** 적을 칸의 길이. */
    private static final int BRANCH_MAX = 255;
    private static final int URL_MAX = 500;

    private final GitLabProjectClient gitlab;
    private final RepoCatalogRepository catalog;
    private final String gitlabBaseUrl;

    public LandingChecker(GitLabProjectClient gitlab, RepoCatalogRepository catalog,
                          @Value("${app.gitlab.base-url:}") String gitlabBaseUrl) {
        this.gitlab = gitlab;
        this.catalog = catalog;
        this.gitlabBaseUrl = gitlabBaseUrl;
    }

    /**
     * @param landing 물은 줄마다의 답. 묻지 못한 줄도 UNKNOWN으로 들어 있다
     * @param error   묻지 못한 첫 까닭. 다 물었으면 null
     */
    public record Answer(Map<LineKey, LandingState> landing, String error) {}

    /** 이 카드의 레포를 물을 수 있는가. 아니면 기다려도 답이 UNKNOWN이다. */
    public boolean canAsk(CardRepo repo) {
        return projectOf(repo) != null;
    }

    /** 까닭이 필요 없을 때의 {@link #ask}. */
    public Map<LineKey, LandingState> check(CardRepo repo, Collection<CardLine> lines, Integer knownMr) {
        return ask(repo, lines, knownMr).landing();
    }

    /**
     * @param lines   내 커밋이 있는 줄
     * @param knownMr 카드에 이미 적힌 MR 번호. 없으면 null
     */
    public Answer ask(CardRepo repo, Collection<CardLine> lines, Integer knownMr) {
        if (lines.isEmpty()) return new Answer(Map.of(), null);
        Asking asking = new Asking(projectOf(repo), repo.defaultBranch(), knownMr);
        Map<LineKey, LandingState> landing = new LinkedHashMap<>();
        lines.forEach(line -> landing.put(line.key, asking.about(line)));
        return new Answer(landing, asking.error);
    }

    /** 카탈로그의 지금 주소에서 다시 푼 프로젝트 경로. 우리 GitLab의 레포가 아니면 null. */
    private String projectOf(CardRepo repo) {
        String gitUrl = catalog.findById(repo.catalogId()).map(RepoCatalogEntry::getGitUrl).orElse(null);
        try {
            RepoUrlParser.Parsed parsed = RepoUrlParser.parse(gitUrl, gitlabBaseUrl);
            return parsed.host().equals("gitlab") ? parsed.ownerRepo() : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** GitLab이 준 그대로의 MR. 카드에 적을 때 {@link #noted}로 다듬는다. */
    private record MergeRequest(int iid, MrState state, String sha, String target, String url, String title,
                                OffsetDateTime mergedAt) {}

    /** 이 줄은 더 물을 것이 없다 — 내 커밋이 서버에 없거나(NOT_PUSHED), 답을 받지 못했다(UNKNOWN). */
    private static final class Stop extends RuntimeException {

        private final Kind kind;

        private Stop(Kind kind, String error) {
            super(error, null, false, false);
            this.kind = kind;
        }

        private static Stop unknown(String error) {
            return new Stop(Kind.UNKNOWN, error);
        }

        private static Stop unreadable() {
            return unknown("GitLab 응답을 읽지 못함");
        }
    }

    /** 카드 한 장을 묻는 동안. 줄끼리 같은 것을 두 번 묻지 않는다. */
    private final class Asking {

        private final String project;
        private final String main;
        private final Integer knownMr;
        private final Map<String, Raw> answers = new HashMap<>();
        private boolean down;
        private String error;

        private Asking(String project, String main, Integer knownMr) {
            this.project = project;
            this.main = main;
            this.knownMr = knownMr;
        }

        private LandingState about(CardLine line) {
            Mr mr = null;
            try {
                if (project == null) throw Stop.unknown("GitLab 레포가 아닙니다");
                // 물을 번호가 없는 것은 묻지 못한 것이 아니다. 알 수 없음으로 두면 사람이 단계를 바꾸는 것까지 늘 막힌다
                if (!isSha(line.ownSha)) throw new Stop(Kind.NOT_PUSHED, null);
                if (line.key.branch().equals(main)) return landed(inMain(line) ? main : null, null);

                List<MergeRequest> mrs = mergeRequestsFrom(line.key.branch());
                Optional<Mr> open = mrs.stream().filter(m -> m.state() == MrState.OPEN)
                        .map(LandingChecker::noted).max(CompletionRule.MR_ORDER);
                if (open.isPresent()) return landed(null, open.get());

                // 브랜치 이름을 다시 쓰면 지난 일의 MR도 목록에 있다. 이 카드의 것만 싣는다
                Optional<Mr> known = mrs.stream().filter(m -> knownMr != null && m.iid() == knownMr)
                        .map(LandingChecker::noted).findFirst();
                mr = known.orElse(null);
                Optional<MergeRequest> carrier = carrierIn(mrs, line);
                if (carrier.isEmpty()) return landed(inMain(line) ? main : null, mr);
                mr = Stream.concat(known.stream(), carrier.stream().map(LandingChecker::noted))
                        .max(CompletionRule.MR_ORDER).get();
                return landed(destinationFrom(carrier.get().target(), line), mr);
            } catch (Stop stop) {
                if (stop.kind != Kind.UNKNOWN) return new LandingState(stop.kind, null, mr);
                if (error == null) error = stop.getMessage();
                return new LandingState(Kind.UNKNOWN, null, null);
            }
        }

        /** 내 커밋이 들어간 브랜치에서 병합된 MR을 따라가 닿는 마지막 브랜치. 아직 갈 곳이 남았으면 null. */
        private String destinationFrom(String target, CardLine line) {
            Set<String> seen = new HashSet<>(Set.of(line.key.branch()));
            String at = target;
            for (int i = 0; i < WorkRecordLimits.LANDING_FOLLOW_MAX; i++) {
                if (at.equals(main) || inMain(line)) return main;
                seen.add(at);
                List<MergeRequest> onward = mergeRequestsFrom(at).stream()
                        .filter(m -> !seen.contains(m.target())).toList();
                if (onward.stream().anyMatch(m -> m.state() == MrState.OPEN)) return null;
                Optional<MergeRequest> carrier = carrierIn(onward, line);
                if (carrier.isEmpty()) return at;
                at = carrier.get().target();
            }
            return null;
        }

        /** 내 커밋이 든 병합된 MR. 큰 번호부터 보다가 찾으면 멈춘다. */
        private Optional<MergeRequest> carrierIn(List<MergeRequest> mrs, CardLine line) {
            return mrs.stream().filter(m -> m.state() == MrState.MERGED)
                    .sorted(Comparator.comparing(MergeRequest::iid).reversed())
                    .filter(m -> m.sha().equals(line.ownSha)
                            || !mergedTooEarly(m, line) && holds(m.sha(), line.ownSha).orElse(false))
                    .findFirst();
        }

        private boolean inMain(CardLine line) {
            return holds(main, line.ownSha).orElseThrow(() -> Stop.unknown("GitLab 응답 400"));
        }

        /** ref에 own이 들어 있는가. ref가 서버에 없으면 빈 값. */
        private Optional<Boolean> holds(String ref, String own) {
            Raw raw = get("/repository/merge_base", "?refs%5B%5D=" + enc(ref) + "&refs%5B%5D=" + enc(own));
            String message = raw.body().path("message").asText("");
            // 둘 다 없으면 "refs: X, Y"로 온다
            if (raw.status() == 400 && message.startsWith("Could not find ref")) {
                if (message.contains(own)) throw new Stop(Kind.NOT_PUSHED, null);
                return Optional.empty();
            }
            JsonNode id = okay(raw).path("id");
            if (!id.isTextual()) throw Stop.unreadable();
            return Optional.of(id.textValue().equals(own));
        }

        private List<MergeRequest> mergeRequestsFrom(String branch) {
            JsonNode list = okay(get("/merge_requests", "?source_branch=" + enc(branch)
                    + "&state=all&scope=all&per_page=" + WorkRecordLimits.LANDING_MRS_MAX));
            if (!list.isArray()) throw Stop.unreadable();
            // 다음 쪽에 열린 MR이 있을 수 있다
            if (list.size() >= WorkRecordLimits.LANDING_MRS_MAX) throw Stop.unknown("MR이 많아 확인하지 못함");
            List<MergeRequest> mrs = new ArrayList<>();
            list.forEach(node -> mrs.add(read(node)));
            return mrs;
        }

        /** 브랜치와 커밋은 query에만 싣는다. 조회가 실패하면 path가 로그에 남는다. */
        private Raw get(String path, String query) {
            if (!down) {
                Raw raw = answers.computeIfAbsent(path + query,
                        key -> gitlab.getRaw("/api/v4/projects/" + enc(project) + path, query));
                if (raw.status() != 0) return raw;
                // 느린 GitLab을 줄마다 기다리면 카드 한 장이 몇 분을 잡는다. 남은 줄도 묻지 않는다
                down = true;
            }
            throw Stop.unknown("GitLab에 연결하지 못함");
        }
    }

    /** 200이 아니면 답이 아니다. 권한 없음을 없음으로 읽으면 안 끝난 일이 끝난다. */
    private static JsonNode okay(Raw raw) {
        if (raw.status() != 200) throw Stop.unknown("GitLab 응답 " + raw.status());
        return raw.body();
    }

    private static MergeRequest read(JsonNode node) {
        MrState state = switch (node.path("state").asText("")) {
            case "opened", "locked" -> MrState.OPEN;   // locked는 병합하는 중에 잠깐 나온다
            case "merged" -> MrState.MERGED;
            case "closed" -> MrState.CLOSED;
            default -> throw Stop.unreadable();
        };
        MergeRequest mr = new MergeRequest(node.path("iid").asInt(), state, node.path("sha").textValue(),
                node.path("target_branch").asText(""), node.path("web_url").textValue(),
                node.path("title").textValue(), time(node.path("merged_at").asText("")));
        if (mr.iid() < 1 || mr.target().isBlank() || state == MrState.MERGED && !isSha(mr.sha())) {
            throw Stop.unreadable();
        }
        return mr;
    }

    private static OffsetDateTime time(String text) {
        try {
            return OffsetDateTime.parse(text);
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    /** 내 커밋보다 훨씬 먼저 병합됐으면 들어 있을 수 없다. 언제 병합됐는지 모르면 이르다고 보지 않는다. */
    private static boolean mergedTooEarly(MergeRequest mr, CardLine line) {
        return mr.mergedAt() != null && line.ownAt != null
                && mr.mergedAt().isBefore(line.ownAt.minus(WorkRecordLimits.MERGED_BEFORE_COMMIT));
    }

    private static Mr noted(MergeRequest mr) {
        return new Mr(mr.iid(), mr.url() == null || mr.url().length() > URL_MAX ? null : mr.url(), mr.state(),
                WorkRecordMasker.clean(mr.target(), BRANCH_MAX),
                WorkRecordMasker.clean(mr.title(), WorkRecordLimits.TITLE_MAX));
    }

    /** @param branch 들어간 브랜치. 아직이면 null */
    private static LandingState landed(String branch, Mr mr) {
        return branch == null ? new LandingState(Kind.NOT_LANDED, null, mr)
                : new LandingState(Kind.LANDED, WorkRecordMasker.clean(branch, BRANCH_MAX), mr);
    }

    private static boolean isSha(String text) {
        return text != null && SHA.matcher(text).matches();
    }

    /** 브랜치 이름과 커밋은 PC와 GitLab이 준 글이라, 넣는 곳마다 거친다. */
    private static String enc(String text) {
        return URLEncoder.encode(text, StandardCharsets.UTF_8);
    }
}
