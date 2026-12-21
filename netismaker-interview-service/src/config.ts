import path from 'node:path';

export interface Config {
  apiBaseUrl: string;
  workerApiKey: string;
  workerId: string;
  claimPollIntervalMs: number;
  heartbeatIntervalMs: number;
  superpowersPluginPath: string;
  /** Optional override for the claude CLI binary; auto-resolved by resolveClaudeCli() when unset. */
  claudeCliPath?: string;
  /** 인터뷰 1세션 최대 assistant 질문 턴(초과 시 FAILED). 무력한 비용 가드를 대체하는 실효 백스톱. */
  maxTurns: number;
  /** 이 턴 수 이상이면 force-finish(정규 형식 plan 강제 요청) 프롬프트 사용. 기본 maxTurns-1. */
  forceFinishTurns: number;
  /** 한 claim(턴 전체)의 wall-clock 상한(ms). 초과 시 SDK abort + FAILED 보고. 기본 30분. */
  turnTimeoutMs: number;
  /** 참조 repo 하나당 받기 상한(ms). 넘으면 그 참조만 ⚠(시간 초과)로 끝나고 턴은 계속된다. 기본 5분 (스펙 2026-10-24 §5.1). */
  refTimeoutMs: number;
  /** 비공개 GitHub 레포 clone용(선택). Java 워커와 같은 GITHUB_PAT. */
  githubPat?: string;
  /** 사내 GitLab clone용(선택). Java 워커와 같은 GITLAB_TOKEN. */
  gitlabToken?: string;
  /** 동시에 돌릴 턴 수(INTERVIEW_CONCURRENCY, 기본 1 = 직렬). 질문·인터뷰 공용 큐에서 최대 N건을 함께 claim한다. */
  concurrency: number;
  /** 서비스 하트비트(POST /worker/heartbeat) 간격 ms(WORKER_HEARTBEAT_INTERVAL_MS, 기본 20초) — 관리 화면 alive 기준 60초보다 짧게. */
  workerHeartbeatIntervalMs: number;
  /** claude 로그인 판정 간격 ms(CLAUDE_AUTH_CHECK_INTERVAL_MS, 기본 5분, 스펙 2026-11-02 §3). */
  claudeAuthCheckIntervalMs: number;
  /**
   * 간단 인터뷰(superpowers 끔)의 입력 폼(INTERVIEW_FORM_ENABLED, 기본 꺼짐 — 스펙 2026-12-03 §8). 켜면 kickoff에 질문 표기 절이 붙고
   * 질문 보고에서 폼(`surface`)을 추출한다. 'true'(대소문자·앞뒤 공백 무시)만 켜고 그 밖의 값은 모두 꺼짐이다.
   */
  formEnabled: boolean;
  /**
   * 켬(superpowers) 인터뷰의 입력 폼(INTERVIEW_FORM_SUPERPOWERS_ENABLED, 기본 꺼짐 — 스펙 2026-12-11 §5.1). `formEnabled`와 독립이다.
   * 켜면 켬 kickoff에 선택 질문 표기 안내가, 켬 resume마다 재안내가 붙고 질문 보고에서 폼을 추출한다. 'true'(대소문자·앞뒤 공백 무시)만 켠다.
   */
  formSuperpowersEnabled: boolean;
  /**
   * 질문 세션 WebFetch 허용 호스트(QUESTION_WEBFETCH_HOSTS, 쉼표 구분, 기본 boho.or.kr,spring.io,nvd.nist.gov).
   * 각 항목과 그 하위 도메인의 https 주소만 허용한다. 빈 문자열이면 질문 세션 WebFetch를 끈다(종전과 같음).
   */
  questionWebFetchHosts: string[];
  /**
   * 이 서비스가 claim할 세션 종류(INTERVIEW_KINDS, 쉼표 구분·대소문자 무시, 기본 둘 다). 원격 PC는 보통 QUESTION만.
   * 모르는 값이 있으면 loadConfig가 던진다.
   */
  kinds: SessionKindName[];
  /** claim 전 여유 메모리 하한 MB(INTERVIEW_MIN_FREE_MB, 0 이상 정수, 기본 0 = 검사 안 함). 모자라면 그 poll은 claim을 쉰다. */
  minFreeMb: number;
  /**
   * 원격 PC의 작업 루트(INTERVIEW_WORK_ROOT, 절대경로). 있으면 이 PC는 API와 파일시스템을 공유하지 않는 원격 서비스로
   * 동작한다(claim에 remoteReady=true). 없으면 API PC의 서비스 — 예전과 같다.
   */
  workRoot?: string;
}

