/**
 * 측정 게이트 — 켬(superpowers) 인터뷰 입력 폼 (스펙 docs/superpowers/specs/2026-12-11-interview-form-superpowers-design.md §8).
 *
 * 실제 `InterviewRunner` + 실제 SDK query + superpowers 플러그인으로 지어낸 작업을 여러 턴 돌린다. API 클라이언트만 가짜다(질문·계획 보고를
 * 메모리에 모은다). 작업마다 임시 git 레포를 새로 만들고, 조건 두 개(새 스위치 켬 / 꺼짐 기준선)를 같은 작업으로 돌린다.
 * 답은 대본이고 두 조건에서 의미가 같다(1차 측정에서 기준선만 "추천대로, 설계도 그대로 좋습니다"로 한꺼번에 맡겨 비교가 기울었다):
 *  - 폼이 있으면 선택 질문마다 첫 선택지를 고른 화면 합성 모양의 글(`N. 질문 → 라벨`)
 *  - 폼이 없고 승인을 묻는 턴이면 "좋습니다, 그대로 진행해 주세요."
 *  - 폼이 없고 글에 안이 나열된 선택 질문이면 "첫 번째 안으로 해 주세요."
 *  - 그 밖(열린 질문)은 첫 번째만 작업별 의도 설명, 다음부터는 승인 글
 * 계획이 나오거나 SPIKE_MAX_TURNS(기본 7)에 닿으면 멈춘다.
 *
 * 실제 사용자 글은 쓰지 않는다(지어낸 작업만). 구독을 쓰므로 표본을 작게 둔다.
 *
 *   SUPERPOWERS_PLUGIN_PATH=…/superpowers/7.0.2 node --import tsx scripts/spikeFormSuperpowers.ts <출력 폴더> [동시 세션 수]
 *
 * claude 로그인: 환경에 CLAUDE_CODE_OAUTH_TOKEN이 없으면 `%USERPROFILE%\netis-maker\public.env`의 같은 줄을 읽어 이 프로세스 env에만 넣는다
 * (값은 출력하지 않는다). 결과: <출력 폴더>/turns.jsonl(턴마다 한 줄), <출력 폴더>/text/<조건>-<작업>-<턴>.md(어시스턴트 원문), 요약 표.
 */
import { execFileSync } from 'node:child_process';
import { appendFileSync, existsSync, mkdirSync, mkdtempSync, readFileSync, writeFileSync } from 'node:fs';
import { homedir, tmpdir } from 'node:os';
import { join } from 'node:path';
import { realQuery } from '../src/sdk/sdkAdapter.js';
import { resolveClaudeCli } from '../src/sdk/claudeCli.js';
import { InterviewRunner } from '../src/runner/interviewRunner.js';
import { extractForm, type ExtractedForm } from '../src/runner/formExtract.js';
import type { InterviewClaimResponse, InterviewTurn } from '../src/types.js';

const outDir = process.argv[2];
const parallel = Math.max(1, Number.parseInt(process.argv[3] ?? '3', 10) || 3);
const MAX_TURNS = Math.max(1, Number.parseInt(process.env.SPIKE_MAX_TURNS ?? '7', 10) || 7);
const MODEL = process.env.SPIKE_MODEL ?? 'claude-opus-5-5';
const EFFORT = (process.env.SPIKE_EFFORT ?? 'medium') as InterviewClaimResponse['effort'];
if (!outDir) throw new Error('출력 폴더를 인자로 주세요');
const pluginPath = process.env.SUPERPOWERS_PLUGIN_PATH ?? '';
if (!pluginPath || !existsSync(join(pluginPath, 'skills', 'brainstorming'))) throw new Error('SUPERPOWERS_PLUGIN_PATH가 superpowers 플러그인 폴더가 아닙니다');

if (!process.env.CLAUDE_CODE_OAUTH_TOKEN) {
  const envFile = join(homedir(), 'netis-maker', 'public.env');
  if (existsSync(envFile)) {
    const line = readFileSync(envFile, 'utf8').split(/\r?\n/).find((l) => l.startsWith('CLAUDE_CODE_OAUTH_TOKEN='));
    if (line) process.env.CLAUDE_CODE_OAUTH_TOKEN = line.slice('CLAUDE_CODE_OAUTH_TOKEN='.length).trim();
  }
}
// eslint-disable-next-line no-console
console.log(`[spike] claude 토큰: ${process.env.CLAUDE_CODE_OAUTH_TOKEN ? 'env 있음' : '없음(CLI 로그인 사용)'} model=${MODEL} effort=${EFFORT}`);

