import { describe, expect, it } from 'vitest';
import { checkDeployArgs, DEPLOY_SERVER_RE, deployToolOf } from '../src/sdk/deployArgs.js';

const ok = (tool: string, input: Record<string, unknown>) => {
  const r = checkDeployArgs(tool, input);
  if (!r.ok) throw new Error(`거부됨: ${r.message}`);
  return r.body;
};
const bad = (tool: string, input: Record<string, unknown>) => {
  const r = checkDeployArgs(tool, input);
  expect(r.ok).toBe(false);
  return r.ok ? '' : r.message;
};

describe('DEPLOY_SERVER_RE', () => {
  it('deploy-<숫자>만', () => {
    expect(DEPLOY_SERVER_RE.test('deploy-12')).toBe(true);
    for (const n of ['deploy-', 'deploy-1a', 'db-3', 'xdeploy-1', 'deploy-1 ', 'deploy--1']) expect(DEPLOY_SERVER_RE.test(n)).toBe(false);
  });
});

describe('deployToolOf', () => {
  it('mcp__deploy-<숫자>__(status|logs|http_get)만 도구 이름을 돌려준다', () => {
    expect(deployToolOf('mcp__deploy-12__status')).toBe('status');
    expect(deployToolOf('mcp__deploy-12__logs')).toBe('logs');
    expect(deployToolOf('mcp__deploy-7__http_get')).toBe('http_get');
    for (const n of ['mcp__deploy-12__exec', 'mcp__deploy-12___status', 'mcp__deploy-12x__status', 'mcp__deployer__status',
      'mcp__db-12__status', 'mcp__deploy-12', 'deploy-12__status', 'mcp__deploy-12__status_x', 'Read']) {
      expect(deployToolOf(n), n).toBeNull();
    }
  });
});

describe('checkDeployArgs', () => {
  it('status는 인자가 와도 무시한다', () => {
    expect(ok('status', {})).toEqual({ tool: 'status' });
    expect(ok('status', { tail: 99999, path: '/x', since: 'zz' })).toEqual({ tool: 'status' });
  });

  it('모르는 도구는 거부', () => {
    for (const t of ['exec', 'cp', 'stats', 'inspect', '', 'LOGS']) bad(t, {});
  });

  it('logs: tail 1~2000 정수, 생략 가능', () => {
    expect(ok('logs', {})).toEqual({ tool: 'logs' });
    expect(ok('logs', { tail: 1 })).toEqual({ tool: 'logs', tail: 1 });
    expect(ok('logs', { tail: 2000 })).toEqual({ tool: 'logs', tail: 2000 });
    for (const t of [0, -1, 2001, 99999, 1.5, '200', NaN, Infinity]) bad('logs', { tail: t });
  });

  it('logs: since는 ^\\d{1,4}[smh]$', () => {
    for (const s of ['30s', '5m', '1h', '9999h', '0s']) expect(ok('logs', { since: s })).toEqual({ tool: 'logs', since: s });
    for (const s of ['10', 'm', '5d', '12345m', '-5m', '5m ', ' 5m', '5M', '1h30m', '2026-01-01T00:00:00', 5]) bad('logs', { since: s });
  });

  it('logs: timestamps는 불리언만', () => {
    expect(ok('logs', { timestamps: true })).toEqual({ tool: 'logs', timestamps: true });
    expect(ok('logs', { timestamps: false })).toEqual({ tool: 'logs', timestamps: false });
    bad('logs', { timestamps: 'true' });
  });

  it('logs: null은 없는 값으로 본다', () => {
    expect(ok('logs', { tail: null, since: null, timestamps: null })).toEqual({ tool: 'logs' });
  });

  it('logs: path·method는 무시', () => {
    expect(ok('logs', { tail: 5, path: '/x', method: 'POST' })).toEqual({ tool: 'logs', tail: 5 });
  });

  it('http_get: path 필수·형식', () => {
    expect(ok('http_get', { path: '/' })).toEqual({ tool: 'http_get', path: '/' });
    expect(ok('http_get', { path: "/a/b.html?x=1&y=%2F#" .replace('#', '') })).toMatchObject({ path: '/a/b.html?x=1&y=%2F' });
    expect(ok('http_get', { path: '/' + 'a'.repeat(2000) })).toMatchObject({ tool: 'http_get' });
    bad('http_get', {});
    bad('http_get', { path: 5 });
    for (const p of ['', 'x', 'http://evil/x', '//evil/x'.replace('//', 'h//'), '/a b', '/a\nb', '/a\\b', '/a"b', '/a<b', '/가', '/a#frag', '/a|b', '/a{b}', '/' + 'a'.repeat(2001)]) bad('http_get', { path: p });
  });

  it('http_get: % 뒤에는 16진수 두 자리 (R2)', () => {
    expect(ok('http_get', { path: '/a%2Fb%7e' })).toMatchObject({ path: '/a%2Fb%7e' });
    for (const p of ['/%zz', '/%', '/%2', '/a%2', '/%2g', '/%%41', '/a%?x']) bad('http_get', { path: p });
  });

  it('http_get: method는 GET·HEAD만', () => {
    expect(ok('http_get', { path: '/', method: 'HEAD' })).toEqual({ tool: 'http_get', path: '/', method: 'HEAD' });
    expect(ok('http_get', { path: '/', method: 'GET' })).toEqual({ tool: 'http_get', path: '/', method: 'GET' });
    for (const m of ['POST', 'get', 'DELETE', 'PUT', '', 1]) bad('http_get', { path: '/', method: m });
  });

  it('http_get: tail 등 logs 인자는 무시', () => {
    expect(ok('http_get', { path: '/', tail: 99999, since: 'zz' })).toEqual({ tool: 'http_get', path: '/' });
  });
});