export type SessionKindName = 'QUESTION' | 'INTERVIEW';
const SESSION_KINDS: readonly SessionKindName[] = ['QUESTION', 'INTERVIEW'];

export const DEFAULT_QUESTION_WEBFETCH_HOSTS = 'boho.or.kr,spring.io,nvd.nist.gov';

/** 쉼표 구분 호스트 목록 → 소문자·앞뒤 공백·끝 점 제거, 빈 항목·스킴/경로/포트가 섞인 항목은 버린다. */
export function hostList(raw: string): string[] {
  return raw
    .split(',')
    .map((h) => h.trim().toLowerCase().replace(/\.$/, ''))
    .filter((h) => /^[a-z0-9-]+(\.[a-z0-9-]+)+$/.test(h));
}

function req(env: Record<string, string | undefined>, key: string): string {
  const v = env[key];
  if (!v) throw new Error(`Missing required env: ${key}`);
  return v;
}

function num(env: Record<string, string | undefined>, key: string, dflt: number): number {
  const v = env[key];
  return v === undefined ? dflt : Number(v);
}

/**
 * setTimeout이 받는 가장 긴 지연(ms, 2^31-1 ≈ 24.8일). 넘는 값은 Node가 경고와 함께 1ms로 바꾸므로 모든 턴·참조가 바로 끊긴다 —
 * 기간 설정은 이 값으로 줄인다(config `posNum`과 러너의 이중 방어).
 */
export const MAX_TIMER_MS = 2_147_483_647;

/**
 * 양수 기간(ms) env — 비숫자('30m')/0/음수는 경고 후 기본값 폴백. NaN이 setTimeout에
 * 들어가면 1ms로 클램프돼 모든 턴이 즉시 abort+FAILED되는 워커 전면 장애가 되므로,
 * 오설정은 여기서 무해화한다. 타이머 한도(`MAX_TIMER_MS`)를 넘는 값도 같은 이유로 경고 후 그 한도로 줄인다.
 */
function posNum(env: Record<string, string | undefined>, key: string, dflt: number): number {
  const v = env[key];
  if (v === undefined) return dflt;
  const n = Number(v);
  if (!Number.isFinite(n) || n <= 0) {
    // eslint-disable-next-line no-console
    console.warn(`[config] ${key}=${v} 무시 — 양수 ms가 아님, 기본값 ${dflt} 사용`);
    return dflt;
  }
  if (n > MAX_TIMER_MS) {
    // eslint-disable-next-line no-console
    console.warn(`[config] ${key}=${v} — 타이머 한도를 넘어 ${MAX_TIMER_MS}ms로 줄임`);
    return MAX_TIMER_MS;
  }
  return n;
}

/** 양의 정수 env — 비정수·0·음수는 경고 후 기본값 폴백(posNum과 같은 규칙). */
function posInt(env: Record<string, string | undefined>, key: string, dflt: number): number {
  const v = env[key];
  if (v === undefined || v === '') return dflt;
  const n = Number(v);
  if (!Number.isInteger(n) || n <= 0) {
    // eslint-disable-next-line no-console
    console.warn(`[config] ${key}=${v} 무시 — 양의 정수가 아님, 기본값 ${dflt} 사용`);
    return dflt;
  }
  return n;
}

