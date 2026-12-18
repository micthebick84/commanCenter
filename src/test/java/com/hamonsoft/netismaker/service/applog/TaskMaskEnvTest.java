package com.hamonsoft.netismaker.service.applog;

import com.hamonsoft.netismaker.entity.EnvVar;
import com.hamonsoft.netismaker.entity.Task;
import com.hamonsoft.netismaker.service.deployconfig.DeployOverrideService;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 가리기 재료 — 앱 로그 카드와 배포 작업 도구가 같이 쓴다. */
class TaskMaskEnvTest {

    private static Task task(List<EnvVar> env) {
        Task t = Task.create("owner/repo", "main", "t", "d", "owner", 3, List.of(), null, null);
        t.setEnvVars(env);
        return t;
    }

    @Test
    void 작업_env_뒤에_배포_DB_비밀번호를_붙인_새_목록() {
        EnvVar env = new EnvVar("DB_PASSWORD", "dbPassw0rd", true);
        EnvVar db = new EnvVar("deploy-db:main", "Secr3t!", true);
        Task t = task(new ArrayList<>(List.of(env)));
        DeployOverrideService overrides = mock(DeployOverrideService.class);
        when(overrides.secretsForMasking(t)).thenReturn(List.of(db));

        List<EnvVar> all = TaskMaskEnv.of(t, overrides);
        all.add(new EnvVar("X", "y", false));

        assertThat(all).startsWith(env, db);
        assertThat(t.getEnvVars()).containsExactly(env); // 작업의 목록은 바뀌지 않는다
    }

    @Test
    void 덮어쓰기_서비스가_없거나_env가_null이어도_된다() {
        EnvVar env = new EnvVar("DB_PASSWORD", "dbPassw0rd", true);

        assertThat(TaskMaskEnv.of(task(List.of(env)), null)).containsExactly(env);
        assertThat(TaskMaskEnv.of(task(null), null)).isEmpty();
        assertThat(TaskMaskEnv.ofOrThrow(task(List.of(env)), null)).containsExactly(env);
        assertThat(TaskMaskEnv.ofOrThrow(task(null), null)).isEmpty();
    }

    @Test
    void ofOrThrow는_같은_재료를_만들고_실패는_그대로_던진다() {
        EnvVar env = new EnvVar("DB_PASSWORD", "dbPassw0rd", true);
        EnvVar db = new EnvVar("deploy-db:main", "Secr3t!", true);
        Task t = task(new ArrayList<>(List.of(env)));
        DeployOverrideService overrides = mock(DeployOverrideService.class);
        when(overrides.secretsForMaskingOrThrow(t)).thenReturn(List.of(db));

        assertThat(TaskMaskEnv.ofOrThrow(t, overrides)).containsExactly(env, db);
        assertThat(t.getEnvVars()).containsExactly(env);

        when(overrides.secretsForMaskingOrThrow(t)).thenThrow(new IllegalStateException("no"));
        assertThatThrownBy(() -> TaskMaskEnv.ofOrThrow(t, overrides)).isInstanceOf(IllegalStateException.class);
    }
}