// ── 지어낸 레포·작업 ────────────────────────────────────────────────────────────────────────────────
const REPO_FILES: Record<string, string> = {
  'README.md': '# 장비 관리 시험 앱\n\nExpress 서버 + 정적 HTML 화면. 장비 목록과 보안 설정 화면이 있다.\n',
  'package.json': JSON.stringify({ name: 'device-admin', private: true, scripts: { start: 'node src/server.js' }, dependencies: { express: '^4.19.0' } }, null, 2) + '\n',
  'src/server.js':
    "const express = require('express')\nconst db = require('./db')\nconst app = express()\napp.use(express.json())\napp.use(express.static('public'))\n" +
    "app.get('/api/devices', (req, res) => res.json(db.devices))\n" +
    "app.get('/api/settings', (req, res) => res.json(db.settings))\n" +
    "app.put('/api/settings', (req, res) => { Object.assign(db.settings, req.body); res.json(db.settings) })\n" +
    "app.post('/api/login', (req, res) => { const u = db.users.find((x) => x.id === req.body.id && x.pw === req.body.pw); u ? res.json({ ok: true }) : res.status(401).end() })\n" +
    'app.listen(3000)\n',
  'src/db.js':
    'module.exports = {\n' +
    "  devices: [\n    { id: 1, name: 'core-sw-01', ip: '10.0.0.1', kind: 'SWITCH', classL1: 'NETWORK' },\n    { id: 2, name: 'ap-12', ip: '10.0.1.12', kind: 'AP', classL1: null },\n    { id: 3, name: 'srv-db', ip: '10.0.2.5', kind: 'SERVER', classL1: 'SERVER' },\n  ],\n" +
    '  settings: { passwordExpireUse: true, loginLockUse: true, loginLockCount: 5 },\n' +
    "  users: [{ id: 'admin', pw: 'admin' }],\n}\n",
  'public/devices.html':
    '<!doctype html><html><body><h1>장비 목록</h1><table id="grid"><thead><tr><th>이름</th><th>IP</th><th>종류</th></tr></thead><tbody></tbody></table>\n<script src="devices.js"></script></body></html>\n',
  'public/devices.js':
    "fetch('/api/devices').then((r) => r.json()).then((list) => {\n  document.querySelector('#grid tbody').innerHTML = list.map((d) => `<tr><td>${d.name}</td><td>${d.ip}</td><td>${d.kind}</td></tr>`).join('')\n})\n",
  'public/settings.html':
    '<!doctype html><html><body><h1>보안 설정</h1>\n<label><input type="checkbox" id="passwordExpireUse"> 비밀번호 만료 사용</label><br>\n<label><input type="checkbox" id="loginLockUse"> 로그인 실패 잠금 사용</label> <input id="loginLockCount" size="2">회<br>\n<button id="save">저장</button><script src="settings.js"></script></body></html>\n',
  'public/settings.js':
    "fetch('/api/settings').then((r) => r.json()).then((s) => { for (const k of ['passwordExpireUse', 'loginLockUse']) document.getElementById(k).checked = s[k] })\n",
};

interface SpikeTask {
  key: string;
  title: string;
  description: string;
  /** 첫 번째 폼 없는 질문(대개 "왜 필요한가")에 줄 의도 설명. */
  intent: string;
}

const TASKS: SpikeTask[] = [
  {
    key: 'otp',
    title: '보안 설정에 2차 인증(OTP) 사용 설정 추가',
    description: '관리자가 보안 설정 화면에서 2차 인증(OTP)을 켜고 끌 수 있게 해 주세요. 켜면 로그인 뒤 OTP 번호를 확인합니다.',
    intent: '보안 점검에서 관리자 계정에 2차 인증이 필요하다는 지적이 나왔습니다. 현장마다 쓰는 곳과 안 쓰는 곳이 있어서 켜고 끌 수 있어야 합니다.',
  },
  {
    key: 'class',
    title: '장비 목록에 분류 컬럼 추가',
    description: '장비 목록 표의 "종류" 대신 장비 분류(classL1)를 보여 주고, 분류로 거를 수 있게 해 주세요. 분류가 없는 장비도 있습니다.',
    intent: '운영자가 장비를 분류별로 모아 보고 싶어 합니다. 종류 값은 세분화돼 있어 한눈에 보기 어렵습니다.',
  },
  {
    key: 'export',
    title: '장비 목록 내려받기',
    description: '장비 목록을 파일로 내려받을 수 있게 해 주세요. 현장에서 엑셀로 열어 봅니다.',
    intent: '정기 점검 보고서에 장비 목록을 붙여야 해서 매번 화면을 복사하고 있습니다.',
  },
];

/**
 * 계획을 채팅이 아니라 파일로 다 썼다고 밝힌 턴 — 러너는 레포 밖(CLI scratchpad 등)의 계획 파일을 못 잡아 질문으로 보고한다(1차 측정에서 관찰).
 * 두 조건에 같이 생기므로 측정에서는 이 턴을 끝(`plan-file`)으로 센다.
 */
