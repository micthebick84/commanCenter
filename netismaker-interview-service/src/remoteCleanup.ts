/* eslint-disable no-console */
import * as fs from 'node:fs/promises';
import * as path from 'node:path';
import type { JavaApiClient } from './api/javaClient.js';

/** 첫 회 지연(10분)·주기(24시간) 기본값. */
const FIRST_DELAY_MS = 10 * 60_000;
const INTERVAL_MS = 24 * 60 * 60_000;

export interface CleanerOpts {
  firstDelayMs?: number;
  intervalMs?: number;
  /** 지금 진행 중인 세션 id — 이 id는 API에 묻지도, 지우지도 않는다. */
  activeIds?: () => Set<number>;
  /** 테스트용 주입 — 기본 fs.rm. */
  rm?: (p: string, o: { recursive: boolean; force: boolean }) => Promise<void>;
}

interface Candidate {
  id: number;
  dir: string;
}

const SESSION_DIR = /^session-(\d+)$/;
const ID_DIR = /^\d+$/;

/**
 * 원격 PC가 자기 체크아웃 폴더를 하루에 한 번 정리한다. 지울 폴더는 루트 아래 정규형 셋뿐이고(두 단계 아래 session-N, _refs/N, _attachments/N),
 * API가 "지워도 된다"고 답한 세션 id만 지운다. 링크·정션은 따라가지 않고, 지우기 직전마다 루트 안인지·모양이 맞는지·진행 중이 아닌지 다시 본다.
 */
export class RemoteCheckoutCleaner {
  private timer: ReturnType<typeof setTimeout> | null = null;
  private stopped = true;
  private readonly root: string;
  constructor(
    private readonly client: Pick<JavaApiClient, 'cleanupCandidates'>,
    workRoot: string,
    private readonly opts: CleanerOpts = {},
  ) {
    this.root = path.resolve(workRoot);
  }

  start(): void {
    this.stopped = false;
    this.schedule(this.opts.firstDelayMs ?? FIRST_DELAY_MS);
  }

  stop(): void {
    this.stopped = true;
    if (this.timer) clearTimeout(this.timer);
    this.timer = null;
  }

  private schedule(ms: number): void {
    if (this.stopped) return;
    this.timer = setTimeout(() => {
      void this.runOnce()
        .catch((e) => console.warn(`[remote-cleanup] 회차 실패: ${(e as Error).message}`))
        .finally(() => this.schedule(this.opts.intervalMs ?? INTERVAL_MS));
    }, ms);
    this.timer.unref?.();
  }

  private active(): Set<number> {
    return this.opts.activeIds?.() ?? new Set();
  }

  /** 링크·정션이 아닌 일반 하위 폴더 이름들. 읽을 수 없으면 빈 목록. */
  private async subdirs(dir: string): Promise<string[]> {
    try {
      const ents = await fs.readdir(dir, { withFileTypes: true });
      return ents.filter((e) => e.isDirectory() && !e.isSymbolicLink()).map((e) => e.name);
    } catch {
      return [];
    }
  }

  private async collect(): Promise<Candidate[]> {
    const out: Candidate[] = [];
    for (const first of await this.subdirs(this.root)) {
      if (first === '_refs' || first === '_attachments') {
        for (const n of await this.subdirs(path.join(this.root, first))) {
          if (ID_DIR.test(n)) out.push({ id: Number(n), dir: path.join(this.root, first, n) });
        }
        // `_attachments`·`_refs` 자체는 `_/name` 모양(localKey 첫 단계 `_`)과 달라 두 번째 단계를 더 보지 않는다.
        continue;
      }
      for (const second of await this.subdirs(path.join(this.root, first))) {
        for (const n of await this.subdirs(path.join(this.root, first, second))) {
          const m = SESSION_DIR.exec(n);
          if (m) out.push({ id: Number(m[1]), dir: path.join(this.root, first, second, n) });
        }
      }
    }
    return out;
  }

  /** 루트 안이고 세 정규형 중 하나인지 — 지우기 직전에 다시 확인한다. */
  private canonical(c: Candidate): boolean {
    const resolved = path.resolve(c.dir);
    if (!resolved.startsWith(this.root + path.sep)) return false;
    const rel = path.relative(this.root, resolved).split(path.sep);
    if (rel.length === 2 && (rel[0] === '_refs' || rel[0] === '_attachments')) return rel[1] === String(c.id) && ID_DIR.test(rel[1]!);
    if (rel.length === 3) {
      const m = SESSION_DIR.exec(rel[2]!);
      return rel[0] !== '_refs' && rel[0] !== '_attachments' && !!m && Number(m[1]) === c.id;
    }
    return false;
  }

  async runOnce(): Promise<{ deleted: number; failed: number }> {
    const found = await this.collect();
    const active = this.active();
    const ids = [...new Set(found.map((c) => c.id).filter((id) => !active.has(id)))];
    if (ids.length === 0) {
      console.log('[remote-cleanup] 후보 없음');
      return { deleted: 0, failed: 0 };
    }
    let approved: Set<number>;
    try {
      approved = new Set(await this.client.cleanupCandidates(ids));
    } catch (e) {
      console.warn(`[remote-cleanup] 정리 후보 조회 실패 — 이번 회차는 지우지 않음: ${(e as Error).message}`);
      return { deleted: 0, failed: 0 };
    }
    const sent = new Set(ids);
    const rm = this.opts.rm ?? ((p, o) => fs.rm(p, o));
    let deleted = 0;
    let failed = 0;
    for (const c of found) {
      if (!approved.has(c.id) || !sent.has(c.id)) continue;
      if (this.active().has(c.id)) continue; // API 답을 기다리는 사이 claim이 들어왔을 수 있다
      if (!this.canonical(c)) continue;
      try {
        const st = await fs.lstat(c.dir);
        if (!st.isDirectory() || st.isSymbolicLink()) continue;
        await rm(c.dir, { recursive: true, force: false });
        deleted++;
      } catch (e) {
        failed++;
        console.warn(`[remote-cleanup] 삭제 실패: session=${c.id} — ${(e as Error).message}`);
      }
    }
    console.log(`[remote-cleanup] 완료: 후보 ${ids.length}개 중 승인 ${approved.size}개, 폴더 삭제 ${deleted}개, 실패 ${failed}개`);
    return { deleted, failed };
  }
}
