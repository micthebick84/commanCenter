package com.hamonsoft.netismaker.dto;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;

import java.io.IOException;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 워커가 보고하는 질문 턴. kind: question | design | gate | note.
 * contextTokens/contextWindow는 스펙 2026-09-05 §4.2 — 구버전 러너는 안 보내므로 null 허용.
 * refStates는 스펙 2026-10-22 §4.5 — 이번 턴에 참조 repo를 준비한 결과. 구버전 러너·참조 없는 질문은 null이나 [].
 * surface는 스펙 2026-12-03 §6 — 간단 인터뷰 질문 턴의 입력 폼. 구버전 러너·폼 없는 질문은 null.
 */
public record WorkerQuestionRequest(
        String content,
        String claudeSessionId,
        String kind,
        BigDecimal costUsd,
        Long inputTokens,
        Long outputTokens,
        Long cacheCreationTokens,
        Long cacheReadTokens,
        /** 마지막 최상위 assistant 메시지의 input+cache_creation+cache_read. null = 미보고. */
        Long contextTokens,
        /** 주 모델의 컨텍스트 창 크기. null = 미보고. */
        Long contextWindow,
        /** 참조 repo 준비 결과 (스펙 2026-10-22 §4.5). null/빈 목록이면 세션의 참조를 바꾸지 않는다. */
        List<RefState> refStates,
        /** 답변과 함께 보고한 대화 중 제안 (스펙 2026-11-22 §6.2). 구버전 러너·제안 없는 답변은 null. 저장 전에 API가 정규화한다. */
        List<Suggestion> suggestions,
        /**
         * 질문 턴의 입력 폼 — A2UI createSurface 메시지 하나 (스펙 2026-12-03 §6). 구버전 러너·폼 없는 질문은 null.
         * JSON 객체가 아니면 null로 읽는다(보고 전체가 400이 되어 질문 턴을 잃지 않게). 저장 전에 TurnSurfaceGuard가 상한을 확인한다.
         */
        @JsonDeserialize(using = ObjectOrNullDeserializer.class)
        Map<String, Object> surface
) {
    /**
     * refStates 도입 전 10개 인자 생성자 — 구버전 러너·기존 호출부 호환.
     * Jackson은 레코드의 정규 생성자(13개)를 쓰므로 역직렬화와 무관하다(WorkerQuestionRequestJsonTest).
     */
    public WorkerQuestionRequest(String content, String claudeSessionId, String kind, BigDecimal costUsd,
                                 Long inputTokens, Long outputTokens, Long cacheCreationTokens,
                                 Long cacheReadTokens, Long contextTokens, Long contextWindow) {
        this(content, claudeSessionId, kind, costUsd, inputTokens, outputTokens, cacheCreationTokens,
                cacheReadTokens, contextTokens, contextWindow, null, null, null);
    }

    /** suggestions 도입 전 11개 인자 생성자 — 기존 호출부 호환. */
    public WorkerQuestionRequest(String content, String claudeSessionId, String kind, BigDecimal costUsd,
                                 Long inputTokens, Long outputTokens, Long cacheCreationTokens,
                                 Long cacheReadTokens, Long contextTokens, Long contextWindow,
                                 List<RefState> refStates) {
        this(content, claudeSessionId, kind, costUsd, inputTokens, outputTokens, cacheCreationTokens,
                cacheReadTokens, contextTokens, contextWindow, refStates, null, null);
    }

    /** surface 도입 전 12개 인자 생성자 — 기존 호출부 호환. */
    public WorkerQuestionRequest(String content, String claudeSessionId, String kind, BigDecimal costUsd,
                                 Long inputTokens, Long outputTokens, Long cacheCreationTokens,
                                 Long cacheReadTokens, Long contextTokens, Long contextWindow,
                                 List<RefState> refStates, List<Suggestion> suggestions) {
        this(content, claudeSessionId, kind, costUsd, inputTokens, outputTokens, cacheCreationTokens,
                cacheReadTokens, contextTokens, contextWindow, refStates, suggestions, null);
    }

    /** JSON 객체는 맵으로, 객체가 아닌 값(문자열·배열·숫자·불리언)은 읽지 않고 null로 — 다른 필드의 바인딩은 그대로 간다. */
    public static final class ObjectOrNullDeserializer extends JsonDeserializer<Map<String, Object>> {
        @Override
        public Map<String, Object> deserialize(JsonParser p, DeserializationContext ctxt) throws IOException {
            if (p.currentToken() != JsonToken.START_OBJECT) {
                p.skipChildren();
                return null;
            }
            return ctxt.readValue(p, ctxt.getTypeFactory().constructMapType(LinkedHashMap.class, String.class, Object.class));
        }
    }

    /**
     * 참조 repo 하나의 준비 결과 (스펙 2026-10-22 §4.5) — 세션의 현재 ref_repos에서 catalogId+branch가 같은 원소에만 반영한다.
     * sha = 이번 턴에 확인한 HEAD 커밋(성공), error = 자격증명을 가린 실패 사유(실패). error가 있으면 sha는 무시한다.
     */
    public record RefState(Long catalogId, String branch, String sha, String error) {}

    /** Claude가 남긴 제안 하나. kind = DB | REF_REPO. 믿지 않고 QuestionSuggestService.record가 후보와 대조해 거른다. */
    public record Suggestion(String kind, Long dbConnectionId, Long repoCatalogId, String reason, List<String> targets) {}
}
