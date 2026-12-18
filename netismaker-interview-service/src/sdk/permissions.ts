import { isAbsolute, relative, resolve, sep } from 'node:path';
import { existsSync, realpathSync } from 'node:fs';
import type { SessionKind } from '../types.js';
import { checkReadOnlySql, type SqlDialect } from './sqlReadOnly.js';
import { checkDeployArgs, DEPLOY_SERVER_RE, DEPLOY_TOOLS } from './deployArgs.js';

export interface PermissionResult {
  behavior: 'allow' | 'deny';
  message?: string;
}
export type CanUseTool = (
  toolName: string,
  input: Record<string, unknown>,
) => Promise<PermissionResult>;

// Bash commands the interview may run. Read-only / inspection only. NO push, rm, curl, write.
const BASH_WHITELIST = [/^git (status|log|diff|show|branch)\b/, /^ls\b/, /^cat\b/, /^grep\b/, /^rg\b/, /^find\b/, /^head\b/, /^tail\b/, /^wc\b/, /^pwd$/];

// 셸 메타문자 — 화이트리스트 접두사로 위장한 명령 체이닝/치환/리다이렉트를 차단.
//   'git status; rm -rf /', 'git log && curl ...', 'cat x `rm y`', 'ls $(...)' 등.
// 화이트리스트는 ^앵커만 검사하므로, 메타문자를 먼저 거부하지 않으면 두 번째 명령이 통과한다.
const SHELL_METACHARS = /[;&|`$(){}<>\n\r]/;

function bashGate(input: Record<string, unknown>): PermissionResult {
  const cmd = String(input.command ?? '').trim();
  // 메타문자 우선 차단: 화이트리스트 접두사 뒤에 ; && | $() `` 등으로 임의 명령을 붙일 수 없게.
  if (SHELL_METACHARS.test(cmd)) {
    return { behavior: 'deny', message: `Bash 셸 메타문자 금지 (명령 체이닝/치환 차단): ${cmd}` };
  }
  if (BASH_WHITELIST.some((re) => re.test(cmd))) return { behavior: 'allow' };
  return { behavior: 'deny', message: `Bash not whitelisted: ${cmd}` };
}

/**
 * target이 root 자신이거나 그 밑인지 — 경로 confinement 비교의 단일 지점. `root + '/'` 접두사 비교는 win32에서
 * resolve()가 `\` 구분자를 돌려주므로 레포 안쪽까지 전부 deny가 된다(2026-09-29 Windows 인터뷰 워커 실측).
 * path.relative는 플랫폼 구분자와 win32의 대소문자 무시 비교를 처리하고, 드라이브가 다르면 절대경로를 돌려준다.
 * `..foo` 같은 이름은 안쪽이므로 `..` 단독/`..` + sep 접두만 탈출로 본다.
 */
function isWithin(root: string, target: string): boolean {
  const rel = relative(root, target);
  return rel === '' || (rel !== '..' && !rel.startsWith('..' + sep) && !isAbsolute(rel));
}

// ---- QUESTION 게이트 전용 경로/인자 confinement (스펙 §6-①, 최종 리뷰 finding #1/#2) ----

/**
 * repoDir(체크아웃 루트) 기준으로 p가 실제로 그 안에 있는지 검사 — QUESTION 게이트의 경로 confinement
 * 공용 헬퍼 (라운드3 bypass #3: 커밋된 symlink, 예: `link -> /etc/passwd`, 로 레포 밖을 읽는 우회 차단).
 * 존재하는 경로는 realpath로 symlink를 해소한 뒤 비교하고, 존재하지 않는 경로는 lexical로 판정한다
 * (도구가 스스로 실패하게 둔다 — 없는 파일을 realpath하면 ENOENT).
 *
 * 구현 주의(실측 확인된 반례): repoDir와 target을 무조건 함께 realpath로 승격하면 안 된다 — macOS는
 * `$TMPDIR`가 `/var/folders/… → /private/var/folders/…` 심볼릭 링크다(같은 이유로 `/tmp → /private/tmp`).
 * "존재하지 않는 파일"의 target(lexical, `/var/folders/...`)과 realpath된 base(`/private/var/folders/...`)를
 * 비교하면 같은 레포 안인데도 접두사가 달라 오탐 deny가 난다. 그래서 존재 여부로 먼저 분기해
 * lexical(둘 다 원본 경로) vs realpath(둘 다 해소된 경로)를 대칭으로 비교한다.
 * TOCTOU는 닫지 않는다 — existsSync와 realpathSync 사이에 symlink가 바뀌면 여전히 우회 가능하다.
 * 상대 경로 p는 repoDir 기준으로 풀린다 — 루트가 둘 이상이면 이 함수를 직접 부르지 말고 insideAnyRoot를 쓸 것.
 */
function insideRepoReal(repoDir: string, p: string): boolean {
  const abs = resolve(repoDir, p);
  if (!existsSync(abs)) {
    return isWithin(repoDir, abs);
  }
  let base = repoDir;
  try {
    base = realpathSync(repoDir);
  } catch {
    /* abs가 repoDir 밑에서 존재를 확인했으므로 repoDir 자체는 반드시 존재한다 — 방어적으로만 유지. */
  }
  try {
    const target = realpathSync(abs);
    return isWithin(base, target);
  } catch {
    return false;
  }
}

/**
 * QUESTION 게이트의 다중 루트 판정 — p(file_path/path)가 roots 중 하나의 안쪽 실제 경로인가. 루트마다 insideRepoReal을 적용한다.
 * 상대 경로는 도구가 cwd(= repoDir) 기준으로 풀어 읽으므로 여기서도 repoDir 기준으로 **한 번만** 절대화해 모든 루트에 같은 경로를 비교한다.
 * 루트마다 `insideRepoReal(root, p)`에 상대 경로를 그대로 넘기면 `resolve(root, p)`가 그 루트 기준으로 풀려, 도구가 실제로 읽는
 * `repoDir/<p>`(예: 레포에 커밋된 symlink `link -> /etc/hosts`)와 다른 파일을 판정한다 — 그 루트 밑에 없는 이름은 lexical 판정으로
 * "안쪽"이 되므로 repoDir 검사에서 거부된 symlink가 두 번째 루트 검사에서 통과한다(2026-10-22 attachmentRoot 실측).
 */
function insideAnyRoot(repoDir: string, roots: readonly string[], p: string): boolean {
  const abs = resolve(repoDir, p);
  return roots.some((root) => insideRepoReal(root, abs));
}

/**
 * 라운드2 재검토(final-review round 2)에서 실행으로 검증된 우회 6종 — 문자열 블록리스트만으로는
 * 실제 셸의 이스케이프/치환을 흉내낼 수 없다는 게 핵심 반례였다. 대신 토큰 단위 POLICY로 전환한다:
 *  1) 인자에 따옴표/백슬래시가 하나라도 있으면 통째로 거부(구조적 차단 — 셸이 이를 벗겨내며
 *     `""/etc/passwd`, `\/etc/passwd` 같은 검사 우회를 만들어내므로, "벗겨서 검사"가 아니라
 *     "있으면 거부"로 우회 표면 자체를 없앤다).
 *  2) '-'로 시작하지 않는 값 인자만 절대경로/홈/상위 탈출을 검사(포지셔널 경로 정책).
 *  3) '-'로 시작하는 플래그 인자는 경로 문자(/,~,..)를 아예 금지(퓨전 옵션 `-f/etc/passwd`,
 *     `--git-dir=/x` 류를 개별 나열 없이 구조적으로 차단).
 *  4) 명령별 위험 플래그 정확매치(+`flag=` 접두)는 여전히 필요 — `-exec`/`--output`/`--pre`처럼
 *     경로를 안 실어도 그 자체로 위험한 플래그이기 때문.
 */
const QUOTE_OR_BACKSLASH = /["'\\]/;

/** 값 인자(플래그가 아닌 토큰)가 레포 밖을 가리키는지 검사: 절대경로/홈/상위 디렉토리 탈출. */
function isPathEscapingArg(token: string): boolean {
  return (
    token.startsWith('/') ||
    token.startsWith('~') ||
    token === '..' ||
    token.startsWith('../') || // 선두 ../
    /\/\.\.\//.test(token) || // 중간 /../
    token.endsWith('/..') // 말미 /..  (예: main..HEAD 같은 리비전 범위는 여기 걸리지 않음)
  );
}

/** 플래그 토큰('-'로 시작)이 경로 문자를 포함하는지 검사 — 플래그는 경로를 실어 나를 수 없다(퓨전 옵션 차단). */
function flagCarriesPath(token: string): boolean {
  return token.includes('/') || token.includes('~') || token.includes('..');
}

/**
 * 질문 세션 전용 Bash 인자 토큰 정책 (finding #1, 라운드2/3). 화이트리스트 명령(cat/git/rg/find/ls/
 * head/tail/wc) 뒤에 붙는 각 인자를 토큰 단위로 검사한다. 명령어 자체(첫 토큰)는 여기서 검사하지 않는다
 * — 그건 questionCommandWordGate(라운드3 (a))가 별도로 정확 일치 검사한다.
 */
function questionBashArgsGate(repoDir: string, cmd: string): PermissionResult | null {
  const tokens = cmd.split(/\s+/).filter((t) => t.length > 0);
  const args = tokens.slice(1);
  // 1) 따옴표/백슬래시 우선 차단 — 셸의 이스케이프 해석에 기댄 우회(bypass #1, #2)를 구조적으로 봉쇄.
  //    읽기전용 조사 명령(cat/grep/find/git 등)은 애초에 따옴표/이스케이프가 필요 없다.
  if (args.some((t) => QUOTE_OR_BACKSLASH.test(t))) {
    return { behavior: 'deny', message: `질문 세션 Bash 인자에 따옴표/이스케이프 문자 금지: ${cmd}` };
  }
  // 2)/3) 플래그 vs 포지셔널 인자를 구분해 각각의 경로 정책 적용.
  for (const token of args) {
    if (token.startsWith('-')) {
      if (flagCarriesPath(token)) {
        return { behavior: 'deny', message: `질문 세션 Bash 플래그에 경로 금지: ${cmd}` };
      }
      continue;
    }
    if (isPathEscapingArg(token)) {
      return { behavior: 'deny', message: `질문 세션 Bash는 레포 체크아웃 안의 상대 경로만 허용합니다: ${cmd}` };
    }
    // 라운드3 (c): lexical 검사를 통과한 포지셔널 인자도 realpath로 재확인 — 커밋된 symlink(예:
    // `link -> /etc/passwd`)가 레포 밖을 가리키면 거부한다. 존재하지 않는 토큰(리비전명 `HEAD`,
    // `main..HEAD`, 아직 없는 파일명 등)은 insideRepoReal이 lexical로 판정해 통과시키고 도구 자신이
    // 실패하게 둔다. TOCTOU는 닫지 않는다(insideRepoReal 주석 참고).
    if (!insideRepoReal(repoDir, token)) {
      return { behavior: 'deny', message: `질문 세션 Bash 인자가 레포 밖을 가리킵니다(symlink 포함): ${cmd}` };
    }
  }
  return null;
}

// 명령별 위험 플래그 — 정확 토큰 매치 또는 `flag=` 접두. 경로를 안 실어도 그 자체로 위험하다.
//   git:  전역 옵션(-c/-C/--git-dir 등)은 BASH_WHITELIST 자체가 `^git (status|log|diff|show|branch)\b`로
//         서브커맨드를 맨 앞에 고정하므로 애초에 화이트리스트 정규식을 통과하지 못한다 — --output만 명시 차단.
//   rg:   --pre/--pre-glob는 전처리 명령 실행(임의 코드 실행), -z/--search-zip은 압축 해제 파이프라인,
//         -L/--follow는 symlink 추종(라운드4) — 재귀 탐색 중 커밋된 symlink를 몰래 따라가 레포 밖을 읽는다
//         (insideRepoReal은 "이름 있는 인자"만 보므로 순회 중 만나는 symlink는 못 본다).
//   find: -L/-H/-follow도 symlink 추종(라운드4) — -L은 전체 추종, -H는 커맨드라인 인자만이지만 동일 위협.
//   grep: -R(대문자, GNU)/-S(BSD)/--dereference-recursive는 재귀 시 symlink 추종(라운드4). 소문자 -r은
//         (BSD·GNU 모두) symlink를 따라가지 않으므로 허용 유지 — 아래 클러스터 검사도 대소문자를 구분한다.
const DANGEROUS_FLAGS: Record<string, readonly string[]> = {
  find: ['-delete', '-exec', '-execdir', '-ok', '-okdir', '-fprint', '-fprint0', '-fprintf', '-fls', '-L', '-H', '-follow'],
  git: ['--output'],
  rg: ['--pre', '--pre-glob', '-z', '--search-zip', '-L', '--follow'],
  grep: ['-R', '-S', '--dereference-recursive'],
};

// 짧은 옵션이 한 토큰에 뭉친 클러스터(`-RS`, `-rS`, `-nL` 등)는 정확 토큰 매치로 못 잡는다 — 토큰 안에
// 위험한 "글자"가 하나라도 있으면 거부한다.
//   find(라운드4 후속): -H/-L/-P는 BSD find에서 상호배타적인 "융합" 플래그 패밀리로, 마지막 것이 이긴다
//   (`실측: /usr/bin/find`) — 즉 `-HL` ≡ `-L`(전체 symlink 추종), `-PL` ≡ `-L`도 마찬가지. 단독 토큰
//   매치(DANGEROUS_FLAGS의 '-L'/'-H')만으로는 이 융합 형태를 못 잡으므로 클러스터 검사에도 포함한다.
//   `-P`(추종 안 함, 기본값)만 단독으로 오면 안전 — 문자 목록에 P는 없으므로 통과한다.
const DANGEROUS_FLAG_LETTERS: Record<string, readonly string[]> = {
  grep: ['R', 'S'],
  rg: ['L'],
  find: ['L', 'H'],
};

function matchesDangerousFlag(token: string, denylist: readonly string[]): boolean {
  return denylist.some((flag) => token === flag || token.startsWith(flag + '='));
}

/** `-abc` 형태(단일 대시 + 문자만)의 클러스터 토큰에 위험한 글자가 하나라도 섞여 있으면 true. */
function matchesDangerousFlagCluster(token: string, letters: readonly string[]): boolean {
  if (!/^-[A-Za-z]+$/.test(token)) return false;
  return letters.some((letter) => token.includes(letter));
}

/**
 * 질문 세션 전용: find/git/rg/grep 명령별 위험 플래그(쓰기·임의실행·symlink 추종) 차단
 * (finding #2 bypass #5/#6, 라운드4 symlink-follow 클러스터).
 */
function questionBashDangerousFlagsGate(cmd: string): PermissionResult | null {
  const tokens = cmd.split(/\s+/).filter((t) => t.length > 0);
  const head = tokens[0];
  if (!head) return null;
  const denylist = DANGEROUS_FLAGS[head];
  const clusterLetters = DANGEROUS_FLAG_LETTERS[head];
  if (!denylist && !clusterLetters) return null;
  for (const t of tokens.slice(1)) {
    if (denylist && matchesDangerousFlag(t, denylist)) {
      return { behavior: 'deny', message: `질문 세션 Bash 위험 플래그 금지: ${cmd}` };
    }
    if (clusterLetters && matchesDangerousFlagCluster(t, clusterLetters)) {
      return { behavior: 'deny', message: `질문 세션 Bash symlink 추종 플래그 금지: ${cmd}` };
    }
  }
  return null;
}

// 라운드3 (a): 명령어 토큰 정확 일치. BASH_WHITELIST의 `^cat\b` 같은 접두사 정규식은 `\b`가
// 단어문자→비단어문자 경계에서도 성립하므로 `cat/evil`(레포에 커밋된 실행파일 경로)이나
// `git status-foo`(서브커맨드 아님) 같은 "명령어처럼 보이는 문자열"까지 통과시킨다 — Set 정확매치로 대체.
const QUESTION_BASH_COMMANDS = new Set(['git', 'ls', 'cat', 'grep', 'rg', 'find', 'head', 'tail', 'wc', 'pwd']);
const QUESTION_GIT_SUBCOMMANDS = new Set(['status', 'log', 'diff', 'show', 'branch']);

/** 질문 세션 전용: tokens[0](및 git이면 tokens[1])이 허용 목록과 정확히 일치해야 한다 (bypass #1, 라운드3). */
function questionCommandWordGate(cmd: string): PermissionResult | null {
  const deny: PermissionResult = {
    behavior: 'deny',
    message: `질문 세션 Bash 명령어가 허용 목록과 정확히 일치해야 합니다: ${cmd}`,
  };
  const tokens = cmd.split(/\s+/).filter((t) => t.length > 0);
  const head = tokens[0];
  if (!head || !QUESTION_BASH_COMMANDS.has(head)) return deny;
  if (head === 'git') {
    const sub = tokens[1];
    if (!sub || !QUESTION_GIT_SUBCOMMANDS.has(sub)) return deny;
  }
  return null;
}

/**
 * 질문 세션 Bash 게이트: (a) 명령어 토큰 정확 일치 → (기존) bashGate(화이트리스트 접두사 정규식+메타문자,
 * belt-and-braces로 유지) → 위험 플래그 → 인자 토큰 정책(따옴표/이스케이프, 플래그 경로, 포지셔널
 * 경로 탈출 + realpath/symlink confinement) 순으로 검사.
 */
function questionBashGate(repoDir: string, input: Record<string, unknown>): PermissionResult {
  const cmd = String(input.command ?? '').trim();
  const commandWordDeny = questionCommandWordGate(cmd);
  if (commandWordDeny) return commandWordDeny;
  const base = bashGate(input);
  if (base.behavior === 'deny') return base;
  return questionBashDangerousFlagsGate(cmd) ?? questionBashArgsGate(repoDir, cmd) ?? base;
}

/**
 * 질문 세션 Read 게이트: file_path 필수 + `~` 금지(라운드3 (b)) + repoDir 안쪽 실제 경로(symlink 포함)만 허용.
 * attachmentRoot(세션 첨부 디렉토리, 스펙 2026-09-13 §6)가 있으면 그 안쪽도 허용 — Read 전용 두 번째 루트로,
 * 같은 insideRepoReal(realpath 대칭 비교)을 쓴다. refRoots(이번 턴에 준비된 참조 repo 폴더, 스펙 2026-10-22 §5.3)도
 * 허용 루트다. Bash 게이트는 이 루트들을 모른다(레포 한정 유지).
 */
function questionReadGate(repoDir: string, attachmentRoot: string | null, refRoots: readonly string[], input: Record<string, unknown>): PermissionResult {
  const fp = input.file_path;
  if (typeof fp !== 'string' || fp.length === 0) {
    return { behavior: 'deny', message: '질문 세션 Read는 file_path가 필요합니다' };
  }
  if (fp.startsWith('~')) {
    return { behavior: 'deny', message: `질문 세션 경로에 ~ 사용 금지: ${fp}` };
  }
  const roots = attachmentRoot ? [repoDir, attachmentRoot, ...refRoots] : [repoDir, ...refRoots];
  if (insideAnyRoot(repoDir, roots, fp)) return { behavior: 'allow' };
  const refNote = refRoots.length > 0 ? ' 또는 참조 repo' : '';
  return {
    behavior: 'deny',
    message: attachmentRoot
      ? `질문 세션 Read는 레포 체크아웃 또는 세션 첨부 디렉토리${refNote} 안쪽 경로만 허용합니다: ${fp}`
      : `질문 세션 Read는 레포 체크아웃${refNote} 안쪽 경로만 허용합니다: ${fp}`,
  };
}

/**
 * Grep/Glob 공용: input.path가 문자열로 있으면 `~` 금지(라운드3 (b)) + repoDir 또는 refRoots(참조 repo 폴더) 안쪽
 * 실제 경로(symlink 포함)인지 검사, 없으면 allow(cwd=repoDir). attachmentRoot는 여기서 허용하지 않는다(Read 전용).
 */
function questionPathScopedGate(repoDir: string, refRoots: readonly string[], input: Record<string, unknown>, toolName: string): PermissionResult {
  const p = input.path;
  if (typeof p !== 'string' || p.length === 0) return { behavior: 'allow' };
  if (p.startsWith('~')) {
    return { behavior: 'deny', message: `질문 세션 경로에 ~ 사용 금지: ${p}` };
  }
  if (!insideAnyRoot(repoDir, [repoDir, ...refRoots], p)) {
    const refNote = refRoots.length > 0 ? ' 또는 참조 repo' : '';
    return { behavior: 'deny', message: `질문 세션 ${toolName}은 레포 체크아웃${refNote} 안쪽 경로만 허용합니다: ${p}` };
  }
  return { behavior: 'allow' };
}

// Windows 절대경로 형태(드라이브 문자 `C:`, UNC `\\server`, 현재 드라이브 루트 `\Windows`) — `/`로 시작하지 않아
// 위의 POSIX 검사를 빠져나간다. 상대 glob 패턴이 이렇게 시작할 일은 없으므로 플랫폼과 무관하게 거부한다.
const WINDOWS_ABSOLUTE_PATTERN = /^([A-Za-z]:|\\)/;

/**
 * Glob 게이트: path confinement(공용 — repoDir 또는 참조 repo 폴더, `~` 포함) + pattern이 `~`로 시작하거나(라운드3 (b))
 * 절대경로로 시작하거나 `..`를 포함하면 거부(pattern은 glob 패턴이지 정규식이 아니므로 경로 취급 — bypass #3:
 * `../../../etc/passwd`는 `/`나 `~`로 시작하지 않지만 여전히 레포를 탈출한다). 참조 repo는 pattern이 아니라 path로 지정한다.
 */
function questionGlobGate(repoDir: string, refRoots: readonly string[], input: Record<string, unknown>): PermissionResult {
  const pathResult = questionPathScopedGate(repoDir, refRoots, input, 'Glob');
  if (pathResult.behavior === 'deny') return pathResult;
  const pattern = input.pattern;
  if (typeof pattern === 'string' && pattern.startsWith('~')) {
    return { behavior: 'deny', message: `질문 세션 경로에 ~ 사용 금지: ${pattern}` };
  }
  if (typeof pattern === 'string' && (pattern.startsWith('/') || WINDOWS_ABSOLUTE_PATTERN.test(pattern) || pattern.includes('..'))) {
    return { behavior: 'deny', message: `질문 세션 Glob pattern은 절대 경로 또는 상위 디렉토리 탈출을 허용하지 않습니다: ${pattern}` };
  }
  return { behavior: 'allow' };
}

// Obsidian(계열) MCP 서버의 읽기전용 도구 allowlist — 사용자 결정(2026-08-30): QUESTION 세션에서
// Obsidian 쓰기/삭제는 불가능해야 한다. denylist가 아니라 allowlist인 이유: 서버가 둘(`obsidian-vault`,
// `obsidian`)이고 두 번째 서버의 정확한 도구 이름 목록을 모른다 — 모르는 도구를 안전 쪽(deny)으로 기본값
// 삼아야, 미래에 추가되는 쓰기형 도구(이름을 모르는)도 자동으로 막힌다.
const OBSIDIAN_READ_ALLOWLIST = new Set([
  'vault_read',
  'vault_list',
  'vault_get_document_map',
  'search_query',
  'search_simple',
  'tag_list',
  'active_file_get_path',
  'command_list',
]);

// 기타(Obsidian 아닌) MCP 서버용 변경 동사 denylist. Obsidian처럼 allowlist로 하면 `mcp__local-db__query`
// 같은 정상적인 읽기 도구까지 이름을 몰라서 막히므로, 여기는 반대로 "위험해 보이는 동사가 섞이면 차단"
// 방식을 쓴다 (`_`로 분리한 각 세그먼트를 검사 — 예: `execute_sql`의 `execute`, `delete_item`의 `delete`).
const MCP_MUTATING_VERBS = new Set([
  'write',
  'delete',
  'remove',
  'move',
  'copy',
  'patch',
  'append',
  'create',
  'update',
  'rename',
  'execute',
  'exec',
  'run',
  'insert',
  'upload',
  'put',
  'set',
  'drop',
  'truncate',
  'kill',
  'send',
  'post',
  'edit',
  'modify',
]);

/** 내장 DB 서버(`db-<id>`, dbMcp.ts) 도구 중 SQL 인자 없이 허용하는 것 (스펙 2026-10-02 §8.1). 입력은 바인딩 파라미터로만 쓰인다. */
export const DB_READ_TOOLS: ReadonlySet<string> = new Set(['list_tables', 'describe_table']);

function dbToolGate(
  toolName: string,
  tool: string,
  input: Record<string, unknown>,
  dialect: SqlDialect,
  scope = '질문 세션',
): PermissionResult {
  if (tool === 'query') {
    if (typeof input.sql !== 'string') return { behavior: 'deny', message: `${scope} DB 도구 입력에 SQL이 없습니다: ${toolName}` };
    const r = checkReadOnlySql(input.sql, dialect);
    return r.ok
      ? { behavior: 'allow' }
      : { behavior: 'deny', message: `${scope} DB 도구는 읽기 전용입니다 — ${r.reason}. SELECT 계열 단일 문장만 실행할 수 있습니다.` };
  }
  if (DB_READ_TOOLS.has(tool)) return { behavior: 'allow' };
  return { behavior: 'deny', message: `${scope}에서 허용되지 않은 DB 도구입니다: ${toolName}` };
}

/**
 * INTERVIEW 세션의 내장 DB 서버 게이트 (스펙 2026-10-14 §5). db-<id>가 아니면 null(기존 INTERVIEW 규칙 = allow).
 * 이번 턴에 붙이지 않은 db-N은 다른 소스가 이름을 흉내 낸 서버로 보고 deny.
 */
function interviewDbGate(
  toolName: string,
  input: Record<string, unknown>,
  dbServers: Record<string, SqlDialect>,
): PermissionResult | null {
  const rest = toolName.slice('mcp__'.length);
  const sepIdx = rest.indexOf('__');
  if (sepIdx === -1) return null;
  const server = rest.slice(0, sepIdx);
  const tool = rest.slice(sepIdx + 2);
  const dialect = dbServers[server];
  if (dialect) return dbToolGate(toolName, tool, input, dialect, '인터뷰');
  if (/^db-\d+$/.test(server)) return { behavior: 'deny', message: `이번 인터뷰에 붙이지 않은 DB 서버입니다: ${toolName}` };
  // 배포 작업 도구는 질문 세션 전용 — 인터뷰에는 붙이지 않으므로 이름을 흉내 낸 서버는 모두 deny.
  if (DEPLOY_SERVER_RE.test(server)) return { behavior: 'deny', message: `인터뷰에서는 배포 작업 도구를 사용할 수 없습니다: ${toolName}` };
  return null;
}

/**
 * 질문 세션 전용 MCP 게이트 (사용자 결정 2026-08-30): `mcp__<server>__<tool>`을 파싱해
 *  - 내장 DB 서버(dbServers에 등록된 db-<id>)는 dbToolGate — query의 SQL을 방언별 읽기 전용 검사(sqlReadOnly.ts), 도구 핸들러가 한 번 더 검사한다.
 *  - Obsidian 계열 서버(`obsidian`으로 시작, 대소문자 무시 — `obsidian-vault`, `obsidian` 둘 다 포함)는
 *    읽기 도구 allowlist만 통과(미지 도구는 기본 deny — vault_write/delete/move/copy/patch/append,
 *    command_execute, open_file 전부 여기서 막힌다).
 *  - 그 외 서버는 변경 동사 denylist(위 MCP_MUTATING_VERBS)로만 차단 — `mcp__local-db__query`처럼
 *    이름을 모르는 읽기 도구가 과차단되지 않게 한다.
 * INTERVIEW 게이트는 내장 DB 서버(db-<id>)만 interviewDbGate로 검사하고 나머지 `mcp__*`는 allow.
 */
function questionMcpGate(
  toolName: string,
  input: Record<string, unknown>,
  dbServers: Record<string, SqlDialect>,
  deployServers: string[],
): PermissionResult {
  const deny: PermissionResult = {
    behavior: 'deny',
    message: `질문 세션에서는 MCP 쓰기/실행 도구를 사용할 수 없습니다: ${toolName}`,
  };
  const rest = toolName.slice('mcp__'.length);
  const sepIdx = rest.indexOf('__');
  if (sepIdx === -1) return deny; // 서버/도구 구분자가 없는 형태 (예: `mcp__foo`) — malformed.
  const server = rest.slice(0, sepIdx);
  const tool = rest.slice(sepIdx + 2);
  if (server.length === 0 || tool.length === 0) return deny; // 서버 또는 도구명이 비어있음.

  // 내장 DB 서버(스펙 2026-10-02 §8.1)는 Obsidian/동사 규칙보다 먼저 — 'query'는 동사 denylist에 안 걸려 SQL 검사 없이 통과하므로.
  const dialect = dbServers[server];
  if (dialect) return dbToolGate(toolName, tool, input, dialect);
  if (/^db-\d+$/.test(server)) return deny; // 이번 턴에 붙이지 않은 db-N — 다른 소스가 이름을 흉내 낸 서버

  // 배포 작업 서버(`deploy-<taskId>`, deployMcp.ts): 이번 턴에 붙인 서버의 세 도구만, 인자도 API와 같은 규칙으로 본다.
  // 붙이지 않은 deploy-N은 다른 소스가 이름을 흉내 낸 서버라 deny.
  if (DEPLOY_SERVER_RE.test(server)) {
    if (!deployServers.includes(server)) return { behavior: 'deny', message: `이번 질문에 붙이지 않은 배포 작업 서버입니다: ${toolName}` };
    if (!DEPLOY_TOOLS.has(tool)) return { behavior: 'deny', message: `질문 세션에서 허용되지 않은 배포 작업 도구입니다: ${toolName}` };
    const r = checkDeployArgs(tool, input);
    return r.ok ? { behavior: 'allow' } : { behavior: 'deny', message: `배포 작업 도구 인자가 맞지 않습니다 — ${r.message}` };
  }

  if (server.toLowerCase().startsWith('obsidian')) {
    return OBSIDIAN_READ_ALLOWLIST.has(tool) ? { behavior: 'allow' } : deny;
  }

  const segments = tool.toLowerCase().split('_');
  if (segments.some((seg) => MCP_MUTATING_VERBS.has(seg))) return deny;
  return { behavior: 'allow' };
}

/**
 * INTERVIEW(기본): Write/Edit/MultiEdit은 docs/superpowers/** 로 경로 제한, Bash는 화이트리스트, 나머지 allow.
 *   (관리자가 승인 시작하는 세션이라 Read/Grep/Glob/Bash 인자에 경로 confinement가 없다 — 그대로 유지.)
 * QUESTION: default-deny — Read/Grep/Glob는 `~` 금지 + repoDir 안쪽 실제 경로(symlink 해소 후)로
 *   confinement(Glob은 pattern의 `~`/`..`도 차단), 읽기전용 Bash는 (a) 명령어 토큰이 허용 목록과 정확히
 *   일치해야 하고(화이트리스트 접두사 정규식만으로는 `cat/evil` 같은 "명령어처럼 보이는 경로"를 못 거른다),
 *   그 위에 화이트리스트+메타문자, (b) 명령별 위험 플래그 정확매치(find -delete/-exec.../-fprint0...,
 *   git --output, rg --pre/-z...), (c) 인자 토큰 정책(따옴표·백슬래시 전면 금지 + 포지셔널 인자 경로 탈출
 *   금지 + realpath/symlink confinement + 플래그 인자 경로문자 전면 금지)을 추가 차단, mcp__*는
 *   questionMcpGate로 검사(Obsidian 계열은 읽기 도구 allowlist, 기타 서버는 변경 동사 denylist —
 *   사용자 결정 2026-08-30, 상세는 questionMcpGate 주석 참고).
 *   쓰기형·미지 도구는 전부 deny(이름 모를 미래 도구도 자동 차단). Q&A 산출물은 대화 텍스트뿐이라 Write
 *   예외가 필요 없다.
 *   attachmentRoot(스펙 2026-09-13 §6, 세션 첨부 디렉토리 `{dir}/question-{sid}`)가 주어지면 **Read만** 그 안쪽도
 *   허용한다(원본 + Tika sidecar .txt를 에이전트가 읽는 경로). Grep/Glob/Bash는 여전히 repoDir 한정이고 `~` 금지도
 *   그대로. null/미지정이면 종전과 동일. INTERVIEW 게이트는 이 인자를 무시한다(애초에 경로 confinement 없음).
 *   refRoots(스펙 2026-10-22 §5.3, 이번 턴에 준비에 성공한 참조 repo 폴더 `{체크아웃 루트}/_refs/{sid}/{catalogId}`)가 주어지면
 *   **Read·Grep·Glob**이 그 안쪽도 허용한다 — Read는 file_path, Grep/Glob은 path로 지정한다(`~` 금지와 Glob pattern의
 *   절대경로·`..`·`~` 금지는 그대로). 판정은 attachmentRoot와 같은 insideRepoReal을 루트마다 적용한다(insideAnyRoot). **Bash는 바뀌지 않는다** —
 *   대상 체크아웃 안의 상대 경로만. 빈 배열/미지정이면 종전과 동일. 절대경로가 아닌 항목(빈 문자열 포함)은 버린다: 빈 루트는
 *   `path.relative`가 서비스 프로세스 cwd로 풀어 인터뷰 서비스 자신의 폴더를 열어 버린다. INTERVIEW 게이트는 이 인자도 무시한다.
 */
/**
 * 질문 세션 WebFetch(2026-12-18): https 주소이고 호스트가 허용 목록의 항목이거나 그 하위 도메인일 때만 허용한다.
 * 사용자 정보(user:pass@)·기본이 아닌 포트·IP 주소는 거부한다. 목록이 비면 항상 거부(종전과 같음).
 * WebFetch는 리다이렉트를 따라가지 않고 다른 호스트로의 이동을 모델에 알리므로, 다음 호출도 이 게이트를 다시 지난다.
 */
export function questionWebFetchGate(hosts: string[], input: Record<string, unknown>): PermissionResult {
  const deny = (why: string): PermissionResult => ({
    behavior: 'deny',
    message: hosts.length === 0
      ? '질문 세션에서는 WebFetch 도구를 사용할 수 없습니다 (읽기 전용 Q&A)'
      : `질문 세션 WebFetch는 https://(${hosts.join(', ')}) 주소만 열 수 있습니다: ${why}`,
  });
  if (hosts.length === 0) return deny('허용 호스트 없음');
  let u: URL;
  try {
    u = new URL(String(input.url ?? ''));
  } catch {
    return deny('주소 형식 오류');
  }
  if (u.protocol !== 'https:') return deny('https만 허용');
  if (u.username || u.password) return deny('사용자 정보가 든 주소');
  if (u.port !== '') return deny('기본이 아닌 포트');
  const host = u.hostname.toLowerCase().replace(/\.$/, '');
  if (!hosts.some((h) => host === h || host.endsWith('.' + h))) return deny(`허용되지 않은 호스트 ${host}`);
  return { behavior: 'allow' };
}

