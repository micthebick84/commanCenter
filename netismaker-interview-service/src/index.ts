import { loadConfig } from './config.js';
import { JavaApiClient } from './api/javaClient.js';
import { realQuery } from './sdk/sdkAdapter.js';
import { resolveClaudeCli } from './sdk/claudeCli.js';
import { loadBaseMcpServers } from './sdk/mcpBase.js';
import { DEPLOY_SERVER_RE } from './sdk/deployArgs.js';
import { SUGGEST_SERVER } from './sdk/suggestMcp.js';
import { InterviewRunner } from './runner/interviewRunner.js';
import { ClaimLoop } from './claimLoop.js';
import { RemoteCheckoutCleaner } from './remoteCleanup.js';
import { checkClaudeAuth, realClaudeAuthDeps } from './claudeAuth.js';
import { WorkerHeartbeatReporter, serviceVersion } from './workerHeartbeat.js';

async function main(): Promise<void> {
  // CLI가 system/session_state_changed(idle = 턴 완전 종료)를 내보내게 한다. SDK 0.2.117은 이 변수를 넘기지 않고,
  // 자식 claude 프로세스는 process.env를 물려받는다. turnInputGate가 이 신호로 프롬프트 입력을 닫는다 — 없으면 종전대로
  // 첫 result에서 닫혀 백그라운드 서브에이전트 뒤 권한 요청이 "Stream closed"로 실패한다(2026-10-15).
  process.env.CLAUDE_CODE_EMIT_SESSION_STATE_EVENTS ??= '1';
  const cfg = loadConfig();
  // Subscription auth: resolve the local claude CLI (Phase-0 spike 00b). No ANTHROPIC_API_KEY.
  const claudeCliPath = resolveClaudeCli(cfg.claudeCliPath);
  // 베이스 MCP 합본: 부팅 시 1회 스냅샷 (Java WorkerMcpSupport @PostConstruct 패리티).
  const mcpsBase = loadBaseMcpServers();
  if (SUGGEST_SERVER in mcpsBase) {
    console.warn('[interview-service] ~/.claude.json의 MCP 서버 "suggest"는 제안할 후보가 있는 질문 턴에서 내장 제안 서버에 가려집니다');
  }
  const reservedDeploy = Object.keys(mcpsBase).filter((n) => DEPLOY_SERVER_RE.test(n));
  if (reservedDeploy.length > 0) {
    console.warn(`[interview-service] ~/.claude.json의 MCP 서버 "${reservedDeploy.join('", "')}"는 질문 턴에서 내장 배포 작업 서버에 가려지고 작업 인터뷰에서는 쓰이지 않습니다`);
  }
  const client = new JavaApiClient({
    apiBaseUrl: cfg.apiBaseUrl,
    workerApiKey: cfg.workerApiKey,
    workerId: cfg.workerId,
    kinds: cfg.kinds,
    remoteReady: cfg.workRoot !== undefined,
  });
  const runner = new InterviewRunner(client, realQuery, {
    superpowersPluginPath: cfg.superpowersPluginPath,
    claudeCliPath,
    mcpsBase,
    maxTurns: cfg.maxTurns,
    forceFinishTurns: cfg.forceFinishTurns,
    heartbeatIntervalMs: cfg.heartbeatIntervalMs,
    turnTimeoutMs: cfg.turnTimeoutMs,
    refTimeoutMs: cfg.refTimeoutMs,
    workRoot: cfg.workRoot,
    gitTokens: { githubPat: cfg.githubPat, gitlabToken: cfg.gitlabToken },
    formEnabled: cfg.formEnabled,
    formSuperpowersEnabled: cfg.formSuperpowersEnabled,
    questionWebFetchHosts: cfg.questionWebFetchHosts,
  });
  const loop = new ClaimLoop(client, runner, {
    pollIntervalMs: cfg.claimPollIntervalMs,
    concurrency: cfg.concurrency,
    minFreeMb: cfg.minFreeMb,
  });

  // 관리 화면 "워커 헬스"에 이 서비스의 생존과 claude 로그인 판정을 남긴다 (스펙 2026-11-02 §5)
  const workerHeartbeat = new WorkerHeartbeatReporter(client, {
    workerId: cfg.workerId,
    version: `interview-service/${serviceVersion()}`,
    intervalMs: cfg.workerHeartbeatIntervalMs,
    authIntervalMs: cfg.claudeAuthCheckIntervalMs,
    checkAuth: () => checkClaudeAuth(realClaudeAuthDeps(claudeCliPath)),
  });

  // 원격 PC(작업 루트 설정됨)만 자기 체크아웃을 하루 한 번 정리한다 — API PC는 API의 정리 잡이 한다.
  const cleaner = cfg.workRoot
    ? new RemoteCheckoutCleaner(client, cfg.workRoot, { activeIds: () => loop.activeSessionIds() })
    : null;

  const shutdown = (): void => {
    cleaner?.stop();
    workerHeartbeat.stop();
    loop.stop();
  };
  process.on('SIGINT', shutdown);
  process.on('SIGTERM', shutdown);

  // eslint-disable-next-line no-console
  console.log(
    `[interview-service] worker=${cfg.workerId} concurrency=${cfg.concurrency} kinds=${cfg.kinds.join(',')} minFreeMb=${cfg.minFreeMb} workRoot=${cfg.workRoot ? '있음' : '없음'} cli=${claudeCliPath} mcps=[${Object.keys(mcpsBase).join(', ')}] polling ${cfg.apiBaseUrl} git=[${cfg.githubPat ? 'github' : ''}${cfg.gitlabToken ? ' gitlab' : ''}] form=[${cfg.formEnabled ? 'simple' : ''}${cfg.formSuperpowersEnabled ? ' superpowers' : ''}] webfetch=[${cfg.questionWebFetchHosts.join(', ')}]`,
  );
  workerHeartbeat.start();
  cleaner?.start();
  await loop.start();
}

void main();
