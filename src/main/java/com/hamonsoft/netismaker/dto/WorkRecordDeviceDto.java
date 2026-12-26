package com.hamonsoft.netismaker.dto;

import java.time.OffsetDateTime;

public final class WorkRecordDeviceDto {

    private WorkRecordDeviceDto() {}

    public record IssueRequest(String pcName) {}

    /** 토큰 평문이 나가는 곳은 발급 응답 하나뿐. */
    public record Issued(long id, String pcName, String token) {
        @Override
        public String toString() {
            return "Issued[id=" + id + ", pcName=" + pcName + ", token=***]";
        }
    }

    public record View(long id, String userId, String pcName, String pluginVersion, OffsetDateTime lastSignalAt,
                       String lastRejectReason, OffsetDateTime lastRejectAt, boolean revoked,
                       OffsetDateTime createdAt) {}
}
