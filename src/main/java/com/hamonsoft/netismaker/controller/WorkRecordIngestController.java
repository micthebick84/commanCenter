package com.hamonsoft.netismaker.controller;

import com.hamonsoft.netismaker.service.TaskException;
import com.hamonsoft.netismaker.workrecord.DevicePrincipal;
import com.hamonsoft.netismaker.workrecord.SnapshotIngestService;
import com.hamonsoft.netismaker.workrecord.WorkRecordDeviceService;
import com.hamonsoft.netismaker.workrecord.WorkRecordLimits;
import com.hamonsoft.netismaker.workrecord.wire.IngestReply;
import com.hamonsoft.netismaker.workrecord.wire.SnapshotParser;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.time.OffsetDateTime;

/** 개발자 PC의 플러그인이 보내는 직접 작업 기록. 누구의 어느 PC인지는 토큰이 정하고 본문은 보지 않는다. */
@RestController
@Profile("api")
@RequestMapping("/api/work-records/ingest/v1")
public class WorkRecordIngestController {

    private final WorkRecordDeviceService devices;
    private final SnapshotIngestService snapshots;

    public WorkRecordIngestController(WorkRecordDeviceService devices, SnapshotIngestService snapshots) {
        this.devices = devices;
        this.snapshots = snapshots;
    }

    @PostMapping("/snapshots")
    public IngestReply receive(@AuthenticationPrincipal DevicePrincipal who, HttpServletRequest request) throws IOException {
        // 길이 머리글은 없거나 틀릴 수 있어 읽으면서 센다
        byte[] body = request.getInputStream().readNBytes(WorkRecordLimits.BODY_MAX + 1);
        if (body.length > WorkRecordLimits.BODY_MAX) {
            devices.noteReject(who.deviceId(), "TOO_LARGE");
            throw new TaskException(HttpStatus.PAYLOAD_TOO_LARGE, "본문이 너무 큽니다");
        }
        SnapshotParser.Parsed parsed;
        try {
            parsed = SnapshotParser.parse(body);
        } catch (SnapshotParser.BadBody e) {
            devices.noteReject(who.deviceId(), e.reason());
            throw new TaskException(HttpStatus.BAD_REQUEST, "본문을 읽을 수 없습니다: " + e.reason());
        }
        devices.noteSignal(who.deviceId(), parsed.snapshot().plugin(), OffsetDateTime.now());
        return snapshots.ingest(who, parsed);
    }
}
