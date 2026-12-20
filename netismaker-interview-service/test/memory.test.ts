import { readFileSync } from 'node:fs';
import { describe, expect, it, vi } from 'vitest';
import { availableMemoryMb, parseVmStat } from '../src/memory.js';

const FIXTURE = readFileSync(new URL('./fixtures/vm_stat.txt', import.meta.url), 'utf8');

describe('parseVmStat', () => {
  it('free + inactive + speculative 페이지를 헤더의 페이지 크기로 MB 환산해 내림한다', () => {
    // (100000 + 200000 + 50000) × 4096 B = 1,433,600,000 B = 1367.18 MB
    expect(parseVmStat(FIXTURE)).toBe(1367);
  });

  it('페이지 크기 헤더가 없으면 4096으로 본다', () => {
    const noHeader = FIXTURE.split('\n').slice(1).join('\n');
    expect(parseVmStat(noHeader)).toBe(1367);
  });

  it('헤더의 페이지 크기를 따른다(Apple Silicon 16384)', () => {
    const big = FIXTURE.replace('page size of 4096 bytes', 'page size of 16384 bytes');
    // 350000 × 16384 B = 5,734,400,000 B = 5468.75 MB
    expect(parseVmStat(big)).toBe(5468);
  });
});

describe('availableMemoryMb', () => {
  it('darwin이면 vm_stat 출력을 파싱한다', async () => {
    const exec = vi.fn().mockResolvedValue(FIXTURE);
    expect(await availableMemoryMb({ platform: 'darwin', execVmStat: exec })).toBe(1367);
    expect(exec).toHaveBeenCalledTimes(1);
  });

  it('darwin 밖에서는 os.freemem()을 쓴다', async () => {
    const exec = vi.fn();
    const mb = await availableMemoryMb({ platform: 'win32', execVmStat: exec, freemem: () => 3 * 1024 * 1024 * 1024 });
    expect(mb).toBe(3072);
    expect(exec).not.toHaveBeenCalled();
  });

  it('실패하면 Infinity를 돌려주고 경고는 한 번만 남긴다', async () => {
    const warn = vi.spyOn(console, 'warn').mockImplementation(() => {});
    try {
      const deps = { platform: 'darwin' as const, execVmStat: vi.fn().mockRejectedValue(new Error('boom')) };
      expect(await availableMemoryMb(deps)).toBe(Infinity);
      expect(await availableMemoryMb(deps)).toBe(Infinity);
      expect(warn).toHaveBeenCalledTimes(1);
    } finally {
      warn.mockRestore();
    }
  });
});
