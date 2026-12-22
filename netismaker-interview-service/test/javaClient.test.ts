import { afterEach, describe, expect, it, vi } from 'vitest';
import { JavaApiClient, HttpStatusError } from '../src/api/javaClient.js';
import type { WorkerPlanRequest, WorkerQuestionRequest } from '../src/types.js';
import { freshClaim } from './fixtures/claims.js';
import { hang, settledWithin, shrinkTimeouts } from './fixtures/hangingApi.js';

const cfg = { apiBaseUrl: 'http://api:8090', workerApiKey: 'KEY', workerId: 'iw-1' };

afterEach(() => vi.restoreAllMocks());

describe('JavaApiClient', () => {
  it('claim POSTs to /worker/interviews/claim?workerId=... with worker key header, returns body', async () => {
    const fetchMock = vi.fn().mockResolvedValue(
      new Response(JSON.stringify(freshClaim), { status: 200 }),
    );
    const client = new JavaApiClient(cfg, fetchMock);
    const res = await client.claim();
    expect(fetchMock).toHaveBeenCalledWith(
      'http://api:8090/worker/interviews/claim?workerId=iw-1',
      expect.objectContaining({
        method: 'POST',
        headers: expect.objectContaining({ 'X-Worker-API-Key': 'KEY' }),
      }),
    );
    expect(res?.sessionId).toBe(42);
  });

  it('claim returns null on 204 (no work)', async () => {
    const fetchMock = vi.fn().mockResolvedValue(new Response(null, { status: 204 }));
    const client = new JavaApiClient(cfg, fetchMock);
    expect(await client.claim()).toBeNull();
  });

  it('postQuestion POSTs body to /worker/interviews/{id}/question?workerId=...', async () => {
    const fetchMock = vi.fn().mockResolvedValue(new Response(null, { status: 200 }));
    const client = new JavaApiClient(cfg, fetchMock);
    await client.postQuestion(42, {
      content: 'What columns?',
      claudeSessionId: 'sess-1',
      kind: 'question',
      costUsd: 0.1,
      inputTokens: 100,
      outputTokens: 50,
      cacheCreationTokens: 0,
      cacheReadTokens: 0,
      contextTokens: null,
      contextWindow: null,
    }, undefined);
    const [url, init] = fetchMock.mock.calls[0]!;
    // Java @RequestParam String workerId is REQUIRED on every worker endpoint (query, not body).
    expect(url).toBe('http://api:8090/worker/interviews/42/question?workerId=iw-1');
    expect(init.method).toBe('POST');
    expect(JSON.parse(init.body).content).toBe('What columns?');
  });

  it('workerHeartbeat POSTs the body to /worker/heartbeat (workerId in body, no query) and throws on non-2xx', async () => {
    const fetchMock = vi.fn().mockResolvedValue(new Response(null, { status: 200 }));
    const client = new JavaApiClient(cfg, fetchMock);
    const body = {
      workerId: 'iw-1',
      hostname: 'h',
      version: 'interview-service/0.1.0',
      claudeSessionOk: false,
      vpnStatus: null,
      mcps: [],
      lostReportCount: 0,
      claudeAuthMethod: 'CREDENTIALS',
      claudeAuthExpiresAt: '2026-10-31T02:23:45.460Z',
    };
    await client.workerHeartbeat(body);
    const [url, init] = fetchMock.mock.calls[0]!;
    expect(url).toBe('http://api:8090/worker/heartbeat');
    expect(init.method).toBe('POST');
    expect(init.headers['X-Worker-API-Key']).toBe('KEY');
    expect(JSON.parse(init.body)).toEqual(body);

    const failing = new JavaApiClient(cfg, vi.fn().mockResolvedValue(new Response(null, { status: 500 })));
    await expect(failing.workerHeartbeat(body)).rejects.toBeInstanceOf(HttpStatusError);
  });

  it('heartbeat POSTs to /worker/interviews/{id}/heartbeat?workerId=... (no body)', async () => {
    // 옛 API 응답(claimSeq 없음)의 턴이라 쿼리에 claimSeq는 없다.
    const fetchMock = vi
      .fn()
      .mockResolvedValueOnce(new Response(JSON.stringify(freshClaim), { status: 200 }))
      .mockResolvedValue(new Response(null, { status: 200 }));
    const client = new JavaApiClient(cfg, fetchMock);
    await client.forTurn((await client.claim())!).heartbeat(42);
    const [url, init] = fetchMock.mock.calls[1]!;
    expect(url).toBe('http://api:8090/worker/interviews/42/heartbeat?workerId=iw-1');
    expect(init.method).toBe('POST');
    expect(init.headers['X-Worker-API-Key']).toBe('KEY');
  });

  it('postPlan sends planJson as a STRING (Java stores as text; frontend parses on use)', async () => {
    const fetchMock = vi.fn().mockResolvedValue(new Response(null, { status: 200 }));
    const client = new JavaApiClient(cfg, fetchMock);
    const planJsonStr = JSON.stringify([{ task: 1, title: 'Build exporter' }]);
    await client.postPlan(42, {
      designMarkdown: '# Design',
      planMarkdown: '# Plan',
      planJson: planJsonStr,
      costUsd: 0.3,
      durationMs: 5000,
      inputTokens: 200,
      outputTokens: 100,
      cacheCreationTokens: 0,
      cacheReadTokens: 0,
    }, undefined);
    const [url, init] = fetchMock.mock.calls[0]!;
    expect(url).toBe('http://api:8090/worker/interviews/42/plan?workerId=iw-1');
    // planJson must be a string on the wire — Java stores it as text, frontend parses on use
    expect(typeof JSON.parse(init.body).planJson).toBe('string');
  });

  it('fail POSTs workerId + reason as QUERY params to /worker/interviews/{id}/fail', async () => {
    const fetchMock = vi.fn().mockResolvedValue(new Response(null, { status: 200 }));
    const client = new JavaApiClient(cfg, fetchMock);
    await client.fail(42, 'cost cap exceeded', undefined);
    // Java reads workerId (@RequestParam, required) + reason (@RequestParam, optional) from the query.
    expect(fetchMock.mock.calls[0]![0]).toBe(
      'http://api:8090/worker/interviews/42/fail?workerId=iw-1&reason=cost%20cap%20exceeded',
    );
  });

  it('postActivity POSTs the batch to /worker/interviews/{id}/activity?workerId=...', async () => {
    const fetchMock = vi.fn().mockResolvedValue(new Response(null, { status: 204 }));
    const client = new JavaApiClient(cfg, fetchMock);
    await client.postActivity(42, {
      events: [
        { seq: 1, type: 'tool', label: 'Read', detail: 'src/app.ts' },
        { seq: 2, type: 'text', content: '이제 ' },
      ],
    });
    const [url, init] = fetchMock.mock.calls[0]!;
    expect(url).toBe('http://api:8090/worker/interviews/42/activity?workerId=iw-1');
    expect(init.method).toBe('POST');
    expect(init.headers['X-Worker-API-Key']).toBe('KEY');
    expect(JSON.parse(init.body).events).toHaveLength(2);
  });

  it('postActivity throws HttpStatusError with the status (404 → poster가 비활성화 판단)', async () => {
    const fetchMock = vi.fn().mockResolvedValue(new Response(null, { status: 404 }));
    const client = new JavaApiClient(cfg, fetchMock);
    await expect(
      client.postActivity(42, { events: [{ seq: 1, type: 'text', content: 'x' }] }),
    ).rejects.toSatisfy((e: unknown) => e instanceof HttpStatusError && (e as HttpStatusError).status === 404);
  });

  it('postRateLimit POSTs to /worker/usage/rate-limits?workerId=… and throws HttpStatusError on non-2xx', async () => {
    const ok = vi.fn().mockResolvedValue(new Response(null, { status: 204 }));
    const body = {
      limitType: 'five_hour',
      status: 'allowed',
      utilization: 0.42,
      resetsAt: '2026-09-05T04:00:00.000Z',
      isUsingOverage: false,
    };
    await new JavaApiClient(cfg, ok).postRateLimit(body);
    const [url, init] = ok.mock.calls[0]!;
    expect(url).toBe('http://api:8090/worker/usage/rate-limits?workerId=iw-1');
    expect(init.method).toBe('POST');
    expect(init.headers['X-Worker-API-Key']).toBe('KEY');
    expect(JSON.parse(init.body)).toEqual(body);

    const notFound = vi.fn().mockResolvedValue(new Response(null, { status: 404 }));
    await expect(new JavaApiClient(cfg, notFound).postRateLimit(body)).rejects.toBeInstanceOf(HttpStatusError);
  });
});

  it('startup posts workerId query and returns body', async () => {
    const fetchMock = vi
      .fn()
      .mockResolvedValue(new Response(JSON.stringify({ released: [1, 2], failed: [3] }), { status: 200 }));
    const client = new JavaApiClient(cfg, fetchMock);
    const res = await client.startup();
    const [url, init] = fetchMock.mock.calls[0]!;
    expect(url).toBe('http://api:8090/worker/interviews/startup?workerId=iw-1');
    expect(init.method).toBe('POST');
    expect(init.headers['X-Worker-API-Key']).toBe('KEY');
    expect(init.body).toBeUndefined();
    expect(res).toEqual({ released: [1, 2], failed: [3] });
  });

  it('startup returns null on 404 (older API)', async () => {
    const fetchMock = vi.fn().mockResolvedValue(new Response(null, { status: 404 }));
    const client = new JavaApiClient(cfg, fetchMock);
    expect(await client.startup()).toBeNull();
  });

  it('startup throws HttpStatusError on other non-2xx', async () => {
    const fetchMock = vi.fn().mockResolvedValue(new Response(null, { status: 500 }));
    const client = new JavaApiClient(cfg, fetchMock);
    await expect(client.startup()).rejects.toMatchObject({ status: 500 });
    await expect(client.startup()).rejects.toBeInstanceOf(HttpStatusError);
  });