const PLAN_FILE_DONE = /계획[^\n]*(다 썼|작성했|저장했|마쳤)|\.md`?[\s\S]*계획만 세우는/;
const APPROVE = '좋습니다, 그대로 진행해 주세요.';
const FIRST_CHOICE = '첫 번째 안으로 해 주세요.';
/** 승인을 묻는 턴 — 끝부분에 "진행해도 될까요"·"승인"·"이대로" 같은 말이 있다. */
const APPROVAL = /(진행해도 될까요|진행할까요|승인|이대로|이 설계로|괜찮을까요|맞는지 봐 주세요|담고 있는지)/;
/** 고르라는 질문 말투 — 끝부분에 "어느 쪽"·"어느 안"·"어느 방법" 등. */
const WHICH = /어느\s*(쪽|안|방법|것|방식)/;
/** 글에 안이 나열된 선택 질문 — A안·B안, 1안·2안, (가)·(나), 굵은 번호 항목 둘 이상. */
const CHOICE_TEXT = /(A안[\s\S]*B안)|(1안[\s\S]*2안)|(1번[\s\S]*2번)|(①[\s\S]*②)|(\(가\)[\s\S]*\(나\))|(\n\s*1\.\s+\*\*[\s\S]*\n\s*2\.\s+\*\*)/;

function answerFor(content: string, surface: ExtractedForm['surface'], task: SpikeTask, state: { intentGiven: boolean }): [string, string] {
  if (surface) return ['form-first', composeFirstChoice(surface)];
  const tail = content.slice(-300);
  // "어느 쪽으로 할까요? … 이대로 괜찮은지도" 같은 선택 질문이 승인 말투에 걸리지 않게 "어느 …"를 먼저 본다(2차 측정의 오분류 3건).
  if (WHICH.test(tail) && CHOICE_TEXT.test(content)) return ['text-first', FIRST_CHOICE];
  if (APPROVAL.test(tail)) return ['approve', APPROVE];
  if (CHOICE_TEXT.test(content)) return ['text-first', FIRST_CHOICE];
  if (!state.intentGiven) {
    state.intentGiven = true;
    return ['intent', task.intent];
  }
  return ['approve', APPROVE];
}

function makeRepo(): string {
  const dir = mkdtempSync(join(tmpdir(), 'spike-form-'));
  for (const [rel, body] of Object.entries(REPO_FILES)) {
    mkdirSync(join(dir, rel, '..'), { recursive: true });
    writeFileSync(join(dir, rel), body);
  }
  const git = (...a: string[]) => execFileSync('git', ['-C', dir, ...a], { stdio: 'ignore' });
  git('init', '-q', '-b', 'main');
  git('add', '-A');
  git('-c', 'user.name=spike', '-c', 'user.email=spike@example.invalid', 'commit', '-q', '-m', 'init');
  return dir;
}

/** 화면의 `composeAnswer`와 같은 모양 — 선택 질문마다 첫 선택지를 고른다(추가 칸은 비움). */
function composeFirstChoice(surface: NonNullable<ExtractedForm['surface']>): string {
  const lines: string[] = [];
  for (const c of surface.createSurface.components) {
    if (c.component === 'ChoicePicker') {
      const options = c.options as Array<{ label: string }>;
      lines.push(`${String(c.label)} → ${options[0]?.label ?? '(선택 안 함)'}`);
    } else if (c.component === 'TextField' && c.id !== 'extra') {
      lines.push(`${String(c.label)} → 생각해 두신 대로 해 주세요`);
    }
  }
  return lines.join('\n');
}

interface Reported {
  kind: 'question' | 'plan' | 'fail';
  body: Record<string, unknown>;
}

function stubClient(sink: Reported[]) {
  const ok = async () => undefined;
  return {
    heartbeat: ok,
    postActivity: ok,
    postRateLimit: ok,
    postMockup: async () => ({ ok: true, mockup: { id: 1, n: 1, version: 1 } }),
    postQuestion: async (_id: number, body: Record<string, unknown>) => {
      sink.push({ kind: 'question', body });
    },
    postPlan: async (_id: number, body: Record<string, unknown>) => {
      sink.push({ kind: 'plan', body });
    },
    fail: async (_id: number, reason: string) => {
      sink.push({ kind: 'fail', body: { reason } });
    },
    // 러너는 턴마다 forTurn(claim)으로 손잡이를 받는다 — 가짜는 자기 자신.
    forTurn() {
      return this;
    },
  };
}

const MARKER = /`(단일|복수|서술)`/;
const MD_EMPHASIS = /\*\*|__|`/;

