package com.hamonsoft.netismaker.workerdaemon;

import java.util.ArrayList;
import java.util.List;

/**
 * 워커가 부르는 모든 git 명령의 앞 인자 — {@code git -c core.longpaths=true}.
 *
 * <p>Git for Windows는 {@code core.longpaths}가 꺼져 있으면(기본) 작업 폴더와 레포 안 경로를 합쳐 260자를 넘는
 * 파일에서 {@code Filename too long}으로 멈춘다 — clone·checkout·worktree add뿐 아니라 status·add·merge도.
 * 워커의 레포 캐시·worktree 경로는 이미 그 한도에 가까우므로(2026-12-11 이 PC 실측 약 244·257자) 운영자 PC의
 * 전역 git 설정에 기대지 않고 명령마다 켠다. 인터뷰 서비스 {@code repoPrepare.ts}의 {@code LONG_PATHS_GIT_PREFIX},
 * Rust 워커 {@code worker-rs/src/repo.rs}의 {@code git_argv}와 같은 앞 인자·같은 순서다(실패 문구가 같게).
 * 다른 OS에서는 쓰이지 않는 설정이라 해가 없다.
 *
 * <p>워커의 git 명령은 이 클래스로만 조립한다 — {@code WorkerGitPrefixGuardTest}가 {@code workerdaemon} 소스에
 * 맨 {@code "git"} 문자열이 새로 생기지 않게 지킨다.
 */
final class WorkerGit {

    /** 모든 워커 git 명령의 앞 인자. */
    static final List<String> PREFIX = List.of("git", "-c", "core.longpaths=true");

    private WorkerGit() {}

    /** {@link #PREFIX} 뒤에 {@code args}를 붙인 바꿀 수 없는 명령. */
    static List<String> git(String... args) {
        List<String> cmd = new ArrayList<>(PREFIX.size() + args.length);
        cmd.addAll(PREFIX);
        cmd.addAll(List.of(args));
        return List.copyOf(cmd);
    }
}
