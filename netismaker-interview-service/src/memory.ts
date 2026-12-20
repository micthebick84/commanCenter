import { execFile } from 'node:child_process';
import os from 'node:os';

/** vm_stat 실행 상한(ms) — 멈춘 명령이 claim 루프를 붙잡지 않게 한다. */
export const VM_STAT_TIMEOUT_MS = 5_000;

const DEFAULT_PAGE_SIZE = 4096;

/**
 * macOS `vm_stat` 출력에서 "바로 쓸 수 있는" 메모리(MB)를 계산한다 — free + inactive + speculative 페이지.
 * 페이지 크기는 머리 줄 `(page size of N bytes)`에서 읽고(Apple Silicon은 16384), 없으면 4096으로 본다.
 * 각 값은 `Pages free:   100000.`처럼 끝에 점이 붙는다. MB는 내림한다.
 */
export function parseVmStat(text: string): number {
  const sizeMatch = /page size of (\d+) bytes/.exec(text);
  const pageSize = sizeMatch ? Number(sizeMatch[1]) : DEFAULT_PAGE_SIZE;
  let pages = 0;
  let found = 0;
  for (const label of ['free', 'inactive', 'speculative']) {
    const m = new RegExp(`^Pages ${label}:\\s+(\\d+)\\.?\\s*$`, 'm').exec(text);
    if (m) {
      pages += Number(m[1]);
      found++;
    }
  }
  // 아무 줄도 못 읽었으면 0MB로 오판해 claim을 영영 막지 않도록 던진다(호출자가 Infinity로 처리).
  if (found === 0) throw new Error('vm_stat 출력을 해석하지 못함');
  return Math.floor((pages * pageSize) / (1024 * 1024));
}

export interface MemoryDeps {
  platform?: NodeJS.Platform;
  /** vm_stat 표준출력을 돌려준다 — 시험에서 바꿔 끼운다. */
  execVmStat?: () => Promise<string>;
  /** 바이트 단위 여유 메모리 — 기본 os.freemem. */
  freemem?: () => number;
}

function realExecVmStat(): Promise<string> {
  return new Promise((resolve, reject) => {
    execFile('vm_stat', [], { timeout: VM_STAT_TIMEOUT_MS }, (err, stdout) => {
      if (err) reject(err);
      else resolve(stdout);
    });
  });
}

let warned = false;

/**
 * 이 PC의 여유 메모리(MB). darwin은 `vm_stat`(os.freemem이 파일 캐시를 빼서 실제보다 너무 작게 나온다),
 * 그 밖은 `os.freemem()`. 재는 데 실패하면 claim을 막지 않으려고 Infinity를 돌려주고 경고는 프로세스당 한 번만 남긴다.
 */
export async function availableMemoryMb(deps: MemoryDeps = {}): Promise<number> {
  const platform = deps.platform ?? process.platform;
  try {
    if (platform === 'darwin') {
      return parseVmStat(await (deps.execVmStat ?? realExecVmStat)());
    }
    return Math.floor((deps.freemem ?? os.freemem)() / (1024 * 1024));
  } catch (err) {
    if (!warned) {
      warned = true;
      // eslint-disable-next-line no-console
      console.warn(`[memory] 여유 메모리를 재지 못해 메모리 기준을 건너뜁니다: ${(err as Error).message}`);
    }
    return Infinity;
  }
}
