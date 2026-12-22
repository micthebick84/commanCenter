import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { JavaApiClient } from '../src/api/javaClient.js';
import { ClaimLoop } from '../src/claimLoop.js';
import { freshClaim } from './fixtures/claims.js';
import { hang, settledWithin, shrinkTimeouts } from './fixtures/hangingApi.js';

describe('ClaimLoop', () => {
  it('claims work, hands it to the runner, then continues; stops when stop() called', async () => {
    const client = {
      startup: vi.fn().mockResolvedValue({ released: [], failed: [] }),
      claim: vi.fn().mockResolvedValueOnce(freshClaim).mockResolvedValue(null),
      heartbeat: vi.fn().mockResolvedValue(undefined),
      fail: vi.fn().mockResolvedValue(undefined),
      forTurn() {
        return this;
      },
    };
    const runner = { run: vi.fn().mockResolvedValue(undefined) };
    const loop = new ClaimLoop(client as never, runner as never, { pollIntervalMs: 1 });

    const p = loop.start();
    // let a few poll cycles happen
    await new Promise((r) => setTimeout(r, 10));
    loop.stop();
    await p;

    expect(runner.run).toHaveBeenCalledWith(freshClaim);
  });

  it('does not run the runner when claim returns null (no work)', async () => {
    const client = {
      startup: vi.fn().mockResolvedValue({ released: [], failed: [] }),
      claim: vi.fn().mockResolvedValue(null),
      heartbeat: vi.fn(),
      fail: vi.fn(),
      forTurn() {
        return this;
      },
    };
    const runner = { run: vi.fn() };
    const loop = new ClaimLoop(client as never, runner as never, { pollIntervalMs: 1 });

    const p = loop.start();
    await new Promise((r) => setTimeout(r, 5));
    loop.stop();
    await p;

    expect(runner.run).not.toHaveBeenCalled();
  });

  it('reports fail to Java if the runner throws (does not crash the loop)', async () => {
    const client = {
      startup: vi.fn().mockResolvedValue({ released: [], failed: [] }),
      claim: vi.fn().mockResolvedValueOnce(freshClaim).mockResolvedValue(null),
      heartbeat: vi.fn(),
      fail: vi.fn().mockResolvedValue(undefined),
      forTurn() {
        return this;
      },
    };
    const runner = { run: vi.fn().mockRejectedValue(new Error('boom')) };
    const loop = new ClaimLoop(client as never, runner as never, { pollIntervalMs: 1 });

    const p = loop.start();
    await new Promise((r) => setTimeout(r, 10));
    loop.stop();
    await p;

    expect(client.fail).toHaveBeenCalledWith(freshClaim.sessionId, expect.stringContaining('boom'));
  });

  it('logs the runner crash to stdout (interview.log must not stay silent)', async () => {
    const warn = vi.spyOn(console, 'warn').mockImplementation(() => {});
    const client = {
      startup: vi.fn().mockResolvedValue({ released: [], failed: [] }),
      claim: vi.fn().mockResolvedValueOnce(freshClaim).mockResolvedValue(null),
      heartbeat: vi.fn(),
      fail: vi.fn().mockResolvedValue(undefined),
      forTurn() {
        return this;
      },
    };
    const runner = { run: vi.fn().mockRejectedValue(new Error('boom')) };
    const loop = new ClaimLoop(client as never, runner as never, { pollIntervalMs: 1 });

    const p = loop.start();
    await new Promise((r) => setTimeout(r, 10));
    loop.stop();
    await p;

    const logged = warn.mock.calls.map((c) => c.join(' ')).join('\n');
    expect(logged).toContain(String(freshClaim.sessionId));
    expect(logged).toContain('boom');
    warn.mockRestore();
  });

  it('survives when both the runner AND the fail report throw (loop keeps polling)', async () => {
    // 회귀 가드: fail 보고가 네트워크 오류/409로 거부되면 예전엔 start()가 통째로 죽어
    // 워커가 영구 유휴가 됐다 — 보고 실패는 격리하고 다음 틱을 계속 돌아야 한다.
    const client = {
      startup: vi.fn().mockResolvedValue({ released: [], failed: [] }),
      claim: vi.fn().mockResolvedValueOnce(freshClaim).mockResolvedValue(null),
      heartbeat: vi.fn(),
      fail: vi.fn().mockRejectedValue(new Error('api down')),
      forTurn() {
        return this;
      },
    };
    const runner = { run: vi.fn().mockRejectedValue(new Error('boom')) };
    const loop = new ClaimLoop(client as never, runner as never, { pollIntervalMs: 1 });

    const p = loop.start();
    await new Promise((r) => setTimeout(r, 10));
    loop.stop();
    await p;

    expect(client.fail).toHaveBeenCalled();
    // fail 거부 후에도 루프가 살아서 추가 claim 폴링을 계속했다
    expect(client.claim.mock.calls.length).toBeGreaterThan(1);
  });
});

