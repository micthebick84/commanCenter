import { describe, expect, it } from 'vitest';
import { PRIOR_MAX_CHARS, takeoverPreamble } from '../src/runner/takeover.js';
import { questionClaim } from './fixtures/claims.js';
import type { InterviewClaimResponse } from '../src/types.js';

type T = { seq: number; role: string; kind: string; content: string; replyToSeq: number | null };
const t = (seq: number, role: string, kind: string, content: string): T => ({ seq, role, kind, content, replyToSeq: null });
const claimOf = (description: string, turns: T[]): InterviewClaimResponse =>
  ({ ...questionClaim, claudeSessionId: null, takeover: true, description, turns }) as InterviewClaimResponse;

describe('takeoverPreamble', () => {
  it('includes_first_question_and_turns_in_order', () => {
    const out = takeoverPreamble(
      claimOf('처음 질문', [
        t(0, 'user', 'answer', '두 번째'),
        t(1, 'assistant', 'answer', '답2'),
        t(2, 'system', 'note', '메모'),
        t(3, 'user', 'answer', '세 번째(지금)'),
      ]),
    );
    expect(out.startsWith('## 앞 대화 (다른 PC에서 진행됨)')).toBe(true);
    const a = out.indexOf('사용자: 처음 질문');
    const b = out.indexOf('사용자: 두 번째');
    const c = out.indexOf('Claude: 답2');
    expect(a).toBeGreaterThan(0);
    expect(b).toBeGreaterThan(a);
    expect(c).toBeGreaterThan(b);
    expect(out).not.toContain('메모');
    expect(out).not.toContain('세 번째(지금)');
  });

  it('skips empty contents', () => {
    const out = takeoverPreamble(claimOf('Q', [t(0, 'assistant', 'answer', '  '), t(1, 'user', 'answer', '지금')]));
    expect(out).not.toContain('Claude:');
  });

  it('cuts_middle_keeps_first_and_latest', () => {
    const turns: T[] = [];
    for (let i = 0; i < 49; i++) turns.push(t(i, i % 2 === 0 ? 'user' : 'assistant', 'answer', `${String(i).padStart(3, '0')}` + 'x'.repeat(1997)));
    turns.push(t(49, 'assistant', 'answer', 'LAST' + 'y'.repeat(1996)));
    turns.push(t(50, 'user', 'answer', '지금'));
    const claim = claimOf('FIRST' + 'z'.repeat(1995), turns);
    const out = takeoverPreamble(claim, 40_000);
    expect(out).toContain('FIRST');
    expect(out).toContain('LAST');
    const m = out.match(/\(중간 문답 (\d+)개 생략\)/);
    expect(m).not.toBeNull();
    expect(Number(m![1])).toBeGreaterThan(0);
    expect(out.length).toBeLessThanOrEqual(40_000 + m![0].length);
    expect(PRIOR_MAX_CHARS).toBe(40_000);
  });
});
