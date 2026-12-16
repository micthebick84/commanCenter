import type { InterviewClaimResponse } from '../types.js';
import { PLAN_FORMAT_RULE } from './skillDispatch.js';

/**
 * 인터뷰 "진행 방식 절" — superpowers 켬/끔(스펙 2026-11-03 간단 인터뷰 §5). kickoff에서 진행 방식만 바뀌는 문구를 한 곳에 둔다:
 *  - `planningOnlyParagraph`: PLANNING-ONLY 문단의 `(via brainstorming → writing-plans)` 괄호
 *  - `processLine`          : kickoff 마지막 줄(켬 = brainstorming 지시, 끔 = 간단 인터뷰 지시)
 *  - `SIMPLE_RESUME_PREFIX` : 끔 세션의 resume(답변·계획 수정 요청) 프롬프트 접두
 *  - `MOCKUP_GUIDE`         : 켬 kickoff 끝(`processLine(true)` 바로 뒤)의 화면 목업 지시 (스펙 2026-11-03 인터뷰 목업 §4)
 *  - `MOCKUP_RESTART_NOTE`  : 재기동 뒤 켬 resume의 답변 바로 앞 안내(`resumedAfterRestart`로 판정)
 *  - `FORM_GUIDE`           : 끔 kickoff 끝(`processLine(false)` 바로 뒤)의 질문 표기 절 — `INTERVIEW_FORM_ENABLED`일 때만 (스펙 2026-12-03 §5.2)
 *  - `FORM_GUIDE_SUPERPOWERS`·`FORM_RESUME_NOTE_SUPERPOWERS`: 켬 kickoff 끝(목업 지시 뒤)의 선택 질문 표기 안내와 켬 resume의 재안내 —
 *    `INTERVIEW_FORM_SUPERPOWERS_ENABLED`일 때만 (스펙 2026-12-11 §5.2). 꺼져 있으면 켬 kickoff·resume은 아래 골든 그대로다.
 * 타입 절(`kickoffByType.ts`의 첫 문장·계획 내용 요구)과 첨부 안내는 이 파일이 아니라 각자의 모듈이 끔 인자를 받는다.
 *
 * 켬 kickoff는 목업 지시가 끝에 붙는 것 말고는 바이트까지 그대로다(`interviewRunner.test.ts`의 KICKOFF_GOLDEN·KICKOFF_FULL_GOLDEN =
 * 이전 리터럴 + MOCKUP_GUIDE가 가드). 끔 kickoff·resume과 QUESTION에는 목업 문구가 붙지 않는다.
 */

/**
 * 끔인가 — **`claim.superpowersEnabled === false`일 때만** 끔이다(스펙 Global Constraints "끔 판정").
 * 칸이 없거나(구버전 API) null이거나 true면 켬이다 — `refsCleared === true` 선례와 같은 엄격 비교.
 */
export function superpowersOn(claim: Pick<InterviewClaimResponse, 'superpowersEnabled'>): boolean {
  return claim.superpowersEnabled !== false;
}

/**
 * kickoff의 PLANNING-ONLY 금지 문단 — 끝에 빈 줄(`\n\n`)을 포함한다. 끔은 켬 문단에서 진행 방식 괄호 ` (via brainstorming → writing-plans)`만
 * 뺀 것이라, 계획만 쓰고 구현하지 않는다는 금지 사항은 두 경우 모두 같다.
 */
export function planningOnlyParagraph(superpowers: boolean): string {
  return (
    'IMPORTANT — this is a PLANNING-ONLY interview. Your only deliverable is a written ' +
    'implementation PLAN' +
    (superpowers ? ' (via brainstorming → writing-plans)' : '') +
    ', NOT code. Do NOT implement the ' +
    'feature: do not create or modify source files, do not run builds/installs/tests, do not ' +
    'git commit or push. Reading the repo for context is fine. Stop once the plan is written — ' +
    'a human reviews and approves it, and implementation happens later in a separate step.\n\n'
  );
}

