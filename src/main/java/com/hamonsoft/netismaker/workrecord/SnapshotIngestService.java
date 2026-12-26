package com.hamonsoft.netismaker.workrecord;

import com.hamonsoft.netismaker.entity.RepoCatalogEntry;
import com.hamonsoft.netismaker.util.RepoUrlParser;
import com.hamonsoft.netismaker.workrecord.wire.IngestReply;
import com.hamonsoft.netismaker.workrecord.wire.IngestReply.Code;
import com.hamonsoft.netismaker.workrecord.wire.IngestReply.Result;
import com.hamonsoft.netismaker.workrecord.wire.Snapshot;
import com.hamonsoft.netismaker.workrecord.wire.SnapshotParser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * PC가 보낸 토막을 온 순서대로 규칙에 넘긴다. 토막 하나가 트랜잭션 하나라, 하나를 받지 못해도 앞의 것은 남는다.
 * 순서가 뜻을 가지므로 받지 못한 토막 뒤는 보지 않는다 — PC가 거기서부터 다시 보낸다.
 */
@Service
@Profile("api")
public class SnapshotIngestService {

    private static final Logger log = LoggerFactory.getLogger(SnapshotIngestService.class);

    private final CardStore store;
    private final WorkRecordLocks locks;
    private final RepoKeys repoKeys;
    private final DefaultBranches defaultBranches;
    private final String gitlabBaseUrl;
    private final TransactionTemplate tx;

    public SnapshotIngestService(CardStore store, WorkRecordLocks locks, RepoKeys repoKeys, DefaultBranches defaultBranches,
                                 @Value("${app.gitlab.base-url:}") String gitlabBaseUrl, PlatformTransactionManager txManager) {
        this.store = store;
        this.locks = locks;
        this.repoKeys = repoKeys;
        this.defaultBranches = defaultBranches;
        this.gitlabBaseUrl = gitlabBaseUrl;
        this.tx = new TransactionTemplate(txManager);
    }

    /** 부르는 쪽에 트랜잭션이 없어야 한다. */
    public IngestReply ingest(DevicePrincipal who, SnapshotParser.Parsed p) {
        Repos repos = new Repos();
        Map<Long, Snapshot.Item> items = p.snapshot().items().stream()
                .collect(Collectors.toMap(Snapshot.Item::seq, Function.identity()));
        List<Result> results = new ArrayList<>();
        Set<String> unknownRepos = new LinkedHashSet<>();
        for (Long seq : p.order()) {
            Snapshot.Item item = items.get(seq);
            Code code = item == null ? Code.BAD_ITEM : take(who, item, repos, unknownRepos);
            results.add(new Result(seq, code));
            if (code == Code.CARD_LIMIT || code == Code.RETRY) break;
        }
        p.snapshot().probe().stream().filter(hash -> repos.entry(hash).isEmpty()).forEach(unknownRepos::add);
        log.info("직접 작업 기록 수신: 기기 {} · {}건 · {}", who.deviceId(), p.order().size(), counts(results));
        return new IngestReply(results, List.copyOf(unknownRepos));
    }

    private Code take(DevicePrincipal who, Snapshot.Item item, Repos repos, Set<String> unknownRepos) {
        try {
            // GitLab에 묻는 일이 있어 잠금과 DB 연결을 쥐기 전에 한다
            if (!repos.prepare(item)) return Code.RETRY;
            CardRules.Outcome outcome = tx.execute(status -> {
                locks.lockUser(who.userId());
                CardRules.Outcome o = new CardRules(store, repos::find, WorkRecordLimits.NEW_CARDS_PER_DAY)
                        .apply(who.userId(), who.deviceId(), item, OffsetDateTime.now());
                if (o.code() == Code.CARD_LIMIT) status.setRollbackOnly();
                return o;
            });
            unknownRepos.addAll(outcome.unknownRepos());
            return outcome.code();
        } catch (RuntimeException e) {
            // 메시지에는 제목·브랜치가 섞일 수 있어 종류만 남긴다
            log.warn("직접 작업 기록을 저장하지 못했습니다: 기기 {} — {}", who.deviceId(), e.getClass().getSimpleName());
            return Code.RETRY;
        }
    }

    private static String counts(List<Result> results) {
        return results.stream().collect(Collectors.groupingBy(Result::code, TreeMap::new, Collectors.counting()))
                .entrySet().stream().map(e -> e.getKey() + " " + e.getValue()).collect(Collectors.joining(", "));
    }

    /** 한 요청에서 찾은 레포. 규칙은 같은 레포를 여러 번 찾고, 카탈로그는 찾을 때마다 통째로 읽힌다. */
    private final class Repos {

        private final Map<String, Optional<RepoCatalogEntry>> entries = new HashMap<>();
        private final Map<String, CardRepo> ready = new HashMap<>();

        Optional<RepoCatalogEntry> entry(String hash) {
            return entries.computeIfAbsent(hash, repoKeys::find);
        }

        /** 토막에 나온 레포를 규칙이 쓸 모양으로 갖춘다. 기본 브랜치를 알 수 없는 레포가 있으면 false. */
        boolean prepare(Snapshot.Item item) {
            return Stream.concat(Stream.ofNullable(item.session().repo()), item.lines().stream().map(Snapshot.LineSignal::repo))
                    .distinct().allMatch(this::prepare);
        }

        private boolean prepare(String hash) {
            Optional<RepoCatalogEntry> entry = entry(hash);
            if (entry.isEmpty() || ready.containsKey(hash)) return true;
            Optional<String> branch = defaultBranches.of(entry.get());
            branch.ifPresent(name -> ready.put(hash, cardRepo(entry.get(), name)));
            return branch.isPresent();
        }

        private CardRepo cardRepo(RepoCatalogEntry e, String defaultBranch) {
            String ownerRepo = RepoUrlParser.parse(e.getGitUrl(), gitlabBaseUrl).ownerRepo();
            return new CardRepo(e.getId(), e.getAlias(), ownerRepo, e.getGitUrl(), defaultBranch);
        }

        /** 갖춰 둔 레포. 카탈로그에 없는 레포면 빈 값. */
        Optional<CardRepo> find(String hash) {
            return Optional.ofNullable(ready.get(hash));
        }
    }
}
