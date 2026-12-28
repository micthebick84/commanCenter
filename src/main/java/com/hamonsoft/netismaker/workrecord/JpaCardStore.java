package com.hamonsoft.netismaker.workrecord;

import com.hamonsoft.netismaker.entity.Task;
import com.hamonsoft.netismaker.entity.TaskStatus;
import com.hamonsoft.netismaker.entity.TaskStatusHistory;
import com.hamonsoft.netismaker.entity.WorkRecord;
import com.hamonsoft.netismaker.entity.WorkRecordLine;
import com.hamonsoft.netismaker.entity.WorkRecordSession;
import com.hamonsoft.netismaker.repository.TaskRepository;
import com.hamonsoft.netismaker.repository.TaskStatusHistoryRepository;
import com.hamonsoft.netismaker.repository.WorkRecordLineRepository;
import com.hamonsoft.netismaker.repository.WorkRecordRepository;
import com.hamonsoft.netismaker.repository.WorkRecordSessionRepository;
import jakarta.persistence.EntityManager;
import org.springframework.context.annotation.Profile;
import org.springframework.data.domain.Limit;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 직접 작업 카드를 {@code com.task} 한 행과 {@code com.work_record*}에 나눠 적는다.
 * 카드·줄·세션·이력은 함께 남거나 함께 되돌아가야 하므로 부른 쪽이 연 트랜잭션이 없으면 거절한다.
 * 열쇠나 상태를 고치는 쪽은 먼저 {@link WorkRecordLocks}로 잠근다.
 */
@Repository
@Profile("api")
@Transactional(propagation = Propagation.MANDATORY)
public class JpaCardStore implements CardStore {

    /** 카탈로그 행이 지워진 카드의 레포 번호. 어떤 카탈로그와도 같지 않다. */
    private static final long NO_CATALOG = 0;

    private final TaskRepository tasks;
    private final TaskStatusHistoryRepository history;
    private final WorkRecordRepository records;
    private final WorkRecordLineRepository lines;
    private final WorkRecordSessionRepository sessions;
    private final EntityManager em;

    public JpaCardStore(TaskRepository tasks, TaskStatusHistoryRepository history, WorkRecordRepository records,
                        WorkRecordLineRepository lines, WorkRecordSessionRepository sessions, EntityManager em) {
        this.tasks = tasks;
        this.history = history;
        this.records = records;
        this.lines = lines;
        this.sessions = sessions;
        this.em = em;
    }

    // ── 카드 ──────────────────────────────────────────────────

    @Override
    public List<Card> openCards(String userId, long catalogId) {
        return cards(records.findOpen(userId, catalogId));
    }

    @Override
    public Optional<Card> lastCardWithLine(String userId, long catalogId, LineKey k) {
        return cards(records.findWithLine(userId, catalogId, k.deviceId(), k.checkoutId(), k.branch(), Limit.of(1)))
                .stream().findFirst();
    }

    /** 카탈로그 행이 지워진 카드는 규칙이 찾지 않으므로 주지 않는다. */
    @Override
    public Optional<Card> find(long taskId) {
        return findAny(taskId).filter(card -> card.repo.catalogId() != NO_CATALOG);
    }

    /** 카탈로그 행이 지워진 카드까지. 규칙은 멈춰도 사람은 그 카드를 끝내고 지울 수 있어야 한다. */
    public Optional<Card> findAny(long taskId) {
        return cards(records.findById(taskId).stream().toList()).stream().findFirst();
    }

    @Override
    public Card create(Card c, String reason) {
        Task task = tasks.save(Task.createDirectWork(c.repo.catalogId(), c.repo.alias(), c.repo.ownerRepo(), c.repo.gitUrl(),
                c.repo.defaultBranch(), c.title, c.description, c.userId, c.status, c.lastSignalAt));
        WorkRecord record = WorkRecord.create(task.getId(), c.userId, c.repo.catalogId(), c.titleSource, c.lastSignalAt);
        write(c, record);
        em.persist(record);
        writeLines(task.getId(), c.lines.values());
        history.save(TaskStatusHistory.log(task.getId(), null, c.status, "system", null, reason));
        em.flush();
        return findAny(task.getId()).orElseThrow();
    }

    @Override
    public void save(Card c, String reasonOrNull) {
        save(c, reasonOrNull, "system", null);
    }

