package com.hamonsoft.netismaker.repository;

import com.hamonsoft.netismaker.entity.InterviewKind;
import com.hamonsoft.netismaker.entity.InterviewSession;
import com.hamonsoft.netismaker.entity.InterviewStatus;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.jpa.repository.QueryHints;
import org.springframework.data.repository.query.Param;

import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface InterviewSessionRepository extends JpaRepository<InterviewSession, Long> {

    /** 사용자가 질문 세션에 마지막으로 쓴 순서의 레포 카탈로그 id (스펙 2026-11-20 §6.1 최근 레포). */
    @Query("""
        SELECT s.repoCatalogId FROM InterviewSession s
        WHERE s.requesterId = :requesterId
          AND s.kind = com.hamonsoft.netismaker.entity.InterviewKind.QUESTION
          AND s.repoCatalogId IS NOT NULL
        GROUP BY s.repoCatalogId
        ORDER BY MAX(s.createdAt) DESC
    """)
    List<Long> findRecentQuestionRepoCatalogIds(@Param("requesterId") String requesterId, Pageable pageable);

    /** 세션 단위 DB MCP 토큰의 해시로 찾는다 (스펙 2026-12-18 §5.7). 해시 칸에는 부분 유니크 인덱스(V54)가 있다. */
    Optional<InterviewSession> findByDbMcpTokenHash(String dbMcpTokenHash);

    /**
     * 세션 단위 DB MCP 토큰 해시를 세션이 RUNNING일 때만 원자적으로 저장한다 (스펙 2026-12-18 §5.7). 반환 = 바뀐 행 수(0이면 세션이 없거나 RUNNING이 아님).
     * 행 전체를 저장하지 않는 단일 UPDATE라 같은 순간의 취소·만료 같은 상태 변경을 RUNNING으로 되돌리지 않는다.
     */
    @Modifying
    @Query("""
        UPDATE InterviewSession s SET s.dbMcpTokenHash = :hash
        WHERE s.id = :id AND s.status = com.hamonsoft.netismaker.entity.InterviewStatus.RUNNING
    """)
    int setDbMcpTokenHashIfRunning(@Param("id") Long id, @Param("hash") String hash);

    /** 단건 조회 (인터뷰는 soft-delete 없음 — id로 직접). */
    @Query("SELECT s FROM InterviewSession s WHERE s.id = :id")
    Optional<InterviewSession> findActiveById(@Param("id") Long id);

    /**
     * 단건 조회 + SELECT ... FOR UPDATE (SKIP LOCKED 없음).
     *
     * 세션 상태 전이(recordQuestion/fail/expire 등)처럼 "읽은 상태를 근거로 전이"하는
     * 흐름에서 쓴다. claim(SKIP LOCKED)과 스윕(expire/fail)이 같은 행을 두고 경합하므로,
     * 나중에 온 트랜잭션은 앞선 커밋을 기다렸다가 갱신된 상태를 재판정해 상태 가드에서
     * 자연히 409로 거절된다. SKIP LOCKED를 넣으면 두 번째 호출이 조용히 건너뛰어
     * "기다렸다가 최신 상태로 재판정"이 불가능해지므로 넣지 않는다
     * (TaskRepository.findActiveByIdForUpdate와 동일한 wait-then-re-judge 의미론).
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT s FROM InterviewSession s WHERE s.id = :id")
    Optional<InterviewSession> findByIdForUpdate(@Param("id") Long id);

    /**
     * 워커가 다음에 처리할 인터뷰 1건을 atomic claim.
     * SELECT FOR UPDATE SKIP LOCKED. 동시 워커가 있어도 1개만 잡음.
     *
     * 순서 = last_activity_at ASC: 가장 오래 대기한 세션 우선. 답변 직후 재큐된 세션은
     * last_activity_at이 갱신되어 자연히 뒤로 가므로 신규/오래된 세션이 굶지 않는다.
     * claim 후보 = QUEUED (신규 또는 답변 후 재큐). claude_session_id null이면 신규,
     * 있으면 resume. TaskRepository.findClaimableForUpdateSkipLocked와 동일 패턴.
     *
     * 렌더링 대기(스펙 2026-10-27 §7.2): 세션의 첨부(INTERVIEW = 소유 task 첨부, QUESTION = 세션 첨부) 중
     * 슬라이드 렌더링이 PENDING·RUNNING이고 renderWaitCutoff보다 나중에 올린 것이 있으면 이번 claim에서 건너뛴다 —
     * 대기 상한(claim-wait-seconds)이 지나면 렌더링이 안 끝나도 claim된다. 하위 쿼리는 WHERE에만 있어
     * FOR UPDATE SKIP LOCKED는 세션 행에만 걸린다.
     *
     * 여러 PC(스펙 2026-12-18 §5.2): kinds에 든 종류만 후보다(빈 집합을 넘기지 말 것 — 호출자가 전부로 바꾼다). 이어 묻기
     * (claude_session_id 있음)는 Claude 대화 기록이 그 PC에만 있으므로 고정 워커(pinned_worker_id)가 요청 워커일 때만,
     * 고정 칸이 빈 이어 묻기(배포 전부터 있던 세션)는 같은 PC(sameHost)일 때만 후보다. 첫 턴은 누구나 가져간다.
     * 이어받기(takeoverAllowed — API 기동 유예가 지났을 때만): 질문 세션이고 고정 워커의 하트비트가 heartbeatCutoff 이후로
     * 없거나 행이 없으면 다른 워커도 가져간다.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @QueryHints(@jakarta.persistence.QueryHint(name = "jakarta.persistence.lock.timeout", value = "-2"))
    @Query("""
        SELECT s FROM InterviewSession s
        WHERE s.status = com.hamonsoft.netismaker.entity.InterviewStatus.QUEUED
          AND s.kind IN :kinds
          AND ( s.claudeSessionId IS NULL
             OR s.pinnedWorkerId = :workerId
             OR (s.pinnedWorkerId IS NULL AND :sameHost = true)
             OR (:takeoverAllowed = true
                 AND s.kind = com.hamonsoft.netismaker.entity.InterviewKind.QUESTION
                 AND s.pinnedWorkerId IS NOT NULL
                 AND NOT EXISTS (SELECT h.workerId FROM WorkerHeartbeat h
                                 WHERE h.workerId = s.pinnedWorkerId AND h.lastSeenAt > :heartbeatCutoff)) )
          AND NOT EXISTS (
            SELECT ta.id FROM TaskAttachment ta
            WHERE s.taskId IS NOT NULL AND ta.taskId = s.taskId
              AND ta.rendition.status IN (com.hamonsoft.netismaker.entity.RenderStatus.PENDING,
                                          com.hamonsoft.netismaker.entity.RenderStatus.RUNNING)
              AND ta.createdAt > :renderWaitCutoff)
          AND NOT EXISTS (
            SELECT qa.id FROM QuestionAttachment qa
            WHERE qa.sessionId = s.id
              AND qa.rendition.status IN (com.hamonsoft.netismaker.entity.RenderStatus.PENDING,
                                          com.hamonsoft.netismaker.entity.RenderStatus.RUNNING)
              AND qa.createdAt > :renderWaitCutoff)
        ORDER BY s.lastActivityAt ASC
    """)
    List<InterviewSession> findClaimableForUpdateSkipLocked(@Param("renderWaitCutoff") OffsetDateTime renderWaitCutoff,
                                                            @Param("kinds") Collection<InterviewKind> kinds,
                                                            @Param("workerId") String workerId,
                                                            @Param("sameHost") boolean sameHost,
                                                            @Param("takeoverAllowed") boolean takeoverAllowed,
                                                            @Param("heartbeatCutoff") OffsetDateTime heartbeatCutoff,
                                                            Pageable pageable);

    /**
     * Stale 회수 잡: 워커가 claim해 처리중인(in-flight = RUNNING) 모든 세션.
     * 회수 여부는 heartbeat + claimed_at으로 판정 (TaskRepository.findInFlightClaimed 미러).
     */
    @Query("""
        SELECT s FROM InterviewSession s
        WHERE s.status = com.hamonsoft.netismaker.entity.InterviewStatus.RUNNING
          AND s.workerId IS NOT NULL
    """)
    List<InterviewSession> findInFlightClaimed();

    /** 기동 정합: 이 워커가 잡고 있는(RUNNING) 세션 id들. */
    @Query("""
        SELECT s.id FROM InterviewSession s
        WHERE s.status = com.hamonsoft.netismaker.entity.InterviewStatus.RUNNING
          AND s.workerId = :workerId
        ORDER BY s.id
    """)
    List<Long> findRunningIdsByWorker(@Param("workerId") String workerId);

    /** 본인/관리자 목록 조회 (status 필터 옵션). */
    @Query("""
        SELECT s FROM InterviewSession s
        WHERE s.requesterId = :requesterId
          AND (:status IS NULL OR s.status = :status)
        ORDER BY s.createdAt DESC
    """)
    List<InterviewSession> findByRequester(@Param("requesterId") String requesterId,
                                           @Param("status") InterviewStatus status);

    /**
     * RUNNING이면서 claimed_at(턴 시작 시각)이 cutoff 이전 — SDK 턴 wall-clock 초과 회수 후보.
     * claimed_at은 claim에서만 기록되고 heartbeat는 건드리지 않는다(절대 백스톱,
     * StaleTaskRecoveryJob의 hungBackstop 미러). 생존 신호는 lastActivityAt(findDeadRunning).
     */
    @Query("""
        SELECT s FROM InterviewSession s
        WHERE s.status = com.hamonsoft.netismaker.entity.InterviewStatus.RUNNING
          AND s.claimedAt IS NOT NULL AND s.claimedAt < :cutoff
    """)
    List<InterviewSession> findStaleRunning(@Param("cutoff") OffsetDateTime cutoff);

    /**
     * RUNNING이면서 last_activity_at(heartbeat가 갱신)이 cutoff 이전 — 워커 사망 회수 후보.
     * heartbeat 주기(기본 15s) 대비 충분히 큰 임계로 블립 오탐을 피한다
     * (StaleTaskRecoveryJob의 worker-dead 판정 미러).
     */
    @Query("""
        SELECT s FROM InterviewSession s
        WHERE s.status = com.hamonsoft.netismaker.entity.InterviewStatus.RUNNING
          AND s.lastActivityAt < :cutoff
    """)
    List<InterviewSession> findDeadRunning(@Param("cutoff") OffsetDateTime cutoff);

    /** AWAITING_INPUT이면서 last_activity_at이 cutoff 이전(=idle TTL 초과) — 만료 후보. */
    @Query("""
        SELECT s FROM InterviewSession s
        WHERE s.status = com.hamonsoft.netismaker.entity.InterviewStatus.AWAITING_INPUT
          AND s.lastActivityAt < :cutoff
    """)
    List<InterviewSession> findIdleAwaitingInput(@Param("cutoff") OffsetDateTime cutoff);

    /**
     * QUEUED 상태로 cutoff 이전부터 대기 중인 세션 — 인터뷰 서비스 미가동 감지용.
     * lastActivityAt은 큐 진입 시점(createForTask/submitAnswer의 touch())이므로
     * '대기 시작' 시계로 정확하다. V11의 부분 인덱스 idx_interview_queued가 커버.
     */
    @Query("""
        SELECT s FROM InterviewSession s
        WHERE s.status = com.hamonsoft.netismaker.entity.InterviewStatus.QUEUED
          AND s.lastActivityAt < :cutoff
    """)
    List<InterviewSession> findStaleQueued(@Param("cutoff") OffsetDateTime cutoff);

    /** task의 최신 세션 1건 (재승인으로 세션이 여러 개일 수 있다). */
    Optional<InterviewSession> findTopByTaskIdOrderByCreatedAtDesc(Long taskId);

    /** task의 전체 세션 이력 (최신순). V18 idx_interview_session_task(task_id, created_at DESC)가 커버. */
    List<InterviewSession> findByTaskIdOrderByCreatedAtDesc(Long taskId);

    /** task에 붙은 비종료 세션들 — 삭제 시 정리 대상. */
    @Query("""
        SELECT s FROM InterviewSession s
        WHERE s.taskId = :taskId
          AND s.status IN (com.hamonsoft.netismaker.entity.InterviewStatus.QUEUED,
                           com.hamonsoft.netismaker.entity.InterviewStatus.RUNNING,
                           com.hamonsoft.netismaker.entity.InterviewStatus.AWAITING_INPUT,
                           com.hamonsoft.netismaker.entity.InterviewStatus.PLAN_READY)
    """)
    List<InterviewSession> findOpenByTaskId(@Param("taskId") Long taskId);

    /** 질문 세션 남용 가드 — 사용자당 활성(QUEUED/RUNNING/AWAITING_INPUT) 질문 수 (스펙 §2). */
    @Query("""
        SELECT COUNT(s) FROM InterviewSession s
        WHERE s.requesterId = :requesterId
          AND s.kind = com.hamonsoft.netismaker.entity.InterviewKind.QUESTION
          AND s.status IN (com.hamonsoft.netismaker.entity.InterviewStatus.QUEUED,
                           com.hamonsoft.netismaker.entity.InterviewStatus.RUNNING,
                           com.hamonsoft.netismaker.entity.InterviewStatus.AWAITING_INPUT)
    """)
    long countActiveQuestionsByRequester(@Param("requesterId") String requesterId);

    /** 질문 목록 — 본인, 최신순 (V20 idx_interview_session_kind_requester 커버). */
    List<InterviewSession> findByKindAndRequesterIdOrderByCreatedAtDesc(InterviewKind kind, String requesterId);

    /** 질문 목록 — 관리자 전체, 최신순. */
    List<InterviewSession> findByKindOrderByCreatedAtDesc(InterviewKind kind);

    /** 첨부 정리 잡(AttachmentCleanupJob)용 경량 행 — 종류·상태·마지막 활동 시각. */
    interface AttachmentOwnerState {
        Long getId();
        InterviewKind getKind();
        InterviewStatus getStatus();
        OffsetDateTime getLastActivityAt();
    }

    /**
     * 첨부 정리 잡: 디스크의 question-{sid} 디렉터리들의 소유 세션 상태. last_activity_at은 종결 전이(cancel/expire/
     * fail)가 touch한 시각이라 "종결 시각"으로 쓴다(이후 활동이 있었다면 더 늦어져 보수적). 행이 없는 id는 결과에서 빠진다(고아).
     */
    @Query("""
        SELECT s.id AS id, s.kind AS kind, s.status AS status, s.lastActivityAt AS lastActivityAt
        FROM InterviewSession s
        WHERE s.id IN :ids
    """)
    List<AttachmentOwnerState> findAttachmentOwnerStates(@Param("ids") Collection<Long> ids);

    interface RemoteCleanupState {
        Long getId();
        InterviewStatus getStatus();
        OffsetDateTime getLastActivityAt();
        String getPinnedWorkerId();
    }

    /** 원격 PC 체크아웃 정리 후보 판정용 세션 상태 (스펙 2026-12-18 §5.6). 행이 없는 id는 결과에 없다. */
    @Query("""
        SELECT s.id AS id, s.status AS status, s.lastActivityAt AS lastActivityAt, s.pinnedWorkerId AS pinnedWorkerId
        FROM InterviewSession s
        WHERE s.id IN :ids
    """)
    List<RemoteCleanupState> findRemoteCleanupStates(@Param("ids") Collection<Long> ids);

    /** 첨부 정리 잡의 고아 판정 가드 — 이 DB가 발급한 적 있는 id의 상한. 빈 테이블이면 null. */
    @Query("SELECT MAX(s.id) FROM InterviewSession s")
    Long findMaxId();
}