describe('JavaApiClient 턴 결과 보고 재시도 (question·plan·fail)', () => {
  const fast = () => ({ delaysMs: [10, 20, 30], sleep: vi.fn().mockResolvedValue(undefined) });
  const question = { content: '답', claudeSessionId: 's', kind: 'question' } as WorkerQuestionRequest;
  const plan = { designMarkdown: 'd', planMarkdown: 'p', planJson: '{}', durationMs: 1 } as WorkerPlanRequest;

  it('네트워크 오류는 기다렸다가 다시 보내고, 성공하면 끝난다', async () => {
    const retry = fast();
    const fetchMock = vi
      .fn()
      .mockRejectedValueOnce(new TypeError('fetch failed'))
      .mockResolvedValueOnce(new Response(null, { status: 204 }));
    await new JavaApiClient(cfg, fetchMock, retry).postQuestion(42, question, undefined);
    expect(fetchMock).toHaveBeenCalledTimes(2);
    expect(fetchMock.mock.calls[1]![0]).toBe('http://api:8090/worker/interviews/42/question?workerId=iw-1');
    expect(JSON.parse(fetchMock.mock.calls[1]![1].body).content).toBe('답');
    expect(retry.sleep).toHaveBeenCalledWith(10);
  });

  it('5xx도 다시 보낸다 (plan)', async () => {
    const retry = fast();
    const fetchMock = vi
      .fn()
      .mockResolvedValueOnce(new Response(null, { status: 503 }))
      .mockResolvedValueOnce(new Response(null, { status: 204 }));
    await new JavaApiClient(cfg, fetchMock, retry).postPlan(42, plan, undefined);
    expect(fetchMock).toHaveBeenCalledTimes(2);
    expect(fetchMock.mock.calls[1]![0]).toBe('http://api:8090/worker/interviews/42/plan?workerId=iw-1');
  });

  it('재시도에서 받은 409는 앞선 시도가 반영된 것으로 보고 성공 처리한다', async () => {
    const retry = fast();
    const fetchMock = vi
      .fn()
      .mockRejectedValueOnce(new TypeError('socket hang up'))
      .mockResolvedValueOnce(new Response(null, { status: 409 }));
    await expect(new JavaApiClient(cfg, fetchMock, retry).postQuestion(42, question, undefined)).resolves.toBeUndefined();
    expect(fetchMock).toHaveBeenCalledTimes(2);
  });

  it('첫 시도의 409와 그 밖의 4xx는 재시도 없이 HttpStatusError', async () => {
    for (const status of [409, 400, 401]) {
      const retry = fast();
      const fetchMock = vi.fn().mockResolvedValue(new Response(null, { status }));
      await expect(new JavaApiClient(cfg, fetchMock, retry).postQuestion(42, question, undefined)).rejects.toMatchObject({
        status,
        message: `question failed: ${status}`,
      });
      expect(fetchMock).toHaveBeenCalledTimes(1);
      expect(retry.sleep).not.toHaveBeenCalled();
    }
  });

  it('재시도를 다 쓰면 마지막 원인으로 던진다 — 5xx', async () => {
    const retry = fast();
    const fetchMock = vi.fn().mockImplementation(async () => new Response(null, { status: 502 }));
    await expect(new JavaApiClient(cfg, fetchMock, retry).postQuestion(42, question, undefined)).rejects.toSatisfy(
      (e: unknown) => e instanceof HttpStatusError && e.status === 502,
    );
    expect(fetchMock).toHaveBeenCalledTimes(4); // 첫 시도 + 재시도 3회
    expect(retry.sleep.mock.calls.map((c) => c[0])).toEqual([10, 20, 30]);
  });

  it('재시도를 다 쓰면 마지막 원인으로 던진다 — 네트워크 오류', async () => {
    const retry = fast();
    const fetchMock = vi.fn().mockRejectedValue(new TypeError('connect ECONNREFUSED 127.0.0.1:8090'));
    await expect(new JavaApiClient(cfg, fetchMock, retry).postQuestion(42, question, undefined)).rejects.toThrow(
      'ECONNREFUSED',
    );
    expect(fetchMock).toHaveBeenCalledTimes(4);
  });

  it('결과 보고는 시도마다 20초 시간 제한을 건다', async () => {
    const timeout = vi.spyOn(AbortSignal, 'timeout');
    const fetchMock = vi.fn().mockResolvedValue(new Response(null, { status: 204 }));
    await new JavaApiClient(cfg, fetchMock, fast()).postQuestion(42, question, undefined);
    expect(timeout).toHaveBeenCalledWith(20_000);
    expect(fetchMock.mock.calls[0]![1].signal).toBeInstanceOf(AbortSignal);
    timeout.mockRestore();
  });

  it('응답 없는 API에서는 시도마다 새 시간 제한으로 끊고 다시 보내며, 재시도를 다 쓰면 TimeoutError로 던진다 (question·plan·fail)', async () => {
    const realTimeout = AbortSignal.timeout.bind(AbortSignal);
    const timeout = vi.spyOn(AbortSignal, 'timeout').mockImplementation(() => realTimeout(20));
    try {
      // 연결은 받고 답하지 않는 API — signal이 끊어야만 끝난다. 신호 없이 오면 바로 표시 오류(시험이 구분할 수 있게).
      const freshAtCall: boolean[] = [];
      const hang = vi.fn((_url: string, init: { signal?: AbortSignal }) => {
        if (!init.signal) return Promise.reject(new Error('신호 없음'));
        freshAtCall.push(!init.signal.aborted);
        const sig = init.signal;
        if (sig.aborted) return Promise.reject(sig.reason);
        return new Promise<Response>((_, reject) => sig.addEventListener('abort', () => reject(sig.reason)));
      });
      const retry = fast();
      const client = new JavaApiClient(cfg, hang as never, retry);
      const calls: (() => Promise<void>)[] = [
        () => client.postQuestion(42, question, undefined),
        () => client.postPlan(42, plan, undefined),
        () => client.fail(42, 'boom', undefined),
      ];
      for (const call of calls) {
        hang.mockClear();
        freshAtCall.length = 0;
        await expect(call()).rejects.toMatchObject({ name: 'TimeoutError' });
        expect(hang).toHaveBeenCalledTimes(retry.delaysMs.length + 1);
        // 재시도마다 아직 끊기지 않은 새 신호를 받는다(한 신호를 재사용하면 두 번째 시도부터 바로 끊긴다)
        expect(freshAtCall).toEqual(Array(retry.delaysMs.length + 1).fill(true));
      }
    } finally {
      timeout.mockRestore();
    }
  });

  it('시간 초과로 끊긴 뒤 재시도에서 409면 앞선 시도가 반영된 것으로 보고 성공 처리한다', async () => {
    const fetchMock = vi
      .fn()
      .mockRejectedValueOnce(Object.assign(new Error('timed out'), { name: 'TimeoutError' }))
      .mockResolvedValueOnce(new Response(null, { status: 409 }));
    await expect(new JavaApiClient(cfg, fetchMock, fast()).postPlan(42, plan, undefined)).resolves.toBeUndefined();
    expect(fetchMock).toHaveBeenCalledTimes(2);
  });

  it('fail도 다시 보내고, 끝내 안 되면 던진다 (호출처가 경고로 처리)', async () => {
    const ok = vi
      .fn()
      .mockRejectedValueOnce(new TypeError('fetch failed'))
      .mockResolvedValueOnce(new Response(null, { status: 204 }));
    await new JavaApiClient(cfg, ok, fast()).fail(42, 'boom', undefined);
    expect(ok).toHaveBeenCalledTimes(2);
    expect(ok.mock.calls[1]![0]).toBe('http://api:8090/worker/interviews/42/fail?workerId=iw-1&reason=boom');

    const notFound = vi.fn().mockResolvedValue(new Response(null, { status: 404 }));
    await expect(new JavaApiClient(cfg, notFound, fast()).fail(42, 'boom', undefined)).rejects.toMatchObject({ status: 404 });
  });
});

