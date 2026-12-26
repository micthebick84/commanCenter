package com.hamonsoft.netismaker.workrecord;

import com.hamonsoft.netismaker.dto.WorkRecordDeviceDto;
import com.hamonsoft.netismaker.entity.WorkRecordDevice;
import com.hamonsoft.netismaker.repository.WorkRecordDeviceRepository;
import com.hamonsoft.netismaker.service.TaskException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Profile;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;

/** 직접 작업을 보내는 PC의 토큰 — 발급·목록·폐기·확인. 평문은 발급 응답에만 있고 저장은 SHA-256뿐이다. */
@Service
@Profile("api")
public class WorkRecordDeviceService {

    /** 로그나 글에 섞여도 PC 토큰인 줄 알 수 있게 붙이는 앞머리. 가리기 규칙({@link WorkRecordMasker})이 이 앞머리로 토큰을 알아본다. */
    private static final String TOKEN_PREFIX = "swr_";
    private static final int TOKEN_BYTES = 32;
    // 아래 셋은 com.work_record_device 칸 길이
    private static final int MAX_PC_NAME = 100;
    private static final int MAX_PLUGIN_VERSION = 40;
    private static final int MAX_REJECT_REASON = 40;

    private final WorkRecordDeviceRepository devices;
    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final SecureRandom random = new SecureRandom();

    @Autowired
    public WorkRecordDeviceService(WorkRecordDeviceRepository devices, JdbcTemplate jdbc) {
        this(devices, jdbc, Clock.systemDefaultZone());
    }

    WorkRecordDeviceService(WorkRecordDeviceRepository devices, JdbcTemplate jdbc, Clock clock) {
        this.devices = devices;
        this.jdbc = jdbc;
        this.clock = clock;
    }

    /** 같은 사용자·PC 이름이면 행은 두고 토큰만 바꾼다(카드의 PC가 이어진다). */
    @Transactional
    public WorkRecordDeviceDto.Issued issue(String adminUserId, String pcName) {
        String name = pcName == null ? "" : pcName.strip();
        if (name.isEmpty() || name.codePointCount(0, name.length()) > MAX_PC_NAME) {
            throw new TaskException(HttpStatus.BAD_REQUEST, "PC 이름은 1~" + MAX_PC_NAME + "자로 적어 주세요");
        }
        Integer users = jdbc.queryForObject("SELECT COUNT(*) FROM com.\"user\" WHERE user_id = ?", Integer.class,
                adminUserId);
        if (users == null || users == 0) {
            throw new TaskException(HttpStatus.BAD_REQUEST, "이 계정은 기록을 연결할 수 없습니다(사용자 행 없음)");
        }

        byte[] bytes = new byte[TOKEN_BYTES];
        random.nextBytes(bytes);
        String token = TOKEN_PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        String hash = sha256Hex(token);

        WorkRecordDevice device = devices.findByUserIdAndPcName(adminUserId, name).orElse(null);
        if (device == null) {
            device = devices.save(WorkRecordDevice.create(adminUserId, name, hash, now()));
        } else {
            device.setTokenHash(hash);
            device.setRevokedAt(null);
        }
        return new WorkRecordDeviceDto.Issued(device.getId(), name, token);
    }

    @Transactional(readOnly = true)
    public List<WorkRecordDeviceDto.View> list() {
        return devices.findAll(Sort.by("id")).stream()
                .map(d -> new WorkRecordDeviceDto.View(d.getId(), d.getUserId(), d.getPcName(), d.getPluginVersion(),
                        d.getLastSignalAt(), d.getLastRejectReason(), d.getLastRejectAt(), d.getRevokedAt() != null,
                        d.getCreatedAt()))
                .toList();
    }

    @Transactional
    public void revoke(long id) {
        WorkRecordDevice device = devices.findById(id).orElseThrow(
                () -> new TaskException(HttpStatus.NOT_FOUND, "PC 토큰 없음: " + id));
        if (device.getRevokedAt() == null) device.setRevokedAt(now());
    }

    @Transactional(readOnly = true)
    public Optional<DevicePrincipal> authenticate(String token) {
        if (token == null || !token.startsWith(TOKEN_PREFIX)) return Optional.empty();
        return devices.findByTokenHash(sha256Hex(token))
                .filter(d -> d.getRevokedAt() == null)
                .map(d -> new DevicePrincipal(d.getId(), d.getUserId(), d.getPcName()));
    }

    /** 플러그인 버전은 PC가 보낸 값이라 칸 길이로 자른다. 버전 없는 신호는 앞의 값을 남긴다. */
    @Transactional
    public void noteSignal(long deviceId, String pluginVersion, OffsetDateTime at) {
        devices.findById(deviceId).ifPresent(d -> {
            if (pluginVersion != null) d.setPluginVersion(clip(pluginVersion, MAX_PLUGIN_VERSION));
            d.setLastSignalAt(at);
        });
    }

    @Transactional
    public void noteReject(long deviceId, String reason) {
        devices.findById(deviceId).ifPresent(d -> {
            d.setLastRejectReason(clip(reason, MAX_REJECT_REASON));
            d.setLastRejectAt(now());
        });
    }

    static String sha256Hex(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private OffsetDateTime now() {
        return OffsetDateTime.now(clock);
    }

    private static String clip(String s, int max) {
        return s == null || s.length() <= max ? s : s.substring(0, max);
    }
}
