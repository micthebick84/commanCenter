package com.hamonsoft.netismaker.workerdaemon;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;

/**
 * 워커가 부르는 모든 git 명령의 앞 인자 — {@code git -c core.longpaths=true} — 와, 워커가 띄운 claude 세션의 git에 같은 설정을
 * 주는 env({@link #addLongPathsEnv}).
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

    /** 긴 경로 설정의 이름과 값 — 앞 인자와 claude 자식 env가 함께 쓴다. */
    static final String LONG_PATHS_KEY = "core.longpaths";
    static final String LONG_PATHS_VALUE = "true";

    /** 모든 워커 git 명령의 앞 인자. */
    static final List<String> PREFIX = List.of("git", "-c", LONG_PATHS_KEY + "=" + LONG_PATHS_VALUE);

    /** git의 환경 설정 개수 변수 — 그 뒤 {@code GIT_CONFIG_KEY_n}·{@code GIT_CONFIG_VALUE_n}(0부터)을 읽는다(git 2.31+). */
    static final String CONFIG_COUNT = "GIT_CONFIG_COUNT";

    private WorkerGit() {}

    /** {@link #PREFIX} 뒤에 {@code args}를 붙인 바꿀 수 없는 명령. */
    static List<String> git(String... args) {
        List<String> cmd = new ArrayList<>(PREFIX.size() + args.length);
        cmd.addAll(PREFIX);
        cmd.addAll(List.of(args));
        return List.copyOf(cmd);
    }

    /**
     * claude 자식 env에 {@code core.longpaths=true}를 git 환경 설정({@code GIT_CONFIG_COUNT}/{@code _KEY_n}/{@code _VALUE_n})으로 하나 더
     * 붙인다 — 세션(과 그 서브에이전트)이 worktree 안에서 직접 부르는 git은 {@link #PREFIX}를 거치지 않기 때문이다. 앞 인자 {@code -c}처럼
     * 그 PC의 전역·시스템 설정보다 우선한다. env에 이미 {@code GIT_CONFIG_COUNT}가 있으면 덮어쓰지 않고 다음 번호로 이어 붙인다(기존 항목은
     * 그대로 — 같은 이름이 앞에 있어도 뒤에 붙인 값이 이긴다).
     *
     * <p>이름 비교는 {@code env} 맵에 맡긴다 — {@code ProcessBuilder.environment()}는 Windows에서 대소문자를 가리지 않는다(git도 그렇다).
     *
     * @return 붙였으면 true. 기존 {@code GIT_CONFIG_COUNT}가 git이 거부하는 값({@link #configCount})이면 아무것도 바꾸지 않고 false —
     *         그 env를 받은 git은 어차피 모든 명령이 실패하니({@code bogus count}) 고쳐 주지도 가리지도 않는다.
     */
    static boolean addLongPathsEnv(Map<String, String> env) {
        Map<String, String> entries = longPathsEnv(env.get(CONFIG_COUNT));
        if (entries == null) return false;
        env.putAll(entries);
        return true;
    }

    /**
     * 지금 {@code GIT_CONFIG_COUNT} 값({@code count}, 없으면 null) 뒤에 붙일 세 칸 — 개수를 하나 늘리고 그 번호에 긴 경로 설정.
     * git이 {@code count}를 거부하면 null.
     */
    static Map<String, String> longPathsEnv(String count) {
        OptionalInt n = configCount(count);
        if (n.isEmpty() || n.getAsInt() == Integer.MAX_VALUE) return null; // 하나 더 붙이면 git이 거부한다(too many entries)
        int i = n.getAsInt();
        Map<String, String> out = new LinkedHashMap<>();
        out.put(CONFIG_COUNT, Integer.toString(i + 1));
        out.put("GIT_CONFIG_KEY_" + i, LONG_PATHS_KEY);
        out.put("GIT_CONFIG_VALUE_" + i, LONG_PATHS_VALUE);
        return out;
    }

    /**
     * git이 {@code GIT_CONFIG_COUNT}를 읽는 규칙(config.c, {@code strtoul}): 없거나 빈 문자열이면 0, 앞 공백과 부호 하나는 받고 숫자 뒤에
     * 다른 글자가 있거나 숫자가 없으면 거부({@code bogus count}), {@code INT_MAX}를 넘으면 거부({@code too many entries}) — {@code -1}은
     * {@code strtoul}이 아주 큰 수로 읽어 여기 걸리고 {@code -0}은 0이다. 거부면 빈 값. Rust {@code repo::git_config_count}와 같은 규칙
     * (사례표는 계약 파일 {@code worker-rs/contract/claude-git-env.json}).
     */
    static OptionalInt configCount(String raw) {
        if (raw == null || raw.isEmpty()) return OptionalInt.of(0);
        int i = 0;
        while (i < raw.length() && " \t\n\u000B\f\r".indexOf(raw.charAt(i)) >= 0) i++;
        boolean negative = false;
        if (i < raw.length() && (raw.charAt(i) == '+' || raw.charAt(i) == '-')) negative = raw.charAt(i++) == '-';
        int start = i;
        while (i < raw.length() && raw.charAt(i) >= '0' && raw.charAt(i) <= '9') i++;
        if (i == start || i != raw.length()) return OptionalInt.empty();
        String digits = raw.substring(start).replaceFirst("^0+", "");
        if (digits.isEmpty()) return OptionalInt.of(0);
        if (negative || digits.length() > 10) return OptionalInt.empty();
        long value = Long.parseLong(digits);
        return value > Integer.MAX_VALUE ? OptionalInt.empty() : OptionalInt.of((int) value);
    }
}
