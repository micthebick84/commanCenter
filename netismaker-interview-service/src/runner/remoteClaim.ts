import * as fs from 'node:fs/promises';
import * as path from 'node:path';
import type { AttachmentRef, InterviewClaimResponse } from '../types.js';

export interface LocalizeOpts {
  /** 이 PC의 체크아웃 루트(INTERVIEW_WORK_ROOT, 절대경로). 원격 claim에만 필요하다. */
  workRoot?: string;
  /** 첨부 한 조각을 dest에 받는다 — JavaApiClient.downloadAttachment. */
  download: (sessionId: number, attachmentId: number, part: string, dest: string, signal?: AbortSignal) => Promise<void>;
  /** 턴 중단 신호(타임아웃·소유 상실) — 켜지면 남은 내려받기를 시작하지 않고 던진다. */
  signal?: AbortSignal;
}

/** localKey는 항상 두 단계(`owner/repo`·`_gitlab/a+b+c`·`_/name`)이고 각 단계는 평범한 이름이어야 한다 — 루트 밖으로 나갈 수 없게. */
const SEGMENT = /^[A-Za-z0-9_][A-Za-z0-9_.+-]*$/;

function checkedLocalKey(key: string | undefined): [string, string] {
  const parts = (key ?? '').split('/');
  if (parts.length !== 2 || !parts.every((p) => SEGMENT.test(p) && p !== '.' && p !== '..')) {
    throw new Error('원격 claim의 localKey가 올바르지 않습니다');
  }
  return [parts[0]!, parts[1]!];
}

/** API PC 경로(Windows일 수 있다)의 마지막 단계에서 확장자만 뽑는다 — `/`·`\` 둘 다 가르고, 안전한 확장자만 쓴다. */
function extOf(sourcePath: string): string {
  const last = sourcePath.split(/[\\/]/).pop() ?? '';
  const ext = path.extname(last);
  return /^\.[A-Za-z0-9]{1,10}$/.test(ext) ? ext : '';
}

async function sizeOf(file: string): Promise<number | null> {
  try {
    const st = await fs.stat(file);
    return st.isFile() ? st.size : null;
  } catch {
    return null;
  }
}

/**
 * 원격 PC용 claim 변환 — claim의 경로(workDir·refRepos[].dir·첨부 절대경로·attachmentRoot)는 API PC 기준이라, 이 PC의
 * `workRoot` 아래로 다시 쓰고 필요한 첨부를 API에서 받아 온다. `sameHost !== false`면 claim을 그대로 돌려준다.
 * 첨부 사본: `{root}/_attachments/{sid}/{attId}/{part}{확장자}`(짧은 이름 — Windows 260자 한도 때문에 fileName은 쓰지 않는다).
 * original은 크기(sizeBytes)가 같으면 다시 받지 않고, 나머지는 파일이 있으면 받지 않는다. (attId, part)마다 한 번만 받는다.
 */
export async function localizeClaim(claim: InterviewClaimResponse, opts: LocalizeOpts): Promise<InterviewClaimResponse> {
  if (claim.sameHost !== false) return claim;
  const root = opts.workRoot;
  if (!root) throw new Error('INTERVIEW_WORK_ROOT가 없어 원격 질문을 처리할 수 없습니다');
  opts.signal?.throwIfAborted();
  const [a, b] = checkedLocalKey(claim.localKey);
  const sid = claim.sessionId;
  const sidDir = String(sid);
  const attRoot = path.join(root, '_attachments', sidDir);
  const done = new Set<string>();

  const fetchPart = async (att: AttachmentRef, part: string, ext: string, expectSize?: number): Promise<string> => {
    const dest = path.join(attRoot, String(att.id), `${part}${ext}`);
    const key = `${att.id}/${part}`;
    if (done.has(key)) return dest;
    done.add(key);
    const have = await sizeOf(dest);
    const fresh = have !== null && (expectSize === undefined || have === expectSize);
    if (!fresh) {
      opts.signal?.throwIfAborted();
      await opts.download(sid, att.id, part, dest, opts.signal);
    }
    return dest;
  };

  const localizeAtt = async (att: AttachmentRef): Promise<AttachmentRef> => {
    const out: AttachmentRef = { ...att };
    out.absolutePath = await fetchPart(att, 'original', extOf(att.absolutePath), att.sizeBytes);
    if (att.extractedTextPath) {
      out.extractedTextPath = await fetchPart(att, 'text', '.txt');
    }
    if (Array.isArray(att.slideImagePaths) && att.slideImagePaths.length > 0) {
      out.slideImagePaths = [];
      for (const [i, src] of att.slideImagePaths.entries()) out.slideImagePaths.push(await fetchPart(att, `slide-${i + 1}`, extOf(src)));
    }
    if (Array.isArray(att.mediaImagePaths) && att.mediaImagePaths.length > 0) {
      out.mediaImagePaths = [];
      for (const [i, src] of att.mediaImagePaths.entries()) out.mediaImagePaths.push(await fetchPart(att, `media-${i + 1}`, extOf(src)));
    }
    return out;
  };

  // 같은 (attId, part)를 두 목록이 가져도 한 번만 받도록 목록은 차례로(병렬 금지) 처리한다.
  const attachments = await serial(claim.attachments, localizeAtt);
  const turns = [];
  for (const t of claim.turns) {
    turns.push(Array.isArray(t.attachments) ? { ...t, attachments: await serial(t.attachments, localizeAtt) } : t);
  }

  return {
    ...claim,
    workDir: path.join(root, a, b, `session-${sid}`),
    attachmentRoot: claim.attachmentRoot == null ? claim.attachmentRoot : attRoot,
    refRepos: Array.isArray(claim.refRepos)
      ? claim.refRepos.map((r) => ({ ...r, dir: path.join(root, '_refs', sidDir, String(r.catalogId)) }))
      : claim.refRepos,
    attachments,
    turns,
  };
}

async function serial<T>(list: T[] | undefined, fn: (x: T) => Promise<T>): Promise<T[] | undefined> {
  if (!Array.isArray(list)) return list;
  const out: T[] = [];
  for (const x of list) out.push(await fn(x));
  return out;
}
