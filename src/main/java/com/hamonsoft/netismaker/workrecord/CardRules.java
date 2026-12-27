package com.hamonsoft.netismaker.workrecord;

import com.hamonsoft.netismaker.entity.RemovedReason;
import com.hamonsoft.netismaker.entity.TaskStatus;
import com.hamonsoft.netismaker.entity.TitleSource;
import com.hamonsoft.netismaker.workrecord.CardStore.LiveTask;
import com.hamonsoft.netismaker.workrecord.wire.IngestReply.Code;
import com.hamonsoft.netismaker.workrecord.wire.Snapshot.Item;
import com.hamonsoft.netismaker.workrecord.wire.Snapshot.LineSignal;
import com.hamonsoft.netismaker.workrecord.wire.Snapshot.SessionSignal;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.function.Function;

import static com.hamonsoft.netismaker.workrecord.CardLine.later;
import static com.hamonsoft.netismaker.workrecord.CardLine.latest;

/**
 * PC가 보낸 한 건(세션 값과 그 세션이 본 줄들)을 어느 카드에 적을지 정한다.
 * 판단의 차례를 바꾸지 않는다 — 하루 흐름 표로 맞춰 둔 것이라, 바꾸면 한 일이 두 카드로 갈리거나 남의 카드에 들어간다.
 * 판단은 신호에 든 시각으로만 한다. 받은 시각은 마지막 신호 시각과 하루 한도에만 쓴다.
 */
public final class CardRules {

    private static final String DEFAULT_DESCRIPTION = "직접 작업 기록입니다.";

    /** @param unknownRepos 카탈로그에 없거나 기본 브랜치가 없다고 GitLab이 답해 건너뛴 레포 표시 */
    public record Outcome(Code code, Set<String> unknownRepos) {}

    /** 한 건을 통째로 그만두고 나온다. */
    private static final class DailyLimit extends RuntimeException {
        DailyLimit() {
            super(null, null, false, false);
        }
    }

    private record RepoLine(CardRepo repo, CardLine line) {}

    /**
     * 그 줄에 대해 이미 적어 둔 것. 처음 보는 줄이면 순번은 0이고 나머지는 비어 있다.
     *
     * @param card    그 줄을 마지막으로 적은 카드
     * @param seq     이보다 작은 순번은 이미 지나간 값이다
     * @param knownAt 여기까지의 수정과 커밋은 이미 셈했다
     * @param stepsAt 여기까지의 진행 수는 앞일의 것이다
     */
    private record Previous(Card card, long seq, OffsetDateTime knownAt, OffsetDateTime stepsAt) {

        boolean closedAfter(OffsetDateTime at) {
            return card != null && !card.removed && card.status == TaskStatus.CLOSED && later(card.closedAt, at);
        }
    }

    private final CardStore store;
    private final Function<String, Optional<CardRepo>> repoByHash;
    private final int dailyLimit;

    public CardRules(CardStore store, Function<String, Optional<CardRepo>> repoByHash, int dailyLimit) {
        this.store = store;
        this.repoByHash = repoByHash;
        this.dailyLimit = dailyLimit;
    }

    /** 답이 CARD_LIMIT이면 이 건이 그때까지 저장한 것을 부른 쪽이 모두 되돌려야 한다. */
    public Outcome apply(String userId, long deviceId, Item item, OffsetDateTime now) {
        Run run = new Run(userId, deviceId, now);
        try {
            run.session(item.seq(), item.session());
            run.lines(item.lines());
            return new Outcome(Code.OK, run.unknownRepos);
        } catch (DailyLimit e) {
            return new Outcome(Code.CARD_LIMIT, run.unknownRepos);
        }
    }

    /** 한 건을 처리하는 동안의 값. */
    private final class Run {
        private final String userId;
        private final long deviceId;
        private final OffsetDateTime now;
        private final Set<String> unknownRepos = new LinkedHashSet<>();

