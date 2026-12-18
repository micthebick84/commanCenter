/**
 * 배포 작업 도구(`deploy-<taskId>` 서버의 status·logs·http_get) 인자 검사. Java `DeployToolArgs`와 같은 규칙이다
 * (tail 1~2000, since `^\d{1,4}[smh]$`, path 정규식 + `%` 뒤 16진수 두 자리(R2), method GET·HEAD).
 * 도구 핸들러(deployMcp.ts)와 질문 세션 게이트(permissions.ts)가 함께 쓴다 — 어느 쪽도 API를 부르기 전에 거른다.
 */

export const DEPLOY_SERVER_RE = /^deploy-\d+$/;
export type DeployTool = 'status' | 'logs' | 'http_get';
export const DEPLOY_TOOLS: ReadonlySet<string> = new Set<DeployTool>(['status', 'logs', 'http_get']);

/** SDK 도구 이름 `mcp__deploy-<id>__<도구>`의 도구 이름 — 서버 이름이 규칙 밖이거나 세 도구가 아니면 null. */
export function deployToolOf(toolName: string): DeployTool | null {
  if (!toolName.startsWith('mcp__')) return null;
  const rest = toolName.slice('mcp__'.length);
  const sep = rest.indexOf('__');
  if (sep === -1) return null;
  const tool = rest.slice(sep + 2);
  return DEPLOY_SERVER_RE.test(rest.slice(0, sep)) && DEPLOY_TOOLS.has(tool) ? (tool as DeployTool) : null;
}
export type DeployToolBody = {
  tool: DeployTool;
  tail?: number;
  since?: string;
  timestamps?: boolean;
  path?: string;
  method?: 'GET' | 'HEAD';
};

export const DEPLOY_TAIL_MAX = 2000;
const SINCE_RE = /^\d{1,4}[smh]$/;
const PATH_RE = /^\/[A-Za-z0-9._~!$&'()*+,;=:@%/?-]{0,2000}$/;
const BAD_PERCENT_RE = /%(?![0-9A-Fa-f]{2})/;

type Checked = { ok: true; body: DeployToolBody } | { ok: false; message: string };
const reject = (message: string): Checked => ({ ok: false, message });
const absent = (v: unknown): boolean => v === undefined || v === null;

export function checkDeployArgs(tool: string, input: Record<string, unknown>): Checked {
  if (tool === 'status') return { ok: true, body: { tool: 'status' } };

  if (tool === 'logs') {
    const body: DeployToolBody = { tool: 'logs' };
    const { tail, since, timestamps } = input;
    if (!absent(tail)) {
      if (typeof tail !== 'number' || !Number.isInteger(tail) || tail < 1 || tail > DEPLOY_TAIL_MAX) {
        return reject(`tail은 1~${DEPLOY_TAIL_MAX} 사이의 정수여야 합니다`);
      }
      body.tail = tail;
    }
    if (!absent(since)) {
      if (typeof since !== 'string' || !SINCE_RE.test(since)) return reject('since는 30s·5m·2h처럼 숫자(1~4자리)와 s·m·h 중 하나여야 합니다');
      body.since = since;
    }
    if (!absent(timestamps)) {
      if (typeof timestamps !== 'boolean') return reject('timestamps는 true 또는 false여야 합니다');
      body.timestamps = timestamps;
    }
    return { ok: true, body };
  }

  if (tool === 'http_get') {
    const { path, method } = input;
    if (typeof path !== 'string' || !PATH_RE.test(path) || BAD_PERCENT_RE.test(path)) {
      return reject('path는 /로 시작하는 경로(쿼리 포함 2001자 이하, 허용 문자만, %는 뒤에 16진수 두 자리)여야 합니다');
    }
    const body: DeployToolBody = { tool: 'http_get', path };
    if (!absent(method)) {
      if (method !== 'GET' && method !== 'HEAD') return reject('method는 GET 또는 HEAD만 쓸 수 있습니다');
      body.method = method;
    }
    return { ok: true, body };
  }

  return reject(`알 수 없는 배포 도구입니다: ${tool}`);
}
