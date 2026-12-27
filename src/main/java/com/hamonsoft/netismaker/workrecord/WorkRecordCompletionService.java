package com.hamonsoft.netismaker.workrecord;

import com.hamonsoft.netismaker.entity.WorkRecord;
import com.hamonsoft.netismaker.repository.WorkRecordRepository;
import com.hamonsoft.netismaker.workrecord.CompletionRule.Decision;
import jakarta.persistence.EntityManager;
import org.springframework.context.annotation.Profile;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.List;

/**
 * 열린 카드를 하나씩 GitLab에 묻고, 올린 일이 기준 브랜치에 들어갔으면 끝낸다. 아무것도 하지 않은 카드는 때가 되면 치운다.
 * 끝났는지는 {@link CompletionRule}이 가른다. 심포니 작업을 끝낼 때의 메일과 산출물은 여기에 없다.
 */
@Service
@Profile("api")
public class WorkRecordCompletionService {

    /** PostgreSQL이 {@code lock_timeout}을 넘겼을 때의 번호. */
    private static final String LOCK_NOT_AVAILABLE = "55P03";

    private static final String BROKEN = "확인하는 중 오류";

    /**
     * 볼 때가 된 카드. 빈 카드인지는 {@link Card#empty()}와 같게 가린다 — 빈 카드는 GitLab에 물을 것이 없어 치울 때만 본다.
     * 카탈로그에서 없어진 레포는 물을 곳을 몰라 보지 않는다.
     */
    private static final String DUE = """
            SELECT r.taskId FROM WorkRecord r JOIN Task t ON t.id = r.taskId
            WHERE t.deletedAt IS NULL AND t.status <> com.hamonsoft.netismaker.entity.TaskStatus.CLOSED
              AND r.repoCatalogId IS NOT NULL
              AND (r.lastCheckedAt IS NULL OR r.lastCheckedAt <= :checkedBy)
              AND (r.handAdjusted = false AND r.lastSignalAt <= :signalledBy
                   OR EXISTS (SELECT 1 FROM WorkRecordLine l WHERE l.taskId = r.taskId
                              AND (r.handAdjusted = true OR l.dirty = true
                                   OR l.ownAt IS NOT NULL AND (r.baseAt IS NULL OR l.ownAt > r.baseAt)
                                      AND (l.baseAt IS NULL OR l.ownAt > l.baseAt))))
            ORDER BY r.lastCheckedAt NULLS FIRST, r.taskId
            """;

    private final EntityManager em;
    private final JpaCardStore store;
    private final WorkRecordLocks locks;
    private final WorkRecordRepository records;
    private final LandingChecker checker;
    private final TransactionTemplate tx;

    public WorkRecordCompletionService(EntityManager em, JpaCardStore store, WorkRecordLocks locks,
                                       WorkRecordRepository records, LandingChecker checker,
                                       PlatformTransactionManager txManager) {
        this.em = em;
        this.store = store;
        this.locks = locks;
        this.records = records;
        this.checker = checker;
        this.tx = new TransactionTemplate(txManager);
    }

    /** 이번 회차에 볼 카드, 확인한 지 오래된 것부터. */
    public List<Long> dueCards(OffsetDateTime now) {
        return em.createQuery(DUE, Long.class)
                .setParameter("checkedBy", now.minus(WorkRecordLimits.RECHECK_AFTER))
                .setParameter("signalledBy", now.minus(WorkRecordLimits.EMPTY_CARD_TTL))
                .setMaxResults(WorkRecordLimits.CHECK_BATCH).getResultList();
    }

    /** 물은 카드와, 그 답이 기대는 값. */
    private record Asked(Card card, List<Object> basis) {}

    /** 카드 한 장을 묻고 적는다. GitLab을 기다리므로 부르는 쪽에 트랜잭션이 없어야 한다. */
    public void checkOne(long taskId) {
        try {
            Asked asked = tx.execute(status -> store.find(taskId).filter(Card::open)
                    .map(card -> new Asked(card, basis(card, store.sessionsOf(taskId)))).orElse(null));
            if (asked == null) return;
            LandingChecker.Answer answer = checker.ask(asked.card().repo, CompletionRule.ownLines(asked.card()), asked.card().mrIid);
            // 서버가 내려가며 끊은 것은 GitLab의 답이 아니다. 다음 기동 때 다시 묻는다
            if (Thread.currentThread().isInterrupted()) return;
            tx.executeWithoutResult(status -> write(taskId, asked.basis(), answer));
        } catch (RuntimeException e) {
            if (Thread.currentThread().isInterrupted() || lockTimedOut(e)) return;
            noteBroken(taskId, e);
            throw e;
        }
    }

    private void write(long taskId, List<Object> askedBasis, LandingChecker.Answer answer) {
        locks.waitAtMost(WorkRecordLimits.INGEST_LOCK_WAIT);
        Card card = locks.lockCard(taskId).orElse(null);
        if (card == null) return;
        List<SessionState> attached = store.sessionsOf(taskId);
        // 묻는 사이에 온 커밋이나 사람의 동작은 이 답이 모른다. 확인한 때도 두어 다음 회차가 바로 다시 묻게 한다
        if (!basis(card, attached).equals(askedBasis)) return;

        OffsetDateTime now = OffsetDateTime.now();
        Decision landed = CompletionRule.apply(card, answer.landing(), attached, now);
        Decision expired = CompletionRule.expire(card, now);
        if (landed.changed() || expired.changed()) {
            store.save(card, expired.changed() ? expired.reason() : landed.reason());
        }
        WorkRecord record = records.findById(taskId).orElseThrow();
        record.setLastCheckedAt(now);
        record.setCheckError(answer.error());
    }

    /** 답은 물은 때의 커밋과 카드에 대한 것이다. 이 값 가운데 하나라도 달라지면 쓰지 않는다. */
    private static List<Object> basis(Card card, List<SessionState> attached) {
        return List.of(
                Arrays.asList(card.repo, card.status, card.stagePinned, card.mrIid, card.mrState, card.baseAt),
                card.lines.values().stream().map(line -> Arrays.asList(line.key, line.ownSha, line.ownAt, line.editedAt,
                        line.dirty, line.stepsDone, line.stepsTotal, line.stepsAt, line.baseAt, line.stepsBaseAt)).toList(),
                attached.stream().map(session -> Arrays.asList(session.deviceId, session.sessionId, session.seq)).toList());
    }

    private static boolean lockTimedOut(RuntimeException e) {
        return NestedExceptionUtils.getMostSpecificCause(e) instanceof SQLException sql
                && LOCK_NOT_AVAILABLE.equals(sql.getSQLState());
    }

    /**
     * 확인한 때를 그대로 두면, 늘 실패하는 카드가 회차마다 맨 앞에서 다른 카드의 자리를 차지한다.
     * 잠그지 않고 적으므로 이 두 칸만 바꾼다.
     */
    private void noteBroken(long taskId, RuntimeException cause) {
        try {
            tx.executeWithoutResult(status -> em.createQuery("UPDATE WorkRecord r"
                            + " SET r.lastCheckedAt = :now, r.checkError = :error WHERE r.taskId = :taskId")
                    .setParameter("now", OffsetDateTime.now()).setParameter("error", BROKEN)
                    .setParameter("taskId", taskId).executeUpdate());
        } catch (RuntimeException e) {
            cause.addSuppressed(e);
        }
    }
}
