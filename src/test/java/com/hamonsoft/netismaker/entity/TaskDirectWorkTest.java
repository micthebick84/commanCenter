package com.hamonsoft.netismaker.entity;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.OffsetDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TaskDirectWorkTest {

    private final OffsetDateTime now = OffsetDateTime.parse("2026-12-26T10:00:00+09:00");

    private static RepoCatalogEntry repo() {
        RepoCatalogEntry repo = RepoCatalogEntry.create("예시", "https://git.example.com/acme/app.git",
                "gitlab", "acme/app", "main", null, "admin1");
        ReflectionTestUtils.setField(repo, "id", 7L);
        return repo;
    }

    private Task direct(TaskStatus status) {
        return Task.createDirectWork(repo(), "develop", "제목", "설명", "user1", status, now);
    }

    @Test
    void 직접_작업은_정한_상태로_만들어지고_워커_칸이_비어_있다() {
        Task t = direct(TaskStatus.INTERVIEWING);

        assertThat(t.getStatus()).isEqualTo(TaskStatus.INTERVIEWING);
        assertThat(t.isRecordOnly()).isTrue();
        assertThat(t.getMaxRetry()).isZero();
        assertThat(t.getWorkerId()).isNull();
        assertThat(t.getTitle()).isEqualTo("제목");
        assertThat(t.getDescription()).isEqualTo("설명");
        assertThat(t.getRequesterId()).isEqualTo("user1");
        assertThat(t.getGithubRepo()).isEqualTo("acme/app");
        assertThat(t.getGithubBranch()).isEqualTo("develop");
        assertThat(t.getGitUrl()).isEqualTo("https://git.example.com/acme/app.git");
        assertThat(t.getRepoAlias()).isEqualTo("예시");
        assertThat(t.getRepoCatalogId()).isEqualTo(7L);
        assertThat(t.getCreatedAt()).isEqualTo(now);
        assertThat(t.getUpdatedAt()).isEqualTo(now);
        assertThat(t.getClosedAt()).isNull();
    }

    @Test
    void 작업종료로_만들면_종료_시각이_있다() {
        assertThat(direct(TaskStatus.CLOSED).getClosedAt()).isEqualTo(now);
    }

    @Test
    void 직접_작업의_제목과_설명을_바꾸고_null이면_그대로_둔다() {
        Task t = direct(TaskStatus.IMPLEMENTING);

        t.editDirectWork("새 제목", null);
        assertThat(t.getTitle()).isEqualTo("새 제목");
        assertThat(t.getDescription()).isEqualTo("설명");

        t.editDirectWork(null, "새 설명");
        assertThat(t.getTitle()).isEqualTo("새 제목");
        assertThat(t.getDescription()).isEqualTo("새 설명");
    }

    @Test
    void 보통_작업은_editDirectWork를_거절한다() {
        Task t = Task.create("acme/app", "main", "t", "d", "user1", 3, List.of(), null, null);

        assertThat(t.isRecordOnly()).isFalse();
        assertThatThrownBy(() -> t.editDirectWork("x", "y")).isInstanceOf(IllegalStateException.class);
        assertThat(t.getTitle()).isEqualTo("t");
    }
}
