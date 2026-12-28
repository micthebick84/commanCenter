package com.hamonsoft.netismaker.workrecord;

import com.hamonsoft.netismaker.dto.WorkRecordDeviceDto;
import com.hamonsoft.netismaker.entity.WorkRecordDevice;
import com.hamonsoft.netismaker.repository.WorkRecordDeviceRepository;
import com.hamonsoft.netismaker.service.TaskException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class WorkRecordDeviceServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-26T01:00:00Z");

    private final List<WorkRecordDevice> rows = new ArrayList<>();
    private final WorkRecordDeviceRepository repo = mock(WorkRecordDeviceRepository.class);
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final WorkRecordDeviceService service =
            new WorkRecordDeviceService(repo, jdbc, Clock.fixed(NOW, ZoneOffset.UTC));

    @BeforeEach
    void setUp() {
        when(jdbc.queryForObject(anyString(), eq(Integer.class), eq("boss"))).thenReturn(1);
        when(jdbc.queryForObject(anyString(), eq(Integer.class), eq("ghost"))).thenReturn(0);
        when(repo.save(any())).thenAnswer(i -> {
            WorkRecordDevice d = i.getArgument(0);
            ReflectionTestUtils.setField(d, "id", rows.size() + 1L);
            rows.add(d);
            return d;
        });
        when(repo.findByUserIdAndPcName(anyString(), anyString())).thenAnswer(i -> rows.stream()
                .filter(d -> d.getUserId().equals(i.getArgument(0)) && d.getPcName().equals(i.getArgument(1)))
                .findFirst());
        when(repo.findByTokenHash(anyString())).thenAnswer(i -> rows.stream()
                .filter(d -> d.getTokenHash().equals(i.getArgument(0))).findFirst());
        when(repo.findById(any())).thenAnswer(i -> rows.stream()
                .filter(d -> d.getId().equals(i.getArgument(0))).findFirst());
        when(repo.findAll(any(Sort.class))).thenReturn(rows);
    }

    @Test
    void 토큰_평문은_저장에도_목록에도_없다() {
        WorkRecordDeviceDto.Issued issued = service.issue("boss", "  pc-1  ");

        // swr_ + 32바이트 base64url(덧붙임 없음)
        assertThat(issued.token()).matches("swr_[A-Za-z0-9_-]{43}");
        assertThat(issued.pcName()).isEqualTo("pc-1");
        assertThat(issued.toString()).doesNotContain(issued.token());
        assertThat(rows.get(0).getTokenHash())
                .isEqualTo(WorkRecordDeviceService.sha256Hex(issued.token()))
                .hasSize(64);
        assertThat(service.list().toString()).doesNotContain(issued.token()).doesNotContain(rows.get(0).getTokenHash());
    }

    @Test
    void 발급한_토큰으로_주인을_찾는다() {
        WorkRecordDeviceDto.Issued issued = service.issue("boss", "pc-1");

        assertThat(service.authenticate(issued.token()))
                .contains(new DevicePrincipal(issued.id(), "boss", "pc-1"));
        assertThat(service.authenticate(issued.token() + "x")).isEmpty();
        assertThat(service.authenticate("")).isEmpty();
        assertThat(service.authenticate(null)).isEmpty();
    }

    @Test
    void 같은_PC_이름으로_다시_발급하면_같은_행이고_옛_토큰은_못_쓴다() {
        WorkRecordDeviceDto.Issued first = service.issue("boss", "pc-1");
        service.revoke(first.id());

        WorkRecordDeviceDto.Issued second = service.issue("boss", "pc-1");

        assertThat(second.id()).isEqualTo(first.id());
        assertThat(second.token()).isNotEqualTo(first.token());
        assertThat(rows).hasSize(1);
        assertThat(service.authenticate(first.token())).isEmpty();
        assertThat(service.authenticate(second.token())).isPresent();
        assertThat(service.list().get(0).revoked()).isFalse();
    }

    @Test
    void 폐기하면_인증이_실패한다() {
        WorkRecordDeviceDto.Issued issued = service.issue("boss", "pc-1");

        service.revoke(issued.id());

        assertThat(service.authenticate(issued.token())).isEmpty();
        assertThat(service.list().get(0).revoked()).isTrue();
    }

    @Test
    void 없는_번호를_폐기하면_404() {
        assertThatThrownBy(() -> service.revoke(99))
                .isInstanceOfSatisfying(TaskException.class,
                        e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.NOT_FOUND));
    }

    @Test
    void 사용자_행이_없으면_400() {
        assertThatThrownBy(() -> service.issue("ghost", "pc-1"))
                .isInstanceOfSatisfying(TaskException.class,
                        e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.BAD_REQUEST))
                .hasMessage("이 계정은 기록을 연결할 수 없습니다(사용자 행 없음)");
        assertThat(rows).isEmpty();
    }

    @Test
    void PC_이름이_비었거나_100자를_넘으면_400() {
        for (String name : new String[] {null, "", "   ", "a".repeat(101)}) {
            assertThatThrownBy(() -> service.issue("boss", name))
                    .isInstanceOfSatisfying(TaskException.class,
                            e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.BAD_REQUEST));
        }
        assertThat(rows).isEmpty();
        // 길이는 글자(코드포인트) 수 — 칸이 VARCHAR(100)이다
        assertThat(service.issue("boss", "😀".repeat(100)).pcName()).hasSize(200);
    }

    @Test
    void 신호와_거절을_남긴다() {
        long id = service.issue("boss", "pc-1").id();
        OffsetDateTime at = OffsetDateTime.parse("2026-12-26T12:00:00+09:00");

        service.noteSignal(id, "v".repeat(50), at);
        service.noteReject(id, "r".repeat(50));

        WorkRecordDeviceDto.View view = service.list().get(0);
        assertThat(view.pluginVersion()).isEqualTo("v".repeat(40));
        assertThat(view.lastSignalAt()).isEqualTo(at);
        assertThat(view.lastRejectReason()).isEqualTo("r".repeat(40));
        assertThat(view.lastRejectAt()).isEqualTo(OffsetDateTime.parse("2026-12-26T01:00:00Z"));
    }
}
