package com.hamonsoft.netismaker.controller;

import com.hamonsoft.netismaker.dbmcp.DbMcpGrantService;
import com.hamonsoft.netismaker.dbmcp.DbWriteService;
import com.hamonsoft.netismaker.dto.ActiveWorktreeTaskSummary;
import com.hamonsoft.netismaker.dto.DbChangeView;
import com.hamonsoft.netismaker.dto.DbMcpGrant;
import com.hamonsoft.netismaker.dto.DeployLogChunkRequest;
import com.hamonsoft.netismaker.dto.CloseProgressRequest;
import com.hamonsoft.netismaker.dto.DeployedTaskSummary;
import com.hamonsoft.netismaker.dto.WorkerHeartbeatRequest;
import com.hamonsoft.netismaker.dto.WorkerResultRequest;
import com.hamonsoft.netismaker.dto.WorkerRuntimeStatusRequest;
import com.hamonsoft.netismaker.dto.WorkerTaskResponse;
import com.hamonsoft.netismaker.service.deployconfig.DeployOverrideService;
import com.hamonsoft.netismaker.service.TaskException;
import com.hamonsoft.netismaker.service.WorkerCapabilities;
import com.hamonsoft.netismaker.service.WorkerService;
import jakarta.validation.Valid;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 *  워커 API (X-Worker-API-Key 인증).
 *
 *   POST /worker/heartbeat        ─► worker_heartbeat upsert
 *   GET  /worker/next-task         ─► PENDING/APPROVED 작업 1건 또는 204 (supports=refRepos·fixRounds 없으면 참조 있는·수정 회차 구현은 제외, dbWrite 없으면 DB 쓰기 도구 없음, kinds로 종류 제한)
 *   POST /worker/tasks/{id}/result ─► 분석/구현 완료/실패 보고
 *   GET  /worker/tasks/{id}/db-changes ─► 그 작업의 DB 변경 기록(시간순) — PR 스크립트 파일·프롬프트 재료
 *   POST /worker/tasks/{id}/close-progress ─► 종료 단계(병합·배포 중지·노트·브랜치 정리) 완료 보고
 *   GET  /worker/deployed-tasks    ─► 배포 런타임 정합·GC 보호 대상 목록(배포완료·배포중단됨 + 배포 계열 진행 중·종료 단계·수정승인대기·열린 수정 회차 — 대사는 앞 둘만)
 *   GET  /worker/active-worktree-tasks ─► worktree 정리 보호 목록(구현중·디자인중·배포중·배포중지중, soft-delete 제외)
 *   POST /worker/tasks/{id}/runtime-status ─► 컨테이너 생존 관측 보고 (reconcile)
 */
@RestController
@RequestMapping("/worker")
@PreAuthorize("hasAuthority('ROLE_WORKER')")
@Profile("api")
public class WorkerController {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(WorkerController.class);

    /** next-task의 supports 토큰 — 참조 repo를 아는 새 워커가 보낸다. */
    static final String SUPPORTS_REF_REPOS = "refRepos";
    /** next-task의 supports 토큰 — 수정 회차(같은 브랜치에서 이어 구현)를 아는 새 워커가 보낸다 (스펙 2026-11-03 §7). */
    static final String SUPPORTS_FIX_ROUNDS = "fixRounds";
    /**
     * next-task의 supports 토큰 — 실행한 SQL을 PR 스크립트로 남기는 새 워커가 보낸다 (스펙 2026-11-03 §6.1 조건 6).
     * 큐 필터가 아니라 DB MCP grant의 쓰기 판정에만 쓴다.
     */
    static final String SUPPORTS_DB_WRITE = "dbWrite";
    /**
     * next-task의 supports 토큰 — 인터뷰 목업 파일·제외 번호를 아는 새 워커가 보낸다 (스펙 2026-11-03 §7).
     * 없으면(구버전 워커) 목업을 고른 구현대기·디자인대기를 넘기지 않는다.
     */
    static final String SUPPORTS_MOCKUPS = "mockups";
    /**
     * next-task의 supports 토큰 — 기준 브랜치 반영 회차(kind=BASE_SYNC)를 아는 새 워커가 보낸다 (스펙 2026-11-13).
     * 없으면(구버전 워커) 그 회차가 열린 구현대기를 넘기지 않는다 — FIX 회차는 {@link #SUPPORTS_FIX_ROUNDS}만 본다.
     */
    static final String SUPPORTS_BASE_SYNC = "baseSync";

    /** 없으면(구버전 워커) 병합하지 않고 종료(close_keep_branch)하는 종료대기를 넘기지 않는다 — 구버전은 모드를 몰라 병합해 버린다 (스펙 2026-11-23 §4.4). */
    static final String SUPPORTS_CLOSE_KEEP_BRANCH = "closeKeepBranch";

