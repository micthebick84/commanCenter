package com.hamonsoft.netismaker.workrecord;

import com.hamonsoft.netismaker.entity.RemovedReason;
import com.hamonsoft.netismaker.entity.TaskStatus;
import com.hamonsoft.netismaker.entity.TitleSource;
import com.hamonsoft.netismaker.service.TaskException;
import com.hamonsoft.netismaker.workrecord.LandingState.Kind;
import org.springframework.http.HttpStatus;

import java.time.OffsetDateTime;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** 사람이 카드에 하는 일. 권한을 보고, 카드와 세션을 읽고 저장하는 것은 부르는 쪽이 한다. */
public final class CardActions {

    /** 사람이 고를 수 있는 단계. PR생성과 작업종료는 GitLab에서 본 것이라 고르지 않는다. */
    private static final Set<TaskStatus> STAGES =
            EnumSet.of(TaskStatus.INTERVIEWING, TaskStatus.DESIGNING, TaskStatus.IMPLEMENTING);

    private CardActions() {}

    public static void rename(Card c, String title) {
        c.titleFrom(TitleSource.HUMAN, title);
    }

    /** @param landing 내 커밋이 있는 줄마다 지금 올라갔는지 물은 답 */
    public static void stage(Card c, TaskStatus to, Map<LineKey, LandingState> landing, OffsetDateTime now) {
        if (!STAGES.contains(to)) {
            throw new TaskException(HttpStatus.BAD_REQUEST, "단계는 인터뷰중·디자인중·구현중으로만 바꿀 수 있습니다");
        }
        requireOpen(c);
        setByHand(c, to, landing);
    }

    public static void finish(Card c, OffsetDateTime now) {
        requireOpen(c);
        c.status = TaskStatus.CLOSED;
        c.closedAt = now;
        c.key = null;
    }

    /** 다시 열 때 되찾을 열쇠 — 가장 최근에 일한 줄의 것. 줄이 없는 카드에는 없다. */
    public static Optional<String> keyOf(Card c) {
        return c.lines.values().stream()
                .max(Comparator.comparing(CardLine::evidenceAt, Comparator.nullsFirst(Comparator.naturalOrder())))
                .map(line -> Card.lineKey(c.repo, line.key));
    }

    /** @param holder {@link #keyOf}의 열쇠를 쥔 다른 열린 카드 */
    public static void reopen(Card c, Optional<Card> holder, Map<LineKey, LandingState> landing, OffsetDateTime now) {
        if (c.status != TaskStatus.CLOSED) {
            throw TaskException.conflict("작업종료 상태에서만 다시 열 수 있습니다 (현재: " + c.status.dbValue() + ")");
        }
        holder.ifPresent(other -> {
            throw TaskException.conflict("같은 자리에 열린 작업 #" + other.taskId + "이 있습니다");
        });
        setByHand(c, TaskStatus.IMPLEMENTING, landing);
        c.closedAt = null;
        c.key = keyOf(c).orElse(null);
    }

    /**
     * 카드를 지우고, 붙어 있던 세션마다 그 일을 기억하게 한다. 그 세션이 이어서 고친 것이 새 카드가 되지 않는다.
     *
     * @return 고친 세션
     */
    public static List<SessionState> remove(Card c, List<SessionState> attached, OffsetDateTime now) {
        c.removed = true;
        c.removedReason = RemovedReason.USER;
        c.key = null;
        for (SessionState session : attached) {
            session.removedAt = now;
            session.removedLiftedAt = null;
            session.removedCatalogId = c.repo.catalogId();
            session.removedTaskId = c.taskId;
        }
        return attached;
    }

    private static void requireOpen(Card c) {
        if (c.status == TaskStatus.CLOSED) throw TaskException.conflict("이미 작업종료인 작업입니다");
    }

    /**
     * 이미 올라간 커밋은 지난 일로 돌린다. 그대로 세면 다음 판정이 이 카드를 곧바로 끝낸다.
     * MR은 그보다 먼저 적는다 — 지난 일이 된 줄은 다시 묻지 않는다. 적으면서 풀린 고정은 그 뒤에 건다.
     */
    private static void setByHand(Card c, TaskStatus to, Map<LineKey, LandingState> landing) {
        CompletionRule.noteMr(c, landing);
        landing.forEach((key, state) -> {
            if (state.kind() == Kind.LANDED) c.ownLine(key).ifPresent(line -> line.baseAt = line.ownAt);
        });
        c.status = to;
        c.stagePinned = true;
        c.handAdjusted = true;
    }
}
