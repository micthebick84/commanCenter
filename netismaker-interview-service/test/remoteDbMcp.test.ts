import { afterEach, describe, expect, it, vi } from 'vitest';
import { createDbMcp } from '../src/sdk/dbMcp.js';
import { createRemoteDbMcp } from '../src/sdk/remoteDbMcp.js';
import type { InterviewClaimResponse } from '../src/types.js';
import { questionClaim } from './fixtures/claims.js';

const TOKEN = 'tok-SECRET-123';
const remoteClaim = (notices?: string[]): InterviewClaimResponse =>
  ({
    ...questionClaim,
    dbMcp: {
      token: TOKEN,
      connections: [
        { connectionId: 3, serverName: 'db-3', label: '개발', dbType: 'POSTGRESQL' },
        { connectionId: 5, serverName: 'db-5', label: '운영', dbType: 'ORACLE' },
      ],
    },
    ...(notices ? { dbNotices: notices } : {}),
  }) as InterviewClaimResponse;
const run = async (p: ReturnType<typeof createRemoteDbMcp>, server: string, name: string, args: Record<string, unknown>) => {
  const t = p.tools[server]!.find((x) => x.name === name)!;
  return (await t.handler(args as never, {})) as { content: Array<{ text: string }>; isError?: boolean };
};

afterEach(() => vi.restoreAllMocks());

describe('createRemoteDbMcp', () => {
  it('same_server_and_tool_names', () => {
    const p = createRemoteDbMcp(remoteClaim(['참고']), vi.fn());
    expect(Object.keys(p.servers)).toEqual(['db-3', 'db-5']);
    expect(p.servers['db-3']!.type).toBe('sdk');
    expect(p.tools['db-3']!.map((t) => t.name)).toEqual(['query', 'list_tables', 'describe_table']);
    expect(p.labels).toEqual([{ serverName: 'db-3', label: '개발' }, { serverName: 'db-5', label: '운영' }]);
    expect(p.dialects).toEqual({ 'db-3': 'postgres', 'db-5': 'oracle' });
    expect(p.notices).toEqual(['참고']);
    expect(createRemoteDbMcp(remoteClaim(), vi.fn()).notices).toEqual([]);
  });

  it('도구 설명·입력 스키마가 내장 서버와 같다', () => {
    const local = createDbMcp({
      ...questionClaim,
      dbConnections: [{ serverName: 'db-3', label: '개발', dbType: 'POSTGRESQL', host: 'h', port: 1, database: 'd', username: 'u', password: 'p' }],
    } as InterviewClaimResponse);
    const remote = createRemoteDbMcp(remoteClaim(), vi.fn());
    const strip = (ts: Array<{ name: string; description: string; inputSchema: unknown }>) =>
      ts.map((t) => ({ name: t.name, description: t.description, keys: Object.keys(t.inputSchema as object) }));
    expect(strip(remote.tools['db-3']! as never)).toEqual(strip(local.tools['db-3']! as never));
    const q = remote.tools['db-3']!.find((t) => t.name === 'query')!;
    expect((q.inputSchema as unknown as { sql: { safeParse(v: unknown): { success: boolean } } }).sql.safeParse('').success).toBe(false);
  });

  it('query_rejects_write_locally', async () => {
    const call = vi.fn();
    const p = createRemoteDbMcp(remoteClaim(), call);
    const r = await run(p, 'db-3', 'query', { sql: 'DELETE FROM t' });
    expect(r.isError).toBe(true);
    expect(r.content[0]!.text).toContain('읽기 전용 도구입니다');
    expect(call).not.toHaveBeenCalled();
  });

  it('forwards_select', async () => {
    const call = vi.fn().mockResolvedValue({ text: '{"rows":1}', isError: false });
    const p = createRemoteDbMcp(remoteClaim(), call);
    const r = await run(p, 'db-3', 'query', { sql: 'SELECT 1' });
    expect(call).toHaveBeenCalledWith(3, TOKEN, 'query', { sql: 'SELECT 1' });
    expect(r.content[0]!.text).toBe('{"rows":1}');
    expect(r.isError).toBeUndefined();
  });

  it('다른 도구는 인자를 그대로 넘기고 isError를 전달한다', async () => {
    const call = vi.fn().mockResolvedValue({ text: 'DB 오류: x', isError: true });
    const p = createRemoteDbMcp(remoteClaim(), call);
    const r = await run(p, 'db-5', 'describe_table', { table: 'T', schema: 'S' });
    expect(call).toHaveBeenCalledWith(5, TOKEN, 'describe_table', { table: 'T', schema: 'S' });
    expect(r.isError).toBe(true);
    await run(p, 'db-5', 'list_tables', {});
    expect(call).toHaveBeenLastCalledWith(5, TOKEN, 'list_tables', {});
  });

  it('close_is_noop', async () => {
    const p = createRemoteDbMcp(remoteClaim(), vi.fn());
    await expect(p.close()).resolves.toBeUndefined();
  });

  it('dbMcp가 없거나 잘못된 serverName이면 빈 결과·건너뜀', () => {
    expect(createRemoteDbMcp({ ...questionClaim } as InterviewClaimResponse, vi.fn()).servers).toEqual({});
    const c = remoteClaim();
    c.dbMcp!.connections[0]!.serverName = 'evil';
    const p = createRemoteDbMcp(c, vi.fn());
    expect(Object.keys(p.servers)).toEqual(['db-5']);
    expect(p.notices.some((n) => n.includes('개발'))).toBe(true);
  });
});
