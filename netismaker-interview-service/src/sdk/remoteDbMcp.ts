import { createSdkMcpServer, tool, type SdkMcpToolDefinition } from '@anthropic-ai/claude-agent-sdk';
import type { InterviewClaimResponse } from '../types.js';
import { dbToolDefs, dialectFor, rejectedSqlResult, textResult, type PreparedDbMcp, type ToolResult } from './dbMcp.js';
import { checkReadOnlySql } from './sqlReadOnly.js';

/**
 * 원격 PC 질문 세션의 DB 도구 프록시. 원격 PC는 접속정보를 받지 않으므로(claim.dbMcp에는 토큰뿐) 같은 이름·설명·스키마의 도구를
 * 이 프로세스 안에 만들고, 호출은 API(`POST /mcp/db/{id}`)로 넘긴다. DB 접속·상한(30초·200행·셀 2000자·결과 60,000자)은 API가 맡는다.
 * 토큰은 호출 인자로만 흘러가며 로그·오류 문구에 싣지 않는다.
 */
export type RemoteDbCall = (
  connectionId: number,
  token: string,
  tool: string,
  args: Record<string, unknown>,
) => Promise<{ text: string; isError: boolean }>;

const SERVER_NAME = /^db-\d+$/;

export function createRemoteDbMcp(claim: InterviewClaimResponse, call: RemoteDbCall): PreparedDbMcp {
  const notices = Array.isArray(claim.dbNotices) ? [...claim.dbNotices] : [];
  const prepared: PreparedDbMcp = {
    servers: {},
    tools: {},
    dialects: {},
    labels: [],
    notices,
    async close() {
      // 열어 둔 접속이 없다 — API가 호출마다 연다.
    },
  };
  const dbMcp = claim.dbMcp;
  if (!dbMcp || !Array.isArray(dbMcp.connections)) return prepared;
  const { token } = dbMcp;
  for (const conn of dbMcp.connections) {
    if (!SERVER_NAME.test(conn.serverName)) {
      notices.push(`잘못된 DB 서버 이름이라 건너뜁니다: ${conn.label}`);
      continue;
    }
    const dialect = dialectFor(conn.dbType);
    const defs = dbToolDefs(conn.label);
    const forward = async (name: string, args: Record<string, unknown>): Promise<ToolResult> => {
      const r = await call(conn.connectionId, token, name, args);
      return textResult(r.text, r.isError);
    };
    const tools = [
      tool('query', defs.query.description, defs.query.schema, async ({ sql }) => {
        // 로컬 검사는 API 왕복 전에 거르는 1차 방어다 — API도 같은 규칙으로 다시 거른다.
        const check = checkReadOnlySql(sql, dialect);
        if (!check.ok) return rejectedSqlResult(check.reason);
        return forward('query', { sql });
      }),
      tool('list_tables', defs.list_tables.description, defs.list_tables.schema, async (args) => forward('list_tables', args)),
      tool('describe_table', defs.describe_table.description, defs.describe_table.schema, async (args) =>
        forward('describe_table', args),
      ),
    ] as unknown as SdkMcpToolDefinition[]; // 도구마다 입력 스키마 타입이 달라 공통 배열 타입으로 맞춘다
    prepared.servers[conn.serverName] = createSdkMcpServer({ name: conn.serverName, version: '1.0.0', tools });
    prepared.tools[conn.serverName] = tools;
    prepared.dialects[conn.serverName] = dialect;
    prepared.labels.push({ serverName: conn.serverName, label: conn.label });
  }
  return prepared;
}
