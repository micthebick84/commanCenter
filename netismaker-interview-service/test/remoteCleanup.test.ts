import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import * as fs from 'node:fs/promises';
import * as os from 'node:os';
import * as path from 'node:path';
import { RemoteCheckoutCleaner } from '../src/remoteCleanup.js';

let root: string;
beforeEach(async () => {
  root = await fs.mkdtemp(path.join(os.tmpdir(), 'rcl-'));
});
afterEach(async () => {
  await fs.rm(root, { recursive: true, force: true });
});

const exists = (p: string) => fs.stat(p).then(() => true, () => false);
const mk = (...p: string[]) => fs.mkdir(path.join(root, ...p), { recursive: true });

async function layout() {
  await mk('a', 'b', 'session-3');
  await mk('_refs', '3', '9');
  await mk('_attachments', '3');
  await mk('a', 'b', 'session-4');
  await mk('a', 'b', 'not-a-session');
}

describe('RemoteCheckoutCleaner', () => {
  it('deletes_only_api_approved_dirs', async () => {
    await layout();
    const client = { cleanupCandidates: vi.fn().mockResolvedValue([3]) };
    const res = await new RemoteCheckoutCleaner(client as never, root, { activeIds: () => new Set() }).runOnce();
    expect(res).toEqual({ deleted: 3, failed: 0 });
    expect(client.cleanupCandidates).toHaveBeenCalledTimes(1);
    expect([...client.cleanupCandidates.mock.calls[0]![0]].sort()).toEqual([3, 4]);
    expect(await exists(path.join(root, 'a', 'b', 'session-3'))).toBe(false);
    expect(await exists(path.join(root, '_refs', '3'))).toBe(false);
    expect(await exists(path.join(root, '_attachments', '3'))).toBe(false);
    expect(await exists(path.join(root, 'a', 'b', 'session-4'))).toBe(true);
    expect(await exists(path.join(root, 'a', 'b', 'not-a-session'))).toBe(true);
  });

  it('skips_active_ids', async () => {
    await layout();
    const client = { cleanupCandidates: vi.fn().mockResolvedValue([3, 4]) };
    const res = await new RemoteCheckoutCleaner(client as never, root, { activeIds: () => new Set([4]) }).runOnce();
    expect(client.cleanupCandidates.mock.calls[0]![0]).toEqual([3]);
    expect(res.deleted).toBe(3);
    expect(await exists(path.join(root, 'a', 'b', 'session-4'))).toBe(true);
  });

  it('id_that_became_active_after_api_answer_is_not_deleted', async () => {
    await layout();
    const active = new Set<number>();
    const client = {
      cleanupCandidates: vi.fn(async () => {
        active.add(3); // API 답이 오는 사이 claim이 들어옴
        return [3];
      }),
    };
    const res = await new RemoteCheckoutCleaner(client as never, root, { activeIds: () => active }).runOnce();
    expect(res.deleted).toBe(0);
    expect(await exists(path.join(root, 'a', 'b', 'session-3'))).toBe(true);
  });

  it('api_failure_deletes_nothing', async () => {
    await layout();
    const client = { cleanupCandidates: vi.fn().mockRejectedValue(new Error('down')) };
    const res = await new RemoteCheckoutCleaner(client as never, root, { activeIds: () => new Set() }).runOnce();
    expect(res).toEqual({ deleted: 0, failed: 0 });
    expect(await exists(path.join(root, 'a', 'b', 'session-3'))).toBe(true);
  });

  it('ids_not_returned_by_api_and_foreign_ids_are_kept', async () => {
    await layout();
    const client = { cleanupCandidates: vi.fn().mockResolvedValue([99]) }; // 우리가 보내지 않은 id
    const res = await new RemoteCheckoutCleaner(client as never, root, { activeIds: () => new Set() }).runOnce();
    expect(res.deleted).toBe(0);
    expect(await exists(path.join(root, 'a', 'b', 'session-3'))).toBe(true);
  });

  it('does_not_follow_symlinks', async (ctx) => {
    const outside = await fs.mkdtemp(path.join(os.tmpdir(), 'out-'));
    try {
      await fs.writeFile(path.join(outside, 'keep.txt'), 'x');
      await mk('a');
      try {
        await fs.symlink(outside, path.join(root, 'a', 'b'), 'junction');
        await fs.symlink(outside, path.join(root, '_refs'), 'junction');
      } catch (e) {
        console.warn(`[test] 링크를 만들 수 없어 시험을 건너뜀 — ${(e as Error).message}`);
        ctx.skip();
        return;
      }
      await fs.mkdir(path.join(outside, 'session-3'));
      await fs.mkdir(path.join(outside, '3'));
      const client = { cleanupCandidates: vi.fn().mockResolvedValue([3]) };
      await new RemoteCheckoutCleaner(client as never, root, { activeIds: () => new Set() }).runOnce();
      expect(await exists(path.join(outside, 'session-3'))).toBe(true);
      expect(await exists(path.join(outside, '3'))).toBe(true);
      expect(await exists(path.join(outside, 'keep.txt'))).toBe(true);
    } finally {
      await fs.rm(outside, { recursive: true, force: true });
    }
  });

  it('failed_delete_is_counted_and_continues', async () => {
    await layout();
    const client = { cleanupCandidates: vi.fn().mockResolvedValue([3]) };
    const rm = vi.fn(async (p: string, o: object) => {
      if (p.endsWith(path.join('_refs', '3'))) throw new Error('EBUSY');
      return fs.rm(p, o);
    });
    const res = await new RemoteCheckoutCleaner(client as never, root, { activeIds: () => new Set(), rm }).runOnce();
    expect(res).toEqual({ deleted: 2, failed: 1 });
    expect(rm.mock.calls.every((c) => (c[1] as { recursive?: boolean; force?: boolean }).force === false)).toBe(true);
  });

  it('link_inside_session_folder_is_removed_without_touching_target', async (ctx) => {
    const outside = await fs.mkdtemp(path.join(os.tmpdir(), 'out-'));
    try {
      await fs.writeFile(path.join(outside, 'keep.txt'), 'x');
      await fs.mkdir(path.join(outside, 'deep'));
      await fs.writeFile(path.join(outside, 'deep', 'keep2.txt'), 'y');
      await mk('a', 'b', 'session-3');
      await fs.writeFile(path.join(root, 'a', 'b', 'session-3', 'own.txt'), 'z');
      try {
        // Windows는 junction, POSIX는 디렉터리 symlink(type 인자는 무시된다)
        await fs.symlink(outside, path.join(root, 'a', 'b', 'session-3', 'link'), 'junction');
      } catch (e) {
        console.warn(`[test] 링크를 만들 수 없어 시험을 건너뜀 — ${(e as Error).message}`);
        ctx.skip();
        return;
      }
      console.log(`[test] 세션 폴더 안 링크 시험 실행됨(platform=${process.platform})`);
      const client = { cleanupCandidates: vi.fn().mockResolvedValue([3]) };
      const res = await new RemoteCheckoutCleaner(client as never, root, { activeIds: () => new Set() }).runOnce();
      expect(res).toEqual({ deleted: 1, failed: 0 });
      expect(await exists(path.join(root, 'a', 'b', 'session-3'))).toBe(false);
      expect(await exists(path.join(outside, 'keep.txt'))).toBe(true);
      expect(await exists(path.join(outside, 'deep', 'keep2.txt'))).toBe(true);
    } finally {
      await fs.rm(outside, { recursive: true, force: true });
    }
  });
});