/** 간단 인터뷰(끔)의 진행 방식 지시 — 줄 사이 `\n`, 끝 줄바꿈 없음. 본문(채팅)에 계획을 쓰게 하는 것은 끔 resume 턴이 plan 파일로 판정하지 않기 때문이다. */
const SIMPLE_PROCESS =
  '간단 인터뷰입니다 — superpowers 스킬은 쓰지 않습니다. 먼저 등록 설명·첨부·레포 코드·(연결돼 있으면) DB를 읽기 도구로 살펴보세요.\n' +
  '할 일과 범위가 분명하면 질문하지 말고 바로 위 정규 형식의 계획을 이 대화 본문에 쓰세요(파일로 저장하지 마세요).\n' +
  "꼭 사람이 정해야 하는 것이 있을 때만 그 질문들을 한 메시지에 번호를 붙여 모두 담아 한 번만 물으세요. 추측으로 정할 수 있는 것은 묻지 말고 계획에 '가정'으로 적으세요.\n" +
  '질문과 계획을 한 메시지에 섞지 마세요 — 질문할 때는 질문만, 계획을 낼 때는 계획만 씁니다.';

/** kickoff의 마지막 줄 — 켬은 brainstorming 지시(예전 문구 그대로), 끔은 간단 인터뷰 지시. 끝 줄바꿈 없음. */
export function processLine(superpowers: boolean): string {
  return superpowers
    ? 'Use the brainstorming skill: read the project context, then ask me one clarifying question at a time.'
    : SIMPLE_PROCESS;
}

/**
 * 끔 세션의 resume 접두 — 답변 앞에 붙는다(참조 절 뒤). 이 답변(또는 계획 수정 요청)으로 질문은 끝이라 더 묻지 않고 정규 형식의 최종 계획을 내게 한다.
 * 계획 형식은 `buildPlanReformatSplice`와 같은 문구(`PLAN_FORMAT_RULE`)다. 끝에 빈 줄(`\n\n`)을 포함한다.
 */
export const SIMPLE_RESUME_PREFIX =
  '이 답변(또는 계획 수정 요청)으로 질문은 끝입니다. 더 묻지 말고 이 내용을 반영해 정규 형식의 최종 계획을 내세요. ' +
  PLAN_FORMAT_RULE +
  '\n\n';

/**
 * 켬 kickoff 끝(`processLine(true)` 바로 뒤)에 붙는 화면 목업 지시 (스펙 2026-11-03 인터뷰 목업 §4) — 앞에 빈 줄(`\n\n`)을 포함하고 끝 줄바꿈은 없다.
 * 켬 인터뷰 턴에는 `show_mockup` 도구(내장 `mockup` MCP 서버, `src/sdk/mockupMcp.ts`)가 붙는다. superpowers brainstorming 스킬의 visual companion
 * 서버는 사용자가 열 수 없으므로 대신 이 도구로 올리게 한다. 끔 kickoff·resume·QUESTION에는 붙지 않는다(목업 서버도 없다).
 * '목업 N' 표기 지시는 kickoff에만 있다 — force-finish·near-miss 재요청(`buildPlanReformatSplice`)과 writing-plans 주입에는 넣지 않는다.
 */
export const MOCKUP_GUIDE =
  '\n\n' +
  '화면 목업: 이 환경에서는 visual companion 서버(start-server.sh)를 띄우지 마세요 — 사용자가 열 수 없습니다. ' +
  '대신 `show_mockup` 도구로 목업을 올리세요. 목업 HTML을 파일로 저장하지 마세요.\n' +
  "- 화면·배치·UI 요소를 고르거나 확인해야 하는 질문이면 '보여 드릴까요?'라고 묻지 말고 바로 목업을 올린 뒤, 질문 메시지에서 '목업 N'으로 가리키세요. 한 질문에 2~4안까지.\n" +
  '- 목업은 외부 리소스(CDN 스크립트·웹 글꼴·외부 이미지) 없는 완전한 HTML 문서(`<!doctype html>`)로 쓰고, 대상 레포의 실제 화면 구성·라벨·용어를 따르세요. ' +
  '고친 목업은 같은 name으로 다시 올리면 새 버전이 됩니다.\n' +
  "- 최종 계획에서 화면을 만드는 작업에는 따라야 할 목업을 '목업 N'으로 적으세요.";

