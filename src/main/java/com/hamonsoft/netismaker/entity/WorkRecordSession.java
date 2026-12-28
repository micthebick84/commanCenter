package com.hamonsoft.netismaker.entity;

import jakarta.persistence.*;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.Map;

/** Claude Code 세션 하나 — 지금 붙은 카드와 활동. */
@Entity
@Table(name = "work_record_session", schema = "com")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class WorkRecordSession {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "device_id", nullable = false)
    private Long deviceId;

    @Column(name = "session_id", nullable = false, length = 64)
    private String sessionId;

    @Column(name = "task_id")
    @Setter
    private Long taskId;

    @Column(name = "seq", nullable = false)
    @Setter
    private long seq;

    @Enumerated(EnumType.STRING)
    @Column(name = "activity", length = 10)
    @Setter
    private WorkActivity activity;

    @Column(name = "activity_at")
    @Setter
    private OffsetDateTime activityAt;

    /** 신호 종류 → 마지막으로 처리한 시각(epoch ms). */
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "handled", nullable = false, columnDefinition = "jsonb")
    @Setter
    private Map<String, Long> handled = new HashMap<>();

    @Column(name = "removed_at")
    @Setter
    private OffsetDateTime removedAt;

    @Column(name = "removed_catalog_id")
    @Setter
    private Long removedCatalogId;

    @Column(name = "removed_lifted_at")
    @Setter
    private OffsetDateTime removedLiftedAt;

    @Column(name = "removed_task_id")
    @Setter
    private Long removedTaskId;

    public static WorkRecordSession create(Long deviceId, String sessionId, long seq) {
        WorkRecordSession s = new WorkRecordSession();
        s.deviceId = deviceId;
        s.sessionId = sessionId;
        s.seq = seq;
        return s;
    }
}
