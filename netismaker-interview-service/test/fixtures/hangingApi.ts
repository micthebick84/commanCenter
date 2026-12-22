import { vi } from 'vitest';

/** 모든 AbortSignal.timeout을 ms로 줄인다 — 실제 상한(10초~2분)을 기다리지 않게. vi.restoreAllMocks()로 되돌린다. */
export function shrinkTimeouts(ms: number): void {
  const realTimeout = AbortSignal.timeout.bind(AbortSignal);
  vi.spyOn(AbortSignal, 'timeout').mockImplementation(() => realTimeout(ms));
}

/** 연결은 받고 답하지 않는 API의 응답 — 진짜 fetch처럼 신호가 끊어야만 끝나고, 신호가 없으면 끝나지 않는다. */
export function hang(init: { signal?: AbortSignal | null } = {}): Promise<Response> {
  const sig = init.signal;
  if (sig?.aborted) return Promise.reject(sig.reason);
  return new Promise<Response>((_, reject) => sig?.addEventListener('abort', () => reject(sig.reason)));
}

/** 끝나면 그 결과, 던지면 오류 이름, ms 안에 안 끝나면 'stuck'. */
export function settledWithin(p: Promise<unknown>, ms: number): Promise<unknown> {
  return Promise.race([
    p.catch((e: unknown) => (e as Error).name),
    new Promise<'stuck'>((r) => setTimeout(() => r('stuck'), ms)),
  ]);
}
