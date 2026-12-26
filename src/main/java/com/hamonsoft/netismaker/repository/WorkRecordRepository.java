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
