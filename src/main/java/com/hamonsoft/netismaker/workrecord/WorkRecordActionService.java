package com.hamonsoft.netismaker.workrecord;

import com.hamonsoft.netismaker.entity.Task;
import com.hamonsoft.netismaker.entity.TaskStatus;
import com.hamonsoft.netismaker.repository.TaskRepository;
import com.hamonsoft.netismaker.service.GitLabProjectClient;
import com.hamonsoft.netismaker.service.TaskException;
import com.hamonsoft.netismaker.workrecord.LandingState.Kind;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * 사람이 직접 작업 카드에 하는 일(설계 2026-12-26 §5.4): 제목, 단계, 끝냄, 다시 열기. 등록자 본인이나 관리자만 한다.
 *
 * <p>단계 바꾸기와 다시 열기는 GitLab에 지금 올라갔는지 먼저 묻는다 — 방금 올린 커밋을 저장된 값으로만 보면
 * 되돌린 카드가 다음 판정에서 곧바로 끝난다. GitLab을 기다리는 동안에는 트랜잭션도 잠금도 쥐지 않으므로,
 * 짧게 읽고 → 묻고 → 잠근 뒤 다시 확인하고 적는다.
 */
@Service
@Profile("api")
public class WorkRecordActionService {

    private static final int TITLE_COLUMN = 500;

    private final TaskRepository tasks;
    private final JpaCardStore store;
    private final WorkRecordLocks locks;
    private final LandingChecker checker;
    private final GitLabProjectClient gitlab;
    private final TransactionTemplate tx;
    private final Clock clock;

    @Autowired
    public WorkRecordActionService(TaskRepository tasks, JpaCardStore store, WorkRecordLocks locks,
                                   LandingChecker checker, GitLabProjectClient gitlab,
                                   PlatformTransactionManager txManager) {
        this(tasks, store, locks, checker, gitlab, txManager, Clock.systemDefaultZone());
    }

    WorkRecordActionService(TaskRepository tasks, JpaCardStore store, WorkRecordLocks locks, LandingChecker checker,
                            GitLabProjectClient gitlab, PlatformTransactionManager txManager, Clock clock) {
        this.tasks = tasks;
        this.store = store;
        this.locks = locks;
        this.checker = checker;
        this.gitlab = gitlab;
        this.tx = new TransactionTemplate(txManager);
        this.clock = clock;
    }

    public void rename(long taskId, String title, String actorId, boolean isAdmin) {
        read(taskId, actorId, isAdmin, card -> null);
        String text = title == null ? "" : title.strip();
        if (text.isEmpty()) throw new TaskException(HttpStatus.BAD_REQUEST, "제목을 입력해 주세요");
        if (text.codePointCount(0, text.length()) > TITLE_COLUMN) {
            throw new TaskException(HttpStatus.BAD_REQUEST, "제목은 " + TITLE_COLUMN + "자까지입니다");
        }
        write(taskId, actorId, isAdmin, card -> {
            boolean changed = !text.equals(card.title);
            CardActions.rename(card, text);
            return changed ? "제목 바꿈" : null;
        });
    }

    public void finish(long taskId, String actorId, boolean isAdmin) {
        read(taskId, actorId, isAdmin, card -> null);
        write(taskId, actorId, isAdmin, card -> {
            CardActions.finish(card, now());
            return "끝났다고 표시";
        });
    }

    public void stage(long taskId, TaskStatus to, String actorId, boolean isAdmin) {
        byHand(taskId, actorId, isAdmin, (card, landing) -> {
            TaskStatus before = card.status;
            boolean pinned = card.stagePinned;
            CardActions.stage(card, to, landing, now());
            return before != card.status || !pinned ? "단계 바꿈" : null;
        });
    }

    public void reopen(long taskId, String actorId, boolean isAdmin) {
        byHand(taskId, actorId, isAdmin, (card, landing) -> {
            CardActions.reopen(card, holderOf(card), landing, now());
            return "다시 열기";
        });
    }

    /** 내 커밋이 있는 줄의 답을 받아 카드를 고치고, 이력에 남길 말을 돌려준다. */
    private interface Change {
        String apply(Card card, Map<LineKey, LandingState> landing);
    }