describe('JavaApiClient.postMockup', () => {
  const body = { name: 'a-plan', title: 'A안', html: '<!doctype html>' };
  const json = (status: number, b: unknown) => new Response(JSON.stringify(b), { status });

  it('postMockup URL·헤더·바디', async () => {
    const fetchMock = vi.fn().mockResolvedValue(json(201, { id: 1, n: 1, version: 1 }));
    await new JavaApiClient(cfg, fetchMock).postMockup(42, body, undefined);
    expect(fetchMock).toHaveBeenCalledWith(
      'http://api:8090/worker/interviews/42/mockups?workerId=iw-1',
      expect.objectContaining({
        method: 'POST',
        headers: expect.objectContaining({ 'X-Worker-API-Key': 'KEY' }),
        body: JSON.stringify(body),
      }),
    );
  });

  it('2xx면 ok와 id·n·version', async () => {
    const fetchMock = vi.fn().mockResolvedValue(json(201, { id: 7, n: 3, version: 2 }));
    expect(await new JavaApiClient(cfg, fetchMock).postMockup(42, body, undefined)).toEqual({
      ok: true,
      mockup: { id: 7, n: 3, version: 2 },
    });
  });

  it('400이면 서버 message를 그대로', async () => {
    const fetchMock = vi.fn().mockResolvedValue(json(400, { error: 'Bad Request', message: '목업이 200KB를 넘습니다: 201KB' }));
    expect(await new JavaApiClient(cfg, fetchMock).postMockup(42, body, undefined)).toEqual({
      ok: false,
      status: 400,
      message: '목업이 200KB를 넘습니다: 201KB',
    });
  });

  it('JSON이 아닌 오류 바디는 HTTP 상태로', async () => {
    const fetchMock = vi.fn().mockResolvedValue(new Response('<html>', { status: 502 }));
    expect(await new JavaApiClient(cfg, fetchMock).postMockup(42, body, undefined)).toEqual({ ok: false, status: 502, message: 'HTTP 502' });
  });

  it('message 없는 Spring 기본 오류 바디도 HTTP 상태로', async () => {
    const fetchMock = vi.fn().mockResolvedValue(json(500, { status: 500, error: 'Internal Server Error' }));
    expect(await new JavaApiClient(cfg, fetchMock).postMockup(42, body, undefined)).toEqual({ ok: false, status: 500, message: 'HTTP 500' });
  });

  it('네트워크 오류도 던지지 않고 한 번만 시도', async () => {
    const fetchMock = vi.fn().mockRejectedValue(new TypeError('fetch failed'));
    const r = await new JavaApiClient(cfg, fetchMock).postMockup(42, body, undefined);
    expect(fetchMock).toHaveBeenCalledTimes(1);
    expect(r).toEqual({ ok: false, status: null, message: '네트워크 오류' });
  });
});

