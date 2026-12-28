package com.hamonsoft.netismaker.entity;

import jakarta.persistence.*;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.hibernate.annotations.DynamicUpdate;

import java.time.OffsetDateTime;

/** 직접 작업을 보내는 PC와 그 토큰 — 토큰은 해시만 저장. */
@Entity
@Table(name = "work_record_device", schema = "com")
// 신호 기록이 그 사이의 폐기·재발급을 옛 값으로 되돌리지 않게 바뀐 칸만 쓴다
@DynamicUpdate
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class WorkRecordDevice {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "user_id", nullable = false, length = 20)
    private String userId;

    @Column(name = "pc_name", nullable = false, length = 100)
    private String pcName;

    @Column(name = "token_hash", nullable = false, length = 64, unique = true)
    @Setter
    private String tokenHash;

    @Column(name = "plugin_version", length = 40)
    @Setter
    private String pluginVersion;

    @Column(name = "last_signal_at")
    @Setter
    private OffsetDateTime lastSignalAt;

    @Column(name = "last_reject_reason", length = 40)
    @Setter
    private String lastRejectReason;

    @Column(name = "last_reject_at")
    @Setter
    private OffsetDateTime lastRejectAt;

    @Column(name = "revoked_at")
    @Setter
    private OffsetDateTime revokedAt;

    @Column(name = "created_at", nullable = false)
    private OffsetDateTime createdAt;

    public static WorkRecordDevice create(String userId, String pcName, String tokenHash, OffsetDateTime now) {
        WorkRecordDevice d = new WorkRecordDevice();
        d.userId = userId;
        d.pcName = pcName;
        d.tokenHash = tokenHash;
        d.createdAt = now;
        return d;
    }
}
