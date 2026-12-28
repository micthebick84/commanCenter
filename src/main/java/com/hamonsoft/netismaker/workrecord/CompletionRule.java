package com.hamonsoft.netismaker.workrecord;

import com.hamonsoft.netismaker.entity.MrState;
import com.hamonsoft.netismaker.entity.RemovedReason;
import com.hamonsoft.netismaker.entity.TaskStatus;
import com.hamonsoft.netismaker.entity.TitleSource;
import com.hamonsoft.netismaker.entity.WorkActivity;
import com.hamonsoft.netismaker.workrecord.LandingState.Kind;
import com.hamonsoft.netismaker.workrecord.LandingState.Mr;

import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Collectors;

import static com.hamonsoft.netismaker.workrecord.CardLine.later;

/** 올린 일이 끝났는지 가르는 규칙. GitLab에 묻는 일과 저장은 부르는 쪽이 한다. */
public final class CompletionRule {

    private static final Decision UNCHANGED = new Decision(false, null);

    /** 카드에 적을 MR — 열린 것, 병합된 것, 닫힌 것 순이고 같으면 번호가 큰 것. 줄을 읽은 순서에 기대지 않는다. */
    static final Comparator<Mr> MR_ORDER =
            Comparator.comparing(Mr::state, Comparator.<MrState>reverseOrder()).thenComparing(Mr::iid);

    private CompletionRule() {}

    /**
     * @param changed 카드를 고쳤다. 저장해야 한다
     * @param reason  이력에 남길 말. 남길 것이 없으면 null
     */
    public record Decision(boolean changed, String reason) {}

    /**
     * 물어 온 답을 카드에 적고, 올린 일이 다 끝났으면 카드를 끝낸다.
     *
     * @param landing  내 커밋이 있는 줄마다의 답. 빠진 줄은 묻지 못한 것으로 본다
     * @param attached 카드에 붙어 있는 세션
     */
    public static Decision apply(Card card, Map<LineKey, LandingState> landing, List<SessionState> attached,
                                 OffsetDateTime now) {
        if (!card.open()) return UNCHANGED;
        List<CardLine> own = ownLines(card);

        List<Object> before = written(card);
        own.stream().filter(line -> kindOf(landing, line) != Kind.UNKNOWN)
                .forEach(line -> noteLanding(line, landing.get(line.key), now));
        String reason = followMr(card, landing);
        // 저장된 값이 아니라 지금 받은 답으로만 끝낸다
        if (!own.isEmpty() && own.stream().allMatch(line -> kindOf(landing, line) == Kind.LANDED)
                && settled(card, attached, now)) {
            CardActions.finish(card, now);
            reason = "커밋이 모두 " + own.stream().map(line -> line.landedBranch).distinct()
                    .collect(Collectors.joining(", ")) + "에 들어감";
        }
        return new Decision(!written(card).equals(before), reason);
    }

    /** 내 커밋이 있는 줄. GitLab에 묻는 것은 이 줄뿐이다. */
    static List<CardLine> ownLines(Card card) {
        return card.lines.keySet().stream().map(card::ownLine).flatMap(Optional::stream).toList();
    }

    private static Kind kindOf(Map<LineKey, LandingState> landing, CardLine line) {
        LandingState state = landing.get(line.key);
        return state == null ? Kind.UNKNOWN : state.kind();
    }

    /** 이 규칙이 고치는 칸의 값. 앞뒤를 견줘 저장할 것이 있는지 안다. */
    private static List<Object> written(Card card) {
        return Arrays.asList(card.status, card.stagePinned, card.title, card.titleSource,
                card.mrIid, card.mrUrl, card.mrTarget, card.mrState,
                card.lines.values().stream().map(line -> Arrays.asList(line.landedAt, line.landedBranch)).toList());
    }

    private static void noteLanding(CardLine line, LandingState state, OffsetDateTime now) {
        boolean landed = state.kind() == Kind.LANDED;
        line.landedAt = !landed ? null : line.landedAt == null ? now : line.landedAt;
        line.landedBranch = landed ? state.branch() : null;
    }

    /** 내 커밋이 있는 줄의 답에 온 MR. */
    private static List<Mr> mrsIn(Card card, Map<LineKey, LandingState> landing) {
        return ownLines(card).stream().filter(line -> kindOf(landing, line) != Kind.UNKNOWN)
                .map(line -> landing.get(line.key).mr()).filter(Objects::nonNull).toList();
    }