describe('JavaApiClient.callDeployTool', () => {
  const body = { tool: 'logs' as const, tail: 200 };
  const json = (status: number, b: unknown) => new Response(JSON.stringify(b), { status });

  it('URL·헤더·바디·45초 시간 제한', async () => {
    const timeout = vi.spyOn(AbortSignal, 'timeout');
    const fetchMock = vi.fn().mockResolvedValue(json(200, { ok: true, text: 't', truncated: false }));
    await new JavaApiClient(cfg, fetchMock).callDeployTool(5, 12, body, undefined);
    expect(fetchMock).toHaveBeenCalledWith(
      'http://api:8090/worker/interviews/5/deploy-tools/12?workerId=iw-1',
      expect.objectContaining({
        method: 'POST',
        headers: expect.objectContaining({ 'X-Worker-API-Key': 'KEY' }),
        body: JSON.stringify(body),
      }),
    );
    expect(timeout).toHaveBeenCalledWith(45_000);
    timeout.mockRestore();
  });

  it('2xx면 toolOk·text·truncated (ok:false 결과도 200)', async () => {
    const f1 = vi.fn().mockResolvedValue(json(200, { ok: true, text: '본문', truncated: true }));
    expect(await new JavaApiClient(cfg, f1).callDeployTool(5, 12, body, undefined)).toEqual({ ok: true, toolOk: true, text: '본문', truncated: true });
    const f2 = vi.fn().mockResolvedValue(json(200, { ok: false, text: '볼 수 없음', truncated: false }));
    expect(await new JavaApiClient(cfg, f2).callDeployTool(5, 12, body, undefined)).toEqual({ ok: true, toolOk: false, text: '볼 수 없음', truncated: false });
  });

  it('칸이 빠진 200 응답도 안전하게', async () => {
    const f = vi.fn().mockResolvedValue(json(200, {}));
    expect(await new JavaApiClient(cfg, f).callDeployTool(5, 12, body, undefined)).toEqual({ ok: true, toolOk: false, text: '', truncated: false });
  });

  it('500 본문의 message를 쓴다', async () => {
    const f = vi.fn().mockResolvedValue(json(500, { message: '도구 오류' }));
    expect(await new JavaApiClient(cfg, f).callDeployTool(5, 12, body, undefined)).toEqual({ ok: false, status: 500, message: '도구 오류' });
  });

  it('message가 없으면 HTTP 상태, JSON이 아니어도', async () => {
    const f1 = vi.fn().mockResolvedValue(json(409, { error: 'x' }));
    expect(await new JavaApiClient(cfg, f1).callDeployTool(5, 12, body, undefined)).toEqual({ ok: false, status: 409, message: 'HTTP 409' });
    const f2 = vi.fn().mockResolvedValue(new Response('<html>', { status: 502 }));
    expect(await new JavaApiClient(cfg, f2).callDeployTool(5, 12, body, undefined)).toEqual({ ok: false, status: 502, message: 'HTTP 502' });
  });

  it('네트워크 오류는 던지지 않고 한 번만 시도', async () => {
    const f = vi.fn().mockRejectedValue(new TypeError('fetch failed'));
    const r = await new JavaApiClient(cfg, f).callDeployTool(5, 12, body, undefined);
    expect(f).toHaveBeenCalledTimes(1);
    expect(r).toEqual({ ok: false, status: null, message: '네트워크 오류' });
  });
});

