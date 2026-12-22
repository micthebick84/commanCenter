import { createWriteStream } from 'node:fs';
import * as fsp from 'node:fs/promises';
import * as nodePath from 'node:path';
import { Readable } from 'node:stream';
import { pipeline } from 'node:stream/promises';
import type { DeployToolBody } from '../sdk/deployArgs.js';
import type {
  InterviewClaimResponse,
  WorkerActivityRequest,
  WorkerHeartbeatRequest,
  WorkerMockupRequest,
  WorkerMockupResponse,
  WorkerPlanRequest,
  WorkerQuestionRequest,
  WorkerRateLimitRequest,
} from '../types.js';

type FetchLike = typeof fetch;
interface ClientConfig {
  apiBaseUrl: string;
  workerApiKey: string;
  workerId: string;
  /** claim할 세션 종류(INTERVIEW_KINDS). 있으면 claim URL에 `&kinds=`로 늘 붙인다. */
  kinds?: string[];
  /** 원격 PC(작업 루트 설정됨)면 true — claim에 `&remoteReady=true`를 붙인다. 아니면 칸을 보내지 않는다. */
  remoteReady?: boolean;
}

/** 목업 게시 1회 상한(ms) — 200KB 본문 + DB 쓰기. */
export const MOCKUP_POST_TIMEOUT_MS = 30_000;

/** 배포 작업 도구 1회 상한(ms) — API가 docker 20초 + HTTP 15초까지 걸리고 동시 실행 자리를 5초 기다린다. */
export const DEPLOY_TOOL_TIMEOUT_MS = 45_000;

/**
 * 활동 배치 전송 1회 상한(ms). 배치는 작고 API는 보통 바로 답한다 — API가 멈춰도 활동 전송기(ActivityPoster)의 stop()이 이 시간
 * 안에 끝나게 한다(시간 초과 뒤에 줄 선 배치는 전송기가 버린다).
 */
export const ACTIVITY_POST_TIMEOUT_MS = 10_000;

/**
 * 턴 결과 보고(question·plan·fail) **시도 하나**의 상한(ms). API가 연결은 받고 답하지 않아도 보고가 끝나게 한다 — 시도마다 새로 건다.
 * 처리기가 느려 끊겨도 해가 없다: 서버가 세션 행을 잠가 보고를 한 번만 반영하므로 재시도는 409를 받고 성공으로 끝난다({@link JavaApiClient.report}).
 * 최악: 시도 8번 × 20초 + 재시도 대기 합계 60초 = 약 220초, 결과 보고가 실패하면 러너가 실패 보고(같은 상한)를 한 번 더 보내 약 440초 — 여기에
 * 활동 전송기 정리(10초)와 사용량 보고 드레인(10초)을 더해도 서버가 하트비트 두절로 턴을 되돌리는 600초 안이다(보고를 시작하면 하트비트는 멈춘다).
 */
export const REPORT_ATTEMPT_TIMEOUT_MS = 20_000;

/**
 * 사용량(구독 한도) 보고 1회 상한(ms). 바디가 작고 API는 보통 바로 답한다 — API가 멈춰도 턴 끝의 사용량 보고 드레인(RateLimitReporter.flush)이
 * 이 시간 안에 끝나게 한다(시간 초과 뒤에 줄 선 보고는 보고기가 버린다).
 */
export const RATE_LIMIT_POST_TIMEOUT_MS = 10_000;

/**
 * claim 1회 상한(ms). 일부러 넉넉하다 — 서버가 세션을 배정한 뒤 응답 전에 끊으면 그 세션은 RUNNING에 묶였다가 하트비트 두절(600초)로 되돌려지고
 * 자동 재개 횟수(턴당 2회)를 하나 쓴다. 보통은 바로 답하고, DB 연결이 모자라면 배정·DB 접속정보·제안 후보·배포 작업 조회가 저마다 20초(API의
 * 연결 대기 상한)까지 기다린다. 첨부 렌더링은 기다리지 않는다(서버가 그 세션을 건너뛴다).
 */
export const CLAIM_TIMEOUT_MS = 120_000;

/** 기동 알림 1회 상한(ms) — 서버가 이 워커의 RUNNING 세션마다 따로 트랜잭션을 돈다. 끊겨도 다시 알리면 된다(이미 되돌린 세션은 서버가 건너뛴다). */
export const STARTUP_TIMEOUT_MS = 120_000;