async function runSession(task: SpikeTask, formOn: boolean, sessionId: number): Promise<void> {
  const cond = formOn ? 'on' : 'off';
  const workDir = makeRepo();
  const turns: InterviewTurn[] = [];
  let claudeSessionId: string | null = null;
  let lastAnswer: string | null = null;
  let totalCost = 0;
  const state = { intentGiven: false };

  for (let t = 0; t < MAX_TURNS; t++) {
    const sink: Reported[] = [];
    let raw: string | null = null;
    const runner = new InterviewRunner(stubClient(sink) as never, realQuery, {
      superpowersPluginPath: pluginPath,
      claudeCliPath: resolveClaudeCli(process.env.CLAUDE_CLI),
      mcpsBase: {},
      maxTurns: 20,
      forceFinishTurns: 19,
      heartbeatIntervalMs: 600_000,
      turnTimeoutMs: 20 * 60_000,
      ensureRepo: async () => {},
      ensureRefRepos: async () => [],
      formSuperpowersEnabled: formOn,
      extractForm: (text: string) => {
        raw = text;
        return extractForm(text);
      },
    } as never);
    const claim = {
      sessionId,
      githubRepo: 'spike/device-admin',
      githubBranch: 'main',
      title: task.title,
      description: task.description,
      claudeSessionId,
      currentPhase: null,
      workDir,
      lastAnswer,
      replyToSeq: null,
      mcpsExtra: [],
      turns,
      model: MODEL,
      effort: EFFORT,
      totalCostUsd: totalCost,
      kind: 'INTERVIEW',
      superpowersEnabled: true,
    } as unknown as InterviewClaimResponse;

    const started = Date.now();
    await runner.run(claim);
    const seconds = Math.round((Date.now() - started) / 1000);
    const r = sink[sink.length - 1];
    if (!r) throw new Error(`${cond}/${task.key}/${t}: 보고 없음`);
    const body = r.body;
    const content = String(body.content ?? body.planMarkdown ?? body.reason ?? '');
    const text = raw ?? content; // 꺼짐 조건은 추출이 돌지 않아 보고 본문이 곧 원문이다
    const surface = (body.surface ?? null) as ExtractedForm['surface'];
    const parsed = extractForm(text);
    const labels = surface
      ? surface.createSurface.components
          .filter((c) => c.component === 'ChoicePicker')
          .flatMap((c) => (c.options as Array<{ label: string }>).map((o) => o.label))
      : [];
    const row = {
      cond,
      task: task.key,
      turn: t,
      kind: r.kind,
      seconds,
      outputTokens: body.outputTokens ?? null,
      costUsd: body.costUsd ?? null,
      chars: content.length,
      hasMarker: MARKER.test(text),
      formQuestions: surface ? parsed.questions : 0,
      surface: surface !== null,
      extractReason: parsed.reason,
      labels,
      labelsWithMarkdown: labels.filter((l) => MD_EMPHASIS.test(l)).length,
      questionMarks: (content.match(/[?？]/g) ?? []).length,
      planFile: r.kind === 'question' && PLAN_FILE_DONE.test(content),
    };
    appendFileSync(join(outDir, 'turns.jsonl'), JSON.stringify(row) + '\n');
    writeFileSync(join(outDir, 'text', `${cond}-${task.key}-${t}.md`), text);
    // eslint-disable-next-line no-console
    console.log(`[spike] ${cond}/${task.key}/${t} ${r.kind} ${seconds}s form=${row.surface} marker=${row.hasMarker} reason=${parsed.reason ?? '-'}`);

    if (r.kind !== 'question' || row.planFile) break;
    claudeSessionId = String(body.claudeSessionId ?? claudeSessionId ?? '');
    totalCost += Number(body.costUsd ?? 0);
    const [answerType, answer] = answerFor(content, surface, task, state);
    lastAnswer = answer;
    appendFileSync(join(outDir, 'answers.jsonl'), JSON.stringify({ cond, task: task.key, turn: t, answerType }) + '\n');
    const seq = turns.length;
    turns.push({ seq, role: 'assistant', kind: 'question', content, replyToSeq: null });
    turns.push({ seq: seq + 1, role: 'user', kind: 'answer', content: lastAnswer, replyToSeq: seq });
  }
}

async function main(): Promise<void> {
  mkdirSync(join(outDir, 'text'), { recursive: true });
  const jobs: Array<() => Promise<void>> = [];
  let id = 9100;
  for (const task of TASKS) for (const formOn of [true, false]) {
    const sid = id++;
    jobs.push(() => runSession(task, formOn, sid).catch((e: unknown) => {
      // eslint-disable-next-line no-console
      console.error(`[spike] ${formOn ? 'on' : 'off'}/${task.key} 실패: ${e instanceof Error ? e.message : String(e)}`);
    }));
  }
  const queue = [...jobs];
  await Promise.all(Array.from({ length: parallel }, async () => {
    for (let job = queue.shift(); job; job = queue.shift()) await job();
  }));
  // eslint-disable-next-line no-console
  console.log('[spike] 끝 —', join(outDir, 'turns.jsonl'));
}

void main();