    /** 물을 것: 그때의 카드에서 내 커밋이 있는 줄과, 줄마다 물은 커밋. */
    private record Asking(CardRepo repo, Integer mrIid, List<CardLine> lines, Map<LineKey, String> shas) {}

    private void byHand(long taskId, String actorId, boolean isAdmin, Change change) {
        Asking asking = read(taskId, actorId, isAdmin, card -> {
            List<CardLine> own = CompletionRule.ownLines(card);
            Map<LineKey, String> shas = new HashMap<>();
            own.forEach(line -> shas.put(line.key, line.ownSha));
            Asking before = new Asking(card.repo, card.mrIid, own, shas);
            // 거절할 것은 묻기 전에 거절한다. 방금 읽은 사본이라 고쳐도 남지 않는다
            change.apply(card, Map.of());
            return before;
        });
        Map<LineKey, LandingState> answered = ask(asking);
        write(taskId, actorId, isAdmin, card -> change.apply(card, stillAbout(card, asking.shas(), answered)));
    }

    /**
     * 트랜잭션 밖에서 부른다. GitLab이 설정되지 않았거나 물을 수 없는 레포면 올라간 것이 없다고 본다 —
     * 기다려도 풀리지 않는 것을 503으로 막으면 그 카드는 영영 못 바꾼다.
     */
    private Map<LineKey, LandingState> ask(Asking asking) {
        if (asking.lines().isEmpty() || !gitlab.configured() || !checker.canAsk(asking.repo())) return Map.of();
        Map<LineKey, LandingState> landing =
                checker.ask(asking.repo(), asking.lines(), asking.mrIid()).landing();
        if (landing.values().stream().anyMatch(state -> state.kind() == Kind.UNKNOWN)) {
            throw new TaskException(HttpStatus.SERVICE_UNAVAILABLE,
                    "GitLab에 확인하지 못했습니다. 잠시 뒤 다시 시도해 주세요");
        }
        return landing;
    }

    /**
     * 답은 물은 때의 커밋에 대한 것이다. 그사이 커밋이 바뀐 줄은 아직 올라가지 않은 것으로 본다 —
     * 옛 "들어감"을 새 커밋에 쓰면 그 커밋까지 지난 일이 되어 사라진다.
     */
    private static Map<LineKey, LandingState> stillAbout(Card card, Map<LineKey, String> asked,
                                                         Map<LineKey, LandingState> answered) {
        if (answered.isEmpty()) return answered;
        Map<LineKey, LandingState> landing = new HashMap<>();
        for (CardLine line : CompletionRule.ownLines(card)) {
            landing.put(line.key, Objects.equals(asked.get(line.key), line.ownSha)
                    ? answered.get(line.key) : new LandingState(Kind.NOT_PUSHED, null, null));
        }
        return landing;
    }

    /** 권한과 직접 작업인지를 보고 카드를 읽는다. 작업의 다른 API와 같이 404 → 403, 그 뒤 409. */
    private <T> T read(long taskId, String actorId, boolean isAdmin, Function<Card, T> then) {
        return tx.execute(status -> {
            Task task = tasks.findActiveById(taskId).orElseThrow(TaskException::notFound);
            if (!isAdmin && !task.isOwnedBy(actorId)) throw TaskException.forbidden();
            if (!task.isRecordOnly()) throw TaskException.conflict("직접 작업 기록에만 쓸 수 있는 기능입니다");
            return then.apply(store.findAny(taskId).orElseThrow(TaskException::notFound));
        });
    }

    /** 잠근 뒤에 읽은 카드에 다시 확인하고 적는다. */
    private void write(long taskId, String actorId, boolean isAdmin, Function<Card, String> change) {
        tx.executeWithoutResult(status -> {
            Card card = locks.lockCard(taskId).filter(c -> !c.removed).orElseThrow(TaskException::notFound);
            if (!isAdmin && !card.userId.equals(actorId)) throw TaskException.forbidden();
            store.save(card, change.apply(card), "user", actorId);
        });
    }

    private Optional<Card> holderOf(Card card) {
        return CardActions.keyOf(card).flatMap(key -> store.openCards(card.userId, card.repo.catalogId()).stream()
                .filter(other -> !other.taskId.equals(card.taskId) && key.equals(other.key))
                .findFirst());
    }

    private OffsetDateTime now() {
        return OffsetDateTime.now(clock);
    }
}