/**
 * 하트비트(서비스·세션) 1회 상한(ms) — 기본 보내는 간격(20초·15초)보다 짧게. 서비스 하트비트는 앞 보고가 끝나야 다음을 보내므로 하나가 멈추면
 * 그동안 이 PC가 죽은 것으로 보인다(관리 화면 60초, 질문 세션 이어받기 10분).
 */
export const HEARTBEAT_TIMEOUT_MS = 10_000;

/** 원격 DB 프록시 호출 1회 상한(ms) — API 문장 제한 30초 + 왕복 여유. */
export const DB_TOOL_TIMEOUT_MS = 60_000;

/** 첨부 1개 내려받기 상한(ms) — 하나가 멈춰도 턴 상한(30분)까지 자리를 쥐지 않게 한다. */
export const ATTACHMENT_DOWNLOAD_TIMEOUT_MS = 120_000;

/** 정리 후보 조회 1회에 보낼 세션 id 상한 — API 한도와 같다. */
const CLEANUP_BATCH = 1000;

/** 정리 후보 조회 1회 상한(ms) — API가 멈춰도 원격 청소기 회차가 끝없이 걸려 있지 않게 한다(세션 1000개 IN 조회 2번 + 왕복 여유). */
export const CLEANUP_CANDIDATES_TIMEOUT_MS = 30_000;

export type CallDeployToolResult =
  | { ok: true; toolOk: boolean; text: string; truncated: boolean }
  | { ok: false; status: number | null; message: string };

export type PostMockupResult =
  | { ok: true; mockup: WorkerMockupResponse }
  | { ok: false; status: number | null; message: string };

/** HTTP 상태를 보존하는 에러 — ActivityPoster가 404(구 Java)를 식별해 비활성화한다. */
export class HttpStatusError extends Error {
  constructor(
    public readonly status: number,
    message: string,
  ) {
    super(message);
  }
}

/** 턴 결과 보고(question·plan·fail)의 재시도 설정. */
export interface ReportRetry {
  /** 재시도 전 대기(ms) — 길이가 최대 재시도 횟수다. */
  delaysMs: number[];
  sleep: (ms: number) => Promise<void>;
}

/** API 재기동(Windows bootRun 약 10–20초)을 넉넉히 넘기는 합계 약 60초. */
const DEFAULT_REPORT_RETRY: ReportRetry = {
  delaysMs: [1_000, 2_000, 4_000, 8_000, 15_000, 15_000, 15_000],
  sleep: (ms) => new Promise((resolve) => setTimeout(resolve, ms)),
};

export class JavaApiClient {
  /** callDbTool JSON-RPC id 카운터. */
  private dbRpcSeq = 0;

  constructor(
    private readonly cfg: ClientConfig,
    private readonly fetchFn: FetchLike = fetch,
    private readonly reportRetry: ReportRetry = DEFAULT_REPORT_RETRY,
  ) {}

  private headers(): Record<string, string> {
    return {
      'Content-Type': 'application/json',
      'X-Worker-API-Key': this.cfg.workerApiKey,
    };
  }

  private url(path: string): string {
    return `${this.cfg.apiBaseUrl}${path}`;
  }

  /** workerId 쿼리파라미터 — Java 워커 엔드포인트는 모두 @RequestParam String workerId(필수)를 받는다. */
  private wq(): string {
    return `workerId=${encodeURIComponent(this.cfg.workerId)}`;
  }

  /**
   * 기동 알림 — 이전 프로세스가 잡고 있던 RUNNING 세션을 API가 되돌리게 한다(첫 claim 전에 1회).
   * 404(알림을 모르는 구 API)면 null, 그 밖의 비정상 응답은 HttpStatusError, {@link STARTUP_TIMEOUT_MS}를 넘기면 TimeoutError.
   */
  async startup(): Promise<{ released: number[]; failed: number[] } | null> {
    const res = await this.fetchFn(this.url(`/worker/interviews/startup?${this.wq()}`), {
      method: 'POST',
      headers: this.headers(),
      signal: AbortSignal.timeout(STARTUP_TIMEOUT_MS),
    });
    if (res.status === 404) return null;
    if (!res.ok) throw new HttpStatusError(res.status, `startup failed: ${res.status}`);
    return (await res.json()) as { released: number[]; failed: number[] };
  }