    /**
     * 답에 온 MR 가운데 하나를 카드에 적는다. MR의 상태가 바뀌면 사람이 고정한 단계도 풀린다.
     *
     * @return 적은 MR
     */
    static Optional<Mr> noteMr(Card card, Map<LineKey, LandingState> landing) {
        List<Mr> mrs = mrsIn(card, landing);
        // 적혀 있던 MR은 묻지 못한 줄의 것일 수 있다. 다른 줄의 것으로 바꾸면 다음 답에서 되돌아온다
        boolean unsure = ownLines(card).stream().anyMatch(line -> kindOf(landing, line) == Kind.UNKNOWN);
        if (unsure && card.mrIid != null && mrs.stream().noneMatch(mr -> card.mrIid.equals(mr.iid()))) {
            return Optional.empty();
        }

        Optional<Mr> chosen = mrs.stream().max(MR_ORDER);
        chosen.ifPresent(mr -> {
            if (card.mrState != mr.state()) card.stagePinned = false;
            card.mrIid = mr.iid();
            card.mrUrl = mr.url();
            card.mrTarget = mr.target();
            card.mrState = mr.state();
            card.titleFrom(TitleSource.MR, mr.title());
        });
        return chosen;
    }

    /**
     * 답에 온 MR을 카드에 적고, 단계를 거기에 맞춘다.
     *
     * @return 단계를 옮긴 까닭. 그대로면 null
     */
    private static String followMr(Card card, Map<LineKey, LandingState> landing) {
        Integer recorded = card.mrIid;
        List<MrState> answered = mrsIn(card, landing).stream().filter(mr -> Objects.equals(mr.iid(), recorded))
                .map(Mr::state).toList();
        // 카드에 적힌 상태가 아니라 이번 답의 MR로만 옮긴다 — 더 묻지 않는 MR은 열림으로 남아 있을 수 있다
        MrState noted = noteMr(card, landing).map(Mr::state).orElse(null);
        if (noted == null || card.stagePinned) return null;
        if (noted == MrState.OPEN && card.status != TaskStatus.PR_CREATED) {
            card.status = TaskStatus.PR_CREATED;
            return "MR !" + card.mrIid + " 열림";
        }
        // 병합된 다른 MR을 적었더라도, 닫힌 MR의 일은 아직 남아 있다
        if (noted != MrState.OPEN && answered.contains(MrState.CLOSED) && card.status == TaskStatus.PR_CREATED) {
            card.status = TaskStatus.IMPLEMENTING;
            return "MR !" + recorded + " 닫힘(병합 안 됨)";
        }
        return null;
    }

    /** 남은 일이 보이지 않는가 — 커밋 안 한 수정, 조금 전까지 한 일, 일하고 있는 세션, 덜 찬 진행 수가 없다. */
    private static boolean settled(Card card, List<SessionState> attached, OffsetDateTime now) {
        Collection<CardLine> lines = card.lines.values();
        // 자리를 내준 카드에는 다음 일이 더 붙지 않아 기다릴 것이 없다
        boolean quiet = card.released()
                || lines.stream().noneMatch(line -> later(line.evidenceAt(), now.minus(WorkRecordLimits.QUIET)));
        return quiet && !card.hasUncommittedEdits()
                && attached.stream().noneMatch(session -> busy(session, now))
                && lines.stream().noneMatch(line -> stepsLeft(card, line));
    }

    /** 언제 온 신호인지 모르면 낡았다고 보지 않는다. */
    private static boolean busy(SessionState session, OffsetDateTime now) {
        return (session.activity == WorkActivity.WORKING || session.activity == WorkActivity.ASKING)
                && (session.activityAt == null
                || !later(now.minus(WorkRecordLimits.ACTIVITY_STALE), session.activityAt));
    }

    private static boolean stepsLeft(Card card, CardLine line) {
        return line.stepsTotal != null && line.stepsDone < line.stepsTotal
                && countsSteps(line.stepsAt, card.baseAt, line.stepsBaseAt);
    }

    /** 이 진행 수가 카드의 것인가. 카드나 그 줄이 세기 시작한 때까지의 진행 수는 앞일의 것이다. */
    public static boolean countsSteps(OffsetDateTime stepsAt, OffsetDateTime cardBaseAt, OffsetDateTime stepsBaseAt) {
        return later(stepsAt, cardBaseAt) && later(stepsAt, stepsBaseAt);
    }

    /** 아무것도 하지 않은 카드를 치운다. 사람이 손대거나 제목을 바꾼 카드는 지우지 않는다. */
    public static Decision expire(Card card, OffsetDateTime now) {
        if (!card.open() || card.handAdjusted || card.titleSource == TitleSource.HUMAN || !card.empty()
                || now.isBefore(card.lastSignalAt.plus(WorkRecordLimits.EMPTY_CARD_TTL))) return UNCHANGED;
        card.removed = true;
        card.removedReason = RemovedReason.EXPIRED;
        card.key = null;
        return new Decision(true, WorkRecordLimits.EMPTY_CARD_TTL.toDays() + "일 동안 신호 없음");
    }
}