describe('JavaApiClient 다중 PC: kinds · remoteReady · claimSeq', () => {
  const claimBody = { ...freshClaim, claimSeq: 5 };
  const claimRes = () => new Response(JSON.stringify(claimBody), { status: 200 });
  const questionBody = {
    content: 'q', claudeSessionId: 's', kind: 'question', costUsd: 0, inputTokens: 0, outputTokens: 0,
    cacheCreationTokens: 0, cacheReadTokens: 0, contextTokens: null, contextWindow: null,
  } as WorkerQuestionRequest;
  const urlOf = (m: ReturnType<typeof vi.fn>, i: number): string => String(m.mock.calls[i]![0]);

  it('claim URL에 kinds를 늘 붙이고 workRoot가 있으면(remoteReady) remoteReady=true도 붙인다', async () => {
    const f1 = vi.fn().mockResolvedValue(new Response(null, { status: 204 }));
    await new JavaApiClient({ ...cfg, kinds: ['QUESTION'] }, f1).claim();
    expect(urlOf(f1, 0)).toBe('http://api:8090/worker/interviews/claim?workerId=iw-1&kinds=QUESTION');

    const f2 = vi.fn().mockResolvedValue(new Response(null, { status: 204 }));
    await new JavaApiClient({ ...cfg, kinds: ['QUESTION', 'INTERVIEW'], remoteReady: true }, f2).claim();
    expect(urlOf(f2, 0)).toBe(
      'http://api:8090/worker/interviews/claim?workerId=iw-1&kinds=QUESTION,INTERVIEW&remoteReady=true',
    );
  });

  it('턴 손잡이(forTurn)는 claim의 claimSeq를 세션 단위 호출(question·mockups·deploy-tools)에 붙인다', async () => {
    const f = vi.fn().mockResolvedValueOnce(claimRes()).mockResolvedValue(new Response(JSON.stringify({}), { status: 200 }));
    const client = new JavaApiClient({ ...cfg, kinds: ['QUESTION'] }, f);
    const turn = client.forTurn((await client.claim())!);
    await turn.postMockup(42, { name: 'a', title: 't', html: '<p/>' } as never);
    await turn.callDeployTool(42, 7, { tool: 'status' } as never);
    await turn.postQuestion(42, questionBody);
    expect(urlOf(f, 1)).toBe('http://api:8090/worker/interviews/42/mockups?workerId=iw-1&claimSeq=5');
    expect(urlOf(f, 2)).toBe('http://api:8090/worker/interviews/42/deploy-tools/7?workerId=iw-1&claimSeq=5');
    expect(urlOf(f, 3)).toBe('http://api:8090/worker/interviews/42/question?workerId=iw-1&claimSeq=5');
  });

  it('턴 손잡이의 postPlan·fail도 claimSeq를 붙인다', async () => {
    const f = vi.fn().mockResolvedValueOnce(claimRes()).mockResolvedValue(new Response(null, { status: 200 }));
    const c1 = new JavaApiClient(cfg, f);
    await c1.forTurn((await c1.claim())!).postPlan(42, { designMarkdown: 'd', planJson: '[]' } as never);
    expect(urlOf(f, 1)).toBe('http://api:8090/worker/interviews/42/plan?workerId=iw-1&claimSeq=5');

    const g = vi.fn().mockResolvedValueOnce(claimRes()).mockResolvedValue(new Response(null, { status: 200 }));
    const c2 = new JavaApiClient(cfg, g);
    await c2.forTurn((await c2.claim())!).fail(42, 'boom');
    expect(urlOf(g, 1)).toBe('http://api:8090/worker/interviews/42/fail?workerId=iw-1&claimSeq=5&reason=boom');
  });

  it('claimSeq가 없는 claim(옛 API)의 턴과 순번을 undefined로 부른 호출은 claimSeq 없이 보낸다', async () => {
    const f = vi.fn().mockResolvedValueOnce(new Response(JSON.stringify(freshClaim), { status: 200 })).mockResolvedValue(new Response(null, { status: 200 }));
    const client = new JavaApiClient(cfg, f);
    await client.forTurn((await client.claim())!).postQuestion(42, questionBody);
    await client.postQuestion(99, questionBody, undefined);
    expect(urlOf(f, 1)).toBe('http://api:8090/worker/interviews/42/question?workerId=iw-1');
    expect(urlOf(f, 2)).toBe('http://api:8090/worker/interviews/99/question?workerId=iw-1');
  });

  it('세션 단위 호출은 순번 인자를 빠뜨릴 수 없다 — 턴 밖에서 부르려면 undefined를 일부러 넘긴다(tsc가 지킨다)', () => {
    const c = new JavaApiClient(cfg, vi.fn());
    // 실행하지 않는다 — 아래 줄들이 타입 오류인지만 tsc가 본다(빠뜨려도 컴파일되면 @ts-expect-error가 남아 tsc가 실패한다).
    const typeOnly = () => {
      // @ts-expect-error 순번 인자 없음
      void c.postQuestion(42, questionBody);
      // @ts-expect-error 순번 인자 없음
      void c.postPlan(42, {} as WorkerPlanRequest);
      // @ts-expect-error 순번 인자 없음
      void c.fail(42, 'boom');
      // @ts-expect-error 순번 인자 없음
      void c.heartbeat(42);
      // @ts-expect-error 순번 인자 없음
      void c.postMockup(42, { name: 'a', title: 't', html: '<p/>' } as never);
      // @ts-expect-error 순번 인자 없음
      void c.callDeployTool(42, 7, { tool: 'status' } as never);
      // @ts-expect-error 신호·순번 인자 없음
      void c.downloadAttachment(42, 7, 'original', '/tmp/x');
    };
    expect(typeof typeOnly).toBe('function');
  });

  it('같은 세션을 다시 claim해도(N+1) 앞 턴의 호출은 자기 순번(N)을 싣고, 앞 턴의 종료 보고는 새 턴의 하트비트를 막지 않는다', async () => {
    let seq = 4;
    const f = vi.fn(async (input: string) =>
      String(input).includes('/claim?')
        ? new Response(JSON.stringify({ ...freshClaim, claimSeq: ++seq }), { status: 200 })
        : new Response(JSON.stringify({}), { status: 200 }),
    );
    const client = new JavaApiClient(cfg, f as never);
    const oldTurn = client.forTurn((await client.claim())!); // 5
    const newTurn = client.forTurn((await client.claim())!); // 6 — 같은 PC가 같은 세션을 다시 가져갔다
    await oldTurn.heartbeat(42);
    await oldTurn.postMockup(42, { name: 'a', title: 't', html: '<p/>' } as never);
    await oldTurn.callDeployTool(42, 7, { tool: 'status' } as never);
    await oldTurn.postQuestion(42, questionBody); // 앞 턴의 늦은 보고
    await newTurn.heartbeat(42);
    const urls = f.mock.calls.map((c) => String(c[0]));
    expect(urls.slice(2)).toEqual([
      'http://api:8090/worker/interviews/42/heartbeat?workerId=iw-1&claimSeq=5',
      'http://api:8090/worker/interviews/42/mockups?workerId=iw-1&claimSeq=5',
      'http://api:8090/worker/interviews/42/deploy-tools/7?workerId=iw-1&claimSeq=5',
      'http://api:8090/worker/interviews/42/question?workerId=iw-1&claimSeq=5',
      'http://api:8090/worker/interviews/42/heartbeat?workerId=iw-1&claimSeq=6',
    ]);
  });

  it('종료 보고가 시작되면(응답 전에도) 그 턴의 heartbeat는 아무것도 보내지 않는다', async () => {
    let release!: (r: Response) => void;
    const pending = new Promise<Response>((r) => { release = r; });
    const f = vi.fn().mockResolvedValueOnce(claimRes()).mockReturnValueOnce(pending);
    const client = new JavaApiClient(cfg, f);
    const turn = client.forTurn((await client.claim())!);
    const reporting = turn.postQuestion(42, questionBody); // 응답을 아직 못 받았다
    await turn.heartbeat(42);
    expect(f).toHaveBeenCalledTimes(2); // claim + question, heartbeat는 없음
    release(new Response(null, { status: 200 }));
    await reporting;
    await turn.heartbeat(42);
    expect(f).toHaveBeenCalledTimes(2);
  });

  it('fail로 끝난 턴의 heartbeat도 보내지 않는다', async () => {
    const f = vi.fn().mockResolvedValueOnce(claimRes()).mockResolvedValue(new Response(null, { status: 200 }));
    const client = new JavaApiClient(cfg, f);
    const turn = client.forTurn((await client.claim())!);
    await turn.fail(42, 'boom');
    await turn.heartbeat(42);
    expect(f).toHaveBeenCalledTimes(2); // claim + fail
  });

  it('턴 손잡이의 heartbeat는 claimSeq를 붙이고 409면 HttpStatusError(409)를 던진다', async () => {
    const f = vi.fn().mockResolvedValueOnce(claimRes()).mockResolvedValue(new Response('{}', { status: 409 }));
    const client = new JavaApiClient(cfg, f);
    const turn = client.forTurn((await client.claim())!);
    await expect(turn.heartbeat(42)).rejects.toMatchObject({ status: 409 });
    expect(urlOf(f, 1)).toBe('http://api:8090/worker/interviews/42/heartbeat?workerId=iw-1&claimSeq=5');
  });

  it('heartbeat 500도 HttpStatusError로 던진다(티커가 경고로만 남긴다)', async () => {
    const f = vi.fn().mockResolvedValueOnce(claimRes()).mockResolvedValue(new Response(null, { status: 500 }));
    const client = new JavaApiClient(cfg, f);
    const turn = client.forTurn((await client.claim())!);
    await expect(turn.heartbeat(42)).rejects.toMatchObject({ status: 500 });
  });
});

