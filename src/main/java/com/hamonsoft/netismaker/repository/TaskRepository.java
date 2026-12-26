package com.hamonsoft.netismaker.repository;

import com.hamonsoft.netismaker.dto.ClosedRepoCount;
import com.hamonsoft.netismaker.entity.Task;
import com.hamonsoft.netismaker.entity.TaskStatus;
import com.hamonsoft.netismaker.entity.TaskType;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.jpa.repository.QueryHints;
import org.springframework.data.repository.query.Param;

import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface TaskRepository extends JpaRepository<Task, Long> {

    /**
     * 사용자별 미완료 작업 카운트. 동시 등록 제한(5건) 검증용.
     */
    @Query("""
        SELECT COUNT(t) FROM Task t
        WHERE t.requesterId = :requesterId
          AND t.deletedAt IS NULL
          AND t.status IN (com.hamonsoft.netismaker.entity.TaskStatus.AWAITING_APPROVAL,
                           com.hamonsoft.netismaker.entity.TaskStatus.INTERVIEWING,
                           com.hamonsoft.netismaker.entity.TaskStatus.INTERVIEW_INPUT,
                           com.hamonsoft.netismaker.entity.TaskStatus.INTERVIEW_REVIEW,
                           com.hamonsoft.netismaker.entity.TaskStatus.PENDING,
                           com.hamonsoft.netismaker.entity.TaskStatus.IN_PROGRESS,
                           com.hamonsoft.netismaker.entity.TaskStatus.COMPLETED,
                           com.hamonsoft.netismaker.entity.TaskStatus.FAILED)
          AND t.recordOnly = false
    """)
    long countActiveByRequester(@Param("requesterId") String requesterId);

    /**
     * 본인 작업 목록 (deleted_at IS NULL).
     * 타입 조건(스펙 2026-11-03 §4.3): anyType=true면 거르지 않고, 아니면 type이 null일 때 "타입 없음"만,
     * 값이 있으면 그 타입만 — JPQL의 `= null`은 늘 거짓이라 "타입 없음"을 IS NULL로 따로 쓴다.
     * excludeClosed=true면 작업종료를 뺀다(작업 화면).
     */
    @Query("""
        SELECT t FROM Task t
        WHERE t.requesterId = :requesterId
          AND t.deletedAt IS NULL
          AND (:status IS NULL OR t.status = :status)
          AND (:anyType = true OR (:type IS NULL AND t.taskType IS NULL) OR t.taskType = :type)
          AND (:excludeClosed = false OR t.status <> com.hamonsoft.netismaker.entity.TaskStatus.CLOSED)
    """)
    Page<Task> findByRequester(@Param("requesterId") String requesterId,
                               @Param("status") TaskStatus status,
                               @Param("anyType") boolean anyType,
                               @Param("type") TaskType type,
                               @Param("excludeClosed") boolean excludeClosed,
                               Pageable pageable);

    /**
     * 전체 작업 목록 (ADMIN용). 타입·종료 제외 조건은 {@link #findByRequester}와 같다.
     */
    @Query("""
        SELECT t FROM Task t
        WHERE t.deletedAt IS NULL
          AND (:status IS NULL OR t.status = :status)
          AND (:anyType = true OR (:type IS NULL AND t.taskType IS NULL) OR t.taskType = :type)
          AND (:excludeClosed = false OR t.status <> com.hamonsoft.netismaker.entity.TaskStatus.CLOSED)
    """)
    Page<Task> findAllActive(@Param("status") TaskStatus status,
                             @Param("anyType") boolean anyType,
                             @Param("type") TaskType type,
                             @Param("excludeClosed") boolean excludeClosed,
                             Pageable pageable);

    /**
     * 종료 작업 메뉴의 목록 — 종료일 최신순. requesterId·repo가 null이면 그 조건을 걸지 않는다.
     * repo는 화면에 보이는 이름(별칭, 없으면 레포 경로)과 비교하고, 날짜는 from 이상 until 미만이다(호출부가 늘 값을 채운다).
     */
    @Query("""
        SELECT t FROM Task t
        WHERE t.deletedAt IS NULL
          AND t.status = com.hamonsoft.netismaker.entity.TaskStatus.CLOSED
          AND (:requesterId IS NULL OR t.requesterId = :requesterId)
          AND (:repo IS NULL OR COALESCE(t.repoAlias, t.githubRepo) = :repo)
          AND t.closedAt >= :from
          AND t.closedAt < :until
        ORDER BY t.closedAt DESC, t.id DESC
    """)
    Page<Task> findClosed(@Param("requesterId") String requesterId,
                          @Param("repo") String repo,
                          @Param("from") OffsetDateTime from,
                          @Param("until") OffsetDateTime until,
                          Pageable pageable);

    /** 종료 작업이 있는 레포의 표시 이름과 건수, 이름순. requesterId가 null이면 전체. */
    @Query("""
        SELECT new com.hamonsoft.netismaker.dto.ClosedRepoCount(COALESCE(t.repoAlias, t.githubRepo), COUNT(t))
        FROM Task t
        WHERE t.deletedAt IS NULL
          AND t.status = com.hamonsoft.netismaker.entity.TaskStatus.CLOSED
          AND (:requesterId IS NULL OR t.requesterId = :requesterId)
        GROUP BY COALESCE(t.repoAlias, t.githubRepo)
        ORDER BY COALESCE(t.repoAlias, t.githubRepo)
    """)
    List<ClosedRepoCount> countClosedByRepo(@Param("requesterId") String requesterId);

    /**
     * 단건 조회 (soft-deleted 제외).
     */
    @Query("SELECT t FROM Task t WHERE t.id = :id AND t.deletedAt IS NULL")
    Optional<Task> findActiveById(@Param("id") Long id);

    /**
     * 단건 조회 + SELECT ... FOR UPDATE (SKIP LOCKED 없음).
     *
     * 관리자 승인(approve)처럼 "읽은 상태를 근거로 상태 전이 + 부수 리소스(인터뷰 세션)를
     * 생성"하는 흐름에서 쓴다. 동시에 두 번의 승인 호출이 들어오면(더블클릭 등) 두 번째
     * 호출은 첫 번째 트랜잭션이 커밋할 때까지 이 SELECT에서 블록되고, 그 다음 갱신된
     * 상태(예: INTERVIEWING)를 읽게 되어 상태 가드에서 자연히 409로 거절된다 — 세션 중복
     * 생성 방지. SKIP LOCKED를 쓰는 워커 claim 큐(findClaimableForUpdateSkipLocked)와 달리
     * 여기서는 두 번째 호출을 건너뛰지 않고 "기다렸다가 최신 상태로 재판정"해야 하므로
     * SKIP LOCKED를 넣지 않는다.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT t FROM Task t WHERE t.id = :id AND t.deletedAt IS NULL")
    Optional<Task> findActiveByIdForUpdate(@Param("id") Long id);

    /** {@link #findActiveByIdForUpdate}와 같은 잠금 조회인데 soft-delete된 행도 준다. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT t FROM Task t WHERE t.id = :id")
    Optional<Task> findByIdForUpdate(@Param("id") Long id);

    /**
     * 같은 레포에서 이 브랜치를 기준(github_branch)으로 쓰는 다른 작업 — 종료된 작업 제외.
     * 종료가 head 브랜치를 지울 때 그 브랜치에 기대던 작업의 기준을 옮기는 데 쓴다. 호스트 비교는 호출부에서 한다.
     */
    @Query("""
        SELECT t FROM Task t
        WHERE t.deletedAt IS NULL
          AND t.id <> :excludeId
          AND t.githubRepo = :githubRepo
          AND t.githubBranch = :branch
          AND t.status <> com.hamonsoft.netismaker.entity.TaskStatus.CLOSED
          AND t.recordOnly = false
        ORDER BY t.id
        """)
    List<Task> findActiveByBaseBranch(@Param("githubRepo") String githubRepo, @Param("branch") String branch,
                                      @Param("excludeId") Long excludeId);

    /**
     * 같은 레포의 열린 작업 — 삭제되지 않았고 작업종료·취소가 아닌 것 (스펙 2026-11-03 §6.3 의존 작업).
     * 기준 브랜치로 거르지 않는다: 재시도(-rN)는 head_branch를 비우므로 호출부가 브랜치 이름 규칙(task-{id}-)으로도 찾는다.
     * findActiveByBaseBranch는 취소된 작업을 포함해 여기에 쓰지 않는다. 호스트 비교는 호출부에서 한다.
     */
    @Query("""
        SELECT t FROM Task t
        WHERE t.deletedAt IS NULL
          AND t.githubRepo = :githubRepo
          AND (:excludeId IS NULL OR t.id <> :excludeId)
          AND t.status NOT IN (com.hamonsoft.netismaker.entity.TaskStatus.CLOSED,
                               com.hamonsoft.netismaker.entity.TaskStatus.CANCELLED)
          AND t.recordOnly = false
        ORDER BY t.id
        """)
    List<Task> findOpenByRepo(@Param("githubRepo") String githubRepo, @Param("excludeId") Long excludeId);

    /**
     * 질문에 붙일 수 있는 배포 작업 후보 — 같은 레포 카탈로그, 삭제 안 됨, 보는 사람 것(관리자는 전부), 허용 상태이거나 열린 수정 회차.
     * 배포 시각 최신순. 마지막 판정(배포 기록·진행 상태 제외)은 DeployTargetPolicy가 한다 — 여기서 자르지 않는다.
     */
    @Query("""
        SELECT t FROM Task t
        WHERE t.deletedAt IS NULL
          AND t.repoCatalogId = :repoCatalogId
          AND (:admin = true OR t.requesterId = :viewerId)
          AND (t.status IN :statuses OR t.activeFixRequestId IS NOT NULL)
        ORDER BY t.deployedAt DESC NULLS LAST, t.id DESC
        """)
    List<Task> findDeployTargets(@Param("repoCatalogId") Long repoCatalogId, @Param("viewerId") String viewerId,
                                 @Param("admin") boolean admin,
                                 @Param("statuses") java.util.Collection<com.hamonsoft.netismaker.entity.TaskStatus> statuses);

    /**
     * 같은 레포에서 env를 넣어 배포 요청한 다른 작업 — '배포대기' 진입이 최근인 순, 최대 20건 (스펙 2026-10-07 §6.2).
     * 배포 중지가 deployed_at을 지우므로 상태 이력으로 정렬한다. env_vars는 배포·재배포 요청 때만 저장되므로
     * "비어 있지 않음" = "배포 요청된 적 있음". 호스트(GitHub/GitLab) 비교는 호출부(TaskService)에서 한다.
     */
    @Query(value = """
        SELECT t.* FROM com.task t
        WHERE t.github_repo = :githubRepo
          AND t.id <> :excludeId
          AND t.deleted_at IS NULL
          AND t.env_vars <> CAST('[]' AS jsonb)
        ORDER BY (SELECT MAX(h.at) FROM com.task_status_history h
                  WHERE h.task_id = t.id AND h.to_status = :deployPending) DESC NULLS LAST,
                 t.id DESC
        LIMIT 20
        """, nativeQuery = true)
    List<Task> findRecentlyDeployedWithEnv(@Param("githubRepo") String githubRepo,
                                           @Param("excludeId") Long excludeId,
                                           @Param("deployPending") String deployPending);

    /**
     * {@link #findRecentlyDeployedWithEnv}와 같되 env 또는 배포 때 고른 DB 연결이 하나라도 있으면 후보 —
     * DB만 고르고 env는 비운 배포도 "배포 요청된 적 있음"이다 (스펙 2026-11-24).
     */
    @Query(value = """
        SELECT t.* FROM com.task t
        WHERE t.github_repo = :githubRepo
          AND t.id <> :excludeId
          AND t.deleted_at IS NULL
          AND (t.env_vars <> CAST('[]' AS jsonb) OR t.deploy_db_selection <> CAST('[]' AS jsonb))
        ORDER BY (SELECT MAX(h.at) FROM com.task_status_history h
                  WHERE h.task_id = t.id AND h.to_status = :deployPending) DESC NULLS LAST,
                 t.id DESC
        LIMIT 20
        """, nativeQuery = true)
    List<Task> findRecentlyDeployedWithInput(@Param("githubRepo") String githubRepo,
                                             @Param("excludeId") Long excludeId,
                                             @Param("deployPending") String deployPending);

    /**
     * 워커가 다음에 처리할 작업 1건을 atomic claim.
     * SELECT FOR UPDATE SKIP LOCKED. 동시 워커가 있어도 1개만 잡음.
     *
     * 분석(PENDING) + 구현(APPROVED) 둘 다 후보. FIFO(createdAt 오래된 순).
     * 구현이 분석보다 훨씬 오래 걸리므로 같은 워커가 잡으면 다른 분석이 대기.
     * 워커 1대 직렬 제약(DESIGN P6) 하에서는 의도된 동작. V2 멀티워커 시 큐 분리.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @QueryHints(@jakarta.persistence.QueryHint(name = "jakarta.persistence.lock.timeout", value = "-2"))
    @Query("""
        SELECT t FROM Task t
        WHERE t.status IN (com.hamonsoft.netismaker.entity.TaskStatus.PENDING,
                           com.hamonsoft.netismaker.entity.TaskStatus.APPROVED,
                           com.hamonsoft.netismaker.entity.TaskStatus.DESIGN_PENDING,
                           com.hamonsoft.netismaker.entity.TaskStatus.DEPLOY_PENDING,
                           com.hamonsoft.netismaker.entity.TaskStatus.UNDEPLOY_PENDING,
                           com.hamonsoft.netismaker.entity.TaskStatus.CLOSE_PENDING)
          AND t.deletedAt IS NULL
        ORDER BY t.createdAt ASC
    """)
    List<Task> findClaimableForUpdateSkipLocked(Pageable pageable);

    /**
     * 워커 claim 후보 상태 — {@link #findClaimableForUpdateSkipLocked}의 JPQL 목록을 그대로 옮긴 것.
     * 네이티브 쿼리({@link #findClaimableAmong})가 이 목록을 쓴다.
     * 두 목록이 어긋나지 않는지는 TaskRepositoryClaimableStatusesTest가 JPQL 문자열을 읽어 확인한다.
     */
    List<TaskStatus> CLAIMABLE_STATUSES = List.of(
            TaskStatus.PENDING,
            TaskStatus.APPROVED,
            TaskStatus.DESIGN_PENDING,
            TaskStatus.DEPLOY_PENDING,
            TaskStatus.UNDEPLOY_PENDING,
            TaskStatus.CLOSE_PENDING);

    /**
     * 기능을 다 알지는 못하는 워커(next-task의 supports가 모자란 구버전)나 받을 작업 종류를 고른 워커(next-task kinds)용 claim.
     * 순서(created_at 오래된 순)·잠금(FOR UPDATE SKIP LOCKED)은 {@link #findClaimableForUpdateSkipLocked}와 같고 후보 상태만
     * 넘겨 받은 목록으로 좁힌다. 구현대기(approved)에 한해 워커가 모르는 기능이 필요한 작업을 건너뛴다 — 그 작업은 아는 워커가 올
     * 때까지 대기로 남고, 디자인·배포·종료 claim은 막지 않는다(수정 회차 안의 자동 재배포도 그대로 간다).
     * <ul>
     *   <li>includeRefImplementations=false(참조를 모르는 워커): 참조(ref_repos)가 있는 구현대기를 건너뛴다 (스펙 2026-10-24 §4.7).</li>
     *   <li>includeFixRounds=false(fixRounds를 모르는 워커): 수정 회차가 열린(active_fix_request_id) 구현대기를 건너뛴다 — 구버전
     *       jar는 회차 필드를 버리고 base에서 -rN 브랜치를 새로 딴다 (스펙 2026-11-03 §7).</li>
     *   <li>includeMockupWork=false(mockups를 모르는 워커): 인터뷰 목업을 고른(implementation_mockup_ids) 또는 제외 번호가 있는
     *       (implementation_mockup_excluded) 구현대기·디자인대기를 건너뛴다 — 구버전 jar는 목업 필드를 버리고 목업 없이 일한다
     *       (스펙 2026-11-03 §7). 디자인대기에도 걸리므로 :designPending이 따로 있다.</li>
     *   <li>includeBaseSync=false(baseSync를 모르는 워커): 기준 브랜치 반영 회차(task_fix_request.kind=BASE_SYNC)가 열린 구현대기를 건너뛴다 —
     *       구버전 jar는 kind를 버리고 빈 수정 요청으로 Claude를 돌린다(스펙 2026-11-13). FIX 회차는 includeFixRounds만 본다.</li>
     *   <li>includeCloseKeepBranch=false(closeKeepBranch를 모르는 워커): 병합하지 않고 종료(close_keep_branch)하는 종료대기를 건너뛴다 —
     *       구버전 jar는 모드를 몰라 그냥 병합해 버린다(스펙 2026-11-23 §4.4). 일반 종료대기는 그대로 넘긴다.</li>
     *   <li>includeClosePatch=false(closePatch를 모르는 워커): 부분 패치(close_patch_mode=REQUIRED)를 만드는 종료대기를 건너뛴다 —
     *       패치 없이 병합해 버리기 때문이다. 부분 패치가 아닌 종료대기는 그대로 넘긴다.</li>
     * </ul>
     * JPQL로 jsonb를 비교하지 못하므로 네이티브 쿼리다(findRecentlyDeployedWithEnv와 같은 CAST 비교).
     * 상태 값은 DB 저장 값(한글)이라 {@link #findClaimableAmongForUpdateSkipLocked}가 채운다.
     */
    @Query(value = """
        SELECT t.* FROM com.task t
        WHERE t.status IN (:claimable) AND t.deleted_at IS NULL
          AND (CAST(:includeRefImplementations AS boolean)
               OR NOT (t.status = :approved AND t.ref_repos <> CAST('[]' AS jsonb)))
          AND (CAST(:includeFixRounds AS boolean)
               OR NOT (t.status = :approved AND t.active_fix_request_id IS NOT NULL))
          AND (CAST(:includeMockupWork AS boolean)
               OR NOT (t.status IN (:approved, :designPending)
                       AND (t.implementation_mockup_ids <> CAST('[]' AS jsonb)
                            OR t.implementation_mockup_excluded <> CAST('[]' AS jsonb))))
          AND (CAST(:includeBaseSync AS boolean)
               OR NOT (t.status = :approved AND EXISTS (
                   SELECT 1 FROM com.task_fix_request r
                   WHERE r.id = t.active_fix_request_id AND r.kind = 'BASE_SYNC')))
          AND (CAST(:includeCloseKeepBranch AS boolean)
               OR NOT (t.status = :closePending AND t.close_keep_branch))
          AND (CAST(:includeClosePatch AS boolean)
               OR NOT (t.status = :closePending AND COALESCE(t.close_patch_mode, '') = 'REQUIRED'))
          AND (CAST(:includeDeployOverrides AS boolean)
               OR NOT (t.status = :deployPending AND (t.deploy_db_selection <> CAST('[]' AS jsonb)
                    OR EXISTS (SELECT 1 FROM com.repo_catalog rc WHERE rc.deploy_config IS NOT NULL
                               AND (rc.id = t.repo_catalog_id
                                    OR (t.repo_catalog_id IS NULL AND rc.git_url = t.git_url))))))
        ORDER BY t.created_at ASC
        LIMIT 1
        FOR UPDATE SKIP LOCKED
        """, nativeQuery = true)
    List<Task> findClaimableAmong(@Param("claimable") Collection<String> claimable,
                                  @Param("approved") String approved,
                                  @Param("designPending") String designPending,
                                  @Param("closePending") String closePending,
                                  @Param("deployPending") String deployPending,
                                  @Param("includeRefImplementations") boolean includeRefImplementations,
                                  @Param("includeFixRounds") boolean includeFixRounds,
                                  @Param("includeMockupWork") boolean includeMockupWork,
                                  @Param("includeBaseSync") boolean includeBaseSync,
                                  @Param("includeCloseKeepBranch") boolean includeCloseKeepBranch,
                                  @Param("includeDeployOverrides") boolean includeDeployOverrides,
                                  @Param("includeClosePatch") boolean includeClosePatch);

    /**
     * 위 네이티브 claim 1건 — 후보 상태는 {@link #CLAIMABLE_STATUSES} 중에서만 고른다(종류를 고르지 않은 워커는 그 전체를 넘긴다).
     * 워커가 두 기능을 다 알고 종류도 안 골랐으면 이 쿼리 대신 전체 큐(JPQL)를 쓴다.
     */
    default List<Task> findClaimableAmongForUpdateSkipLocked(Collection<TaskStatus> statuses,
                                                             boolean supportsRefRepos, boolean supportsFixRounds,
                                                             boolean supportsMockups, boolean supportsBaseSync) {
        return findClaimableAmongForUpdateSkipLocked(statuses, supportsRefRepos, supportsFixRounds, supportsMockups,
                supportsBaseSync, false);
    }

    default List<Task> findClaimableAmongForUpdateSkipLocked(Collection<TaskStatus> statuses,
                                                             boolean supportsRefRepos, boolean supportsFixRounds,
                                                             boolean supportsMockups, boolean supportsBaseSync,
                                                             boolean supportsCloseKeepBranch) {
        return findClaimableAmongForUpdateSkipLocked(statuses, supportsRefRepos, supportsFixRounds, supportsMockups,
                supportsBaseSync, supportsCloseKeepBranch, false);
    }

    default List<Task> findClaimableAmongForUpdateSkipLocked(Collection<TaskStatus> statuses,
                                                             boolean supportsRefRepos, boolean supportsFixRounds,
                                                             boolean supportsMockups, boolean supportsBaseSync,
                                                             boolean supportsCloseKeepBranch,
                                                             boolean supportsDeployOverrides) {
        return findClaimableAmongForUpdateSkipLocked(statuses, supportsRefRepos, supportsFixRounds, supportsMockups,
                supportsBaseSync, supportsCloseKeepBranch, supportsDeployOverrides, false);
    }

    default List<Task> findClaimableAmongForUpdateSkipLocked(Collection<TaskStatus> statuses,
                                                             boolean supportsRefRepos, boolean supportsFixRounds,
                                                             boolean supportsMockups, boolean supportsBaseSync,
                                                             boolean supportsCloseKeepBranch,
                                                             boolean supportsDeployOverrides,
                                                             boolean supportsClosePatch) {
        List<String> claimable = statuses.stream().filter(CLAIMABLE_STATUSES::contains).map(TaskStatus::dbValue).toList();
        if (claimable.isEmpty()) return List.of();
        return findClaimableAmong(claimable, TaskStatus.APPROVED.dbValue(), TaskStatus.DESIGN_PENDING.dbValue(),
                TaskStatus.CLOSE_PENDING.dbValue(), TaskStatus.DEPLOY_PENDING.dbValue(), supportsRefRepos,
                supportsFixRounds, supportsMockups, supportsBaseSync, supportsCloseKeepBranch,
                supportsDeployOverrides, supportsClosePatch);
    }

    /** 호환 alias. 기존 호출처 단계적 마이그레이션 위함. */
    default List<Task> findPendingForUpdateSkipLocked(Pageable pageable) {
        return findClaimableForUpdateSkipLocked(pageable);
    }

    /**
     * Stale 회수 잡: 워커가 claim해 처리중인(in-flight) 모든 작업을 행 잠금(FOR UPDATE SKIP LOCKED)으로 읽는다.
     * 회수 여부(워커 사망/행업)는 StaleTaskRecoveryJob이 heartbeat + claimed_at로 판정한다.
     * 다른 트랜잭션(결과 보고 등)이 쥔 행은 건너뛴다 — 이번 회차에 못 본 행은 다음 회차가 본다.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @QueryHints(@jakarta.persistence.QueryHint(name = "jakarta.persistence.lock.timeout", value = "-2"))
    @Query("""
        SELECT t FROM Task t
        WHERE t.status IN (com.hamonsoft.netismaker.entity.TaskStatus.IN_PROGRESS,
                           com.hamonsoft.netismaker.entity.TaskStatus.IMPLEMENTING,
                           com.hamonsoft.netismaker.entity.TaskStatus.DESIGNING,
                           com.hamonsoft.netismaker.entity.TaskStatus.DEPLOYING,
                           com.hamonsoft.netismaker.entity.TaskStatus.UNDEPLOYING,
                           com.hamonsoft.netismaker.entity.TaskStatus.CLOSING)
          AND t.workerId IS NOT NULL
          AND t.deletedAt IS NULL
    """)
    List<Task> findInFlightClaimedForUpdateSkipLocked();

    /**
     * 워커 기동 정합: 그 워커가 claim해 처리중인(in-flight) 작업을 행 잠금(FOR UPDATE)으로 읽는다.
     * SKIP LOCKED가 아니다 — 결과 보고 등이 쥔 행은 끝나길 기다렸다가 갱신된 상태로 재판정한다.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
        SELECT t FROM Task t
        WHERE t.status IN (com.hamonsoft.netismaker.entity.TaskStatus.IN_PROGRESS,
                           com.hamonsoft.netismaker.entity.TaskStatus.IMPLEMENTING,
                           com.hamonsoft.netismaker.entity.TaskStatus.DESIGNING,
                           com.hamonsoft.netismaker.entity.TaskStatus.DEPLOYING,
                           com.hamonsoft.netismaker.entity.TaskStatus.UNDEPLOYING,
                           com.hamonsoft.netismaker.entity.TaskStatus.CLOSING)
          AND t.workerId = :workerId
          AND t.deletedAt IS NULL
        ORDER BY t.id ASC
    """)
    List<Task> findInFlightClaimedByWorkerForUpdate(@Param("workerId") String workerId);

    /**
     * 배포 계열 활성 task: reconcile 관측 + GC 보호 겸용.
     * DeployReconcileJob은 이 중 DEPLOYED/DEPLOY_LOST만 대사하고 나머지는 무시한다.
     * in-flight 상태(배포대기~중지중)를 포함하는 이유: GC 보호 목록이 DEPLOYED만 담으면
     * 재배포 클릭 직후(DEPLOY_PENDING) 보호가 풀려 GC가 새 컨테이너를 죽이는 race가 생긴다.
     * 종료 4상태(종료승인대기·종료대기·종료중·종료실패)도 포함한다: 컨테이너는 종료 ②단계에서야 내려가므로
     * 그 전(반려·철회 후 배포완료로 복귀 포함)에 GC가 지우면 "반려했더니 배포가 죽었다"가 된다.
     * 작업종료는 ②에서 이미 중지했으므로 제외. 대사는 여전히 DEPLOYED/DEPLOY_LOST만 한다.
     * 수정승인대기와 열린 수정 회차(active_fix_request_id)가 있는 작업도 포함한다: 회차 동안 구현중·PR생성 등
     * 어느 상태든 이전에 배포된 컨테이너를 사용자가 계속 보고 있어야 하므로 GC가 지우면 안 된다(대사는 영향 없음).
     */
    @Query("""
        SELECT t FROM Task t
        WHERE (t.status IN (com.hamonsoft.netismaker.entity.TaskStatus.DEPLOYED,
                           com.hamonsoft.netismaker.entity.TaskStatus.DEPLOY_LOST,
                           com.hamonsoft.netismaker.entity.TaskStatus.DEPLOY_PENDING,
                           com.hamonsoft.netismaker.entity.TaskStatus.DEPLOYING,
                           com.hamonsoft.netismaker.entity.TaskStatus.UNDEPLOY_PENDING,
                           com.hamonsoft.netismaker.entity.TaskStatus.UNDEPLOYING,
                           com.hamonsoft.netismaker.entity.TaskStatus.CLOSE_REVIEW,
                           com.hamonsoft.netismaker.entity.TaskStatus.CLOSE_PENDING,
                           com.hamonsoft.netismaker.entity.TaskStatus.CLOSING,
                           com.hamonsoft.netismaker.entity.TaskStatus.CLOSE_FAILED,
                           com.hamonsoft.netismaker.entity.TaskStatus.FIX_REVIEW)
               OR t.activeFixRequestId IS NOT NULL)
          AND t.deletedAt IS NULL
    """)
    List<Task> findDeployReconcilable();

    /**
     * worktree 정리 잡 보호 목록 — 워커가 claim해 worktree를 쓰는 중인 task(구현중·디자인중·배포중·배포중지중).
     * 대기 상태는 아직 worktree를 안 쓰고 재시도 때 새로 만든다.
     * soft-delete된 작업은 제외한다: 구현중·디자인중 중에 삭제된 작업은 결과 보고(findActiveByIdForUpdate)도
     * StaleTaskRecoveryJob(findInFlightClaimedForUpdateSkipLocked)도 deletedAt IS NULL만 다뤄 상태가 영영 안 바뀌므로,
     * 포함하면 그 worktree와 레포 캐시가 영구히 보호된다. 방금 삭제된 진행 중 작업의 worktree는
     * 정리 잡의 7일 나이 판정(TOO_NEW)이 그대로 보호하므로 제외해도 안전하다.
     * 삭제되지 않은 작업은 워커가 죽어도 StaleTaskRecoveryJob이 네 상태를 회수해 목록에 영구히 남지 않는다.
     */
    @Query("""
        SELECT t FROM Task t
        WHERE t.status IN (com.hamonsoft.netismaker.entity.TaskStatus.IMPLEMENTING,
                           com.hamonsoft.netismaker.entity.TaskStatus.DESIGNING,
                           com.hamonsoft.netismaker.entity.TaskStatus.DEPLOYING,
                           com.hamonsoft.netismaker.entity.TaskStatus.UNDEPLOYING)
          AND t.deletedAt IS NULL
          AND t.recordOnly = false
    """)
    List<Task> findWorktreeActive();

    /** 첨부 정리 잡(AttachmentCleanupJob)용 경량 행 — id + soft-delete 시각. */
    interface AttachmentOwnerState {
        Long getId();
        OffsetDateTime getDeletedAt();
    }

    /**
     * 첨부 정리 잡: 디스크의 task-{id} 디렉터리들의 소유 task 삭제 상태.
     * deleted_at 필터 없음 — soft-delete된 task도 포함해야 보존 기간을 판정할 수 있다. 행이 없는 id는 결과에서 빠진다(고아).
     */
    @Query("SELECT t.id AS id, t.deletedAt AS deletedAt FROM Task t WHERE t.id IN :ids")
    List<AttachmentOwnerState> findAttachmentOwnerStates(@Param("ids") Collection<Long> ids);

    /** 첨부 정리 잡의 고아 판정 가드 — 이 DB가 발급한 적 있는 id의 상한. 빈 테이블이면 null. */
    @Query("SELECT MAX(t.id) FROM Task t")
    Long findMaxId();
}
