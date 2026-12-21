import { HttpStatusError, type JavaApiClient } from '../api/javaClient.js';
import type { ActivityEvent, ActivityInput } from '../types.js';

export interface ActivityPosterOpts {
  /** flush 주기 (기본 300ms — 스펙 §5.3). */
  flushIntervalMs?: number;
  /** 이 개수 도달 시 interval 전 즉시 flush (기본 20 — Java @Size(max=100)보다 충분히 작게). */
  maxQueue?: number;
}

// Java ActivityEvent @Size 상한과 동기 — 위반 시 400으로 배치 전체가 폐기되므로 생산 측에서 절단한다.
// 병합 상한(4000)은 4096보다 여유를 둔다: SDK 자식프로세스 stdout이 델타 다수를 한 chunk로 실어오면
// for-await 드레인이 setInterval을 기아시켜 연속 델타가 한 항목으로 병합될 수 있다(검증 리뷰 MAJOR).
const MAX_CONTENT = 4096;
const MAX_MERGED = 4000;
const MAX_LABEL = 100;
// Java @Size(max=200) 동기 — 합성 이벤트(예: '환경 준비' 활동의 claim.githubRepo, VARCHAR(255)로 스키마상 합법)가
// 상한을 넘으면 400으로 배치 전체가 폐기되므로 생산 측에서 절단한다.
const MAX_DETAIL = 200;

/**
 * 활동 이벤트 배치 전송기 (스펙 §5.3).
 * - push()는 큐 적재만 — 어떤 경로로도 throw하지 않는다 (활동 스트림은 인터뷰를 절대 죽이지 않는다).
 * - 배치 내 동일 type 연속 text/thinking 델타는 content 병합(페이로드 수 최소화) — 단 병합 4000자,
 *   개별 content 4096자·label 100자 상한(Java @Size 동기, 초과 시 배치 전체 400 폐기 방지).
 * - in-flight POST 1개 직렬 체이닝(순서 보장). 실패 배치는 폐기 + 경고 1회.
 * - 404(구 Java, activity 엔드포인트 부재)면 남은 세션 동안 전송 비활성화.
 * - 시간 초과(TimeoutError — 클라이언트가 요청마다 시간 제한을 건다)면 그 요청 뒤에 줄 선 배치를 보내지 않고 버린다. 멈춘 API 뒤로
 *   주기마다 배치가 쌓여도 stop()이 요청 하나의 시간 제한 안에 끝나게 한다. 그 뒤에 새로 쌓인 활동은 다시 보낸다.
 */
export class ActivityPoster {
  private queue: ActivityEvent[] = [];
  private seq = 0;
  private timer: ReturnType<typeof setInterval> | null = null;
  private inFlight: Promise<void> = Promise.resolve();
  private disabled = false;
  /** stop() 뒤 — 더 들어오는 활동은 버린다(소유를 잃고 abort된 턴이 풀리는 동안의 출력이 새 소유자의 스트림에 섞이지 않게). */
  private closed = false;
  private warned = false;
  /** 시간 초과가 날 때마다 1 올린다 — 그 전에 줄 선 배치(멈춘 요청 뒤에 쌓인 것)는 자기 차례에 보내지 않고 버린다. */
  private epoch = 0;

  constructor(
    private readonly client: Pick<JavaApiClient, 'postActivity'>,
    private readonly sessionId: number,
    private readonly opts: ActivityPosterOpts = {},
  ) {}

  start(): void {
    if (this.timer) return;
    this.timer = setInterval(() => this.flush(), this.opts.flushIntervalMs ?? 300);
  }

  push(e: ActivityInput): void {
    if (this.disabled || this.closed) return;
    const content = typeof e.content === 'string' ? e.content.slice(0, MAX_CONTENT) : e.content;
    const label = typeof e.label === 'string' ? e.label.slice(0, MAX_LABEL) : e.label;
    const detail = typeof e.detail === 'string' ? e.detail.slice(0, MAX_DETAIL) : e.detail;
    const last = this.queue[this.queue.length - 1];
    if (
      last &&
      last.type === e.type &&
      (e.type === 'text' || e.type === 'thinking') &&
      typeof last.content === 'string' &&
      typeof content === 'string' &&
      last.content.length + content.length <= MAX_MERGED
    ) {
      last.content += content;
      return;
    }
    this.queue.push({ ...e, label, detail, content, seq: ++this.seq });
    if (this.queue.length >= (this.opts.maxQueue ?? 20)) this.flush();
  }

  private flush(): void {
    if (this.disabled || this.queue.length === 0) return;
    const events = this.queue;
    this.queue = [];
    const epoch = this.epoch;
    // 직렬 체이닝: 이전 POST 완료 후 다음 배치 — 순서 보장, 동시 요청 없음.
    this.inFlight = this.inFlight.then(async () => {
      if (this.disabled) return; // 체인 대기 중 앞 배치가 404로 비활성화됐으면 전송하지 않는다
      if (epoch !== this.epoch) return; // 앞 요청이 시간 초과로 끝났다 — 그 뒤에 줄 서 있던 배치는 버린다
      try {
        await this.client.postActivity(this.sessionId, { events });
      } catch (err) {
        if (err instanceof HttpStatusError && err.status === 404) this.disabled = true;
        if ((err as { name?: unknown } | null)?.name === 'TimeoutError') this.epoch += 1;
        if (!this.warned) {
          this.warned = true;
          // eslint-disable-next-line no-console
          console.warn(
            `[activity] session=${this.sessionId} 전송 실패 — 활동 스트림만 유실, 인터뷰는 계속: ${(err as Error).message}`,
          );
        }
        // 실패 배치는 폐기 — 재시도 없음 (transient 미리보기라 유실 수용)
      }
    });
  }

  /**
   * 타이머 정리 + 잔여 큐 flush 후 in-flight 완료 대기. 그 뒤의 push는 버린다. run()의 finally(소유 상실이면 그 전)에서 호출, 여러 번
   * 불러도 된다. API가 멈춰 있으면 지금 나가 있는 요청의 시간 제한까지 기다린다(줄 선 배치는 그 시간 초과로 버려진다).
   */
  async stop(): Promise<void> {
    if (this.timer) {
      clearInterval(this.timer);
      this.timer = null;
    }
    this.flush();
    this.closed = true;
    await this.inFlight;
  }
}
