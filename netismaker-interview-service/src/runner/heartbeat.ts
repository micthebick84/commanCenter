import { HttpStatusError, type TurnClient } from '../api/javaClient.js';

/**
 * Periodically POSTs /worker/interviews/{id}/heartbeat while a turn is in flight.
 * 하트비트가 409면(claimSeq 불일치 또는 서버가 턴을 재큐함) 이 PC는 더 이상 세션을 쥐고 있지 않다 — `onLost`를 한 번 부르고 멈춘다.
 */
export class HeartbeatTicker {
  private timer: ReturnType<typeof setInterval> | null = null;
  constructor(
    /** 그 턴의 손잡이 — 하트비트가 이 턴의 claimSeq를 싣는다(JavaApiClient.forTurn). */
    private readonly client: Pick<TurnClient, 'heartbeat'>,
    private readonly sessionId: number,
    private readonly intervalMs: number,
    private readonly onLost?: () => void,
  ) {}

  start(): void {
    if (this.timer) return;
    this.timer = setInterval(() => {
      void this.client.heartbeat(this.sessionId).catch((err: unknown) => {
        if (err instanceof HttpStatusError && err.status === 409) {
          // 소유 상실 — 한 번만 알리고 더 보내지 않는다.
          const first = this.timer !== null;
          this.stop();
          if (first) this.onLost?.();
          return;
        }
        // 무성 swallow 금지 — heartbeat 실패는 stale 오탐으로 이어지므로 최소한 경고는 남긴다.
        // eslint-disable-next-line no-console
        console.warn(`[heartbeat] session=${this.sessionId} 실패: ${(err as Error).message}`);
      });
    }, this.intervalMs);
  }

  stop(): void {
    if (this.timer) {
      clearInterval(this.timer);
      this.timer = null;
    }
  }
}
