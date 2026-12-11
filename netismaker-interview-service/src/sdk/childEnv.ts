/**
 * claude CLI 자식 프로세스(그리고 그 밑에서 도는 도구·빌드 스크립트·stdio MCP 서버)에 넘기지 않는 스택 비밀.
 * 인터뷰 서비스 자신은 쓰지만(GITLAB_TOKEN으로 clone, WORKER_API_KEY로 API 호출) 세션 안의 에이전트나
 * 대상 레포의 코드가 볼 이유는 없다. claude 로그인(CLAUDE_*)과 빌드 도구 자체의 토큰은 건드리지 않도록 패턴이
 * 아니라 이 스택이 정의한 이름만 뺀다.
 * 워커·API 쪽 같은 목록: src/main/java/com/hamonsoft/netismaker/util/StackSecretEnv.java(NAMES) — 바꿀 때 같이 바꿀 것.
 */
export const STACK_SECRET_ENV: readonly string[] = [
  'WORKER_API_KEY',
  'SPRING_DATASOURCE_PASSWORD',
  'GITLAB_TOKEN',
  'GITHUB_PAT',
  'GH_TOKEN',
  'GITHUB_TOKEN',
  'CLOUDFLARE_API_TOKEN',
  'NETISMAKER_DB_SECRET_KEY',
  'NETISMAKER_DB_SECRET_SALT',
  'MAIL_PASSWORD',
  'PGPASSWORD',
  'TYPESAFE_API_KEY',
];

const SECRET_NAMES = new Set(STACK_SECRET_ENV.map((k) => k.toUpperCase()));

/** git의 환경 설정 개수 변수 — 그 뒤 `GIT_CONFIG_KEY_n`·`GIT_CONFIG_VALUE_n`(0부터)을 읽는다(git 2.31+). */
const GIT_CONFIG_COUNT = 'GIT_CONFIG_COUNT';
const INT_MAX = 2147483647;

/**
 * git이 `GIT_CONFIG_COUNT`를 읽는 규칙(config.c, `strtoul`): 없거나 빈 문자열이면 0, 앞 공백과 부호 하나는 받고 숫자 뒤에 다른 글자가
 * 있거나 숫자가 없으면 거부(`bogus count`), `INT_MAX`를 넘으면 거부(`too many entries` — `-1`은 `strtoul`이 아주 큰 수로 읽어 여기
 * 걸리고 `-0`은 0이다). 거부면 undefined. 워커 `WorkerGit.configCount`·Rust `repo::git_config_count`와 같은 규칙이고 사례표는 계약 파일
 * `worker-rs/contract/claude-git-env.json`(git 2.55로 확인한 경계값)이다.
 */
export function gitConfigCount(raw: string | undefined): number | undefined {
  if (raw === undefined || raw === '') return 0;
  const m = /^[ \t\n\v\f\r]*([+-]?)([0-9]+)$/.exec(raw);
  if (!m) return undefined;
  const [, sign, rawDigits = ''] = m;
  const digits = rawDigits.replace(/^0+/, '');
  if (digits === '') return 0;
  if (sign === '-' || digits.length > 10) return undefined;
  const n = Number(digits);
  return n > INT_MAX ? undefined : n;
}

/**
 * 지금 `GIT_CONFIG_COUNT` 값(`count`, 없으면 undefined) 뒤에 붙일 세 칸 — 개수를 하나 늘리고 그 번호에 `core.longpaths=true`.
 * git이 `count`를 거부하면(또는 하나 더 붙이면 거부될 INT_MAX면) undefined.
 */
export function longPathsGitEnv(count: string | undefined): Record<string, string> | undefined {
  const n = gitConfigCount(count);
  if (n === undefined || n === INT_MAX) return undefined;
  return {
    [GIT_CONFIG_COUNT]: String(n + 1),
    [`GIT_CONFIG_KEY_${n}`]: 'core.longpaths',
    [`GIT_CONFIG_VALUE_${n}`]: 'true',
  };
}

/**
 * SDK options.env로 넘길 env — 받은 env를 복사해 스택 비밀만 빼고(원본은 그대로), git `core.longpaths=true`를 git 환경 설정으로
 * 이어 붙인다. SDK는 options.env를 process.env와 합치지 않고 그대로 쓰므로 복사본 전체를 넘긴다. Windows env는 대소문자를 가리지
 * 않아 비밀 이름은 대소문자 없이 비교한다.
 *
 * 긴 경로 설정: 체크아웃은 `repoPrepare.ts`의 `LONG_PATHS_GIT_PREFIX`로 260자를 넘는 파일까지 꺼내지만, 세션의 Bash·claude CLI가
 * 그 폴더에서 직접 부르는 git은 이 PC의 git 설정만 따른다 — 꺼져 있으면(Git for Windows 기본) 읽기 전용 명령도 조용히 틀린다
 * (`git grep`이 긴 파일을 빠뜨리고, `git diff HEAD`가 안 바뀐 긴 파일을 바뀌었다고 보이고, `git show HEAD:<긴 경로>`·`blame`은 실패,
 * 2026-12-11 git 2.55 실측). env에 이미 `GIT_CONFIG_COUNT`가 있으면 덮어쓰지 않고 다음 번호로 잇는다(앞 항목은 그대로 — 같은 이름이
 * 앞에 있어도 뒤에 붙인 값이 이긴다). git이 거부하는 값이면 아무것도 붙이지 않고 경고만 남긴다(그 env의 git은 어차피 모두 실패한다).
 * 워커 `ClaudeExecAdapter.processBuilder`·Rust `claude::claude_env`와 같다.
 */
export function childEnv(
  env: NodeJS.ProcessEnv = process.env,
  platform: NodeJS.Platform = process.platform,
): Record<string, string | undefined> {
  const out: Record<string, string | undefined> = {};
  for (const [k, v] of Object.entries(env)) {
    if (!SECRET_NAMES.has(k.toUpperCase())) out[k] = v;
  }
  const same = (a: string, b: string): boolean =>
    platform === 'win32' ? a.toUpperCase() === b.toUpperCase() : a === b;
  const countKey = Object.keys(out).find((k) => same(k, GIT_CONFIG_COUNT));
  const count = countKey === undefined ? undefined : out[countKey];
  const extra = longPathsGitEnv(count);
  if (extra === undefined) {
    console.warn(
      `[child-env] ${GIT_CONFIG_COUNT}=${JSON.stringify(count)}를 git이 받지 않는 값이라 claude 자식 env에 core.longpaths를 붙이지 않았습니다 — 이 env의 git은 모두 실패합니다`,
    );
    return out;
  }
  for (const name of Object.keys(extra)) {
    for (const k of Object.keys(out)) if (same(k, name)) delete out[k];
  }
  return Object.assign(out, extra);
}