  /** 세션 단위 호출의 `&claimSeq=N` — 순번이 없으면(옛 API의 claim) 칸을 보내지 않는다(API는 칸이 없으면 순번 검사를 건너뛴다). */
  private seqQs(claimSeq: number | undefined): string {
    return typeof claimSeq === 'number' ? `&claimSeq=${claimSeq}` : '';
  }

  /**
   * 이 claim(턴) 전용 손잡이 — 그 턴의 세션 단위 호출이 모두 이 claim의 순번을 싣는다. 러너는 턴을 시작할 때 하나 만들고 그 턴의
   * 보고·하트비트·첨부·목업·배포 도구 호출을 모두 이것으로 보낸다({@link TurnClient}).
   */
  forTurn(claim: Pick<InterviewClaimResponse, 'claimSeq'>): TurnClient {
    return new TurnClient(this, typeof claim.claimSeq === 'number' ? claim.claimSeq : undefined);
  }

  /** 할 일이 없으면(204) null. {@link CLAIM_TIMEOUT_MS}를 넘기면 TimeoutError — 서버는 이미 세션을 배정했을 수 있다. */
  async claim(): Promise<InterviewClaimResponse | null> {
    // workerId is a QUERY param (LOCKED CONTRACT); auth is the X-Worker-API-Key header.
    let qs = `workerId=${encodeURIComponent(this.cfg.workerId)}`;
    if (this.cfg.kinds && this.cfg.kinds.length > 0) qs += `&kinds=${this.cfg.kinds.join(',')}`;
    if (this.cfg.remoteReady) qs += '&remoteReady=true';
    const res = await this.fetchFn(this.url(`/worker/interviews/claim?${qs}`), {
      method: 'POST',
      headers: this.headers(),
      signal: AbortSignal.timeout(CLAIM_TIMEOUT_MS),
    });
    if (res.status === 204) return null;
    if (!res.ok) throw new Error(`claim failed: ${res.status}`);
    return (await res.json()) as InterviewClaimResponse;
  }

  /**
   * 턴 결과 보고(question·plan·fail). 턴이 끝난 순간 API가 재기동 중이면 결과를 잃지 않게 네트워크 오류·5xx는
   * reportRetry 간격으로 다시 보낸다. 서버는 RUNNING이고 이 워커가 쥔 세션에만 기록하므로(아니면 409) 같은
   * 보고가 두 번 반영되지는 않는다 — 그래서 재시도에서 받은 409는 "앞선 시도가 이미 반영됐는데 응답만 잃었다"로
   * 보고 성공 처리한다(그사이 사용자가 세션을 끝냈어도 이 결과는 더 쓸 데가 없다). 첫 시도의 409와 그 밖의 4xx는
   * 재시도 없이 HttpStatusError, 재시도를 다 써도 안 되면 마지막 원인으로 던진다. 시도마다 {@link REPORT_ATTEMPT_TIMEOUT_MS} 시간 제한을 새로
   * 건다(한 신호를 재사용하면 첫 시간 초과 뒤 모든 재시도가 바로 끊긴다) — 시간 초과(TimeoutError)는 네트워크 오류처럼 다시 보낸다.
   */
  private async report(path: string, init: RequestInit, label: string): Promise<void> {
    const delays = this.reportRetry.delaysMs;
    for (let attempt = 0; ; attempt++) {
      let failure: Error;
      try {
        const res = await this.fetchFn(this.url(path), { ...init, signal: AbortSignal.timeout(REPORT_ATTEMPT_TIMEOUT_MS) });
        if (res.ok) return;
        if (res.status === 409 && attempt > 0) {
          // eslint-disable-next-line no-console
          console.warn(`[java-client] ${label}: 재시도에서 409 — 앞선 시도가 이미 반영된 것으로 본다`);
          return;
        }
        failure = new HttpStatusError(res.status, `${label} failed: ${res.status}`);
        if (res.status < 500) throw failure;
      } catch (err) {
        if (err instanceof HttpStatusError && err.status < 500) throw err;
        failure = err as Error;
      }
      if (attempt >= delays.length) throw failure;
      // eslint-disable-next-line no-console
      console.warn(
        `[java-client] ${label}: ${failure.message} — ${delays[attempt]}ms 뒤 재시도 (${attempt + 1}/${delays.length})`,
      );
      await this.reportRetry.sleep(delays[attempt]!);
    }
  }

