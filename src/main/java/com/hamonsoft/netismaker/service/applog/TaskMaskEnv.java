package com.hamonsoft.netismaker.service.applog;

import com.hamonsoft.netismaker.entity.EnvVar;
import com.hamonsoft.netismaker.entity.Task;
import com.hamonsoft.netismaker.service.deployconfig.DeployOverrideService;

import java.util.ArrayList;
import java.util.List;

/**
 * 작업 출력에서 가릴 비밀 env 재료 — {@link SecretMasker#of}에 넘긴다. 앱 로그 카드({@link AppLogStreamService})와
 * 질문 세션 배포 작업 도구({@code DeployToolService})가 같은 재료를 쓴다.
 */
public final class TaskMaskEnv {

    private TaskMaskEnv() {
    }

    /**
     * 작업 env + 배포에 고른 DB 연결의 비밀번호. 새 목록이라 작업의 목록은 바뀌지 않는다.
     * overrides가 null이면(시험 생성자 등) 작업 env만. {@link DeployOverrideService#secretsForMasking}은 자체 트랜잭션을 열고
     * 실패하면 빈 목록이다.
     */
    public static List<EnvVar> of(Task task, DeployOverrideService overrides) {
        List<EnvVar> all = new ArrayList<>();
        if (task.getEnvVars() != null) {
            all.addAll(task.getEnvVars());
        }
        if (overrides != null) {
            all.addAll(overrides.secretsForMasking(task));
        }
        return all;
    }

    /**
     * {@link #of}와 같은 재료이되 배포 DB 비밀번호 목록을 못 만들면 던진다(fail closed) — 출력이 질문 대화에 남는 배포 작업
     * 도구용. {@link DeployOverrideService#secretsForMaskingOrThrow} 참고.
     */
    public static List<EnvVar> ofOrThrow(Task task, DeployOverrideService overrides) {
        List<EnvVar> all = new ArrayList<>();
        if (task.getEnvVars() != null) {
            all.addAll(task.getEnvVars());
        }
        if (overrides != null) {
            all.addAll(overrides.secretsForMaskingOrThrow(task));
        }
        return all;
    }
}
