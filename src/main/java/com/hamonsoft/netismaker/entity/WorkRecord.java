package com.hamonsoft.netismaker.entity;

import jakarta.persistence.*;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.OffsetDateTime;

/** 직접 작업 카드의 기록 — com.task 행 하나에 하나(PK = task_id). */
@Entity
@Table(name = "work_record", schema = "com")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class WorkRecord {

    /** com.task.id — 직접 넣는 PK라 저장소 save()는 merge한다(돌려받은 객체를 쓸 것). */
    @Id
    @Column(name = "task_id")
    private Long taskId;

    @Column(name = "user_id", nullable = false, length = 20)
    private String userId;

    @Column(name = "repo_catalog_id")
    @Setter
    private Long repoCatalogId;

    @Column(name = "card_key", length = 300)
    @Setter
    private String cardKey;

    @Column(name = "base_at")
    @Setter
    private OffsetDateTime baseAt;

    @Column(name = "signal_at")
    @Setter
    private OffsetDateTime signalAt;

    @Enumerated(EnumType.STRING)
    @Column(name = "title_source", nullable = false, length = 10)
    @Setter
    private TitleSource titleSource;

    @Column(name = "plan_written_at")
    @Setter
    private OffsetDateTime planWrittenAt;

    @Column(name = "designed", nullable = false)
    @Setter
    private boolean designed;

    @Column(name = "stage_pinned", nullable = false)
    @Setter
    private boolean stagePinned;

    @Column(name = "hand_adjusted", nullable = false)
    @Setter
    private boolean handAdjusted;

    @Column(name = "mr_iid")
    @Setter
    private Integer mrIid;

    @Column(name = "mr_url", length = 500)
    @Setter
    private String mrUrl;

    @Enumerated(EnumType.STRING)
    @Column(name = "mr_state", length = 10)
    @Setter
    private MrState mrState;

    @Column(name = "mr_target", length = 255)
    @Setter
    private String mrTarget;

    @Column(name = "continued_from_task_id")
    @Setter
    private Long continuedFromTaskId;

    @Column(name = "merged_into_task_id")
    @Setter
    private Long mergedIntoTaskId;

    @Enumerated(EnumType.STRING)
    @Column(name = "removed_reason", length = 10)
    @Setter
    private RemovedReason removedReason;

    @Column(name = "last_signal_at", nullable = false)
    @Setter
    private OffsetDateTime lastSignalAt;

    @Column(name = "last_checked_at")
    @Setter
    private OffsetDateTime lastCheckedAt;

    @Column(name = "check_error", length = 40)
    @Setter
    private String checkError;

    @Column(name = "created_at", nullable = false)
    private OffsetDateTime createdAt;

    public static WorkRecord create(Long taskId, String userId, Long repoCatalogId,
                                    TitleSource titleSource, OffsetDateTime now) {
        WorkRecord r = new WorkRecord();
        r.taskId = taskId;
        r.userId = userId;
        r.repoCatalogId = repoCatalogId;
        r.titleSource = titleSource;
        r.lastSignalAt = now;
        r.createdAt = now;
        return r;
    }
}
