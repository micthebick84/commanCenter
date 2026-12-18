package com.hamonsoft.netismaker.service.deploytool;

import com.hamonsoft.netismaker.entity.Task;
import com.hamonsoft.netismaker.entity.TaskStatus;
import org.junit.jupiter.api.Test;

import java.time.OffsetDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class DeployTargetPolicyTest {

    private static Task task(TaskStatus status, String deployUrl, OffsetDateTime deployedAt, Long fixId) {
        Task t = Task.create("owner/repo", "main", "제목", "설명", "owner", 3, List.of(), null, null);
        t.setStatus(status);
        t.setDeployUrl(deployUrl);
        t.setDeployedAt(deployedAt);
        t.setActiveFixRequestId(fixId);
        t.setRepoCatalogId(7L);
        return t;
    }

    @Test
    void 배포실패는_배포_기록이_없어도_고를_수_있다() {
        assertThat(DeployTargetPolicy.statusAllowed(task(TaskStatus.DEPLOY_FAILED, null, null, null))).isTrue();
    }

    @Test
    void 배포완료는_배포_기록이_있어야_한다() {
        assertThat(DeployTargetPolicy.statusAllowed(task(TaskStatus.DEPLOYED, null, null, null))).isFalse();
        assertThat(DeployTargetPolicy.statusAllowed(task(TaskStatus.DEPLOYED, null, OffsetDateTime.now(), null))).isTrue();
    }

    @Test
    void 배포중과_PR생성은_고를_수_없다() {
        for (TaskStatus s : List.of(TaskStatus.DEPLOYING, TaskStatus.DEPLOY_PENDING, TaskStatus.PR_CREATED)) {
            assertThat(DeployTargetPolicy.statusAllowed(task(s, "http://x:19000", OffsetDateTime.now(), null))).as("%s", s).isFalse();
        }
    }

    @Test
    void 열린_수정_회차는_고를_수_있다() {
        assertThat(DeployTargetPolicy.statusAllowed(task(TaskStatus.IMPLEMENTING, null, OffsetDateTime.now(), 9L))).isTrue();
    }

    @Test
    void 다른_레포_남의_작업_삭제된_작업은_쓸_수_없다() {
        Task t = task(TaskStatus.DEPLOYED, null, OffsetDateTime.now(), null);
        assertThat(DeployTargetPolicy.usable(t, 7L, "owner", false)).isTrue();
        assertThat(DeployTargetPolicy.usable(t, 8L, "owner", false)).isFalse();
        assertThat(DeployTargetPolicy.usable(t, 7L, "other", false)).isFalse();
        assertThat(DeployTargetPolicy.usable(t, 7L, "other", true)).isTrue();
        assertThat(DeployTargetPolicy.usable(t, null, "owner", false)).isFalse();

        t.setRepoCatalogId(null);
        assertThat(DeployTargetPolicy.usable(t, 7L, "owner", true)).isFalse();

        t.setRepoCatalogId(7L);
        t.setDeletedAt(OffsetDateTime.now());
        assertThat(DeployTargetPolicy.usable(t, 7L, "owner", true)).isFalse();
    }
}
