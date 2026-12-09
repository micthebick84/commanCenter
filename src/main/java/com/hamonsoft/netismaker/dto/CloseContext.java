package com.hamonsoft.netismaker.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.hamonsoft.netismaker.entity.CloseStep;
import com.hamonsoft.netismaker.entity.RepoCatalogEntry;
import com.hamonsoft.netismaker.entity.Task;
import com.hamonsoft.netismaker.entity.TaskAnalysis;
import com.hamonsoft.netismaker.entity.TaskStageUsage;
import com.hamonsoft.netismaker.entity.TaskStatusHistory;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;

/**
 * 종료 노트 재료 (스펙 2026-10-13 §4 ③). 워커는 이것만으로 노트 프롬프트를 만든다 — DB를 직접 읽지 않는다.
 * 긴 본문은 여기서 자른다(프롬프트 크기 상한 겸 claim 응답 크기 상한).
 */
public record CloseContext(
        String planMarkdown,
        String analysisMarkdown,
        /** implementation_log의 끝부분(결과 요약이 보통 끝에 있다). */
        String implementationTail,
        String mergeCommitSha,
        String deployUrl,
        OffsetDateTime deployedAt,
        List<HistoryLine> history,
        List<UsageLine> usage,
        /** 보관한 산출물 이름·크기(재시도에서 이미 올렸을 때 노트에 쓴다). 없으면 null. */
        String artifactName,
        Long artifactSizeBytes,
        /** 관리자가 '산출물 없이 마무리'를 눌렀다 — 노트에 '없음'을 쓴다. */
        boolean artifactSkipped,
        /** 작업 화면 주소({APP_PUBLIC_BASE_URL}/tasks/{id}). 설정이 비면 null. */
        String taskUrl,
        /** 노트 폴더 결정 재료 (스펙 2026-10-28 close-note-folder §5) — 작업의 레포 별칭 스냅샷. */
        String repoAlias,
        /** 카탈로그 설명. 카탈로그가 없으면 null. */
        String repoDescription,
        /** 카탈로그의 노트 폴더. 비었거나 카탈로그가 없으면 null — 워커가 정한다. */
        String noteFolder,
        /**
         * 공용 레포 표시(스펙 2026-12-09 close-note-folder-per-task) — true면 워커가 카탈로그 노트 폴더를 앞세우지 않고
         * 작업 제목·설명·계획을 보고 폴더를 고른다(카탈로그 값은 대체값, 카탈로그에 기록하지 않는다). 구버전 워커는 이 칸을 모른다.
         * 꺼짐(false)이면 키를 내보내지 않는다 — 표시를 안 켠 레포의 claim 응답은 예전과 바이트까지 같다.
         */
        @JsonInclude(JsonInclude.Include.NON_DEFAULT) boolean noteFolderPerTask
) {
    /** 공용 레포 표시 도입 전 15개 인자 — 기존 테스트 호환. */
    public CloseContext(String planMarkdown, String analysisMarkdown, String implementationTail, String mergeCommitSha,
                        String deployUrl, OffsetDateTime deployedAt, List<HistoryLine> history, List<UsageLine> usage,
                        String artifactName, Long artifactSizeBytes, boolean artifactSkipped, String taskUrl,
                        String repoAlias, String repoDescription, String noteFolder) {
        this(planMarkdown, analysisMarkdown, implementationTail, mergeCommitSha, deployUrl, deployedAt, history, usage,
                artifactName, artifactSizeBytes, artifactSkipped, taskUrl, repoAlias, repoDescription, noteFolder, false);
    }

    /** 노트 폴더 재료 도입 전 12개 인자 — 기존 테스트 호환. */
    public CloseContext(String planMarkdown, String analysisMarkdown, String implementationTail, String mergeCommitSha,
                        String deployUrl, OffsetDateTime deployedAt, List<HistoryLine> history, List<UsageLine> usage,
                        String artifactName, Long artifactSizeBytes, boolean artifactSkipped, String taskUrl) {
        this(planMarkdown, analysisMarkdown, implementationTail, mergeCommitSha, deployUrl, deployedAt, history, usage,
                artifactName, artifactSizeBytes, artifactSkipped, taskUrl, null, null, null);
    }

    /** 산출물 필드 도입 전 8개 인자 생성자 — 기존 테스트 호환. */
    public CloseContext(String planMarkdown, String analysisMarkdown, String implementationTail, String mergeCommitSha,
                        String deployUrl, OffsetDateTime deployedAt, List<HistoryLine> history, List<UsageLine> usage) {
        this(planMarkdown, analysisMarkdown, implementationTail, mergeCommitSha, deployUrl, deployedAt, history, usage,
                null, null, false, null, null, null, null);
    }

    static final int PLAN_MAX = 12_000;
    static final int ANALYSIS_MAX = 8_000;
    static final int IMPL_TAIL_MAX = 8_000;

    /** 상태 이력 한 줄 — from/to는 DB 값(한글 상태명), 시간순(오래된 것 먼저). */
    public record HistoryLine(OffsetDateTime at, String from, String to, String actor, String reason) {}

    /** 단계별 사용량 한 줄. */
    public record UsageLine(String stage, BigDecimal costUsd, long inputTokens, long outputTokens) {}

    /** @param historyOldestFirst 시간순(오래된 것 먼저) */
    public static CloseContext of(Task t, String planMarkdown, TaskAnalysis a,
                                  List<TaskStatusHistory> historyOldestFirst, List<TaskStageUsage> usage) {
        return of(t, planMarkdown, a, historyOldestFirst, usage, null);
    }

    /** @param taskUrl 노트의 내려받기 안내에 쓰는 작업 화면 주소(설정이 비면 null) */
    public static CloseContext of(Task t, String planMarkdown, TaskAnalysis a,
                                  List<TaskStatusHistory> historyOldestFirst, List<TaskStageUsage> usage,
                                  String taskUrl) {
        return of(t, planMarkdown, a, historyOldestFirst, usage, taskUrl, null);
    }

    /** @param catalog 작업의 레포 카탈로그(노트 폴더·설명). 없으면 null */
    public static CloseContext of(Task t, String planMarkdown, TaskAnalysis a,
                                  List<TaskStatusHistory> historyOldestFirst, List<TaskStageUsage> usage,
                                  String taskUrl, RepoCatalogEntry catalog) {
        return new CloseContext(
                head(planMarkdown, PLAN_MAX),
                a == null ? null : head(a.getMarkdownResult(), ANALYSIS_MAX),
                tail(t.getImplementationLog(), IMPL_TAIL_MAX),
                t.getMergeCommitSha(),
                t.getDeployUrl(),
                t.getDeployedAt(),
                historyOldestFirst.stream().map(h -> new HistoryLine(h.getAt(), h.getFromStatus(), h.getToStatus(),
                        h.getActorId() == null ? h.getActorType() : h.getActorId(), h.getReason())).toList(),
                usage.stream().map(u -> new UsageLine(u.getStage(), u.getCostUsd(),
                        u.getInputTokens(), u.getOutputTokens())).toList(),
                t.getArtifactName(),
                t.getArtifactSize(),
                CloseStep.ARTIFACT_SKIPPED.equals(t.getCloseArtifactMode()),
                taskUrl,
                t.getRepoAlias(),
                catalog == null ? null : catalog.getDescription(),
                catalog == null ? null : catalog.getNoteFolder(),
                catalog != null && catalog.isNoteFolderPerTask());
    }

    static String head(String s, int max) {
        if (s == null) return null;
        if (s.length() <= max) return s;
        int end = max;
        if (Character.isHighSurrogate(s.charAt(end - 1))) end--; // 서로게이트 쌍 한가운데서 자르지 않는다
        return s.substring(0, end) + "\n…(이하 생략)";
    }

    static String tail(String s, int max) {
        if (s == null) return null;
        if (s.length() <= max) return s;
        int from = s.length() - max;
        if (Character.isLowSurrogate(s.charAt(from))) from++;
        return "(앞부분 생략)…\n" + s.substring(from);
    }
}