    /**
     * 누가 고쳤는지를 이력에 남기며 저장한다. 이미 지운 카드면 기록과 줄만 적고, 작업 행과 이력은 지울 때 그대로 둔다.
     *
     * @param actorType {@code user}·{@code system}
     * @param actorId   사람이면 로그인 id
     */
    public void save(Card c, String reasonOrNull, String actorType, String actorId) {
        WorkRecord record = records.findById(c.taskId).orElseThrow();
        Task task = tasks.findById(c.taskId).orElseThrow();
        boolean mrChanged = !(Objects.equals(record.getMrIid(), c.mrIid) && Objects.equals(record.getMrUrl(), c.mrUrl)
                && Objects.equals(record.getMrTarget(), c.mrTarget) && record.getMrState() == c.mrState);
        write(c, record);
        writeLines(c.taskId, c.lines.values());
        if (task.getDeletedAt() == null) {
            TaskStatus before = task.getStatus();
            // 목록이 updated_at 순이다. 활동 신호까지 여기에 적으면 켜 둔 세션이 늘 맨 위에 온다
            if (before != c.status || !task.getTitle().equals(c.title) || mrChanged || c.removed) {
                task.setUpdatedAt(OffsetDateTime.now());
            }
            task.setStatus(c.status);
            task.setClosedAt(c.closedAt);
            task.editDirectWork(c.title, c.description);
            if (c.removed) task.setDeletedAt(task.getUpdatedAt());
            if (before != c.status || reasonOrNull != null) {
                history.save(TaskStatusHistory.log(c.taskId, before, c.status, actorType, actorId, reasonOrNull));
            }
        }
        // 한 flush 안에서는 INSERT가 UPDATE보다 먼저 나간다. 비운 열쇠를 지금 내보내야 다음 카드가 그 열쇠로 들어간다
        em.flush();
    }

    @Override
    public int createdSince(String userId, OffsetDateTime from) {
        return Math.toIntExact(records.countCreatedSince(userId, from));
    }

    private List<Card> cards(List<WorkRecord> found) {
        if (found.isEmpty()) return List.of();
        List<Long> ids = found.stream().map(WorkRecord::getTaskId).toList();
        Map<Long, Task> taskOf = tasks.findAllById(ids).stream().collect(Collectors.toMap(Task::getId, Function.identity()));
        Map<Long, List<WorkRecordLine>> linesOf = lines.findByTaskIdInOrderById(ids).stream()
                .collect(Collectors.groupingBy(WorkRecordLine::getTaskId));
        return found.stream().map(record -> card(record, taskOf.get(record.getTaskId()),
                linesOf.getOrDefault(record.getTaskId(), List.of()))).toList();
    }

    private static Card card(WorkRecord record, Task task, List<WorkRecordLine> lines) {
        long catalogId = record.getRepoCatalogId() == null ? NO_CATALOG : record.getRepoCatalogId();
        Card c = new Card(record.getUserId(), new CardRepo(catalogId, task.getRepoAlias(), task.getGithubRepo(),
                task.getGitUrl(), task.getGithubBranch()));
        c.taskId = record.getTaskId();
        c.key = record.getCardKey();
        c.status = task.getStatus();
        c.removed = task.getDeletedAt() != null;
        c.removedReason = record.getRemovedReason();
        c.mergedInto = record.getMergedIntoTaskId();
        c.continuedFrom = record.getContinuedFromTaskId();
        c.baseAt = record.getBaseAt();
        c.signalAt = record.getSignalAt();
        c.planWrittenAt = record.getPlanWrittenAt();
        c.closedAt = task.getClosedAt();
        c.lastSignalAt = record.getLastSignalAt();
        c.designed = record.isDesigned();
        c.stagePinned = record.isStagePinned();
        c.handAdjusted = record.isHandAdjusted();
        c.title = task.getTitle();
        c.description = task.getDescription();
        c.titleSource = record.getTitleSource();
        c.mrIid = record.getMrIid();
        c.mrUrl = record.getMrUrl();
        c.mrTarget = record.getMrTarget();
        c.mrState = record.getMrState();
        lines.stream().map(JpaCardStore::line).forEach(line -> c.lines.put(line.key, line));
        return c;
    }

    private static void write(Card c, WorkRecord record) {
        record.setCardKey(c.key);
        record.setRemovedReason(c.removedReason);
        record.setMergedIntoTaskId(c.mergedInto);
        record.setContinuedFromTaskId(c.continuedFrom);
        record.setBaseAt(c.baseAt);
        record.setSignalAt(c.signalAt);
        record.setPlanWrittenAt(c.planWrittenAt);
        record.setLastSignalAt(c.lastSignalAt);
        record.setDesigned(c.designed);
        record.setStagePinned(c.stagePinned);
        record.setHandAdjusted(c.handAdjusted);
        record.setTitleSource(c.titleSource);
        record.setMrIid(c.mrIid);
        record.setMrUrl(c.mrUrl);
        record.setMrTarget(c.mrTarget);
        record.setMrState(c.mrState);
    }

    // ── 줄 ────────────────────────────────────────────────────

    @Override
    public Optional<CardLine> linkedLine(long taskId, LineKey k) {
        return lines.findByTaskIdAndDeviceIdAndCheckoutIdAndBranch(taskId, k.deviceId(), k.checkoutId(), k.branch())
                .map(JpaCardStore::line);
    }

    @Override
    public void saveLinkedLine(long taskId, CardLine line) {
        writeLines(taskId, List.of(line));
    }

    /** 새 줄은 받은 순서대로 넣고, 있던 줄은 제자리에서 고친다 — 읽을 때 늘 처음 적힌 순서로 나온다. */
    private void writeLines(long taskId, Collection<CardLine> written) {
        if (written.isEmpty()) return;
        Map<LineKey, WorkRecordLine> saved = lines.findByTaskIdInOrderById(List.of(taskId)).stream()
                .collect(Collectors.toMap(JpaCardStore::key, Function.identity()));
        for (CardLine line : written) {
            WorkRecordLine row = saved.get(line.key);
            boolean created = row == null;
            if (created) {
                row = WorkRecordLine.create(taskId, line.key.deviceId(), line.key.checkoutId(), line.key.branch(), line.seq);
            }
            write(line, row);
            if (created) lines.save(row);
        }
    }