export function buildCanUseTool(
  repoDir: string,
  kind: SessionKind = 'INTERVIEW',
  attachmentRoot: string | null = null,
  dbServers: Record<string, SqlDialect> = {},
  refRoots: string[] = [],
  webFetchHosts: string[] = [],
  deployServers: string[] = [],
): CanUseTool {
  if (kind === 'QUESTION') {
    const refs = refRoots.filter((r) => typeof r === 'string' && isAbsolute(r));
    return async (toolName, input) => {
      if (toolName === 'WebFetch') return questionWebFetchGate(webFetchHosts, input);
      if (toolName === 'Bash') return questionBashGate(repoDir, input);
      if (toolName === 'Read') return questionReadGate(repoDir, attachmentRoot, refs, input);
      if (toolName === 'Grep') return questionPathScopedGate(repoDir, refs, input, 'Grep');
      if (toolName === 'Glob') return questionGlobGate(repoDir, refs, input);
      if (toolName.startsWith('mcp__')) return questionMcpGate(toolName, input, dbServers, deployServers);
      return { behavior: 'deny', message: `질문 세션에서는 ${toolName} 도구를 사용할 수 없습니다 (읽기 전용 Q&A)` };
    };
  }
  const allowedWriteRoot = resolve(repoDir, 'docs/superpowers');
  return async (toolName, input) => {
    if (toolName === 'Write' || toolName === 'Edit' || toolName === 'MultiEdit') {
      const fp = String(input.file_path ?? '');
      const abs = resolve(repoDir, fp);
      if (isWithin(allowedWriteRoot, abs)) {
        return { behavior: 'allow' };
      }
      return { behavior: 'deny', message: 'Write confined to docs/superpowers/**' };
    }
    if (toolName === 'Bash') return bashGate(input);
    if (toolName.startsWith('mcp__')) {
      const db = interviewDbGate(toolName, input, dbServers);
      if (db) return db;
    }
    // Read/Grep/Glob/Skill and other inspection tools are allowed.
    return { behavior: 'allow' };
  };
}