        private Run(String userId, long deviceId, OffsetDateTime now) {
            this.userId = userId;
            this.deviceId = deviceId;
            this.now = now;
        }

        // ---- 세션 값 ----

        private void session(long seq, SessionSignal signal) {
            SessionState session = store.session(deviceId, signal.id());
            if (seq > session.seq) {
                session.seq = seq;
                session.activity = signal.activity();
                session.activityAt = signal.activityAt();
                attachedCard(session).ifPresent(card -> {
                    card.lastSignalAt = now;
                    store.save(card, null);
                });
            }
            // 레포를 모르면 처리했다고 적지 않는다. 카탈로그에 오른 뒤 같은 신호가 다시 오면 그때 처리한다
            if (signal.repo() != null) {
                repo(signal.repo()).ifPresent(repo -> {
                    SessionSignal fresh = onlyNew(session, signal);
                    startJob(session, fresh, repo);
                    startFromPlanOrReport(session, fresh, repo);
                    // 계획을 쓴 것과 실행한 것이 함께 오면 일어난 차례대로 본다. 먼저 쓴 내 계획이 있으면 남의 것을 안 이어받는다
                    if (later(fresh.planWrittenAt(), fresh.planExecAt())) {
                        takeOverPlan(session, fresh, repo);
                        writePlan(session, fresh);
                    } else {
                        writePlan(session, fresh);
                        takeOverPlan(session, fresh, repo);
                    }
                    describe(session, fresh);
                });
            }
            // 카드를 합치면 이 세션도 저장소에서 고쳐진다. 덮어쓰지 않게 여기서 한 번에 저장한다
            store.save(session);
        }

        /** 이미 처리한 신호는 시각을 비운다. 새 신호는 처리했다고 적는다. */
        private SessionSignal onlyNew(SessionState session, SessionSignal s) {
            return new SessionSignal(s.id(), s.repo(), s.activity(), s.activityAt(),
                    ifNew(session, "interviewAt", s.interviewAt()),
                    ifNew(session, "planWrittenAt", s.planWrittenAt()),
                    ifNew(session, "planExecAt", s.planExecAt()),
                    ifNew(session, "designAt", s.designAt()),
                    ifNew(session, "planApprovedAt", s.planApprovedAt()),
                    ifNew(session, "reportAt", s.reportAt()),
                    ifNew(session, "newJobAt", s.newJobAt()),
                    s.docTitle(), s.reportTitle(), s.reportSummary());
        }

        private OffsetDateTime ifNew(SessionState session, String name, OffsetDateTime at) {
            if (!later(at, session.handled.get(name))) return null;
            session.handled.put(name, at);
            return at;
        }

        /** 인터뷰를 시작했거나 새 일이라고 알렸다. */
        private void startJob(SessionState session, SessionSignal fresh, CardRepo repo) {
            OffsetDateTime at = latest(fresh.interviewAt(), fresh.newJobAt());
            if (at == null) return;
            if (session.removedIn(repo) && !later(at, session.removedAt)) return;
            session.liftRemoval(at);
            if (emptyCard(session).isPresent()) return;

            Card card = newCard(repo, TaskStatus.INTERVIEWING);
            card.signalAt = at;
            startForSession(session, card, at.equals(fresh.interviewAt()) ? "인터뷰 시작" : "새 일 시작");
        }

        /** 인터뷰 없이 계획이나 보고부터 왔다. 하던 일이 있으면 그 일의 것이다. */
        private void startFromPlanOrReport(SessionState session, SessionSignal fresh, CardRepo repo) {
            String reason = fresh.planWrittenAt() != null ? "계획 작성"
                    : fresh.planApprovedAt() != null ? "계획 승인"
                    : fresh.reportAt() != null ? "작업 보고"
                    : null;
            if (reason == null || attachedCard(session).filter(Card::open).isPresent() || inLiveTask(session)) return;
            if (session.removedIn(repo) && session.removedLiftedAt == null) return;
            // signalAt은 비워 둔다. 새 일이라고 알린 것이 아니라서 앞서 한 수정과 커밋도 이 카드로 와야 한다
            startForSession(session, newCard(repo, TaskStatus.INTERVIEWING), reason);
        }