/**
 * 간단 인터뷰(끔) kickoff 끝(`processLine(false)` 바로 뒤)에 붙는 질문 표기 절 (스펙 2026-12-03 §5.2) — 앞에 빈 줄(`\n\n`)을 포함하고 끝 줄바꿈은 없다.
 * 러너가 질문 보고에서 이 표기를 파싱해(`formExtract.ts`) 입력 폼을 만든다. env `INTERVIEW_FORM_ENABLED`가 켜진 끔 kickoff에만 붙고,
 * 켬 kickoff·모든 resume·QUESTION 세션에는 붙지 않는다(켬에는 따로 `FORM_GUIDE_SUPERPOWERS` — 스펙 2026-12-11). 본문은 측정 게이트(스펙 부록 B)에서 쓴 문구다 — 개수 한도(2~8개·최대 5개)는
 * `FORM_LIMITS`와 같은 값이라 한쪽을 바꾸면 다른 쪽도 고친다.
 */
export const FORM_GUIDE =
  '\n\n' +
  '[질문 표기]\n' +
  '질문은 아래 모양으로만 씁니다(번호 질문마다 입력 폼이 만들어집니다).\n' +
  '**1. 질문 문장** `단일`\n' +
  '- 선택지\n' +
  '- 선택지\n' +
  '**2. 질문 문장** `복수`\n' +
  '- 선택지\n' +
  '- 선택지\n' +
  '**3. 질문 문장** `서술`\n' +
  '- 유형 표지: `단일`(하나만 고름), `복수`(여러 개 고름), `서술`(선택지 없이 글로 답).\n' +
  '- 선택지는 `- ` 줄로 2~8개이고 `서술`에는 선택지 줄을 쓰지 않습니다. 질문은 최대 5개입니다.\n' +
  '- 질문 블록 앞뒤의 소개·맺음 글은 자유롭게 써도 됩니다.';

/**
 * 켬(superpowers) kickoff 끝(`processLine(true)` + `MOCKUP_GUIDE` 뒤)에 붙는 선택 질문 표기 안내 (스펙 2026-12-11 §5.2) — 앞에 빈 줄(`\n\n`)을
 * 포함하고 끝 줄바꿈은 없다. env `INTERVIEW_FORM_SUPERPOWERS_ENABLED`가 켜진 켬 kickoff에만 붙는다.
 * 간단 인터뷰의 `FORM_GUIDE`와 다른 점: brainstorming 스킬은 한 번에 한 질문씩, 이유를 알기 전에는 예시 답 없는 열린 질문을 하라고 하므로
 * **선택지를 제시하는 질문에만** 표기하게 하고(열린 질문·설계 승인 요청은 표기 없이), `서술` 표지와 "최대 5개"는 알리지 않는다.
 * 선택지 줄에는 짧은 이름만 — 렌더러가 평문만 그려 마크다운 강조가 별표로 보이고, 안마다 붙는 설명·장단점·추천은 라벨(200자)에 맞지 않는다.
 * 질문 문장을 물음표로 끝내게 하는 것은 handoff·near-miss 판정(`skillDispatch.asksUser`)이 이 턴을 묻는 턴으로 보게 하려는 것이다.
 * 마지막 불릿("질문을 늘리지 않습니다")은 측정 1차(스펙 §8 부록)에서 이 안내만 붙였을 때 모델이 직접 정해 알리던 세부 사항까지 선택 질문으로
 * 물어 계획까지 턴이 늘었기 때문에 넣었다 — 재안내에도 같은 문장이 있다. 2차는 이 문장과 함께 측정 대본도 바꿔서 문장만의 효과는 따로 재지 않았다.
 * 예시와 규칙 사이의 빈 줄은 규칙 불릿이 예시 질문의 선택지로 읽히지 않게 한다(안내문 자체를 `extractForm`이 1질문 폼으로 읽는 시험이 가드).
 */
