import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { HeartbeatTicker } from '../src/runner/heartbeat.js';
import { HttpStatusError, JavaApiClient } from '../src/api/javaClient.js';
import { hang, shrinkTimeouts } from './fixtures/hangingApi.js';

// fake timers: 실타이머(2ms 간격 + 9ms 슬립)는 러너 부하 시 인터벌이 밀려 ~1/10 간헐 실패했다
// (CI/로컬 공통). 가짜 타이머로 발화 횟수를 결정적으로 고정한다.
beforeEach(() => vi.useFakeTimers());
afterEach(() => vi.useRealTimers());

describe('HeartbeatTicker', () => {
  it('sends heartbeats on the interval until stopped', async () => {
    const client = { heartbeat: vi.fn().mockResolvedValue(undefined) };
    const ticker = new HeartbeatTicker(client as never, 42, 1000);
    ticker.start();
    await vi.advanceTimersByTimeAsync(3000); // 정확히 3회 발화
    ticker.stop();
    expect(client.heartbeat).toHaveBeenCalledTimes(3);
    expect(client.heartbeat).toHaveBeenCalledWith(42);
    // no more after stop
    await vi.advanceTimersByTimeAsync(5000);
    expect(client.heartbeat).toHaveBeenCalledTimes(3);
  });
});

describe('HeartbeatTicker onLost', () => {
  it('409면 onLost를 한 번만 부르고 스스로 멈춘다', async () => {
    const warn = vi.spyOn(console, 'warn').mockImplementation(() => {});
    const client = { heartbeat: vi.fn().mockRejectedValue(new HttpStatusError(409, 'heartbeat failed: 409')) };
    const onLost = vi.fn();
    const ticker = new HeartbeatTicker(client as never, 42, 1000, onLost);
    ticker.start();
    await vi.advanceTimersByTimeAsync(5000);
    expect(onLost).toHaveBeenCalledTimes(1);
    expect(client.heartbeat).toHaveBeenCalledTimes(1); // 첫 409 뒤로는 더 보내지 않는다
    warn.mockRestore();
  });

  it('500이면 onLost를 부르지 않고 계속 보낸다', async () => {
    const warn = vi.spyOn(console, 'warn').mockImplementation(() => {});
    const client = { heartbeat: vi.fn().mockRejectedValue(new HttpStatusError(500, 'heartbeat failed: 500')) };
    const onLost = vi.fn();
    const ticker = new HeartbeatTicker(client as never, 42, 1000, onLost);
    ticker.start();
    await vi.advanceTimersByTimeAsync(3000);
    ticker.stop();
    expect(onLost).not.toHaveBeenCalled();
    expect(client.heartbeat).toHaveBeenCalledTimes(3);
    warn.mockRestore();
  });

  it('네트워크 오류도 onLost가 아니다', async () => {
    const warn = vi.spyOn(console, 'warn').mockImplementation(() => {});
    const client = { heartbeat: vi.fn().mockRejectedValue(new Error('ECONNRESET')) };
    const onLost = vi.fn();
    const ticker = new HeartbeatTicker(client as never, 42, 1000, onLost);
    ticker.start();
    await vi.advanceTimersByTimeAsync(2000);
    ticker.stop();
    expect(onLost).not.toHaveBeenCalled();
    warn.mockRestore();
  });
});

describe('HeartbeatTicker — API가 연결은 받고 답하지 않을 때(실제 JavaApiClient)', () => {
  it('멈춘 하트비트는 시간 제한으로 끊겨 경고를 남기고, 소유 상실로 보지 않고 계속 보낸다', async () => {
    vi.useRealTimers(); // AbortSignal.timeout은 가짜 타이머를 따르지 않는다
    shrinkTimeouts(20);
    const warn = vi.spyOn(console, 'warn').mockImplementation(() => {});
    const fetchFn = vi.fn((_u: string, init: RequestInit) => hang(init));
    const client = new JavaApiClient({ apiBaseUrl: 'http://api:8090', workerApiKey: 'KEY', workerId: 'iw-1' }, fetchFn as never);
    const onLost = vi.fn();
    const ticker = new HeartbeatTicker(client.forTurn({ claimSeq: 5 }), 42, 10, onLost);
    try {
      ticker.start();
      await vi.waitFor(() => expect(warn).toHaveBeenCalledWith(expect.stringContaining('session=42 실패')), { timeout: 3_000 });
      const sent = fetchFn.mock.calls.length;
      await vi.waitFor(() => expect(fetchFn.mock.calls.length).toBeGreaterThan(sent), { timeout: 3_000 });
      expect(onLost).not.toHaveBeenCalled();
    } finally {
      ticker.stop();
      vi.restoreAllMocks();
    }
  });
});
