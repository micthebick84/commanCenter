package com.hamonsoft.netismaker.entity;

import jakarta.persistence.*;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.OffsetDateTime;

/** 직접 작업의 줄 — PC·체크아웃·브랜치 하나에서 본 진행. */
@Entity
@Table(name = "work_record_line", schema = "com")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class WorkRecordLine {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "task_id", nullable = false)
    @Setter
    private Long taskId;

    @Column(name = "device_id", nullable = false)
    private Long deviceId;

    @Column(name = "checkout_id", nullable = false, length = 64)
    private String checkoutId;

    @Column(name = "branch", nullable = false, length = 255)
    private String branch;

    @Column(name = "seq", nullable = false)
    @Setter
    private long seq;

    @Column(name = "base_at")
    @Setter
    private OffsetDateTime baseAt;

    @Column(name = "steps_base_at")
    @Setter
    private OffsetDateTime stepsBaseAt;

    @Column(name = "session_id", length = 64)
    @Setter
    private String sessionId;

    @Column(name = "edited_at")
    @Setter
    private OffsetDateTime editedAt;

    @Column(name = "dirty", nullable = false)
    @Setter
    private boolean dirty;

    @Column(name = "own_sha", length = 40)
    @Setter
    private String ownSha;

    @Column(name = "own_at")
    @Setter
    private OffsetDateTime ownAt;

    @Column(name = "own_title", length = 400)
    @Setter
    private String ownTitle;

    @Column(name = "steps_done")
    @Setter
    private Integer stepsDone;

    @Column(name = "steps_total")
    @Setter
    private Integer stepsTotal;

    @Column(name = "steps_at")
    @Setter
    private OffsetDateTime stepsAt;

    @Column(name = "landed_at")
    @Setter
    private OffsetDateTime landedAt;

    @Column(name = "landed_branch", length = 255)
    @Setter
    private String landedBranch;

    public static WorkRecordLine create(Long taskId, Long deviceId, String checkoutId, String branch, long seq) {
        WorkRecordLine l = new WorkRecordLine();
        l.taskId = taskId;
        l.deviceId = deviceId;
        l.checkoutId = checkoutId;
        l.branch = branch;
        l.seq = seq;
        return l;
    }
}
