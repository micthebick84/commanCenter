import type { JavaApiClient } from './api/javaClient.js';
import type { InterviewRunner } from './runner/interviewRunner.js';
import type { InterviewClaimResponse } from './types.js';
import { maskSecrets } from './sdk/gitRemote.js';
import { availableMemoryMb } from './memory.js';

export interface LoopConfig {
  pollIntervalMs: number;
  /**
   * 동시에 돌릴 턴 수(기본 1 = 직렬). 세션마다 체크아웃 폴더(session-{id})·SDK 옵션·heartbeat·DB MCP가 따로라
   * 턴끼리 공유하는 상태가 없다 — 실제 천장은 PC 메모리(claude CLI 프로세스당 수백 MB)와 구독 한도.
   */
  concurrency?: number;
  /** claim 전 여유 메모리 하한 MB(0 또는 없음 = 검사 안 함). 모자라면 그 poll 주기는 claim을 쉰다(세션은 큐에 남는다). */
  minFreeMb?: number;
  /** 여유 메모리(MB)를 재는 함수 — 기본 `availableMemoryMb`. 시험에서 바꿔 끼운다. */
  availableMemoryMb?: () => Promise<number>;
}

const sleep = (ms: number) => new Promise<void>((r) => setTimeout(r, ms));

/**
 * Polls POST /worker/interviews/claim. For each claimed session, hands it to the
 * InterviewRunner (one turn). The runner itself reports /question, /plan, or /fail.
 * A throw escaping the runner is reported via /fail so the loop never dies.
 *
 * 최대 `concurrency`개의 턴을 함께 돌린다. 자리가 차 있으면 claim하지 않으므로 남은 세션은 큐(QUEUED)에 그대로
 * 남는다(SKIP LOCKED라 다른 인터뷰 서비스가 가져갈 수 있다). stop() 뒤에는 새로 claim하지 않고, 진행 중인 턴이
 * 모두 끝나야 start()가 끝난다.
 */
export class ClaimLoop {
  private running = false;
  /** 마지막 메모리 판정(부족이면 true) — 바뀔 때만 로그를 남긴다. */
  private memoryLow = false;
  private readonly inFlight = new Set<Promise<void>>();
  /**
   * 진행 중인 세션 id → 그 세션을 돌리는 턴 수 — 원격 체크아웃 정리기가 이 세션의 폴더를 건드리지 않게 한다. 수를 세는 것은 소유를 잃은
   * 앞 턴이 상한까지 풀리기를 기다리는 동안 같은 세션을 다시 claim한 새 턴이 함께 잡혀 있을 수 있어서다(새 턴은 러너에서 앞 턴이 끝날 때까지
   * 체크아웃에 들어가지 않고 기다린다) — 앞 턴이 끝나도 새 턴이 남아 있으면 빠지지 않는다.
   */
  private readonly activeSessions = new Map<number, number>();
  constructor(
    private readonly client: JavaApiClient,
    private readonly runner: InterviewRunner,
    private readonly cfg: LoopConfig,
  ) {}

  /** 지금 이 서비스가 돌리고 있는 세션 id(복사본). */
  activeSessionIds(): Set<number> {
    return new Set(this.activeSessions.keys());
  }

  stop(): void {
    this.running = false;
  }

