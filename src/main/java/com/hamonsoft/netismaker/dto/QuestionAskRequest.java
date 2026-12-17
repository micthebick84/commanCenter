package com.hamonsoft.netismaker.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;

import java.util.List;

/**
 * 추가 질문(POST /api/questions/{id}/ask). answer/replyToSeq는 AnswerRequest와 같은 의미
 * (replyToSeq = idempotency 키). model/effort는 선택 — 값이 있으면 ModelEffortPolicy로 조합을 검증한 뒤
 * 세션 값을 갱신해 <b>다음 claim(턴)부터</b> 적용된다(대화 중 모델·effort 변경, 스펙 2026-09-05 §2 개정).
 * null/blank는 "현재 값 유지" — 등록 시와 달리 기본값으로 되돌리지 않는다.
 *
 * mcpCatalogIds(스펙 2026-09-13 §5.1): 대화 중 MCP 변경. <b>null = 유지, 빈 리스트 = 전부 해제</b> —
 * 문자열의 blank=유지 규칙과 비대칭이니 주의. 현재 선택과 집합이 같으면 검증 없는 no-op.
 * dbConnectionIds(스펙 2026-10-02 §5.3): mcpCatalogIds와 같은 null/빈 리스트 규칙.
 * refRepos(스펙 2026-10-22 §4.2): 같은 null/빈 리스트 규칙 — null = 유지, 빈 리스트 = 전부 해제, 현재와 같은
 * (카탈로그 id + 브랜치) 집합이면 검증 없는 no-op.
 */
public record QuestionAskRequest(
        @NotBlank String answer,
        Integer replyToSeq,
        String model,
        String effort,
        List<Long> mcpCatalogIds,
        /** 대화 중 DB 연결 변경 (스펙 2026-10-02 §5.3) — mcpCatalogIds와 같은 규칙: null = 유지, 빈 리스트 = 전부 해제. */
        List<Long> dbConnectionIds,
        /**
         * 대화 중 참조 repo 변경 (스펙 2026-10-22 §4.2) — mcpCatalogIds와 같은 규칙: null = 유지, 빈 리스트 = 전부 해제.
         * @Valid가 있어야 원소의 @Size(branch 255자)가 적용된다.
         */
        @Valid
        List<RefRepoInput> refRepos,
        /**
         * 이번 질문과 함께 받아들이는 제안 id (스펙 2026-11-22 §6.3). null/빈 목록 = 받아들이는 것 없음 - 남은 PENDING 제안은
         * 지나감(SUPERSEDED)이 된다. 붙이는 것은 위 dbConnectionIds·refRepos이고, 이 칸은 제안 기록용이다.
         */
        List<Long> acceptSuggestionIds,
        /** 대화 중 배포 작업 변경 — mcpCatalogIds와 같은 규칙: null = 유지, 빈 리스트 = 전부 해제, 최대 2개. 검증은 세션 요청자 기준. */
        List<Long> deployTaskIds
) {
    /** 배포 작업 변경 없이 — 기존 호출처/테스트 호환. */
    public QuestionAskRequest(String answer, Integer replyToSeq, String model, String effort,
                              List<Long> mcpCatalogIds, List<Long> dbConnectionIds, List<RefRepoInput> refRepos,
                              List<Long> acceptSuggestionIds) {
        this(answer, replyToSeq, model, effort, mcpCatalogIds, dbConnectionIds, refRepos, acceptSuggestionIds, null);
    }

    /** 제안 받아들임 없이 — 기존 호출처/테스트 호환. */
    public QuestionAskRequest(String answer, Integer replyToSeq, String model, String effort,
                              List<Long> mcpCatalogIds, List<Long> dbConnectionIds, List<RefRepoInput> refRepos) {
        this(answer, replyToSeq, model, effort, mcpCatalogIds, dbConnectionIds, refRepos, null, null);
    }

    /** MCP 변경 없이(유지) 답변만 — 기존 호출처/테스트 호환. */
    public QuestionAskRequest(String answer, Integer replyToSeq, String model, String effort) {
        this(answer, replyToSeq, model, effort, null, null, null);
    }

    /** DB·참조 변경 없이 — 기존 호출처/테스트 호환. */
    public QuestionAskRequest(String answer, Integer replyToSeq, String model, String effort, List<Long> mcpCatalogIds) {
        this(answer, replyToSeq, model, effort, mcpCatalogIds, null, null);
    }

    /** 참조 변경 없이 — 기존 호출처/테스트 호환. */
    public QuestionAskRequest(String answer, Integer replyToSeq, String model, String effort,
                              List<Long> mcpCatalogIds, List<Long> dbConnectionIds) {
        this(answer, replyToSeq, model, effort, mcpCatalogIds, dbConnectionIds, null);
    }

    /** 상태 전이(InterviewService.submitAnswer)에는 답변 부분만 넘긴다. */
    public AnswerRequest toAnswerRequest() {
        return new AnswerRequest(answer, replyToSeq);
    }
}
