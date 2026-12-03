package com.hamonsoft.netismaker.entity;

import jakarta.persistence.*;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.OffsetDateTime;
import java.util.Map;

/**
 * 인터뷰 Q&A 추가전용 로그 (com.task_status_history 미러).
 * role: assistant | user | system,  kind: question | answer | design | gate | note.
 */
@Entity
@Table(name = "interview_turn", schema = "com")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class InterviewTurn {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "session_id", nullable = false)
    private Long sessionId;

    @Column(nullable = false)
    private int seq;

    @Column(nullable = false, length = 20)
    private String role;

    @Column(nullable = false, length = 20)
    private String kind;

    @Column(nullable = false, columnDefinition = "TEXT")
    private String content;

    /** user answer가 응답하는 question 턴의 seq. idempotency 키 + UI 스레딩. 그 외 턴은 null. */
    @Column(name = "reply_to_seq")
    private Integer replyToSeq;

    /**
     * 질문 턴의 입력 폼 — A2UI createSurface 메시지 하나(스펙 2026-12-03 §6). 폼 없는 턴·기존 행은 null.
     * 저장 전에 {@code TurnSurfaceGuard}가 상한을 확인한다. 질문·선택지 글뿐이고 접속정보·비밀은 없다.
     */
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "surface", columnDefinition = "jsonb")
    private Map<String, Object> surface;

    @Column(name = "created_at", nullable = false)
    private OffsetDateTime createdAt;

    public static InterviewTurn of(Long sessionId, int seq, String role, String kind,
                                   String content, Integer replyToSeq) {
        InterviewTurn t = new InterviewTurn();
        t.sessionId = sessionId;
        t.seq = seq;
        t.role = role;
        t.kind = kind;
        t.content = content;
        t.replyToSeq = replyToSeq;
        t.createdAt = OffsetDateTime.now();
        return t;
    }

    /** 방금 만든 턴에 폼을 붙여 돌려준다(체이닝용, 같은 인스턴스) — 저장 전에만 부른다. null이면 폼 없음. */
    public InterviewTurn withSurface(Map<String, Object> surface) {
        this.surface = surface;
        return this;
    }
}
