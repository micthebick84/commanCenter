package com.hamonsoft.netismaker.workrecord;

import com.hamonsoft.netismaker.repository.TaskRepository;
import com.hamonsoft.netismaker.repository.WorkRecordRepository;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.util.Optional;

/**
 * 직접 작업 카드를 바꾸는 모든 트랜잭션의 잠금. 순서는 늘 사용자 → 작업 행 → 딸린 행이고, 트랜잭션이 끝나면 풀린다.
 *
 * <p>카드 하나가 아니라 사용자를 잠근다 — 수신은 토막을 읽어야 어느 카드를 바꿀지 알고, 한 토막이 여러 카드를 바꾼다.
 * 기다리는 동안 다른 쪽이 커밋한 값을 보려면 카드는 잠근 뒤에 읽어야 한다.
 */
@Component
@Profile("api")
@Transactional(propagation = Propagation.MANDATORY)
public class WorkRecordLocks {

    private final JdbcTemplate jdbc;
    private final WorkRecordRepository records;
    private final TaskRepository tasks;
    private final JpaCardStore store;

    public WorkRecordLocks(JdbcTemplate jdbc, WorkRecordRepository records, TaskRepository tasks, JpaCardStore store) {
        this.jdbc = jdbc;
        this.records = records;
        this.tasks = tasks;
        this.store = store;
    }

    /** 이 트랜잭션은 이제부터 잠금 하나를 이만큼까지만 기다린다. 넘으면 예외다. */
    public void waitAtMost(Duration limit) {
        jdbc.execute("SET LOCAL lock_timeout = " + limit.toMillis());
    }

    /** 이 사용자의 직접 작업 카드·줄·세션을 이 트랜잭션만 바꾼다. */
    public void lockUser(String userId) {
        jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended('work-record:' || ?, 0))", rs -> { }, userId);
    }

    /**
     * 직접 작업 카드의 주인을 잠근다. 보통 작업이면 아무것도 잠그지 않고 빈 값.
     * 작업 행을 잠그기 전에 부른다 — 거꾸로 하면 수신과 서로 기다린다.
     */
    public Optional<String> lockOwnerOf(long taskId) {
        Optional<String> owner = records.findOwner(taskId);
        owner.ifPresent(this::lockUser);
        return owner;
    }

    /** 주인과 작업 행을 잠그고 그 뒤에 읽은 카드. 직접 작업이 아니거나 그사이 지워졌으면 빈 값. */
    public Optional<Card> lockCard(long taskId) {
        if (lockOwnerOf(taskId).isEmpty()) return Optional.empty();
        return tasks.findActiveByIdForUpdate(taskId).flatMap(t -> store.findAny(taskId));
    }
}