        private void startForSession(SessionState session, Card card, String reason) {
            giveSessionKey(session, card);
            session.taskId = create(card, reason).taskId;
        }

        /** 다른 세션이 써 둔 계획을 실행하면 그 카드를 이어받는다. */
        private void takeOverPlan(SessionState session, SessionSignal fresh, CardRepo repo) {
            OffsetDateTime execAt = fresh.planExecAt();
            if (execAt == null || inLiveTask(session)) return;
            boolean beforeRemoval = session.removedIn(repo) && !later(execAt, session.removedAt);
            if (beforeRemoval || hasPlanWithoutCard(session, fresh, repo)) return;
            Optional<Card> mine = attachedCard(session).filter(card -> card.open() && !card.takenOverFrom(session));
            if (mine.filter(card -> !card.empty() || card.planWrittenAt != null).isPresent()) return;

            List<Card> plans = store.openCards(userId, repo.catalogId()).stream()
                    .filter(card -> card.empty() && card.hasSessionKey()
                            && card.planWrittenAt != null && card.planWrittenAt.isBefore(execAt))
                    .toList();
            // 여럿이면 어느 계획인지 알 수 없다
            if (plans.size() != 1) return;
            Card plan = plans.get(0);
            mine.ifPresent(card -> merge(card, plan.taskId));
            giveSessionKey(session, plan);
            // 이어받기 전에 고친 것은 앞일의 것이다
            plan.signalAt = latest(plan.signalAt, execAt);
            plan.lastSignalAt = now;
            store.save(plan, "다른 세션이 계획을 이어받음");
            session.taskId = plan.taskId;
            session.liftRemoval(execAt);
        }

        /** 실행하기 전에 쓴 내 계획이 있는데, 지운 기억 때문에 카드가 없어 카드로는 알 수 없는가. */
        private static boolean hasPlanWithoutCard(SessionState session, SessionSignal fresh, CardRepo repo) {
            if (!session.removedIn(repo) || session.removedLiftedAt != null) return false;
            OffsetDateTime planAt = session.handled.get("planWrittenAt");
            // 지우기 전에 처리한 계획은 지운 카드에 적혔다
            boolean wasOnCard = fresh.planWrittenAt() == null && !later(planAt, session.removedAt);
            return planAt != null && !wasOnCard && !later(planAt, fresh.planExecAt());
        }

        private void writePlan(SessionState session, SessionSignal fresh) {
            if (fresh.planWrittenAt() == null) return;
            attachedCard(session).filter(Card::open).ifPresent(card -> {
                card.planWrittenAt = fresh.planWrittenAt();
                card.titleFrom(TitleSource.DOC, fresh.docTitle());
                store.save(card, null);
            });
        }

        /** 제목과 요약은 PC가 계속 다시 보낸다. 함께 온 신호가 새것이 아니면 앞일의 것이거나 이미 적은 것이다. */
        private void describe(SessionState session, SessionSignal fresh) {
            attachedCard(session).filter(Card::open).ifPresent(card -> {
                if (fresh.designAt() != null) {
                    card.designed = true;
                    if (card.status == TaskStatus.INTERVIEWING && !card.stagePinned) card.status = TaskStatus.DESIGNING;
                }
                if (fresh.reportAt() != null || fresh.newJobAt() != null) {
                    card.titleFrom(TitleSource.TOOL, fresh.reportTitle());
                    if (fresh.reportSummary() != null) card.description = fresh.reportSummary();
                }
                store.save(card, null);
            });
        }

        // ---- 줄 ----

