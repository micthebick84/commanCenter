package com.hamonsoft.netismaker.entity;

/** 직접 작업 카드 제목의 출처. 선언 순서가 우선순위다 — 뒤가 앞을 덮는다. */
public enum TitleSource {
    FALLBACK, COMMIT, DOC, MR, TOOL, HUMAN
}