/** 밖에서 끝낼 수 있는 runner.run — 동시에 몇 턴이 돌고 있는지 센다. */
function controllableRunner() {
  const pending: Array<() => void> = [];
  let active = 0;
  let peak = 0;
  const runner = {
    run: vi.fn(
      () =>
        new Promise<void>((resolve) => {
          active++;
          peak = Math.max(peak, active);
          pending.push(() => {
            active--;
            resolve();
          });
        }),
    ),
  };
  return {
    runner,
    finishOne: () => pending.shift()?.(),
    finishAll: () => {
      while (pending.length) pending.shift()!();
    },
    active: () => active,
    peak: () => peak,
  };
}

const tick = (ms = 10) => new Promise((r) => setTimeout(r, ms));

describe('ClaimLoop concurrency', () => {
  const claims = [1, 2, 3, 4].map((n) => ({ ...freshClaim, sessionId: 100 + n }));

  it('concurrency 1 (default) keeps turns strictly serial', async () => {
    const queue = [...claims];
    const client = {
      startup: vi.fn().mockResolvedValue({ released: [], failed: [] }),
      claim: vi.fn().mockImplementation(async () => queue.shift() ?? null),
      fail: vi.fn(),
      forTurn() {
        return this;
      },
    };
    const r = controllableRunner();
    const loop = new ClaimLoop(client as never, r.runner as never, { pollIntervalMs: 1 });

    const p = loop.start();
    await tick();
    expect(r.active()).toBe(1);
    // 앞 턴이 안 끝났으면 다음 claim을 하지 않는다 — 큐에 남은 세션은 다른 워커 몫으로 남는다.
    expect(client.claim).toHaveBeenCalledTimes(1);
    r.finishOne();
    await tick();
    expect(r.runner.run).toHaveBeenCalledTimes(2);
    loop.stop();
    r.finishAll();
    await p;
    expect(r.peak()).toBe(1);
  });

  it('runs up to N turns at once and claims no more until a slot frees', async () => {
    const queue = [...claims];
    const client = {
      startup: vi.fn().mockResolvedValue({ released: [], failed: [] }),
      claim: vi.fn().mockImplementation(async () => queue.shift() ?? null),
      fail: vi.fn(),
      forTurn() {
        return this;
      },
    };
    const r = controllableRunner();
    const loop = new ClaimLoop(client as never, r.runner as never, { pollIntervalMs: 1, concurrency: 2 });

    const p = loop.start();
    await tick();
    expect(r.active()).toBe(2);
    expect(client.claim).toHaveBeenCalledTimes(2);
    expect(r.runner.run.mock.calls.map((c) => (c as unknown[])[0])).toEqual([claims[0], claims[1]]);

    r.finishOne();
    await tick();
    expect(r.active()).toBe(2);
    expect(r.runner.run).toHaveBeenCalledTimes(3);
    expect(r.peak()).toBe(2);

    loop.stop();
    r.finishAll();
    await p;
  });

  it('stop() waits for in-flight turns before start() resolves', async () => {
    const queue = [...claims];
    const client = {
      startup: vi.fn().mockResolvedValue({ released: [], failed: [] }),
      claim: vi.fn().mockImplementation(async () => queue.shift() ?? null),
      fail: vi.fn(),
      forTurn() {
        return this;
      },
    };
    const r = controllableRunner();
    const loop = new ClaimLoop(client as never, r.runner as never, { pollIntervalMs: 1, concurrency: 3 });

    const p = loop.start();
    await tick();
    expect(r.active()).toBe(3);
    loop.stop();
    let done = false;
    void p.then(() => {
      done = true;
    });
    await tick();
    expect(done).toBe(false);
    r.finishAll();
    await p;
    expect(done).toBe(true);
    // 멈춘 뒤에는 새로 claim하지 않는다.
    expect(client.claim).toHaveBeenCalledTimes(3);
  });

  it('a crashing turn is reported and frees its slot without disturbing the other', async () => {
    vi.spyOn(console, 'warn').mockImplementation(() => {});
    const queue = [claims[0], claims[1], claims[2]];
    const client = {
      startup: vi.fn().mockResolvedValue({ released: [], failed: [] }),
      claim: vi.fn().mockImplementation(async () => queue.shift() ?? null),
      fail: vi.fn().mockResolvedValue(undefined),
      forTurn() {
        return this;
      },
    };
    const releases: Array<() => void> = [];
    const runner = {
      run: vi.fn().mockImplementation(async (c: { sessionId: number }) => {
        if (c.sessionId === claims[0]!.sessionId) throw new Error('boom');
        await new Promise<void>((r) => releases.push(r));
      }),
    };
    const loop = new ClaimLoop(client as never, runner as never, { pollIntervalMs: 1, concurrency: 2 });

    const p = loop.start();
    await tick();
    expect(client.fail).toHaveBeenCalledWith(claims[0]!.sessionId, expect.stringContaining('boom'));
    // 실패한 턴의 자리로 세 번째 세션을 claim했고, 두 번째 세션은 그대로 돌고 있다.
    expect(runner.run).toHaveBeenCalledTimes(3);
    expect(releases).toHaveLength(2);
    expect(client.fail).toHaveBeenCalledTimes(1);
    loop.stop();
    releases.forEach((r) => r());
    await p;
    vi.restoreAllMocks();
  });
});