  /**
   * `claimSeq`는 그 턴의 claim 순번이다 — 턴 안에서는 {@link forTurn}의 손잡이로 부른다(순번이 늘 자기 claim의 것). 세션 단위 호출의
   * 순번 인자는 모두 필수다(값은 undefined일 수 있다 = 옛 API의 claim): 손잡이를 거치지 않은 호출이 순번을 조용히 빠뜨리지 못하게 한다.
   */
  async postQuestion(id: number, body: WorkerQuestionRequest, claimSeq: number | undefined): Promise<void> {
    await this.report(
      `/worker/interviews/${id}/question?${this.wq()}${this.seqQs(claimSeq)}`,
      { method: 'POST', headers: this.headers(), body: JSON.stringify(body) },
      'question',
    );
  }

  async postPlan(id: number, body: WorkerPlanRequest, claimSeq: number | undefined): Promise<void> {
    await this.report(
      `/worker/interviews/${id}/plan?${this.wq()}${this.seqQs(claimSeq)}`,
      { method: 'POST', headers: this.headers(), body: JSON.stringify(body) },
      'plan',
    );
  }

  /**
   * 활동 배치 전송 — 실패 처리(폐기/비활성화)는 호출자(ActivityPoster) 책임. {@link ACTIVITY_POST_TIMEOUT_MS}를 넘기면
   * 이름이 `TimeoutError`인 오류로 끝난다(AbortSignal.timeout의 사유).
   */
  async postActivity(id: number, body: WorkerActivityRequest): Promise<void> {
    const res = await this.fetchFn(this.url(`/worker/interviews/${id}/activity?${this.wq()}`), {
      method: 'POST',
      headers: this.headers(),
      body: JSON.stringify(body),
      signal: AbortSignal.timeout(ACTIVITY_POST_TIMEOUT_MS),
    });
    if (!res.ok) throw new HttpStatusError(res.status, `activity failed: ${res.status}`);
  }

  /**
   * 목업 게시 — 던지지 않고 재시도하지 않는다(멱등이 아니라 report() 금지: 같은 name을 두 번 보내면 버전이 둘 생긴다).
   * 실패 사유는 서버 JSON `message`(비어 있지 않은 문자열), 없으면 `HTTP {status}`, 네트워크 오류·시간 초과는 status null.
   */
  async postMockup(sessionId: number, body: WorkerMockupRequest, claimSeq: number | undefined): Promise<PostMockupResult> {
    try {
      const res = await this.fetchFn(this.url(`/worker/interviews/${sessionId}/mockups?${this.wq()}${this.seqQs(claimSeq)}`), {
        method: 'POST',
        headers: this.headers(),
        body: JSON.stringify(body),
        signal: AbortSignal.timeout(MOCKUP_POST_TIMEOUT_MS),
      });
      if (res.ok) {
        return { ok: true, mockup: (await res.json()) as WorkerMockupResponse };
      }
      let message = `HTTP ${res.status}`;
      try {
        const parsed = (await res.json()) as { message?: unknown } | null;
        const m = parsed && typeof parsed === 'object' ? parsed.message : undefined;
        if (typeof m === 'string' && m.trim() !== '') message = m;
      } catch {
        // JSON이 아닌 오류 바디(프록시 HTML 등) — 상태 코드로 대신한다
      }
      return { ok: false, status: res.status, message };
    } catch {
      return { ok: false, status: null, message: '네트워크 오류' };
    }
  }

