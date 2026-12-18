package com.hamonsoft.netismaker.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.hamonsoft.netismaker.entity.InterviewPlan;
import com.hamonsoft.netismaker.entity.InterviewSession;
import com.hamonsoft.netismaker.entity.InterviewTurn;
import com.hamonsoft.netismaker.entity.RefRepo;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

/** 인터뷰 세션 상세 뷰 (status + turns + plan). status는 한글 dbValue로 노출(프론트 표시용). */
public record InterviewResponse(
        Long id,
        String githubRepo,
        String githubBranch,
        String title,
        String description,
        String status,        // 한글 dbValue (사용자 표시). SSE status 이벤트는 영문 enum name 사용.
        String statusName,     // 영문 enum name (InterviewStatus.name()). 프론트 로직/하이드레이션용.
        String currentPhase,
        String workDir,
        Long taskId,
        String model,
        String effort,
        List<TurnView> turns,
        PlanView plan,
        OffsetDateTime createdAt,
        OffsetDateTime updatedAt,
        /** 'INTERVIEW' | 'QUESTION' — 프론트가 질문 세션 UI 분기에 사용. */
        String kind,
        /** 세션 누적 SHADOW 비용(상세 헤더 칩). */
        BigDecimal totalCostUsd,
        /** 마지막 턴 컨텍스트 토큰 / 창 크기 (스펙 2026-09-05 §4.2). null = 미보고 → 프론트는 칩 숨김. */
        Long contextTokens,
        Long contextWindow,
        /** 선택한 MCP 카탈로그 id — 대화 페이지 McpPicker 시딩 (스펙 2026-09-13 §5.1). 항상 non-null. */
        List<Long> mcpCatalogIds,
        /** 등록 시(킥오프) 첨부 — turn_seq null. 항상 non-null. 절대경로·추출경로는 내보내지 않는다. */
        List<AttachmentView> attachments,
        /** 세션의 레포 카탈로그 id — 대화 화면이 DB 접속정보 목록을 조회하는 키 (스펙 2026-10-02 §5.3). 구버전 세션은 null. */
        Long repoCatalogId,
        /** 선택한 DB 접속정보 id. 항상 non-null. */
        List<Long> dbConnectionIds,
        /** 칩 표시용 {id,name,dbType} — 현재 행 기준. QuestionService.get이 withDbConnections로 채운다. 항상 non-null. */
        List<DbConnectionDto.Chip> dbConnections,
        /** 읽기 전용 참조 repo 칩 (스펙 2026-10-22 §4.3) — 세션에 박제된 순서 그대로. 항상 non-null(없으면 []). */
        List<RefRepoView> refRepos,
        /**
         * 인터뷰 방식 — false면 간단 인터뷰(superpowers 끔). 인터뷰 패널이 이 값으로 칩과 PLAN_READY 입력창을 가른다
         * (설계 2026-11-03-interview-superpowers-toggle §4·§6). 질문 세션은 보지 않는다(기본 켬).
         */
        Boolean superpowersEnabled,
        /**
         * 인터뷰 목업 요약 (스펙 2026-11-03 §5) — 버린 것 제외, n 순, html 없음(본문은 단건 조회로만). 패널이 스트림이 늦거나 끊겨도
         * 목록·확정 체크 목록을 채우는 스냅샷이다. 질문 세션과 목업 서비스가 없는 구성은 []. 항상 non-null.
         */
        List<InterviewMockupSummary> mockups,
        /** 대화 중 제안 (스펙 2026-11-22 §6.2) — id 순. QuestionController가 응답 직전에 withSuggestions로 붙인다(조회 트랜잭션 밖). 항상 non-null. */
        List<SuggestionView> suggestions,
        /** 붙인 배포 작업 id(질문 세션, 선택 순서). 항상 non-null. */
        List<Long> deployTaskIds,
        /** 배포 작업 칩 — 현재 행 기준. QuestionService.get이 withDeployTasks로 채운다. 항상 non-null. */
        List<DeployTaskView> deployTasks
) {
    public InterviewResponse {
        mcpCatalogIds = mcpCatalogIds == null ? List.of() : List.copyOf(mcpCatalogIds);
        attachments = attachments == null ? List.of() : List.copyOf(attachments);
        // jsonb 역직렬화가 List<Long> 안에 Integer를 담아 오므로 Number로 정규화 (List<?>로 받아야 Long 캐스트가 안 터진다)
        dbConnectionIds = dbConnectionIds == null ? List.of() : ((List<?>) dbConnectionIds).stream()
                .map(o -> ((Number) o).longValue()).toList();
        dbConnections = dbConnections == null ? List.of() : List.copyOf(dbConnections);
        refRepos = refRepos == null ? List.of() : List.copyOf(refRepos);
        mockups = mockups == null ? List.of() : List.copyOf(mockups);
        suggestions = suggestions == null ? List.of() : List.copyOf(suggestions);
        deployTaskIds = deployTaskIds == null ? List.of() : ((List<?>) deployTaskIds).stream()
                .map(o -> ((Number) o).longValue()).toList();
        deployTasks = deployTasks == null ? List.of() : List.copyOf(deployTasks);
    }

    /** 칩만 바꾼 사본 (QuestionService.get이 DbConnectionService.chipsFor 결과로 채운다). */
    public InterviewResponse withDbConnections(List<DbConnectionDto.Chip> chips) {
        return new InterviewResponse(id, githubRepo, githubBranch, title, description, status, statusName, currentPhase,
                workDir, taskId, model, effort, turns, plan, createdAt, updatedAt, kind, totalCostUsd, contextTokens,
                contextWindow, mcpCatalogIds, attachments, repoCatalogId, dbConnectionIds, chips, refRepos,
                superpowersEnabled, mockups, suggestions, deployTaskIds, deployTasks);
    }

    /** 배포 작업 칩만 바꾼 사본 (QuestionService.get이 QuestionDeployTaskService.chipsFor 결과로 채운다). */
    public InterviewResponse withDeployTasks(List<DeployTaskView> chips) {
        return new InterviewResponse(id, githubRepo, githubBranch, title, description, status, statusName, currentPhase,
                workDir, taskId, model, effort, turns, plan, createdAt, updatedAt, kind, totalCostUsd, contextTokens,
                contextWindow, mcpCatalogIds, attachments, repoCatalogId, dbConnectionIds, dbConnections, refRepos,
                superpowersEnabled, mockups, suggestions, deployTaskIds, chips);
    }

    /** 목업 요약만 바꾼 사본 (InterviewService.getResponse가 INTERVIEW 세션에 채운다). withDbConnections가 그대로 실어 나른다. */
    public InterviewResponse withMockups(List<InterviewMockupSummary> mockups) {
        return new InterviewResponse(id, githubRepo, githubBranch, title, description, status, statusName, currentPhase,
                workDir, taskId, model, effort, turns, plan, createdAt, updatedAt, kind, totalCostUsd, contextTokens,
                contextWindow, mcpCatalogIds, attachments, repoCatalogId, dbConnectionIds, dbConnections, refRepos,
                superpowersEnabled, mockups, suggestions, deployTaskIds, deployTasks);
    }

    /** 제안 뷰만 바꾼 사본 (QuestionController가 붙인다 — QuestionService.get은 제안을 건드리지 않는다). */
    public InterviewResponse withSuggestions(List<SuggestionView> suggestions) {
        return new InterviewResponse(id, githubRepo, githubBranch, title, description, status, statusName, currentPhase,
                workDir, taskId, model, effort, turns, plan, createdAt, updatedAt, kind, totalCostUsd, contextTokens,
                contextWindow, mcpCatalogIds, attachments, repoCatalogId, dbConnectionIds, dbConnections, refRepos,
                superpowersEnabled, mockups, suggestions, deployTaskIds, deployTasks);
    }

    /**
     * attachments = 이 턴(user answer)에 첨부된 파일. 항상 non-null.
     * surface = 질문 턴의 입력 폼(A2UI createSurface 메시지, 스펙 2026-12-03 §6). 폼 없는 턴은 null이고 JSON에서 키를 내지 않는다 —
     * 다른 칸(replyToSeq 등)은 그대로 null을 싣는다. 맵은 복사하지 않는다(값에 null이 있어도 안전).
     */
    public record TurnView(int seq, String role, String kind, String content,
                           Integer replyToSeq, OffsetDateTime createdAt, List<AttachmentView> attachments,
                           @JsonInclude(JsonInclude.Include.NON_NULL) Map<String, Object> surface) {
        public TurnView {
            attachments = attachments == null ? List.of() : List.copyOf(attachments);
        }

        /** 폼 없는 턴 — surface 도입 전 7개 인자 호출처 호환. */
        public TurnView(int seq, String role, String kind, String content,
                        Integer replyToSeq, OffsetDateTime createdAt, List<AttachmentView> attachments) {
            this(seq, role, kind, content, replyToSeq, createdAt, attachments, null);
        }

        /** 첨부·폼 없는 턴 — 기존 호출처 호환. */
        public TurnView(int seq, String role, String kind, String content,
                        Integer replyToSeq, OffsetDateTime createdAt) {
            this(seq, role, kind, content, replyToSeq, createdAt, List.of(), null);
        }
    }

    public record PlanView(String designMarkdown, String planMarkdown, String planJson,
                           Long durationMs, OffsetDateTime completedAt) {}

    /**
     * 브라우저용 첨부 메타 — 경로 없음(다운로드는 GET /api/questions/{id}/attachments/{attId}).
     * expired = 종료된 질문의 첨부를 정리 잡이 보존 기간 뒤 지웠다(다운로드하면 410) — 화면은 칩을 비활성으로 그린다.
     */
    public record AttachmentView(long id, String fileName, String contentType, long sizeBytes, boolean expired) {
        public AttachmentView(long id, String fileName, String contentType, long sizeBytes) {
            this(id, fileName, contentType, sizeBytes, false);
        }
    }

    /**
     * 참조 repo 칩 한 개 (스펙 2026-10-22 §4.3) — 화면에 필요한 것만 싣는다(path·gitUrl은 내보내지 않는다).
     * sha = 처음 받아 고정한 커밋(없으면 null = 아직 안 받음), fetchedAt = 그 시각(ISO-8601),
     * error = 마지막 준비 실패 사유(자격증명을 가린 문구, 없으면 null).
     */
    public record RefRepoView(Long catalogId, String alias, String branch, String sha, String fetchedAt, String error) {
        static RefRepoView of(RefRepo r) {
            return new RefRepoView(r.catalogId(), r.alias(), r.branch(), r.sha(), r.fetchedAt(), r.error());
        }
    }

    /** 레거시 3-arg — 첨부/MCP id 없음 (INTERVIEW 세션 형태). */
    public static InterviewResponse of(InterviewSession s, List<InterviewTurn> turns, InterviewPlan plan) {
        return of(s, turns, plan, List.of(), Map.of());
    }

    public static InterviewResponse of(InterviewSession s, List<InterviewTurn> turns, InterviewPlan plan,
                                       List<AttachmentView> attachments,
                                       Map<Integer, List<AttachmentView>> turnAttachments) {
        Map<Integer, List<AttachmentView>> byTurn = turnAttachments == null ? Map.of() : turnAttachments;
        List<TurnView> tvs = turns.stream()
                .map(t -> new TurnView(t.getSeq(), t.getRole(), t.getKind(), t.getContent(),
                        t.getReplyToSeq(), t.getCreatedAt(), byTurn.get(t.getSeq()), t.getSurface()))
                .toList();
        PlanView pv = plan == null ? null : new PlanView(
                plan.getDesignMarkdown(), plan.getPlanMarkdown(), plan.getPlanJson(),
                plan.getDurationMs(), plan.getCompletedAt());
        return new InterviewResponse(
                s.getId(), s.getGithubRepo(), s.getGithubBranch(), s.getTitle(), s.getDescription(),
                s.getStatus().dbValue(), s.getStatus().name(), s.getCurrentPhase(), s.getWorkDir(), s.getTaskId(),
                s.getModel(), s.getEffort(), tvs, pv, s.getCreatedAt(), s.getUpdatedAt(),
                s.getKind().name(), s.getTotalCostUsd(), s.getContextTokens(), s.getContextWindow(),
                s.getMcpCatalogIds(), attachments,
                s.getRepoCatalogId(), s.getDbConnectionIds(), List.of(), refViews(s), s.isSuperpowersEnabled(), List.of(), List.of(),
                s.getDeployTaskIds(), List.of());
    }

    /** 세션의 참조 repo → 칩 뷰. 세션 쪽 값이 null이어도 []. */
    private static List<RefRepoView> refViews(InterviewSession s) {
        List<RefRepo> refs = s.getRefRepos();
        return refs == null ? List.of() : refs.stream().map(RefRepoView::of).toList();
    }
}
