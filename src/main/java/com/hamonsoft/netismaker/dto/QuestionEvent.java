package com.hamonsoft.netismaker.dto;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.Map;

/**
 * SSE event:question 페이로드 — {seq, content[, surface]} JSON 객체.
 * 프론트(useInterviewStream)가 seq로 dedup(재연결 replay 중복 방지)하므로 bare 문자열이 아니라 객체로 전달.
 * surface = 질문 턴의 입력 폼(A2UI createSurface 메시지, 스펙 2026-12-03 §6). 폼이 없으면 키를 내지 않는다 —
 * 폼 기능이 꺼져 있을 때 와이어가 예전과 바이트 동일해야 한다.
 */
public record QuestionEvent(int seq, String content,
                            @JsonInclude(JsonInclude.Include.NON_NULL) Map<String, Object> surface) {

    /** 폼 없는 이벤트 — note·기존 호출처 호환. */
    public QuestionEvent(int seq, String content) {
        this(seq, content, null);
    }
}