    private static LineKey key(WorkRecordLine row) {
        return new LineKey(row.getDeviceId(), row.getCheckoutId(), row.getBranch());
    }

    private static CardLine line(WorkRecordLine row) {
        CardLine line = new CardLine(key(row));
        line.seq = row.getSeq();
        line.sessionId = row.getSessionId();
        line.editedAt = row.getEditedAt();
        line.dirty = row.isDirty();
        line.ownSha = row.getOwnSha();
        line.ownAt = row.getOwnAt();
        line.ownTitle = row.getOwnTitle();
        line.stepsDone = row.getStepsDone();
        line.stepsTotal = row.getStepsTotal();
        line.stepsAt = row.getStepsAt();
        line.baseAt = row.getBaseAt();
        line.stepsBaseAt = row.getStepsBaseAt();
        line.landedAt = row.getLandedAt();
        line.landedBranch = row.getLandedBranch();
        return line;
    }

    /** 빈 값도 그대로 덮어쓴다. 비우는 것(올라간 표시, 없어진 진행 기록)도 규칙이 정한 값이다. */
    private static void write(CardLine line, WorkRecordLine row) {
        row.setSeq(line.seq);
        row.setSessionId(line.sessionId);
        row.setEditedAt(line.editedAt);
        row.setDirty(line.dirty);
        row.setOwnSha(line.ownSha);
        row.setOwnAt(line.ownAt);
        row.setOwnTitle(line.ownTitle);
        row.setStepsDone(line.stepsDone);
        row.setStepsTotal(line.stepsTotal);
        row.setStepsAt(line.stepsAt);
        row.setBaseAt(line.baseAt);
        row.setStepsBaseAt(line.stepsBaseAt);
        row.setLandedAt(line.landedAt);
        row.setLandedBranch(line.landedBranch);
    }

    // ── 세션 ──────────────────────────────────────────────────

    @Override
    public SessionState session(long deviceId, String sessionId) {
        return sessions.findByDeviceIdAndSessionId(deviceId, sessionId).map(JpaCardStore::session)
                .orElseGet(() -> new SessionState(deviceId, sessionId));
    }

    @Override
    public List<SessionState> sessionsOf(long taskId) {
        return sessions.findByTaskIdOrderById(taskId).stream().map(JpaCardStore::session).toList();
    }

    @Override
    public void save(SessionState s) {
        WorkRecordSession row = sessions.findByDeviceIdAndSessionId(s.deviceId, s.sessionId)
                .orElseGet(() -> WorkRecordSession.create(s.deviceId, s.sessionId, s.seq));
        row.setTaskId(s.taskId);
        row.setSeq(s.seq);
        row.setActivity(s.activity);
        row.setActivityAt(s.activityAt);
        // 새 map으로 바꿔야 JSON 칸이 바뀐 것으로 보인다
        Map<String, Long> handled = new HashMap<>();
        s.handled.forEach((signal, at) -> handled.put(signal, at.toInstant().toEpochMilli()));
        row.setHandled(handled);
        row.setRemovedAt(s.removedAt);
        row.setRemovedLiftedAt(s.removedLiftedAt);
        row.setRemovedCatalogId(s.removedCatalogId);
        row.setRemovedTaskId(s.removedTaskId);
        sessions.save(row);
    }

    private static SessionState session(WorkRecordSession row) {
        SessionState s = new SessionState(row.getDeviceId(), row.getSessionId());
        s.taskId = row.getTaskId();
        s.seq = row.getSeq();
        s.activity = row.getActivity();
        s.activityAt = row.getActivityAt();
        row.getHandled().forEach((signal, at) -> s.handled.put(signal, Instant.ofEpochMilli(at).atOffset(ZoneOffset.UTC)));
        s.removedAt = row.getRemovedAt();
        s.removedLiftedAt = row.getRemovedLiftedAt();
        s.removedCatalogId = row.getRemovedCatalogId();
        s.removedTaskId = row.getRemovedTaskId();
        return s;
    }

    // ── 심포니가 맡은 작업 ──────────────────────────────────────

    /** 워커가 고치는 행이라 잠그지 않고, 값만 읽고 바로 놓는다. 이 트랜잭션이 그 행을 다시 적는 일은 없어야 한다. */
    @Override
    public Optional<LiveTask> symphonyTask(long taskId) {
        Task task = tasks.findById(taskId).orElse(null);
        if (task == null || task.isRecordOnly()) return Optional.empty();
        em.detach(task);
        boolean alive = task.getDeletedAt() == null
                && task.getStatus() != TaskStatus.CLOSED && task.getStatus() != TaskStatus.CANCELLED;
        return Optional.of(new LiveTask(task.getId(), task.getGithubRepo(), task.getGitUrl(), alive));
    }
}