describe('ClaimLoop startup', () => {
  it('does not claim before startup succeeds', async () => {
    vi.spyOn(console, 'warn').mockImplementation(() => {});
    vi.spyOn(console, 'log').mockImplementation(() => {});
    const client = {
      startup: vi.fn(),
      claim: vi.fn().mockResolvedValue(null),
      fail: vi.fn(),
      forTurn() {
        return this;
      },
    };
    // startup이 성공하는 순간까지 claim이 몇 번 불렸는지 기록한다.
    let claimsAtSuccess = -1;
    client.startup.mockImplementation(async () => {
      if (client.startup.mock.calls.length < 3) throw new Error('api down');
      claimsAtSuccess = client.claim.mock.calls.length;
      return { released: [1], failed: [] };
    });
    const loop = new ClaimLoop(client as never, { run: vi.fn() } as never, { pollIntervalMs: 1 });

    const p = loop.start();
    await tick(30);
    loop.stop();
    await p;

    expect(client.startup).toHaveBeenCalledTimes(3);
    expect(claimsAtSuccess).toBe(0);
    expect(client.claim).toHaveBeenCalled();
    vi.restoreAllMocks();
  });

  it('proceeds after 404 (startup returns null)', async () => {
    const warn = vi.spyOn(console, 'warn').mockImplementation(() => {});
    const log = vi.spyOn(console, 'log').mockImplementation(() => {});
    const client = {
      startup: vi.fn().mockResolvedValue(null),
      claim: vi.fn().mockResolvedValue(null),
      fail: vi.fn(),
      forTurn() {
        return this;
      },
    };
    const loop = new ClaimLoop(client as never, { run: vi.fn() } as never, { pollIntervalMs: 1 });

    const p = loop.start();
    await tick();
    loop.stop();
    await p;

    expect(client.startup).toHaveBeenCalledTimes(1);
    expect(client.claim).toHaveBeenCalled();
    const logged = [...warn.mock.calls, ...log.mock.calls].map((c) => c.join(' ')).join('\n');
    expect(logged).toContain('[claim-loop] API가 /worker/interviews/startup을 모름 — 기동 정합 건너뜀');
    vi.restoreAllMocks();
  });

  it('logs released/failed on success', async () => {
    const log = vi.spyOn(console, 'log').mockImplementation(() => {});
    const client = {
      startup: vi.fn().mockResolvedValue({ released: [3, 4], failed: [5] }),
      claim: vi.fn().mockResolvedValue(null),
      fail: vi.fn(),
      forTurn() {
        return this;
      },
    };
    const loop = new ClaimLoop(client as never, { run: vi.fn() } as never, { pollIntervalMs: 1 });

    const p = loop.start();
    await tick();
    loop.stop();
    await p;

    const logged = log.mock.calls.map((c) => c.join(' ')).join('\n');
    expect(logged).toContain('[claim-loop] startup: released=[3,4] failed=[5]');
    vi.restoreAllMocks();
  });

  it('stop during startup retry ends start() without claiming', async () => {
    vi.spyOn(console, 'warn').mockImplementation(() => {});
    const client = {
      startup: vi.fn().mockRejectedValue(new Error('api down')),
      claim: vi.fn().mockResolvedValue(null),
      fail: vi.fn(),
      forTurn() {
        return this;
      },
    };
    const loop = new ClaimLoop(client as never, { run: vi.fn() } as never, { pollIntervalMs: 1 });

    const p = loop.start();
    await tick();
    expect(client.startup.mock.calls.length).toBeGreaterThan(1);
    loop.stop();
    await p; // 재시도 대기 중 stop()이면 start()가 끝나야 한다
    expect(client.claim).not.toHaveBeenCalled();
    vi.restoreAllMocks();
  });
});