    /** 없으면(구버전 워커) 배포 설정이 있는 레포·고른 배포 DB가 있는 배포대기를 넘기지 않는다 — 구버전은 덮어쓰기를 버린다 (스펙 2026-11-24). */
    static final String SUPPORTS_DEPLOY_OVERRIDES = "deployOverrides";

    /** 없으면(Rust 워커 등) 부분 패치(close_patch_mode=REQUIRED)를 만드는 종료대기를 넘기지 않는다 — 패치 없이 병합해 버린다. */
    static final String SUPPORTS_CLOSE_PATCH = "closePatch";

    private final WorkerService workerService;
    private final DbMcpGrantService dbMcpGrantService;
    private final DbWriteService dbWriteService;
    /** 시험이 3인자 생성자로 만들 수 있게 필드 주입 — 없으면 덮어쓰기를 싣지 않는다. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private DeployOverrideService deployOverrideService;

    public WorkerController(WorkerService workerService, DbMcpGrantService dbMcpGrantService,
                            DbWriteService dbWriteService) {
        this.workerService = workerService;
        this.dbMcpGrantService = dbMcpGrantService;
        this.dbWriteService = dbWriteService;
    }

    @PostMapping("/heartbeat")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void heartbeat(@RequestBody @Valid WorkerHeartbeatRequest req) {
        workerService.heartbeat(req);
    }

    /**
     * supports: 워커가 아는 기능 목록(쉼표 구분). {@value #SUPPORTS_REF_REPOS}가 없으면(구버전 워커) 참조 repo가 있는
     * 구현대기는 넘기지 않는다 (스펙 2026-10-24 §4.7). {@value #SUPPORTS_FIX_ROUNDS}가 없으면 수정 회차가 열린
     * 구현대기를 넘기지 않는다 (스펙 2026-11-03 §7). {@value #SUPPORTS_DB_WRITE}는 큐를 거르지 않는다 — 있을 때만 구현 claim의
     * DB 연결에 쓰기 도구가 열릴 수 있고, 없으면(옛 워커) 작업은 그대로 받되 모든 연결이 읽기 전용이다 (스펙 2026-11-03 §6.1 조건 6).
     * {@value #SUPPORTS_MOCKUPS}가 없으면 인터뷰 목업을 고른(또는 제외 번호가 있는) 구현대기·디자인대기를 넘기지 않는다 (스펙 2026-11-03 §7).
     * {@value #SUPPORTS_BASE_SYNC}가 없으면 기준 브랜치 반영 회차가 열린 구현대기를 넘기지 않는다 — FIX 회차는 그대로 (스펙 2026-11-13).
     * kinds: 이 워커가 받을 작업 종류(쉼표 구분, {@link WorkerTaskResponse.Kind} 이름). 없거나 비면 전부 —
     * 다른 PC의 워커가 볼트·미리 빌드 도구가 필요한 종료·배포를 잡지 않게 구현·디자인만 받을 때 쓴다.
     */
    @GetMapping("/next-task")
    public ResponseEntity<WorkerTaskResponse> nextTask(@RequestParam String workerId,
                                                       @RequestParam(required = false) String supports,
                                                       @RequestParam(required = false) String kinds) {
        WorkerCapabilities caps = new WorkerCapabilities(supports(supports, SUPPORTS_REF_REPOS),
                supports(supports, SUPPORTS_FIX_ROUNDS), supports(supports, SUPPORTS_DB_WRITE),
                supports(supports, SUPPORTS_MOCKUPS), supports(supports, SUPPORTS_BASE_SYNC),
                supports(supports, SUPPORTS_CLOSE_KEEP_BRANCH), supports(supports, SUPPORTS_DEPLOY_OVERRIDES),
                supports(supports, SUPPORTS_CLOSE_PATCH));
        Optional<WorkerTaskResponse> claimed = workerService.claimNextTask(workerId, caps, parseKinds(kinds))
                .map(r -> withDbMcp(r, caps))
                .map(this::withDeployOverrides);
        return claimed.map(ResponseEntity::ok)
                      .orElseGet(() -> ResponseEntity.noContent().build());
    }

    ResponseEntity<WorkerTaskResponse> nextTask(String workerId, String supports) {
        return nextTask(workerId, supports, null);
    }

    /** kinds를 쉼표로 나눠 종류 이름으로 읽는다(대소문자 무시). null·빈 값이면 null(=전부), 모르는 이름이면 400. */
    static Set<WorkerTaskResponse.Kind> parseKinds(String kinds) {
        if (kinds == null || kinds.isBlank()) return null;
        Set<WorkerTaskResponse.Kind> out = EnumSet.noneOf(WorkerTaskResponse.Kind.class);
        for (String token : kinds.split(",")) {
            String name = token.trim().toUpperCase(Locale.ROOT);
            if (name.isEmpty()) continue;
            try {
                out.add(WorkerTaskResponse.Kind.valueOf(name));
            } catch (IllegalArgumentException e) {
                throw new TaskException(HttpStatus.BAD_REQUEST, "모르는 작업 종류: " + token.trim());
            }
        }
        if (out.isEmpty()) return null;
        return out;
    }