/** INTERVIEW_KINDS — 쉼표 구분·공백 제거·대소문자 무시. 비었거나 없으면 둘 다, 모르는 값이 하나라도 있으면 던진다. */
function kindList(env: Record<string, string | undefined>): SessionKindName[] {
  const raw = env.INTERVIEW_KINDS;
  if (raw === undefined || raw.trim() === '') return [...SESSION_KINDS];
  const out: SessionKindName[] = [];
  for (const part of raw.split(',')) {
    const k = part.trim().toUpperCase();
    if (k === '') continue;
    if (!(SESSION_KINDS as readonly string[]).includes(k)) {
      throw new Error(`INTERVIEW_KINDS에 알 수 없는 값: ${part.trim()} (QUESTION, INTERVIEW만 가능)`);
    }
    if (!out.includes(k as SessionKindName)) out.push(k as SessionKindName);
  }
  return out.length > 0 ? out : [...SESSION_KINDS];
}

/** 0 이상의 정수 env — 아니면 던진다(메모리 하한을 조용히 0으로 돌리면 보호가 사라진다). */
function nonNegInt(env: Record<string, string | undefined>, key: string, dflt: number): number {
  const v = env[key];
  if (v === undefined || v.trim() === '') return dflt;
  const n = Number(v);
  if (!Number.isInteger(n) || n < 0) throw new Error(`${key}=${v} — 0 이상의 정수여야 합니다`);
  return n;
}

function absPath(env: Record<string, string | undefined>, key: string): string | undefined {
  const v = env[key]?.trim();
  if (!v) return undefined;
  if (!path.isAbsolute(v)) throw new Error(`${key}=${v} — 절대경로여야 합니다`);
  return v;
}

export function loadConfig(env: Record<string, string | undefined> = process.env): Config {
  return {
    apiBaseUrl: req(env, 'API_BASE_URL'),
    workerApiKey: req(env, 'WORKER_API_KEY'),
    workerId: req(env, 'WORKER_ID'),
    claimPollIntervalMs: num(env, 'CLAIM_POLL_INTERVAL_MS', 3000),
    heartbeatIntervalMs: num(env, 'HEARTBEAT_INTERVAL_MS', 15000),
    superpowersPluginPath: req(env, 'SUPERPOWERS_PLUGIN_PATH'),
    // Auth = subscription via the local claude CLI (Phase-0 spike 00b). No ANTHROPIC_API_KEY.
    claudeCliPath: env.CLAUDE_CLI,
    maxTurns: num(env, 'INTERVIEW_MAX_TURNS', 20),
    forceFinishTurns: num(env, 'INTERVIEW_FORCE_FINISH_TURNS', 19),
    turnTimeoutMs: posNum(env, 'INTERVIEW_TURN_TIMEOUT_MS', 1_800_000),
    refTimeoutMs: posNum(env, 'INTERVIEW_REF_TIMEOUT_MS', 300_000),
    githubPat: env.GITHUB_PAT || undefined,
    gitlabToken: env.GITLAB_TOKEN || undefined,
    concurrency: posInt(env, 'INTERVIEW_CONCURRENCY', 1),
    workerHeartbeatIntervalMs: posNum(env, 'WORKER_HEARTBEAT_INTERVAL_MS', 20_000),
    claudeAuthCheckIntervalMs: posNum(env, 'CLAUDE_AUTH_CHECK_INTERVAL_MS', 300_000),
    formEnabled: env.INTERVIEW_FORM_ENABLED?.trim().toLowerCase() === 'true',
    formSuperpowersEnabled: env.INTERVIEW_FORM_SUPERPOWERS_ENABLED?.trim().toLowerCase() === 'true',
    questionWebFetchHosts: hostList(env.QUESTION_WEBFETCH_HOSTS ?? DEFAULT_QUESTION_WEBFETCH_HOSTS),
    kinds: kindList(env),
    minFreeMb: nonNegInt(env, 'INTERVIEW_MIN_FREE_MB', 0),
    workRoot: absPath(env, 'INTERVIEW_WORK_ROOT'),
  };
}