describe('ClaimLoop memory gate', () => {
  const settle = () => new Promise((r) => setTimeout(r, 15));

  it('skips_claim_when_memory_low: 여유 메모리가 기준보다 낮으면 claim하지 않는다', async () => {
    const log = vi.spyOn(console, 'log').mockImplementation(() => {});
    const client = {
      startup: vi.fn().mockResolvedValue({ released: [], failed: [] }),
      claim: vi.fn().mockResolvedValue(null),
      fail: vi.fn(),
      forTurn() {
        return this;
      },
    };
    const loop = new ClaimLoop(client as never, { run: vi.fn() } as never, {
      pollIntervalMs: 1,
      minFreeMb: 2048,
      availableMemoryMb: async () => 1000,
    });
    const p = loop.start();
    await settle();
    loop.stop();
    await p;
    expect(client.claim).not.toHaveBeenCalled();
    log.mockRestore();
  });

  it('여유 메모리가 기준 이상이면 claim한다', async () => {
    const client = {
      startup: vi.fn().mockResolvedValue({ released: [], failed: [] }),
      claim: vi.fn().mockResolvedValue(null),
      fail: vi.fn(),
      forTurn() {
        return this;
      },
    };
    const loop = new ClaimLoop(client as never, { run: vi.fn() } as never, {
      pollIntervalMs: 1,
      minFreeMb: 2048,
      availableMemoryMb: async () => 3000,
    });
    const p = loop.start();
    await settle();
    loop.stop();
    await p;
    expect(client.claim).toHaveBeenCalled();
  });

  it('minFreeMb가 0이면 메모리를 재지 않고 claim한다', async () => {
    const client = {
      startup: vi.fn().mockResolvedValue({ released: [], failed: [] }),
      claim: vi.fn().mockResolvedValue(null),
      fail: vi.fn(),
      forTurn() {
        return this;
      },
    };
    const measure = vi.fn().mockResolvedValue(0);
    const loop = new ClaimLoop(client as never, { run: vi.fn() } as never, {
      pollIntervalMs: 1,
      minFreeMb: 0,
      availableMemoryMb: measure,
    });
    const p = loop.start();
    await settle();
    loop.stop();
    await p;
    expect(measure).not.toHaveBeenCalled();
    expect(client.claim).toHaveBeenCalled();
  });

  it('부족 ↔ 충분이 바뀔 때만 로그를 남긴다', async () => {
    const log = vi.spyOn(console, 'log').mockImplementation(() => {});
    const client = {
      startup: vi.fn().mockResolvedValue({ released: [], failed: [] }),
      claim: vi.fn().mockResolvedValue(null),
      fail: vi.fn(),
      forTurn() {
        return this;
      },
    };
    let mb = 1000;
    const loop = new ClaimLoop(client as never, { run: vi.fn() } as never, {
      pollIntervalMs: 1,
      minFreeMb: 2048,
      availableMemoryMb: async () => mb,
    });
    const p = loop.start();
    await settle(); // 부족 상태로 여러 번 돈다
    mb = 3000;
    await settle();
    loop.stop();
    await p;
    const lines = log.mock.calls.map((c) => c.join(' ')).filter((l) => l.includes('남은 메모리'));
    // 부족으로 바뀔 때 한 줄, 충분으로 돌아올 때 한 줄 — poll마다 찍지 않는다.
    expect(lines).toHaveLength(2);
    expect(lines[0]).toContain('[claim-loop] 남은 메모리 1000 MB < 기준 2048 MB — claim 쉼');
    expect(lines[1]).toContain('3000 MB');
    log.mockRestore();
  });
});

