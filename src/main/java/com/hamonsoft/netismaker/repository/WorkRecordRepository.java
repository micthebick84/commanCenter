package com.hamonsoft.netismaker.repository;

import com.hamonsoft.netismaker.entity.WorkRecord;
import org.springframework.data.domain.Limit;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;

public interface WorkRecordRepository extends JpaRepository<WorkRecord, Long> {

    /** 열린 카드 하나 (uq_work_record_open_key). */
    Optional<WorkRecord> findByUserIdAndRepoCatalogIdAndCardKey(String userId, Long repoCatalogId, String cardKey);

    /** 값만 읽는다 — 잠그기 전에 엔티티를 올리면 잠근 뒤에도 옛 값이 보인다. */
    @Query("SELECT r.userId FROM WorkRecord r WHERE r.taskId = :taskId")
    Optional<String> findOwner(@Param("taskId") Long taskId);

    /** 끝나지도 지우지도 않은 카드, 작업 id 순. */
    @Query("""
            SELECT r FROM WorkRecord r JOIN Task t ON t.id = r.taskId
            WHERE r.userId = :userId AND r.repoCatalogId = :catalogId
              AND t.deletedAt IS NULL AND t.status <> com.hamonsoft.netismaker.entity.TaskStatus.CLOSED
            ORDER BY r.taskId
            """)
    List<WorkRecord> findOpen(@Param("userId") String userId, @Param("catalogId") Long catalogId);

    /**
     * 끝났는지 볼 때가 된 카드, 확인한 지 오래된 것부터. 빈 카드인지는 Card#empty()와 같게 가린다 —
     * 빈 카드는 GitLab에 물을 것이 없어 치울 때만 본다. 치우지 않는 것(사람이 손대거나 제목을 바꾼 것)은 보지 않는다.
     * 카탈로그에서 없어진 레포는 물을 곳을 몰라 보지 않는다.
     */
    @Query("""
            SELECT r.taskId FROM WorkRecord r JOIN Task t ON t.id = r.taskId
            WHERE t.deletedAt IS NULL AND t.status <> com.hamonsoft.netismaker.entity.TaskStatus.CLOSED
              AND r.repoCatalogId IS NOT NULL
              AND (r.lastCheckedAt IS NULL OR r.lastCheckedAt <= :checkedBy)
              AND (r.handAdjusted = false AND r.titleSource <> com.hamonsoft.netismaker.entity.TitleSource.HUMAN
                      AND r.lastSignalAt <= :signalledBy
                   OR EXISTS (SELECT 1 FROM WorkRecordLine l WHERE l.taskId = r.taskId
                              AND (r.handAdjusted = true OR l.dirty = true
                                   OR l.ownAt IS NOT NULL AND (r.baseAt IS NULL OR l.ownAt > r.baseAt)
                                      AND (l.baseAt IS NULL OR l.ownAt > l.baseAt))))
            ORDER BY r.lastCheckedAt NULLS FIRST, r.taskId
            """)
    List<Long> findDue(@Param("checkedBy") OffsetDateTime checkedBy, @Param("signalledBy") OffsetDateTime signalledBy,
                       Limit limit);

    /** 그 줄이 적힌 카드, 그 줄을 나중에 적은 순. 끝난 것과 지운 것도 준다. */
    @Query("""
            SELECT r FROM WorkRecord r JOIN WorkRecordLine l ON l.taskId = r.taskId
            WHERE r.userId = :userId AND r.repoCatalogId = :catalogId
              AND l.deviceId = :deviceId AND l.checkoutId = :checkoutId AND l.branch = :branch
            ORDER BY l.seq DESC, r.taskId DESC
            """)
    List<WorkRecord> findWithLine(@Param("userId") String userId, @Param("catalogId") Long catalogId,
                                  @Param("deviceId") Long deviceId, @Param("checkoutId") String checkoutId,
                                  @Param("branch") String branch, Limit limit);

    /** 하루 한도에 쓰는 수. 지운 카드도 센다. */
    @Query("SELECT COUNT(r) FROM WorkRecord r WHERE r.userId = :userId AND r.createdAt >= :from")
    long countCreatedSince(@Param("userId") String userId, @Param("from") OffsetDateTime from);
}