    /** supports를 쉼표로 나눠 앞뒤 공백을 지운 토큰 중 {@value #SUPPORTS_REF_REPOS}와 정확히 같은 것이 있는지. */
    static boolean supportsRefRepos(String supports) {
        return supports(supports, SUPPORTS_REF_REPOS);
    }

    /** supports를 쉼표로 나눠 앞뒤 공백을 지운 토큰 중 token과 정확히(대소문자 구분) 같은 것이 있는지. null이면 false. */
    static boolean supports(String supports, String token) {
        if (supports == null) return false;
        for (String candidate : supports.split(",")) {
            if (token.equals(candidate.trim())) return true;
        }
        return false;
    }

    /**
     * 구현·디자인 claim에 DB MCP 지시를 붙인다 (스펙 2026-10-14 §6.4). claim 트랜잭션은 이미 커밋됐으므로
     * 여기서 실패해도 claim 응답을 깨지 않는다 — DB 없이 진행. caps.dbWrite()가 거짓이면(쓰기를 모르는 워커) 모든 연결이 읽기 전용이다
     * (스펙 2026-11-03 §6.1 조건 6).
     */
    private WorkerTaskResponse withDbMcp(WorkerTaskResponse r, WorkerCapabilities caps) {
        if (r.kind() != WorkerTaskResponse.Kind.IMPLEMENTATION && r.kind() != WorkerTaskResponse.Kind.DESIGN) return r;
        try {
            DbMcpGrant g = dbMcpGrantService.grantFor(r.id(), caps.dbWrite());
            return g == null ? r : r.withDbMcp(g);
        } catch (RuntimeException e) {
            log.warn("claim DB MCP 준비 실패 task={}: {}", r.id(), e.getClass().getSimpleName());
            return r.withDbMcp(new DbMcpGrant(null, List.of(), List.of("DB 연결을 준비하지 못해 DB 도구 없이 진행합니다")));
        }
    }

    /**
     * DEPLOY claim에 배포 덮어쓰기(DB 연결 복호화 결과 포함)를 붙인다 (스펙 2026-11-24). claim 트랜잭션이 이미 커밋된 뒤라
     * 비밀번호는 커밋 전 경로에 나오지 않는다. forClaim은 던지지 않지만 만일을 위해 여기서도 막는다.
     */
    private WorkerTaskResponse withDeployOverrides(WorkerTaskResponse r) {
        if (r.kind() != WorkerTaskResponse.Kind.DEPLOY || deployOverrideService == null) return r;
        try {
            com.hamonsoft.netismaker.dto.DeployOverrides o = deployOverrideService.forClaim(r.id());
            return o == null ? r : r.withDeployOverrides(o);
        } catch (RuntimeException e) {
            log.warn("claim 배포 덮어쓰기 준비 실패 task={}: {}", r.id(), e.getClass().getSimpleName());
            return r.withDeployOverrides(com.hamonsoft.netismaker.dto.DeployOverrides
                    .failed("배포 덮어쓰기 준비 실패: " + e.getClass().getSimpleName()));
        }
    }

    @PostMapping("/tasks/{id}/result")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void result(@PathVariable Long id, @RequestBody @Valid WorkerResultRequest req) {
        workerService.recordResult(id, req);
    }

    /**
     * 이 작업의 DB 변경 기록(시간순) — 워커가 구현 세션이 끝난 뒤 PR 스크립트 파일을 만들고 프롬프트의 적용한 SQL 절에 쓴다
     * (스펙 2026-11-03 §6.6). 화면용 {@code GET /api/tasks/{id}/db-changes}와 같은 모양이다.
     */
    @GetMapping("/tasks/{id}/db-changes")
    public List<DbChangeView> dbChanges(@PathVariable Long id) {
        return dbWriteService.list(id);
    }

    @PostMapping("/tasks/{id}/close-progress")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void closeProgress(@PathVariable Long id, @RequestBody @Valid CloseProgressRequest req) {
        workerService.recordCloseProgress(id, req);
    }

    @PostMapping("/tasks/{id}/deploy-log")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deployLog(@PathVariable Long id, @RequestBody @Valid DeployLogChunkRequest req) {
        workerService.appendDeployLog(id, req);
    }

    @GetMapping("/deployed-tasks")
    public List<DeployedTaskSummary> deployedTasks() {
        return workerService.listDeployReconcilable();
    }

    @GetMapping("/active-worktree-tasks")
    public List<ActiveWorktreeTaskSummary> activeWorktreeTasks() {
        return workerService.listWorktreeActive();
    }

    @PostMapping("/tasks/{id}/runtime-status")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void runtimeStatus(@PathVariable Long id, @RequestBody @Valid WorkerRuntimeStatusRequest req) {
        workerService.recordRuntimeStatus(id, req);
    }
}