describe('ClaimLoop 같은 세션이 겹칠 때(소유 상실 뒤 재claim)', () => {
  const wait = (ms = 15) => new Promise((r) => setTimeout(r, ms));

  it('같은 세션의 두 턴이 겹치면 앞 턴이 끝나도 activeSessionIds에 남고, 둘 다 끝나야 빠진다', async () => {
    const client = {
      startup: vi.fn().mockResolvedValue({ released: [], failed: [] }),
      claim: vi
        .fn()
        .mockResolvedValueOnce({ ...freshClaim, claimSeq: 5 })
        .mockResolvedValueOnce({ ...freshClaim, claimSeq: 6 })
        .mockResolvedValue(null),
      fail: vi.fn().mockResolvedValue(undefined),
      forTurn() {
        return this;
      },
    };
    const releases: Array<() => void> = [];
    const runner = { run: vi.fn(() => new Promise<void>((r) => releases.push(r))) };
    const loop = new ClaimLoop(client as never, runner as never, { pollIntervalMs: 1, concurrency: 2 });
    const p = loop.start();
    await wait();
    expect(releases).toHaveLength(2);
    releases[0]!(); // 앞 턴(claimSeq 5)이 끝난다
    await wait();
    expect(loop.activeSessionIds().has(freshClaim.sessionId)).toBe(true); // 새 턴(6)이 아직 쥐고 있다
    releases[1]!();
    await wait();
    expect(loop.activeSessionIds().has(freshClaim.sessionId)).toBe(false);
    loop.stop();
    await p;
  });

  it('런너가 던지면 그 claim의 순번으로 fail을 보낸다(실제 JavaApiClient)', async () => {
    vi.spyOn(console, 'warn').mockImplementation(() => {});
    const urls: string[] = [];
    let claimed = false;
    const fetchFn = vi.fn(async (input: string | URL) => {
      const url = String(input);
      urls.push(url);
      if (url.includes('/startup?')) return new Response(JSON.stringify({ released: [], failed: [] }), { status: 200 });
      if (url.includes('/claim?')) {
        if (claimed) return new Response(null, { status: 204 });
        claimed = true;
        return new Response(JSON.stringify({ ...freshClaim, claimSeq: 5 }), { status: 200 });
      }
      return new Response(null, { status: 200 });
    });
    const client = new JavaApiClient({ apiBaseUrl: 'http://api:8090', workerApiKey: 'KEY', workerId: 'iw-1' }, fetchFn as never);
    const runner = { run: vi.fn().mockRejectedValue(new Error('boom')) };
    const loop = new ClaimLoop(client, runner as never, { pollIntervalMs: 1 });
    const p = loop.start();
    await wait();
    loop.stop();
    await p;
    const fail = urls.find((u) => u.includes('/fail?'));
    expect(fail).toBe('http://api:8090/worker/interviews/42/fail?workerId=iw-1&claimSeq=5&reason=runner%20crashed%3A%20boom');
    vi.restoreAllMocks();
  });
});

