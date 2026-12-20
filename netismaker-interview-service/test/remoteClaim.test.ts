import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import * as fs from 'node:fs/promises';
import * as os from 'node:os';
import * as path from 'node:path';
import { localizeClaim } from '../src/runner/remoteClaim.js';
import type { AttachmentRef, InterviewClaimResponse } from '../src/types.js';
import { freshClaim } from './fixtures/claims.js';

let root: string;
beforeEach(async () => {
  root = await fs.mkdtemp(path.join(os.tmpdir(), 'rc-'));
});
afterEach(async () => {
  await fs.rm(root, { recursive: true, force: true });
});

const longName = '가'.repeat(150) + '.pptx';
function att(over: Partial<AttachmentRef> = {}): AttachmentRef {
  return {
    id: 7,
    fileName: longName,
    absolutePath: 'C:\\apipc\\attachments\\question-12\\create\\1-' + longName,
    contentType: null,
    sizeBytes: 5,
    extractedTextPath: null,
    slideImagePaths: [],
    mediaImagePaths: [],
    ...over,
  };
}
function remote(over: Partial<InterviewClaimResponse> = {}): InterviewClaimResponse {
  return {
    ...freshClaim,
    sessionId: 12,
    sameHost: false,
    localKey: 'owner/repo',
    workDir: '/api/pc/interviews/owner/repo/session-12',
    attachmentRoot: '/api/pc/attachments/question-12',
    refRepos: [
      { catalogId: 4, alias: 'r', githubRepo: 'a/b', branch: 'main', dir: '/api/pc/interviews/_refs/12/4' },
    ],
    attachments: [],
    ...over,
  };
}
/** 가짜 내려받기 — dest에 내용을 쓴다. */
function fakeDownload() {
  return vi.fn(async (_s: number, _a: number, part: string, dest: string, _sig?: AbortSignal) => {
    await fs.mkdir(path.dirname(dest), { recursive: true });
    await fs.writeFile(dest, part === 'original' ? 'hello' : 'x');
  });
}