  /**
   * 배포 작업 도구 호출 — 던지지 않고 재시도하지 않는다(도구 호출은 에이전트가 결과를 보고 다시 정한다).
   * 200이면 도구 결과(`ok:false`도 200), 그 밖은 서버 JSON `message`(비어 있지 않은 문자열), 없으면 `HTTP {status}`,
   * 네트워크 오류·시간 초과는 status null.
   */
  async callDeployTool(
    sessionId: number,
    taskId: number,
    body: DeployToolBody,
    claimSeq: number | undefined,
  ): Promise<CallDeployToolResult> {
    try {
      const res = await this.fetchFn(this.url(`/worker/interviews/${sessionId}/deploy-tools/${taskId}?${this.wq()}${this.seqQs(claimSeq)}`), {
        method: 'POST',
        headers: this.headers(),
        body: JSON.stringify(body),
        signal: AbortSignal.timeout(DEPLOY_TOOL_TIMEOUT_MS),
      });
      if (res.ok) {
        const j = (await res.json()) as { ok?: unknown; text?: unknown; truncated?: unknown } | null;
        return {
          ok: true,
          toolOk: j?.ok === true,
          text: typeof j?.text === 'string' ? j.text : '',
          truncated: j?.truncated === true,
        };
      }
      let message = `HTTP ${res.status}`;
      try {
        const parsed = (await res.json()) as { message?: unknown } | null;
        const m = parsed && typeof parsed === 'object' ? parsed.message : undefined;
        if (typeof m === 'string' && m.trim() !== '') message = m;
      } catch {
        // JSON이 아닌 오류 바디(프록시 HTML 등) — 상태 코드로 대신한다
      }
      return { ok: false, status: res.status, message };
    } catch {
      return { ok: false, status: null, message: '네트워크 오류' };
    }
  }