describe('ClaimLoop — API가 연결은 받고 답하지 않을 때(실제 JavaApiClient)', () => {
  const cfg = { apiBaseUrl: 'http://api:8090', workerApiKey: 'KEY', workerId: 'iw-1' };
  const json = (body: unknown) => Promise.resolve(new Response(JSON.stringify(body), { status: 200 }));
  let warn: ReturnType<typeof vi.spyOn>;

  beforeEach(() => {
    shrinkTimeouts(20);
    warn = vi.spyOn(console, 'warn').mockImplementation(() => {});
    vi.spyOn(console, 'log').mockImplementation(() => {});
  });
  afterEach(() => vi.restoreAllMocks());

  /** 엔드포인트마다 첫 요청만 멈추는 API. */
  function apiHangingFirst(part: string) {
    const urls: string[] = [];
    let hung = false;
    let claimed = false;
    const fetchFn = (url: string, init: RequestInit) => {
      urls.push(url);
      if (url.includes(part) && !hung) {
        hung = true;
        return hang(init);
      }
      if (url.includes('/startup?')) return json({ released: [], failed: [] });
      if (url.includes('/claim?') && !claimed) {
        claimed = true;
        return json(freshClaim);
      }
      return Promise.resolve(new Response(null, { status: 204 }));
    };
    return { client: new JavaApiClient(cfg, fetchFn as never), urls };
  }

  it('claim이 멈추면 시간 제한 뒤 경고를 남기고 다시 claim해 세션을 받는다', async () => {
    const { client, urls } = apiHangingFirst('/claim?');
    const run = vi.fn().mockResolvedValue(undefined);
    const loop = new ClaimLoop(client, { run } as never, { pollIntervalMs: 1 });
    const done = loop.start();
    await vi.waitFor(() => expect(run).toHaveBeenCalledTimes(1), { timeout: 3_000 });
    loop.stop();
    expect(await settledWithin(done, 3_000)).toBeUndefined();
    expect(warn.mock.calls.filter(([m]) => String(m).includes('claim 시간 초과'))).toHaveLength(1);
    // 진행 중인 다른 턴까지 되돌리므로 claim이 끊겼다고 기동 알림을 다시 보내지 않는다
    expect(urls.filter((u) => u.includes('/startup?'))).toHaveLength(1);
  });

  it('기동 알림이 멈추면 시간 제한 뒤 다시 알리고, 알림이 끝난 다음에만 claim한다', async () => {
    const { client, urls } = apiHangingFirst('/startup?');
    const run = vi.fn().mockResolvedValue(undefined);
    const loop = new ClaimLoop(client, { run } as never, { pollIntervalMs: 1 });
    const done = loop.start();
    await vi.waitFor(() => expect(run).toHaveBeenCalledTimes(1), { timeout: 3_000 });
    loop.stop();
    expect(await settledWithin(done, 3_000)).toBeUndefined();
    expect(urls.slice(0, 3).map((u) => (u.includes('/startup?') ? 'startup' : 'claim'))).toEqual(['startup', 'startup', 'claim']);
  });
});