describe('localizeClaim', () => {
  it('same_host_claim_unchanged', async () => {
    const download = fakeDownload();
    const claim = { ...freshClaim };
    expect(await localizeClaim(claim, { workRoot: undefined, download })).toBe(claim);
    const c2 = { ...freshClaim, sameHost: true };
    expect(await localizeClaim(c2, { workRoot: root, download })).toBe(c2);
    expect(download).not.toHaveBeenCalled();
  });

  it('rewrites_paths', async () => {
    const out = await localizeClaim(remote(), { workRoot: root, download: fakeDownload() });
    expect(out.workDir).toBe(path.join(root, 'owner/repo', 'session-12'));
    expect(out.refRepos![0]!.dir).toBe(path.join(root, '_refs', '12', '4'));
    expect(out.attachmentRoot).toBe(path.join(root, '_attachments', '12'));
  });

  it('gitlab_and_underscore_local_keys', async () => {
    const out = await localizeClaim(remote({ localKey: '_gitlab/a+b+c' }), { workRoot: root, download: fakeDownload() });
    expect(out.workDir).toBe(path.join(root, '_gitlab', 'a+b+c', 'session-12'));
  });

  it('null_attachment_root_stays_null', async () => {
    const out = await localizeClaim(remote({ attachmentRoot: null }), { workRoot: root, download: fakeDownload() });
    expect(out.attachmentRoot).toBeNull();
  });

  it('attachments_downloaded_with_short_names', async () => {
    const download = fakeDownload();
    const a = att({
      slideImagePaths: ['C:\\apipc\\x.render\\slide-001.png', 'C:\\apipc\\x.render\\slide-002.png'],
    });
    const out = await localizeClaim(remote({ attachments: [a] }), { workRoot: root, download });
    const dir = path.join(root, '_attachments', '12', '7');
    const o = out.attachments![0]!;
    expect(o.absolutePath).toBe(path.join(dir, 'original.pptx'));
    expect(o.slideImagePaths).toEqual([path.join(dir, 'slide-1.png'), path.join(dir, 'slide-2.png')]);
    expect(download.mock.calls.map((c) => [c[0], c[1], c[2], c[3]])).toEqual([
      [12, 7, 'original', path.join(dir, 'original.pptx')],
      [12, 7, 'slide-1', path.join(dir, 'slide-1.png')],
      [12, 7, 'slide-2', path.join(dir, 'slide-2.png')],
    ]);
    expect(o.fileName).toBe(longName);
    for (const p of [o.absolutePath, ...o.slideImagePaths!]) expect(p.length).toBeLessThanOrEqual(root.length + 60);
  });

  it('text_ext_is_txt_and_media_keeps_ext', async () => {
    const download = fakeDownload();
    const a = att({
      extractedTextPath: '/api/pc/x.sidecar',
      mediaImagePaths: ['/api/pc/media/image1.JPG'],
    });
    const out = await localizeClaim(remote({ attachments: [a] }), { workRoot: root, download });
    const dir = path.join(root, '_attachments', '12', '7');
    expect(out.attachments![0]!.extractedTextPath).toBe(path.join(dir, 'text.txt'));
    expect(out.attachments![0]!.mediaImagePaths).toEqual([path.join(dir, 'media-1.JPG')]);
  });

  it('existing_original_with_same_size_not_redownloaded', async () => {
    const download = fakeDownload();
    const dir = path.join(root, '_attachments', '12', '7');
    await fs.mkdir(dir, { recursive: true });
    await fs.writeFile(path.join(dir, 'original.pptx'), '12345'); // sizeBytes 5
    await fs.writeFile(path.join(dir, 'slide-1.png'), 'x');
    const a = att({ slideImagePaths: ['/p/s1.png', '/p/s2.png'] });
    await localizeClaim(remote({ attachments: [a] }), { workRoot: root, download });
    expect(download.mock.calls.map((c) => c[2])).toEqual(['slide-2']);
  });

  it('original_with_different_size_is_redownloaded', async () => {
    const download = fakeDownload();
    const dir = path.join(root, '_attachments', '12', '7');
    await fs.mkdir(dir, { recursive: true });
    await fs.writeFile(path.join(dir, 'original.pptx'), '123');
    await localizeClaim(remote({ attachments: [att()] }), { workRoot: root, download });
    expect(download.mock.calls.map((c) => c[2])).toEqual(['original']);
  });

  it('turn_attachments_also_localized_and_deduped', async () => {
    const download = fakeDownload();
    const a = att();
    const turns = [{ seq: 1, role: 'user', kind: 'answer', content: 'x', replyToSeq: null, attachments: [a] }];
    const out = await localizeClaim(remote({ attachments: [a], turns }), { workRoot: root, download });
    const dir = path.join(root, '_attachments', '12', '7');
    expect(out.turns[0]!.attachments![0]!.absolutePath).toBe(path.join(dir, 'original.pptx'));
    expect(download).toHaveBeenCalledTimes(1);
  });

  it('windows_source_path_ext_on_posix_host', async () => {
    const download = fakeDownload();
    const a = att({ absolutePath: 'C:\\a.b\\dir\\report.docx' });
    const out = await localizeClaim(remote({ attachments: [a] }), { workRoot: root, download });
    expect(path.basename(out.attachments![0]!.absolutePath)).toBe('original.docx');
  });

  it('missing_work_root_throws', async () => {
    await expect(localizeClaim(remote(), { workRoot: undefined, download: fakeDownload() })).rejects.toThrow(
      'INTERVIEW_WORK_ROOT가 없어 원격 질문을 처리할 수 없습니다',
    );
  });

  it('bad_local_key_throws', async () => {
    for (const k of ['../x/y', '/abs/y', 'a', 'a/b/c', undefined]) {
      await expect(
        localizeClaim(remote({ localKey: k as string }), { workRoot: root, download: fakeDownload() }),
      ).rejects.toThrow();
    }
  });

  it('download_error_propagates', async () => {
    const download = vi.fn().mockRejectedValue(new Error('boom'));
    await expect(localizeClaim(remote({ attachments: [att()] }), { workRoot: root, download })).rejects.toThrow('boom');
  });

  it('aborted_signal_stops_further_downloads', async () => {
    const ac = new AbortController();
    const download = vi.fn(async () => {
      ac.abort(); // 첫 내려받기 도중 타임아웃·소유 상실
    });
    const a = att({ slideImagePaths: ['/p/s1.png', '/p/s2.png'] });
    await expect(
      localizeClaim(remote({ attachments: [a] }), { workRoot: root, download, signal: ac.signal }),
    ).rejects.toThrow();
    expect(download).toHaveBeenCalledTimes(1);
  });

  it('pre_aborted_signal_downloads_nothing', async () => {
    const download = fakeDownload();
    const ac = new AbortController();
    ac.abort();
    await expect(
      localizeClaim(remote({ attachments: [att()] }), { workRoot: root, download, signal: ac.signal }),
    ).rejects.toThrow();
    expect(download).not.toHaveBeenCalled();
  });

  it('signal_is_passed_to_download', async () => {
    const download = fakeDownload();
    const ac = new AbortController();
    await localizeClaim(remote({ attachments: [att()] }), { workRoot: root, download, signal: ac.signal });
    expect(download.mock.calls[0]![4]).toBe(ac.signal);
  });
});
