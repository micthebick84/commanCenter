import type { InterviewClaimResponse } from '../types.js';

/** 이어받기 때 앞 문답으로 싣는 글자 수 상한(머리 줄·구분 포함). 첫 질문은 상한과 무관하게 항상 남긴다. */
export const PRIOR_MAX_CHARS = 40_000;

const HEADER = '## 앞 대화 (다른 PC에서 진행됨)';

/**
 * 이어받기(다른 PC가 하던 질문 세션을 새 Claude 세션으로 잇기) 때 프롬프트에 넣는 "앞 대화" 절.
 *
 * - 첫 질문(`description`)을 `사용자:`로 맨 앞에 고정하고, 이어서 `claim.turns` 중 role이 user·assistant인 턴만
 *   시간순으로 싣는다(system 안내 턴·빈 글은 뺀다).
 * - 마지막 `role=user, kind=answer` 턴은 지금 답할 질문(`이번 질문:`)이라 여기서 뺀다 — `lastAnswerAttachments`가
 *   고르는 턴과 같은 기준이다.
 * - 상한을 넘으면 첫 질문은 두고 최신 항목부터 거꾸로 채워 가운데를 버리고 `(중간 문답 N개 생략)` 줄을 넣는다.
 */
export function takeoverPreamble(claim: InterviewClaimResponse, maxChars = PRIOR_MAX_CHARS): string {
  const turns = Array.isArray(claim.turns) ? claim.turns : [];
  let lastUser = -1;
  for (let i = turns.length - 1; i >= 0; i--) {
    const t = turns[i];
    if (t && t.role === 'user' && t.kind === 'answer') {
      lastUser = i;
      break;
    }
  }
  const items: string[] = [];
  const first = (claim.description ?? '').trim();
  if (first) items.push(`사용자: ${first}`);
  const firstCount = items.length;
  turns.forEach((t, i) => {
    if (!t || i === lastUser) return;
    if (t.role !== 'user' && t.role !== 'assistant') return;
    const text = (t.content ?? '').trim();
    if (!text) return;
    items.push(`${t.role === 'user' ? '사용자' : 'Claude'}: ${text}`);
  });

  const SEP = '\n\n';
  // 머리 줄 + 고정 항목(첫 질문)을 먼저 예산에서 뺀다.
  let used = HEADER.length + items.slice(0, firstCount).reduce((n, s) => n + SEP.length + s.length, 0);
  const rest = items.slice(firstCount);
  let keepFrom = rest.length;
  for (let i = rest.length - 1; i >= 0; i--) {
    const cost = SEP.length + (rest[i] as string).length;
    // 최신 항목은 상한을 넘어도 하나는 남긴다.
    if (used + cost > maxChars && keepFrom < rest.length) break;
    used += cost;
    keepFrom = i;
  }
  const parts = [HEADER, ...items.slice(0, firstCount)];
  if (keepFrom > 0) parts.push(`(중간 문답 ${keepFrom}개 생략)`);
  parts.push(...rest.slice(keepFrom));
  return parts.join(SEP);
}
