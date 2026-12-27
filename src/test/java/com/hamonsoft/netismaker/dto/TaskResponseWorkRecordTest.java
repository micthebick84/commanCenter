package com.hamonsoft.netismaker.dto;

import com.hamonsoft.netismaker.entity.Task;
import com.hamonsoft.netismaker.entity.TaskStatus;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** 응답을 베끼는 곳이 하나라도 묶음을 빠뜨리면 일반 사용자나 비용이 있는 작업에서만 직접 작업 표시가 사라진다. */
class TaskResponseWorkRecordTest {

    private static final WorkRecordView VIEW = new WorkRecordView(true, "IDLE", OffsetDateTime.now(), List.of("pc"),
            "fix/a", null, null, null, null, false, false, false, null, null, null, false, null, List.of());

    private static TaskResponse response() {
        Task task = Task.createDirectWork(1L, "알파", "group/alpha", "https://git.example.com/group/alpha.git", "main",
                "제목", null, "user1", TaskStatus.IMPLEMENTING, OffsetDateTime.now());
        return TaskResponse.of(task, null);
    }

    @Test
    void 만들_때는_없고_덧붙여도_다른_칸은_그대로다() {
        TaskResponse plain = response();
        assertThat(plain.workRecord()).isNull();
        assertThat(plain.withWorkRecord(null)).isEqualTo(plain);
        assertThat(plain.withWorkRecord(VIEW).workRecord()).isSameAs(VIEW);
    }

    @Test
    void 사본을_만드는_곳마다_묶음이_남는다() {
        TaskResponse r = response().withWorkRecord(VIEW);

        assertThat(TaskResponse.withTotalCost(r, BigDecimal.ONE).workRecord()).isSameAs(VIEW);
        assertThat(r.withRefRepos(List.of()).workRecord()).isSameAs(VIEW);
        assertThat(r.withFix(null).workRecord()).isSameAs(VIEW);
        assertThat(r.withInterviewSuperpowersEnabled(true).workRecord()).isSameAs(VIEW);
        assertThat(r.redactSecretValues().workRecord()).isSameAs(VIEW);
    }
}
