package com.hamonsoft.netismaker.workrecord;

import com.hamonsoft.netismaker.dto.WorkRecordView;
import com.hamonsoft.netismaker.entity.WorkActivity;
import com.hamonsoft.netismaker.entity.WorkRecord;
import com.hamonsoft.netismaker.entity.WorkRecordLine;
import com.hamonsoft.netismaker.entity.WorkRecordSession;
import com.hamonsoft.netismaker.repository.WorkRecordLineRepository;
import com.hamonsoft.netismaker.repository.WorkRecordLineRepository.LineWithPc;
import com.hamonsoft.netismaker.repository.WorkRecordRepository;
import com.hamonsoft.netismaker.repository.WorkRecordSessionRepository;
import com.hamonsoft.netismaker.repository.WorkRecordSessionRepository.SessionWithPc;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * 작업마다의 직접 작업 묶음. 한 쪽의 id를 모아 카드·줄·세션을 한 번씩만 읽는다.
 * 줄의 커밋과 진행 수가 카드의 것인지는 판정과 같은 규칙({@link Card#ownLine}, {@link CompletionRule#countsSteps})이 가른다.
 */
@Component
@Profile("api")
public class WorkRecordViewLoader {

    private static final List<WorkActivity> SHOWN_FIRST =
            List.of(WorkActivity.WORKING, WorkActivity.ASKING, WorkActivity.IDLE);

    private static final Comparator<OffsetDateTime> OLDEST_FIRST = Comparator.nullsFirst(Comparator.naturalOrder());

    private final WorkRecordRepository records;
    private final WorkRecordLineRepository lines;
    private final WorkRecordSessionRepository sessions;
    private final Clock clock;

    @Autowired
    public WorkRecordViewLoader(WorkRecordRepository records, WorkRecordLineRepository lines,
                                WorkRecordSessionRepository sessions) {
        this(records, lines, sessions, Clock.systemDefaultZone());
    }

    WorkRecordViewLoader(WorkRecordRepository records, WorkRecordLineRepository lines,
                         WorkRecordSessionRepository sessions, Clock clock) {
        this.records = records;
        this.lines = lines;
        this.sessions = sessions;
        this.clock = clock;
    }

    /** 묶음이 있는 작업만 담는다. 세션 목록은 비어 있다. */
    @Transactional(readOnly = true)
    public Map<Long, WorkRecordView> forList(Collection<Long> taskIds) {
        return load(taskIds, false);
    }

    /** 세션 목록까지. 묶음이 없으면 null. */
    @Transactional(readOnly = true)
    public WorkRecordView detail(long taskId) {
        return load(List.of(taskId), true).get(taskId);
    }

    private Map<Long, WorkRecordView> load(Collection<Long> taskIds, boolean withSessions) {
        if (taskIds.isEmpty()) return Map.of();
        Map<Long, WorkRecord> recordOf = records.findAllById(taskIds).stream()
                .collect(Collectors.toMap(WorkRecord::getTaskId, r -> r));
        Map<Long, List<LineWithPc>> linesOf = lines.findWithPc(taskIds).stream()
                .collect(Collectors.groupingBy(row -> row.getLine().getTaskId()));
        Map<Long, List<SessionWithPc>> sessionsOf = sessions.findWithPc(taskIds).stream()
                .collect(Collectors.groupingBy(row -> row.getSession().getTaskId()));

        OffsetDateTime now = OffsetDateTime.now(clock);
        Map<Long, WorkRecordView> views = new HashMap<>();
        for (Long taskId : taskIds) {
            WorkRecord record = recordOf.get(taskId);
            List<SessionWithPc> attached = sessionsOf.getOrDefault(taskId, List.of());
            if (record != null) {
                views.put(taskId, card(record, linesOf.getOrDefault(taskId, List.of()), attached, withSessions, now));
            } else if (!attached.isEmpty()) {
                // 보통 작업 — 그 작업의 브랜치와 PR은 작업 행이 이미 보인다
                views.put(taskId, linked(attached, withSessions, now));
            }
        }
        return views;
    }

    private static WorkRecordView linked(List<SessionWithPc> attached, boolean withSessions, OffsetDateTime now) {
        OffsetDateTime lastSignalAt = attached.stream().map(row -> row.getSession().getActivityAt())
                .filter(Objects::nonNull).max(Comparator.naturalOrder()).orElse(null);
        return new WorkRecordView(false, activity(attached, now), lastSignalAt, pcs(List.of(), attached),
                null, null, null, null, null, false, false, false, null, null, null, false, null,
                withSessions ? sessionViews(attached, now) : List.of());
    }

    private static WorkRecordView card(WorkRecord record, List<LineWithPc> rows, List<SessionWithPc> attached,
                                       boolean withSessions, OffsetDateTime now) {
        Card card = new Card(record.getUserId(), null);
        card.baseAt = record.getBaseAt();
        rows.forEach(row -> {
            CardLine line = line(row.getLine());
            card.lines.put(line.key, line);
        });

        String branch = card.lines.values().stream().filter(line -> line.evidenceAt() != null)
                .max(Comparator.comparing(CardLine::evidenceAt)).map(line -> line.key.branch()).orElse(null);
        List<CardLine> own = CompletionRule.ownLines(card);
        Optional<CardLine> commit = own.stream().max(Comparator.comparing(line -> line.ownAt));
        boolean landed = !own.isEmpty() && own.stream().allMatch(line -> line.landedAt != null);
        Optional<CardLine> steps = card.lines.values().stream()
                .filter(line -> line.stepsDone != null && line.stepsTotal != null
                        && CompletionRule.countsSteps(line.stepsAt, card.baseAt, line.stepsBaseAt))
                .max(Comparator.comparing(line -> line.stepsAt));
        WorkRecordView.Mr mr = record.getMrIid() == null ? null : new WorkRecordView.Mr(record.getMrIid(),
                record.getMrUrl(), record.getMrState() == null ? null : record.getMrState().name(), record.getMrTarget());

        return new WorkRecordView(true, activity(attached, now), record.getLastSignalAt(), pcs(rows, attached),
                branch,
                commit.map(line -> line.ownSha).orElse(null),
                commit.map(line -> line.ownTitle).orElse(null),
                steps.map(line -> line.stepsDone).orElse(null),
                steps.map(line -> line.stepsTotal).orElse(null),
                record.getPlanWrittenAt() != null,
                record.isDesigned(),
                landed,
                landed ? commit.map(line -> line.landedBranch).orElse(null) : null,
                mr,
                record.getContinuedFromTaskId(),
                record.isStagePinned(),
                record.getCheckError(),
                withSessions ? sessionViews(attached, now) : List.of());
    }

    private static CardLine line(WorkRecordLine row) {
        CardLine line = new CardLine(new LineKey(row.getDeviceId(), row.getCheckoutId(), row.getBranch()));
        line.editedAt = row.getEditedAt();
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

    /** 지금도 그러고 있다고 볼 수 있는 활동. 작업 중·답 기다림은 오래되면 알 수 없다. */
    private static WorkActivity shown(WorkRecordSession session, OffsetDateTime now) {
        WorkActivity activity = session.getActivity();
        if (activity == null || activity == WorkActivity.IDLE) return activity;
        Duration kept = activity == WorkActivity.WORKING ? WorkRecordLimits.ACTIVITY_SHOWN : WorkRecordLimits.ACTIVITY_STALE;
        OffsetDateTime at = session.getActivityAt();
        return at == null || at.isBefore(now.minus(kept)) ? null : activity;
    }

    private static String name(WorkActivity activity) {
        return activity == null ? null : activity.name();
    }

    private static String activity(List<SessionWithPc> attached, OffsetDateTime now) {
        return attached.stream().map(row -> shown(row.getSession(), now)).filter(Objects::nonNull)
                .min(Comparator.comparingInt(SHOWN_FIRST::indexOf)).map(Enum::name).orElse(null);
    }

    /** PC마다 가장 늦게 쓴 때로, 최근 것부터. 같으면 이름순. */
    private static List<String> pcs(List<LineWithPc> rows, List<SessionWithPc> attached) {
        Map<String, OffsetDateTime> used = new HashMap<>();
        rows.forEach(row -> note(used, row.getPcName(), line(row.getLine()).evidenceAt()));
        attached.forEach(row -> note(used, row.getPcName(), row.getSession().getActivityAt()));
        List<String> names = new ArrayList<>(used.keySet());
        names.sort(Comparator.<String, OffsetDateTime>comparing(used::get, OLDEST_FIRST.reversed())
                .thenComparing(Comparator.naturalOrder()));
        return names;
    }

    private static void note(Map<String, OffsetDateTime> used, String pc, OffsetDateTime at) {
        if (!used.containsKey(pc) || at != null && (used.get(pc) == null || at.isAfter(used.get(pc)))) used.put(pc, at);
    }

    private static List<WorkRecordView.Session> sessionViews(List<SessionWithPc> attached, OffsetDateTime now) {
        return attached.stream()
                .sorted(Comparator.comparing((SessionWithPc row) -> row.getSession().getActivityAt(), OLDEST_FIRST.reversed()))
                .map(row -> new WorkRecordView.Session(row.getPcName(), name(shown(row.getSession(), now)),
                        row.getSession().getActivityAt()))
                .toList();
    }
}