        private void lines(List<LineSignal> signals) {
            List<RepoLine> news = new ArrayList<>();
            for (LineSignal signal : signals) {
                repo(signal.repo()).ifPresent(repo -> {
                    CardLine line = CardLine.of(deviceId, signal);
                    Previous previous = previous(repo, line.key);
                    if (line.seq < previous.seq()) return;
                    if (later(line.evidenceAt(), previous.knownAt())) news.add(new RepoLine(repo, line));
                    else refresh(repo, previous.card(), line);
                });
            }
            news.sort(Comparator.comparing(n -> n.line().evidenceAt()));
            news.forEach(n -> place(n.repo(), n.line()));
        }

        private Previous previous(CardRepo repo, LineKey key) {
            Card card = store.lastCardWithLine(userId, repo.catalogId(), key).orElse(null);
            List<CardLine> known = new ArrayList<>();
            if (card != null) known.add(card.lines.get(key));
            // 심포니 작업에 이어 적은 것도 이미 셈했다. 그 작업이 끝난 뒤에 새 일로 보이면 안 된다
            symphonyTask(repo, key.branch()).flatMap(task -> store.linkedLine(task.id(), key)).ifPresent(known::add);

            long seq = 0;
            OffsetDateTime knownAt = card != null && card.open() ? card.baseAt : null;
            OffsetDateTime stepsAt = null;
            for (CardLine line : known) {
                seq = Math.max(seq, line.seq);
                knownAt = latest(knownAt, line.evidenceAt());
                stepsAt = latest(stepsAt, line.stepsAt);
            }
            return new Previous(card, seq, knownAt, stepsAt);
        }

        /** 새로 고치거나 커밋한 것이 없다. 되돌림이나 체크 수만 달라졌을 수 있어, 아직 하고 있는 일이면 값만 맞춘다. */
        private void refresh(CardRepo repo, Card card, CardLine line) {
            symphonyTask(repo, line.key.branch()).filter(LiveTask::alive)
                    .ifPresent(task -> refreshLinkedLine(task.id(), line));
            if (card == null || !card.open() || card.released()) return;
            write(card, line);
            store.save(card, null);
        }

        private void refreshLinkedLine(long taskId, CardLine line) {
            store.linkedLine(taskId, line.key).ifPresent(linked -> {
                linked.takeSteps(line);
                store.saveLinkedLine(taskId, linked);
            });
        }

        /** 새로 고치거나 커밋한 줄을 카드에 적는다. 여기서 세션은 보낸 세션이 아니라 그 줄을 고친 세션이다. */
        private void place(CardRepo repo, CardLine line) {
            SessionState session = store.session(deviceId, line.sessionId);
            OffsetDateTime at = line.evidenceAt();
            Card mine = emptyCard(session).filter(card -> card.repo.catalogId() == repo.catalogId()).orElse(null);
            // 새 일을 알리기 전에 고친 것은 앞일의 것이다. 세션은 새 일에 그대로 둔다
            boolean beforeMine = mine != null && mine.signalAt != null && !later(at, mine.signalAt);
            LiveTask task = symphonyTask(repo, line.key.branch()).orElse(null);
            if (task != null && task.alive()) {
                linkToTask(task, line, session, mine, beforeMine);
                return;
            }

            Previous previous = previous(repo, line.key);
            String key = Card.lineKey(repo, line.key);
            Card seat = store.openCards(userId, repo.catalogId()).stream()
                    .filter(card -> key.equals(card.key)).findFirst().orElse(null);
            // 사람이 카드를 지운 뒤에도 그 일을 이어서 고쳤다
            boolean lifted = session.removedLiftedAt != null && later(at, session.removedLiftedAt);
            boolean continuesRemoved = session.removedIn(repo) && !lifted;

            boolean startsMine = mine != null && !beforeMine && !same(mine, seat);
            Card card;
            String reason = null;
            if (startsMine && seat != null && seat.hasUncommittedEdits()) {
                // 커밋하지 않은 앞일과 한 폴더에 섞였다. 나중에 가를 수 없으니 한 카드로 둔다
                merge(mine, seat.taskId);
                card = seat;
                enter(card, line, previous);
            } else if (startsMine) {
                if (seat != null) release(seat);
                card = mine;
                start(card, key, line, previous);
            } else if (seat != null && (!seat.empty() || same(mine, seat))) {
                card = seat;
                enter(card, line, previous);
            } else if (seat == null && previous.closedAfter(at)) {
                // PC가 끊겨 있던 동안의 신호가 끝난 뒤에 왔다
                card = previous.card();
                card.status = TaskStatus.IMPLEMENTING;
                card.closedAt = null;
                card.key = key;
                write(card, line);
                reason = "끝나기 전의 일이 늦게 도착해 다시 엶";
            } else if (continuesRemoved) {
                // 새 카드는 만들지 않는다. 자리에 앉은 남의 빈 카드도 그대로 둔다
                keepOnRemovedCard(session, line, previous);
                return;
            } else {
                if (seat != null) release(seat);
                card = newCard(repo, TaskStatus.IMPLEMENTING);
                start(card, key, line, previous);
                reason = "코드 수정";
            }

            if (task != null && card.continuedFrom == null) {
                card.continuedFrom = task.id();
                reason = "작업 #" + task.id() + "에서 이어짐";
            }
            if (card.taskId == null) card = create(card, reason);
            else store.save(card, reason);
            if (!beforeMine) {
                session.taskId = card.taskId;
                store.save(session);
            }
        }