describe('JavaApiClient 원격 첨부·정리', () => {
  it('턴 손잡이의 downloadAttachment는 claimSeq를 붙여 받고 .part로 쓴 뒤 rename한다', async () => {
    const os = await import('node:os');
    const fs = await import('node:fs/promises');
    const path = await import('node:path');
    const dir = await fs.mkdtemp(path.join(os.tmpdir(), 'dl-'));
    try {
      const fetchMock = vi
        .fn()
        .mockResolvedValueOnce(new Response(JSON.stringify({ ...freshClaim, claimSeq: 5 }), { status: 200 }))
        .mockResolvedValueOnce(new Response('hello', { status: 200 }));
      const client = new JavaApiClient(cfg, fetchMock);
      const turn = client.forTurn((await client.claim())!);
      const dest = path.join(dir, 'sub', 'original.pptx');
      await turn.downloadAttachment(42, 7, 'slide-2', dest);
      const [url, init] = fetchMock.mock.calls[1]!;
      expect(url).toBe('http://api:8090/worker/interviews/42/attachments/7/slide-2?workerId=iw-1&claimSeq=5');
      expect(init.signal).toBeDefined();
      expect(await fs.readFile(dest, 'utf8')).toBe('hello');
      expect(await fs.readdir(path.join(dir, 'sub'))).toEqual(['original.pptx']);
    } finally {
      await fs.rm(dir, { recursive: true, force: true });
    }
  });

  it('downloadAttachment 409는 HttpStatusError(409)이고 .part를 남기지 않는다', async () => {
    const os = await import('node:os');
    const fs = await import('node:fs/promises');
    const path = await import('node:path');
    const dir = await fs.mkdtemp(path.join(os.tmpdir(), 'dl-'));
    try {
      const client = new JavaApiClient(cfg, vi.fn().mockResolvedValue(new Response('no', { status: 409 })));
      await expect(client.downloadAttachment(42, 7, 'original', path.join(dir, 'o.pptx'), undefined, undefined)).rejects.toMatchObject({
        status: 409,
      });
      expect(await fs.readdir(dir)).toEqual([]);
    } finally {
      await fs.rm(dir, { recursive: true, force: true });
    }
  });

  it('cleanupCandidates는 1000개씩 나눠 보내고 deletable을 합친다', async () => {
    const ids = Array.from({ length: 1500 }, (_, i) => i + 1);
    const fetchMock = vi
      .fn()
      .mockResolvedValueOnce(new Response(JSON.stringify({ deletable: [1, 2] }), { status: 200 }))
      .mockResolvedValueOnce(new Response(JSON.stringify({ deletable: [1500] }), { status: 200 }));
    const client = new JavaApiClient(cfg, fetchMock);
    expect(await client.cleanupCandidates(ids)).toEqual([1, 2, 1500]);
    const [url, init] = fetchMock.mock.calls[0]!;
    expect(url).toBe('http://api:8090/worker/interviews/cleanup-candidates?workerId=iw-1');
    expect(JSON.parse(init.body).sessionIds).toHaveLength(1000);
    expect(JSON.parse(fetchMock.mock.calls[1]![1].body).sessionIds).toHaveLength(500);
  });

  it('cleanupCandidates는 요청마다 30초 시간 제한을 건다(API가 멈춰도 청소기 회차가 걸려 있지 않게)', async () => {
    const timeout = vi.spyOn(AbortSignal, 'timeout');
    const fetchMock = vi.fn().mockResolvedValue(new Response(JSON.stringify({ deletable: [] }), { status: 200 }));
    await new JavaApiClient(cfg, fetchMock).cleanupCandidates([1, 2]);
    expect(timeout).toHaveBeenCalledWith(30_000);
    expect(fetchMock.mock.calls[0]![1].signal).toBeInstanceOf(AbortSignal);
    timeout.mockRestore();
  });

  it('postActivity는 요청마다 10초 시간 제한을 건다(API가 멈춰도 활동 전송기의 stop이 끝없이 걸리지 않게)', async () => {
    const timeout = vi.spyOn(AbortSignal, 'timeout');
    const fetchMock = vi.fn().mockResolvedValue(new Response(null, { status: 200 }));
    await new JavaApiClient(cfg, fetchMock).postActivity(42, { events: [] });
    expect(timeout).toHaveBeenCalledWith(10_000);
    expect(fetchMock.mock.calls[0]![1].signal).toBeInstanceOf(AbortSignal);
    timeout.mockRestore();
  });

  it('postActivity가 시간 제한에 걸리면 TimeoutError로 던진다(활동 전송기가 이 이름으로 줄 선 배치를 버린다)', async () => {
    const realTimeout = AbortSignal.timeout.bind(AbortSignal);
    vi.spyOn(AbortSignal, 'timeout').mockImplementation(() => realTimeout(20));
    const hang = vi.fn(
      (_url: string, init: { signal: AbortSignal }) =>
        new Promise<Response>((_, reject) => init.signal.addEventListener('abort', () => reject(init.signal.reason))),
    );
    await expect(new JavaApiClient(cfg, hang as never).postActivity(42, { events: [] })).rejects.toMatchObject({
      name: 'TimeoutError',
    });
  });

  it('postRateLimit은 요청마다 10초 시간 제한을 건다(API가 멈춰도 턴 끝의 사용량 보고 드레인이 끝없이 걸리지 않게)', async () => {
    const timeout = vi.spyOn(AbortSignal, 'timeout');
    const fetchMock = vi.fn().mockResolvedValue(new Response(null, { status: 204 }));
    await new JavaApiClient(cfg, fetchMock).postRateLimit({
      limitType: 'five_hour',
      status: 'allowed',
      utilization: 0.1,
      resetsAt: null,
      isUsingOverage: false,
    });
    expect(timeout).toHaveBeenCalledWith(10_000);
    expect(fetchMock.mock.calls[0]![1].signal).toBeInstanceOf(AbortSignal);
    timeout.mockRestore();
  });

  const heartbeatBody = {
    workerId: 'iw-1',
    hostname: 'h',
    version: 'v',
    claudeSessionOk: true,
    vpnStatus: null,
    mcps: [],
    lostReportCount: 0,
    claudeAuthMethod: null,
    claudeAuthExpiresAt: null,
  };
  const pollingCalls: [string, number, (c: JavaApiClient) => Promise<unknown>][] = [
    ['claim', 120_000, (c) => c.claim()],
    ['startup', 120_000, (c) => c.startup()],
    ['workerHeartbeat', 10_000, (c) => c.workerHeartbeat(heartbeatBody)],
    ['heartbeat', 10_000, (c) => c.heartbeat(42, 5)],
  ];

  it.each(pollingCalls)('%s: 요청마다 %ims 시간 제한을 건다', async (_name, ms, call) => {
    const timeout = vi.spyOn(AbortSignal, 'timeout');
    const fetchMock = vi.fn(async () => new Response(JSON.stringify({ released: [], failed: [] }), { status: 200 }));
    await call(new JavaApiClient(cfg, fetchMock as never));
    expect(timeout.mock.calls).toEqual([[ms]]);
    expect((fetchMock.mock.calls[0] as unknown as [string, RequestInit])[1].signal).toBe(timeout.mock.results[0]!.value);
  });

  it.each(pollingCalls)('%s: API가 답하지 않으면 TimeoutError로 끝난다', async (_name, _ms, call) => {
    shrinkTimeouts(20);
    const client = new JavaApiClient(cfg, ((_u: string, init: RequestInit) => hang(init)) as never);
    expect(await settledWithin(call(client), 3_000)).toBe('TimeoutError');
  });

  it('cleanupCandidates는 비정상 응답이면 던진다', async () => {
    const client = new JavaApiClient(cfg, vi.fn().mockResolvedValue(new Response(null, { status: 500 })));
    await expect(client.cleanupCandidates([1])).rejects.toThrow();
  });

  it('downloadAttachment는 호출자 signal이 abort되면 중단하고 .part를 남기지 않는다', async () => {
    const os = await import('node:os');
    const fs = await import('node:fs/promises');
    const path = await import('node:path');
    const dir = await fs.mkdtemp(path.join(os.tmpdir(), 'dl-'));
    try {
      const ac = new AbortController();
      const fetchMock = vi.fn((_u: string, init: { signal: AbortSignal }) =>
        new Promise<Response>((_res, rej) => {
          if (init.signal.aborted) rej(new Error('aborted'));
          init.signal.addEventListener('abort', () => rej(new Error('aborted')));
        }),
      );
      const client = new JavaApiClient(cfg, fetchMock as never);
      const p = client.downloadAttachment(42, 7, 'original', path.join(dir, 'o.pptx'), ac.signal, undefined);
      ac.abort();
      await expect(p).rejects.toThrow();
      expect(await fs.readdir(dir)).toEqual([]);
    } finally {
      await fs.rm(dir, { recursive: true, force: true });
    }
  });
});