  async start(): Promise<void> {
    this.running = true;
    // 첫 claim 전에 기동 알림 — 성공(또는 404 = null)할 때까지 pollIntervalMs 간격으로 다시 시도한다.
    // 알림 전에 claim하면 이전 프로세스가 잡던 RUNNING 세션과 새 claim이 뒤섞이므로 그동안은 claim하지 않는다.
    while (this.running && !(await this.notifyStartup())) {
      await sleep(this.cfg.pollIntervalMs);
    }
    const slots = Math.max(1, Math.floor(this.cfg.concurrency ?? 1));
    while (this.running) {
      if (this.inFlight.size >= slots) {
        // 자리가 날 때까지 기다린다 — runOne은 throw하지 않는다.
        await Promise.race(this.inFlight);
        continue;
      }
      if (await this.memoryTooLow()) {
        await sleep(this.cfg.pollIntervalMs);
        continue;
      }
      let claim: InterviewClaimResponse | null = null;
      try {
        claim = await this.client.claim();
      } catch (err) {
        claim = null; // transient API error: back off and retry next tick
        if ((err as Error).name === 'TimeoutError') {
          // 기동 알림으로 되돌리지 않는다 — 알림은 이 워커의 RUNNING 세션을 모두 되돌려 진행 중인 다른 턴까지 끊는다.
          // eslint-disable-next-line no-console
          console.warn('[claim-loop] claim 시간 초과 — API가 이미 배정한 세션이 있으면 하트비트 두절로 서버가 되돌린다');
        }
      }
      if (claim) {
        const sid = claim.sessionId;
        this.activeSessions.set(sid, (this.activeSessions.get(sid) ?? 0) + 1);
        const turn = this.runOne(claim).finally(() => {
          this.inFlight.delete(turn);
          const left = (this.activeSessions.get(sid) ?? 1) - 1;
          if (left > 0) this.activeSessions.set(sid, left);
          else this.activeSessions.delete(sid);
        });
        this.inFlight.add(turn);
        // 남은 자리가 있으면 쉬지 않고 바로 다음 세션을 claim한다 — 쌓인 큐를 빨리 채운다.
        continue;
      }
      await sleep(this.cfg.pollIntervalMs);
    }
    await Promise.all(this.inFlight);
  }

  /**
   * 여유 메모리가 기준(minFreeMb)보다 낮으면 true — 이 poll 주기는 claim하지 않는다. 기준이 0이거나 없으면 재지 않는다.
   * 부족 ↔ 충분이 바뀔 때만 로그를 남긴다(poll마다 찍으면 interview.log가 넘친다).
   */
  private async memoryTooLow(): Promise<boolean> {
    const floor = this.cfg.minFreeMb ?? 0;
    if (floor <= 0) return false;
    const free = await (this.cfg.availableMemoryMb ?? availableMemoryMb)();
    const low = free < floor;
    if (low !== this.memoryLow) {
      this.memoryLow = low;
      // eslint-disable-next-line no-console
      console.log(
        low
          ? `[claim-loop] 남은 메모리 ${free} MB < 기준 ${floor} MB — claim 쉼`
          : `[claim-loop] 남은 메모리 ${free} MB ≥ 기준 ${floor} MB — claim 재개`,
      );
    }
    return low;
  }

  /** 기동 알림 1회 시도. 끝났으면(성공 또는 API가 모름) true, 다시 시도해야 하면 false. */
  private async notifyStartup(): Promise<boolean> {
    try {
      const res = await this.client.startup();
      if (res === null) {
        // eslint-disable-next-line no-console
        console.log('[claim-loop] API가 /worker/interviews/startup을 모름 — 기동 정합 건너뜀');
      } else {
        // eslint-disable-next-line no-console
        console.log(
          `[claim-loop] startup: released=[${res.released.join(',')}] failed=[${res.failed.join(',')}]`,
        );
      }
      return true;
    } catch (err) {
      // eslint-disable-next-line no-console
      console.warn(`[claim-loop] startup 알림 실패, 재시도: ${maskSecrets((err as Error).message)}`);
      return false;
    }
  }

  /** 한 턴. 런너를 빠져나온 throw는 /fail로 보고하고 삼킨다 — 다른 턴과 루프에 번지지 않게. */
  private async runOne(claim: InterviewClaimResponse): Promise<void> {
    try {
      await this.runner.run(claim);
    } catch (err) {
      // 런너를 빠져나온 throw는 이례적이다 — 서버 보고와 별개로 stdout에도 남긴다(interview.log).
      // eslint-disable-next-line no-console
      console.warn(
        `[claim-loop] 런너 crash: session=${claim.sessionId} — ${maskSecrets((err as Error).message)}`,
      );
      // fail 보고 자체가 실패(네트워크/409)해도 루프는 계속 돌아야 한다 — 여기서 격리. 이 claim의 순번을 싣는다(forTurn).
      try {
        await this.client.forTurn(claim).fail(claim.sessionId, `runner crashed: ${(err as Error).message}`);
      } catch (failErr) {
        // eslint-disable-next-line no-console
        console.warn(
          `[claim-loop] fail 보고 실패: session=${claim.sessionId} — ${(failErr as Error).message}`,
        );
      }
    }
  }
}