        /** 브랜치 이름이 가리키는 심포니 작업. 번호가 같아도 다른 레포의 것이면 없다. */
        private Optional<LiveTask> symphonyTask(CardRepo repo, String branch) {
            OptionalLong taskId = BranchTasks.taskIdOf(branch);
            String url = RepoKeys.normalize(repo.gitUrl());
            if (taskId.isEmpty() || url == null) return Optional.empty();
            return store.symphonyTask(taskId.getAsLong()).filter(task -> url.equals(RepoKeys.normalize(task.gitUrl())));
        }

        /** 심포니가 맡고 있는 작업의 브랜치를 사람이 고쳤다. 카드를 만들지 않고 줄과 세션을 그 작업에 이어 둔다. */
        private void linkToTask(LiveTask task, CardLine line, SessionState session, Card mine, boolean beforeMine) {
            store.saveLinkedLine(task.id(), line);
            if (beforeMine) return;
            if (mine != null) merge(mine, task.id());
            session.taskId = task.id();
            store.save(session);
        }

        /** 이 줄부터 이 카드의 일이다. 그 전의 수정·커밋·체크는 앞일의 것이다. */
        private void start(Card card, String key, CardLine line, Previous previous) {
            card.key = key;
            card.baseAt = latest(card.baseAt, previous.knownAt());
            write(card, line);
            line.stepsBaseAt = latest(line.stepsBaseAt, previous.stepsAt());
        }

        /** 이미 있는 카드에 줄을 적는다. */
        private void enter(Card card, CardLine line, Previous previous) {
            raiseBase(card, line, previous);
            write(card, line);
        }

        /**
         * 지운 일을 이어서 한 것은 지운 카드에 줄만 적어 둔다. 단계도 제목도 마지막 신호도 바꾸지 않는다.
         * 안 적으면 그 줄로 생기는 다음 카드가 지운 일의 커밋과 체크를 제 것으로 센다.
         */
        private void keepOnRemovedCard(SessionState session, CardLine line, Previous previous) {
            if (session.removedTaskId == null) return;
            store.find(session.removedTaskId).ifPresent(card -> {
                raiseBase(card, line, previous);
                putLine(card, line);
                store.save(card, null);
            });
        }

        /** 그 줄을 마지막으로 적은 곳이 이 카드가 아니면, 그때까지의 커밋·체크는 앞일의 것이다. */
        private void raiseBase(Card card, CardLine line, Previous previous) {
            if (same(previous.card(), card)) return;
            CardLine kept = card.lines.getOrDefault(line.key, line);
            kept.baseAt = latest(kept.baseAt, previous.knownAt());
            kept.stepsBaseAt = latest(kept.stepsBaseAt, previous.stepsAt());
        }