describe('JavaApiClient.callDbTool (원격 DB 프록시)', () => {
  const TOKEN = 'tok-SECRET-123';
  const rpc = (body: unknown, status = 200) => new Response(JSON.stringify(body), { status });

  it('POST /mcp/db/{id} — Bearer만 보내고 워커 키는 보내지 않으며 JSON-RPC tools/call 바디', async () => {
    const fetchMock = vi.fn().mockResolvedValue(rpc({ jsonrpc: '2.0', id: 1, result: { content: [{ type: 'text', text: 'OK' }] } }));
    const client = new JavaApiClient(cfg, fetchMock);
    const r = await client.callDbTool(3, TOKEN, 'query', { sql: 'SELECT 1' });
    expect(r).toEqual({ text: 'OK', isError: false });
    const [url, init] = fetchMock.mock.calls[0]!;
    expect(url).toBe('http://api:8090/mcp/db/3');
    expect(init.method).toBe('POST');
    expect(init.headers).toEqual({ 'Content-Type': 'application/json', Authorization: `Bearer ${TOKEN}` });
    expect(init.headers['X-Worker-API-Key']).toBeUndefined();
    const body = JSON.parse(init.body as string);
    expect(body).toMatchObject({ jsonrpc: '2.0', method: 'tools/call', params: { name: 'query', arguments: { sql: 'SELECT 1' } } });
    expect(typeof body.id).toBe('number');
    expect(init.signal).toBeDefined();
  });

  it('result.isError를 그대로 전달하고 id는 호출마다 늘어난다', async () => {
    const fetchMock = vi.fn().mockImplementation(async () => rpc({ result: { content: [{ type: 'text', text: 'DB 오류: x' }], isError: true } }));
    const client = new JavaApiClient(cfg, fetchMock);
    expect(await client.callDbTool(3, TOKEN, 'query', {})).toEqual({ text: 'DB 오류: x', isError: true });
    await client.callDbTool(3, TOKEN, 'query', {});
    const ids = fetchMock.mock.calls.map((c) => JSON.parse(c[1].body as string).id);
    expect(ids[1]).toBeGreaterThan(ids[0]);
  });

  it('401·404는 쓸 수 없음 안내(isError)', async () => {
    for (const st of [401, 404]) {
      const client = new JavaApiClient(cfg, vi.fn().mockResolvedValue(new Response('', { status: st })));
      expect(await client.callDbTool(3, TOKEN, 'query', {})).toEqual({ isError: true, text: `DB 도구를 쓸 수 없습니다(HTTP ${st})` });
    }
  });

  it('그 밖의 비정상·JSON-RPC error·네트워크·시간 초과는 던지지 않고 isError', async () => {
    const c1 = new JavaApiClient(cfg, vi.fn().mockResolvedValue(new Response('', { status: 500 })));
    expect(await c1.callDbTool(3, TOKEN, 'query', {})).toEqual({ isError: true, text: 'DB 도구 호출 실패: HTTP 500' });
    const c2 = new JavaApiClient(cfg, vi.fn().mockResolvedValue(rpc({ error: { code: -32602, message: '잘못된 인자' } })));
    expect(await c2.callDbTool(3, TOKEN, 'query', {})).toEqual({ isError: true, text: '잘못된 인자' });
    const c3 = new JavaApiClient(cfg, vi.fn().mockRejectedValue(new Error('connect ECONNREFUSED')));
    const r3 = await c3.callDbTool(3, TOKEN, 'query', {});
    expect(r3.isError).toBe(true);
    expect(r3.text).toMatch(/^DB 도구 호출 실패: /);
    const c4 = new JavaApiClient(cfg, vi.fn().mockRejectedValue(Object.assign(new Error('t'), { name: 'TimeoutError' })));
    expect((await c4.callDbTool(3, TOKEN, 'query', {})).text).toContain('시간 초과');
    const c5 = new JavaApiClient(cfg, vi.fn().mockResolvedValue(new Response('<html>', { status: 200 })));
    expect((await c5.callDbTool(3, TOKEN, 'query', {})).isError).toBe(true);
  });

  it('token_never_in_result_or_logs', async () => {
    const spies = (['log', 'warn', 'error', 'info', 'debug'] as const).map((m) => vi.spyOn(console, m).mockImplementation(() => {}));
    const msgs = [
      await new JavaApiClient(cfg, vi.fn().mockRejectedValue(new Error(`boom ${TOKEN}`))).callDbTool(3, TOKEN, 'query', {}),
      await new JavaApiClient(cfg, vi.fn().mockResolvedValue(new Response('', { status: 401 }))).callDbTool(3, TOKEN, 'query', {}),
      await new JavaApiClient(cfg, vi.fn().mockResolvedValue(rpc({ error: { message: `bad ${TOKEN}` } }))).callDbTool(3, TOKEN, 'query', {}),
      await new JavaApiClient(cfg, vi.fn().mockResolvedValue(new Response('', { status: 502 }))).callDbTool(3, TOKEN, 'query', {}),
    ];
    for (const m of msgs) expect(JSON.stringify(m)).not.toContain(TOKEN);
    for (const s of spies) expect(JSON.stringify(s.mock.calls)).not.toContain(TOKEN);
  });
});