  /**
   * 원격 DB 프록시 호출 — API `POST /mcp/db/{connectionId}`(JSON-RPC tools/call). 이 경로는 워커 키가 아니라 세션 토큰(Bearer)으로 인증한다.
   * 절대 던지지 않는다(DB 문제가 턴을 실패시키지 않게 도구 오류 결과로 돌려준다). ⚠️ 토큰은 결과 문구·로그에 싣지 않는다.
   */
  async callDbTool(
    connectionId: number,
    token: string,
    tool: string,
    args: Record<string, unknown>,
  ): Promise<{ text: string; isError: boolean }> {
    const fail = (reason: string) => ({ isError: true, text: `DB 도구 호출 실패: ${reason}` });
    try {
      const res = await this.fetchFn(this.url(`/mcp/db/${connectionId}`), {
        method: 'POST',
        headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${token}` },
        body: JSON.stringify({ jsonrpc: '2.0', id: ++this.dbRpcSeq, method: 'tools/call', params: { name: tool, arguments: args } }),
        signal: AbortSignal.timeout(DB_TOOL_TIMEOUT_MS), // API 문장 제한 30초 + 여유
      });
      if (res.status === 401 || res.status === 404) return { isError: true, text: `DB 도구를 쓸 수 없습니다(HTTP ${res.status})` };
      if (!res.ok) return fail(`HTTP ${res.status}`);
      const j = (await res.json()) as {
        error?: { message?: unknown } | null;
        result?: { content?: Array<{ text?: unknown }>; isError?: unknown } | null;
      } | null;
      if (j?.error) {
        const m = typeof j.error.message === 'string' && j.error.message.trim() !== '' ? j.error.message : '알 수 없는 오류';
        return { isError: true, text: m.split(token).join('****') };
      }
      const text = j?.result?.content?.[0]?.text;
      if (typeof text !== 'string') return fail('응답 형식 오류');
      return { text, isError: !!j?.result?.isError };
    } catch (e) {
      // 예외 메시지는 쓰지 않는다 — 종류만 알린다.
      return fail((e as { name?: string } | null)?.name === 'TimeoutError' ? '시간 초과' : '네트워크 오류');
    }
  }

  /**
   * 구독 한도 스냅샷 보고 (스펙 2026-09-05 §4.1). 실패 처리(비활성/경고·시간 초과 뒤 줄 선 보고 버리기)는 RateLimitReporter 책임 — 404 식별용
   * HttpStatusError, {@link RATE_LIMIT_POST_TIMEOUT_MS}를 넘기면 TimeoutError.
   */
  async postRateLimit(body: WorkerRateLimitRequest): Promise<void> {
    const res = await this.fetchFn(this.url(`/worker/usage/rate-limits?${this.wq()}`), {
      method: 'POST',
      headers: this.headers(),
      body: JSON.stringify(body),
      signal: AbortSignal.timeout(RATE_LIMIT_POST_TIMEOUT_MS),
    });
    if (!res.ok) throw new HttpStatusError(res.status, `rate-limit failed: ${res.status}`);
  }

  /**
   * 서비스 하트비트 — Java 워커와 같은 POST /worker/heartbeat(바디에 workerId, 쿼리 없음). 관리 화면 "워커 헬스"의 한 줄.
   * 실패 처리(경고 1회)는 호출자(WorkerHeartbeatReporter) 책임. {@link HEARTBEAT_TIMEOUT_MS}를 넘기면 TimeoutError.
   */
  async workerHeartbeat(body: WorkerHeartbeatRequest): Promise<void> {
    const res = await this.fetchFn(this.url('/worker/heartbeat'), {
      method: 'POST',
      headers: this.headers(),
      body: JSON.stringify(body),
      signal: AbortSignal.timeout(HEARTBEAT_TIMEOUT_MS),
    });
    if (!res.ok) throw new HttpStatusError(res.status, `worker heartbeat failed: ${res.status}`);
  }

  /**
   * 세션 하트비트 — 부르면 늘 보낸다(턴을 보고하기 시작한 뒤에는 보내지 않는 규칙은 {@link TurnClient.heartbeat}).
   * 2xx가 아니면 HttpStatusError(409 = 소유 상실: claimSeq 불일치·서버의 턴 재큐 — 티커가 onLost로 처리). {@link HEARTBEAT_TIMEOUT_MS}를
   * 넘기면 TimeoutError(소유 상실이 아니다 — 다음 회차가 다시 보낸다).
   */
  async heartbeat(id: number, claimSeq: number | undefined): Promise<void> {
    // workerId는 쿼리파라미터(Java @RequestParam). 바디 없음.
    const res = await this.fetchFn(this.url(`/worker/interviews/${id}/heartbeat?${this.wq()}${this.seqQs(claimSeq)}`), {
      method: 'POST',
      headers: this.headers(),
      signal: AbortSignal.timeout(HEARTBEAT_TIMEOUT_MS),
    });
    if (!res.ok) throw new HttpStatusError(res.status, `heartbeat failed: ${res.status}`);
  }

  /** 끝내 실패하면 던진다 — 호출처(러너 safeFail·ClaimLoop)가 경고로만 남기고 계속 간다. */
  async fail(id: number, reason: string, claimSeq: number | undefined): Promise<void> {
    // workerId(필수) + reason(선택) 모두 쿼리파라미터(Java @RequestParam). 바디 없음.
    const reasonQs = reason ? `&reason=${encodeURIComponent(reason)}` : '';
    await this.report(
      `/worker/interviews/${id}/fail?${this.wq()}${this.seqQs(claimSeq)}${reasonQs}`,
      { method: 'POST', headers: this.headers() },
      'fail',
    );
  }

  /**
   * 첨부 파일 한 조각(`original`·`text`·`slide-N`·`media-N`)을 받아 dest에 둔다 — `dest + '.part'`에 먼저 쓰고 rename한다(중간에 끊겨도
   * 반쪽 파일이 사본으로 남지 않는다). claimSeq는 숫자일 때만 붙는다(undefined면 칸 없음). 비정상 응답은 HttpStatusError(409 = 소유 상실),
   * 시간 초과·네트워크 오류는 그대로 던진다. 실패하면 `.part`를 지운다.
   */
  async downloadAttachment(
    sessionId: number,
    attachmentId: number,
    part: string,
    dest: string,
    signal: AbortSignal | undefined,
    claimSeq: number | undefined,
  ): Promise<void> {
    const tmp = `${dest}.part`;
    await fsp.mkdir(nodePath.dirname(dest), { recursive: true });
    try {
      const res = await this.fetchFn(
        this.url(
          `/worker/interviews/${sessionId}/attachments/${attachmentId}/${encodeURIComponent(part)}?${this.wq()}${this.seqQs(claimSeq)}`,
        ),
        { method: 'GET', headers: { 'X-Worker-API-Key': this.cfg.workerApiKey }, signal: signal ? AbortSignal.any([signal, AbortSignal.timeout(ATTACHMENT_DOWNLOAD_TIMEOUT_MS)]) : AbortSignal.timeout(ATTACHMENT_DOWNLOAD_TIMEOUT_MS) },
      );
      if (!res.ok || !res.body) {
        throw new HttpStatusError(res.ok ? 502 : res.status, `attachment download failed: ${res.status}`);
      }
      await pipeline(Readable.fromWeb(res.body as never), createWriteStream(tmp));
      await fsp.rename(tmp, dest);
    } catch (err) {
      await fsp.rm(tmp, { force: true }).catch(() => {});
      throw err;
    }
  }

  /**
   * 지워도 되는 세션 id를 API에 묻는다(원격 PC 체크아웃 정리용). 1000개씩 나눠 보내고 `deletable`을 합친다.
   * 어느 한 번이라도 실패하면 던진다 — 호출자는 그 회차에 아무것도 지우지 않는다.
   */
  async cleanupCandidates(ids: number[]): Promise<number[]> {
    const out: number[] = [];
    for (let i = 0; i < ids.length; i += CLEANUP_BATCH) {
      const res = await this.fetchFn(this.url(`/worker/interviews/cleanup-candidates?${this.wq()}`), {
        method: 'POST',
        headers: this.headers(),
        body: JSON.stringify({ sessionIds: ids.slice(i, i + CLEANUP_BATCH) }),
        signal: AbortSignal.timeout(CLEANUP_CANDIDATES_TIMEOUT_MS),
      });
      if (!res.ok) throw new HttpStatusError(res.status, `cleanup-candidates failed: ${res.status}`);
      const j = (await res.json()) as { deletable?: unknown } | null;
      if (Array.isArray(j?.deletable)) for (const n of j.deletable) if (typeof n === 'number') out.push(n);
    }
    return out;
  }
}

/**
 * 한 claim(턴)의 API 손잡이 — {@link JavaApiClient.forTurn}이 만든다. 세션 단위 호출(question·plan·fail·heartbeat·첨부·목업·
 * 배포 도구)이 모두 **이 claim의** 순번을 싣는다. 순번을 호출 때 세션 id로 찾지 않으므로, 소유를 잃은 앞 턴(N)이 같은 PC가
 * 같은 세션을 다시 가져간 새 턴(N+1) 뒤에 늦게 보고해도 N을 싣고(API가 409로 거절) 새 턴의 상태를 건드리지 않는다.
 * 메서드 모양(세션 id가 첫 인자)은 JavaApiClient와 같다.
 *
 * 하트비트 규칙: 턴을 끝내는 보고(question·plan·fail)가 시작되면 — 요청을 보내기 **전에** — 이 턴을 끝난 것으로 표시하고, 그 뒤
 * 이 턴의 하트비트는 요청 없이 끝난다(보고 뒤 하트비트가 나가면 "방금 보고한 턴"이 409로 보여 소유 상실로 오판된다). 끝나기
 * 전에는 하트비트가 늘 이 턴의 순번으로 나가므로, 그사이 같은 세션이 새 순번으로 다시 claim됐으면 API가 409로 소유 상실을 알린다.
 */
export class TurnClient {
  private ended = false;

  constructor(
    private readonly api: JavaApiClient,
    /** 이 claim의 순번 — 옛 API(순번 없음)의 claim이면 undefined(쿼리에 칸이 빠진다). */
    readonly claimSeq: number | undefined,
  ) {}

  postQuestion(id: number, body: WorkerQuestionRequest): Promise<void> {
    this.ended = true;
    return this.api.postQuestion(id, body, this.claimSeq);
  }

  postPlan(id: number, body: WorkerPlanRequest): Promise<void> {
    this.ended = true;
    return this.api.postPlan(id, body, this.claimSeq);
  }

  fail(id: number, reason: string): Promise<void> {
    this.ended = true;
    return this.api.fail(id, reason, this.claimSeq);
  }

  /** 이 턴을 보고하기 시작했으면 요청 없이 끝난다. */
  async heartbeat(id: number): Promise<void> {
    if (this.ended) return;
    await this.api.heartbeat(id, this.claimSeq);
  }

  postMockup(sessionId: number, body: WorkerMockupRequest): Promise<PostMockupResult> {
    return this.api.postMockup(sessionId, body, this.claimSeq);
  }

  callDeployTool(sessionId: number, taskId: number, body: DeployToolBody): Promise<CallDeployToolResult> {
    return this.api.callDeployTool(sessionId, taskId, body, this.claimSeq);
  }

  downloadAttachment(sessionId: number, attachmentId: number, part: string, dest: string, signal?: AbortSignal): Promise<void> {
    return this.api.downloadAttachment(sessionId, attachmentId, part, dest, signal, this.claimSeq);
  }
}