        /** 줄 값을 카드에 적고, 그 값이 알려 주는 단계와 제목을 맞춘다. */
        private void write(Card card, CardLine line) {
            CardLine old = putLine(card, line);
            card.lastSignalAt = now;

            boolean ownCommit = card.ownLine(line.key).isPresent();
            // 사람이 고정한 단계는 이 카드에서 새로 커밋하면 풀린다. 앞일의 커밋이 이제야 적힌 것으로는 안 풀린다
            if (ownCommit && later(line.ownAt, old == null ? null : old.ownAt)) card.stagePinned = false;
            boolean notStarted = card.status == TaskStatus.INTERVIEWING || card.status == TaskStatus.DESIGNING;
            if (notStarted && !card.stagePinned && card.hasWork()) card.status = TaskStatus.IMPLEMENTING;
            if (ownCommit && card.titleSource == TitleSource.FALLBACK) {
                card.titleFrom(TitleSource.COMMIT, line.ownTitle);
            }
        }

        /** @return 그 줄에 적혀 있던 값. 처음 적는 줄이면 null */
        private static CardLine putLine(Card card, CardLine line) {
            CardLine old = card.lines.put(line.key, line);
            if (old != null) line.keepCardValues(old);
            return old;
        }

        // ---- 카드와 세션 ----

        private Optional<CardRepo> repo(String hash) {
            Optional<CardRepo> repo = repoByHash.apply(hash);
            if (repo.isEmpty()) unknownRepos.add(hash);
            return repo;
        }

        private Optional<Card> attachedCard(SessionState session) {
            return session.taskId == null ? Optional.empty() : store.find(session.taskId);
        }

        /** 이 세션이 시작했지만 아직 아무것도 고치지 않은 카드. 다른 세션이 이어받았으면 그 세션의 것이다. */
        private Optional<Card> emptyCard(SessionState session) {
            return attachedCard(session).filter(card -> card.open() && card.empty() && !card.takenOverFrom(session));
        }

        private boolean inLiveTask(SessionState session) {
            return session.taskId != null && store.symphonyTask(session.taskId).filter(LiveTask::alive).isPresent();
        }

        private Card newCard(CardRepo repo, TaskStatus status) {
            Card card = new Card(userId, repo);
            card.status = status;
            card.title = repo.alias() + " 직접 작업";
            card.titleSource = TitleSource.FALLBACK;
            card.description = DEFAULT_DESCRIPTION;
            return card;
        }

        private Card create(Card card, String reason) {
            if (store.createdSince(userId, now.minusHours(24)) >= dailyLimit) throw new DailyLimit();
            card.lastSignalAt = now;
            return store.create(card, reason);
        }

        /** 앞 카드가 가진 세션 열쇠를 먼저 비워 저장한다. 저장하는 순간마다 열쇠가 겹치지 않아야 한다. */
        private void giveSessionKey(SessionState session, Card card) {
            String key = Card.sessionKey(session);
            store.openCards(userId, card.repo.catalogId()).stream()
                    .filter(other -> key.equals(other.key) && !same(other, card))
                    .forEach(this::release);
            card.key = key;
        }

        private void release(Card card) {
            card.key = null;
            store.save(card, "다음 일로 넘어감");
        }

        /** 빈 카드를 다른 작업에 합쳐 지운다. 붙어 있던 세션은 모두 그 작업으로 간다. */
        private void merge(Card card, long into) {
            card.removed = true;
            card.removedReason = RemovedReason.MERGED;
            card.mergedInto = into;
            card.key = null;
            store.save(card, "작업 #" + into + "에 합침");
            for (SessionState attached : store.sessionsOf(card.taskId)) {
                attached.taskId = into;
                store.save(attached);
            }
        }

        private static boolean same(Card a, Card b) {
            return a != null && b != null && a.taskId.equals(b.taskId);
        }
    }
}