export const FORM_GUIDE_SUPERPOWERS =
  '\n\n' +
  '[선택 질문 표기]\n' +
  '선택지를 제시하는 질문은 아래 모양으로 쓰면 사용자 화면에 클릭해서 고르는 폼이 만들어집니다.\n' +
  '**1. 어느 쪽으로 할까요?** `단일`\n' +
  '- A안 — 짧은 이름\n' +
  '- B안 — 짧은 이름\n' +
  '\n' +
  '- 유형 표지: `단일`(하나만 고름), `복수`(여러 개 고름). 질문 문장은 물음표로 끝냅니다.\n' +
  '- 선택지 줄은 2~8개이고 `- ` 뒤에 짧은 이름만 씁니다(마크다운 강조 없이). 각 안의 설명·장단점·추천은 질문 줄 위 본문에 씁니다.\n' +
  '- 한 번에 한 질문만 묻는 방식은 그대로입니다 — 표기한 질문은 메시지 끝에 하나만 두고 번호는 1입니다.\n' +
  '- 열린 질문(선택지 없이 생각을 묻는 질문)과 설계 승인 요청에는 이 표기를 쓰지 않고 평소처럼 씁니다.\n' +
  '- 이 표기 때문에 질문을 늘리지 않습니다 — 무엇을 물을지는 지금 기준 그대로입니다(답이 만들 것을 바꿀 때만 묻고, 나머지는 직접 정해 알립니다). ' +
  '물어야 할 선택 질문이 생겼을 때 모양만 이렇게 씁니다.';

/**
 * 켬 resume에서 답변 바로 앞(재기동이면 `MOCKUP_RESTART_NOTE` 뒤)에 붙는 선택 질문 표기 재안내 (스펙 2026-12-11 §5.2) — 끝에 빈 줄(`\n\n`)을
 * 포함한다. 켬은 질문이 여러 resume 턴에 걸쳐 나와 kickoff 안내만으로는 뒤 턴에서 표기를 놓치기 쉽고, 스위치를 켜기 전에 시작한 세션은
 * kickoff 안내를 받은 적이 없다 — 그래서 이 한 단락만으로 표기를 정의한다(헤더 예시는 한 줄 안에 있어 질문 헤더로 읽히지 않는다).
 */
export const FORM_RESUME_NOTE_SUPERPOWERS =
  '[선택 질문 표기] 선택지를 제시하는 질문이면 질문 줄을 `**1. 질문 문장?**` 뒤에 한 칸 띄고 `단일`(여러 개 고르면 `복수`) 표지를 ' +
  '백틱으로 감싸 붙인 모양으로 쓰고, 그 바로 아래에 `- 짧은 선택지 이름` 줄 2~8개를 마크다운 강조 없이 씁니다' +
  '(설명·장단점·추천은 질문 줄 위 본문에). 질문 문장은 물음표로 끝내고, 열린 질문·설계 승인 요청에는 이 표기를 쓰지 않습니다. ' +
  '이 표기 때문에 질문을 늘리지 않습니다(무엇을 물을지는 지금 기준 그대로).\n\n';

/**
 * 재기동 뒤 켬 resume에서 답변 바로 앞에 붙는 안내 — 끝에 빈 줄(`\n\n`)을 포함한다. API는 재기동으로 끊긴 턴이 올린 목업을 버린다
 * (`InterviewService.releaseForRestart` → `discardUnboundMockups`). 그런데 끊긴 턴의 `show_mockup` 결과("목업 N 게시됨")는 CLI 대화 기록에
 * 남을 수 있어, 에이전트가 버려진 번호를 질문·계획에서 가리키지 않게 한다.
 */
export const MOCKUP_RESTART_NOTE = '앞 시도에서 올린 목업은 버려졌습니다 — 필요하면 다시 올리세요.\n\n';

/**
 * 재기동 노트 문구의 앞부분 — `InterviewService.releaseForRestart`가 남기는 system 노트
 * `인터뷰 서비스가 다시 시작돼 이 단계를 다시 진행합니다.`와 맞춘다. Java 문구를 바꾸면 이 값도 같이 고친다.
 */
const RESTART_NOTE_PREFIX = '인터뷰 서비스가 다시 시작돼';

/**
 * 이 claim이 재기동으로 되돌린 턴을 다시 돌리는 것인가 — `turns`의 마지막 턴이 재기동 system 노트(`role === 'system'`이고
 * `content`가 RESTART_NOTE_PREFIX로 시작)일 때만 true. 배열이 아니거나 모양이 다르면 false(구버전·이상한 claim은 지금과 같다).
 */
export function resumedAfterRestart(turns: unknown): boolean {
  if (!Array.isArray(turns) || turns.length === 0) return false;
  const last: unknown = turns[turns.length - 1];
  if (!last || typeof last !== 'object') return false;
  const { role, content } = last as { role?: unknown; content?: unknown };
  return role === 'system' && typeof content === 'string' && content.startsWith(RESTART_NOTE_PREFIX);
}
