# 간단 인터뷰 입력 폼 (A2UI 형식) Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 간단 인터뷰(superpowers 끔)의 질문 턴에 클릭으로 답하는 폼을 붙인다. 모델은 정해진 글 표기로 질문하고, 인터뷰 서비스가 A2UI 1.0 `createSurface` 부분집합을 만들어 `interview_turn.surface`에 싣고, 프론트가 검증해 그린다.

**Architecture:** 러너가 질문 보고 직전에 `extractForm`으로 표지를 지우고 폼을 만든다 → API가 상한만 확인해 턴 행 JSONB에 저장하고 SSE·replay·스냅샷에 싣는다 → 프론트가 부분집합을 엄격 재검증해 말풍선 아래에 그리고, 제출은 라벨로 합친 글을 기존 `answer`로 보낸다.

**Tech Stack:** Java 21·Spring Boot·Hibernate(JSONB)·Flyway / Node·TypeScript·vitest(`netismaker-interview-service`) / Nuxt 3·Vue 3·Quasar·vitest(`frontend`)

**Spec:** `docs/superpowers/specs/2026-12-03-interview-a2ui-form-design.md` (PR #158). 이 계획은 그 문서의 § 번호를 가리킨다.

## Global Constraints

- 기본 **꺼짐**: 인터뷰 서비스 env `INTERVIEW_FORM_ENABLED=true`일 때만 동작. 켜짐 판정 = `formEnabled && 끔 인터뷰(superpowersOn(claim) === false) && INTERVIEW`(`runTurn`; QUESTION은 `runQuestionTurn`이라 해당 없음). 꺼짐이면 kickoff 프롬프트·SDK 옵션·`postQuestion` 바디(`surface` 키 생략)·API 응답(`surface` null이면 키 생략)이 지금과 바이트까지 같다.
- 마이그레이션 **V51**(구현 PR 병합 직전 `origin/main`의 최대 번호를 다시 확인). 컬럼 `com.interview_turn.surface JSONB NULL`, 기본값 없음.
- 부품은 `Column`·`Text`·`ChoicePicker`·`TextField`·`Button` 5개. 속성은 스펙 §7 "허용 속성 표" 그대로(표 밖 속성·`@checks`·`@accessibility`·`@metadata`·`@catalogId`·`@call`·템플릿 `children`·`functionCall` 액션·`TextField.variant: obscured` 거부). 문자열 칸은 리터럴만, `@path`는 입력 부품의 `value`에만.
- 한도(값 그대로): 러너 파서 — 질문 ≤ 5, 선택지 2~8, 선택지 라벨 ≤ 200자, 질문 문장 ≤ 300자. API·렌더러 공통 — JSON 직렬화 ≤ 16KB(UTF-8 바이트), 컴포넌트 ≤ 40, 깊이 ≤ 4(root = 0, 간선 수), 질문당 선택지 ≤ 12. 렌더러 문자열 칸 ≤ 500자(이 계획의 결정). 프론트 입력 서술 칸·추가 입력칸 각 2,000자. 서버 `answer`에는 상한을 새로 넣지 않는다.
- 바인딩 키 `^[A-Za-z][A-Za-z0-9_-]{0,31}$`, 포인터는 세그먼트 하나(`/q1`). 데이터 모델은 `Object.create(null)`/`Map`(`__proto__` 방어).
- 렌더: 텍스트 보간만(마크다운 해석 없음), `v-html`·이미지·외부 URL 금지. 클래스 이름에 Quasar 반응형 헬퍼 이름(`xs sm md lg xl`, `gt-*`, `lt-*`, `*-hide`) 금지. 프론트 코드는 작은따옴표·세미콜론 없음, 인터뷰 서비스는 세미콜론 있음.
- 폼은 `InterviewPanel`의 질문 세션(QUESTION)·열람 전용(`readonly`)·가장 최근 질문이 아닌 턴·`status !== 'AWAITING_INPUT'`(계획 고쳐 달라기 아님)에는 그리지 않는다. 파싱 실패는 폼만 없애고 글은 그대로 둔다.
- 배포 순서(만드는 쪽 마지막): API(V51) → 프론트 → 인터뷰 서비스. 워커(Java·Rust)는 바꾸지 않는다. 외부 서비스(Jev 등) 호출 없음.
- 시험 환경: 이 worktree의 `netismaker-interview-service/node_modules`·`frontend/node_modules`는 라이브 체크아웃으로 정션을 걸어 쓴다(정리할 때 정션부터 끊고 지운다). Testcontainers 시험은 이 PC에서 건너뛰고(CI가 돌림) Mockito 단위 시험만 돌린다. Gradle은 `--no-daemon`.
- 커밋: 한국어 conventional(`feat(interview): …`·`test(interview): …`), 끝 줄 `Co-Authored-By: Claude Sonnet 5.5 <noreply@anthropic.com>`. 작업마다 하나씩.

## Review Focus

1. 모델이 헤더 모양을 어긋나게 씀(`1. **질문** \`단일\``, 표지 오타 `\`단일선택\``, 번호 없음): 폼 없이 글만 나가고, **매칭 안 된 줄의 표지는 지우지 않는다**(Task 2).
2. 새 질문이 오거나 새로고침해도 이전 질문 폼의 값이 새 폼에 섞이지 않는다 — 값은 턴 seq별로 가진다(Task 6).
3. 제출 중 더블클릭은 한 번만 전송되고, 서버 409(이미 처리)면 알림 후 값이 남는다(Task 5·6).
4. 사용자가 서술 칸에 개행·`**`·`<script>`·이모지를 넣거나 2,000자를 붙여넣어도 합성 글에 평문 그대로 담기고 상한은 입력에서 막힌다(Task 4·5).
5. 선택지 라벨이 중복이거나 마크다운·HTML 문자를 담거나 200자를 넘는다: 파서는 중복·마크다운을 그대로 보존하고 200자 초과는 폼 포기, 렌더러는 평문으로 보인다(Task 2·5).

## File Structure

Java 경로의 `…`는 `src/main/java/com/hamonsoft/netismaker/`, 테스트의 `…`는 `src/test/java/com/hamonsoft/netismaker/`를 줄인 것이다.

| 파일 | 역할 | 작업 |
|---|---|---|
| `src/main/resources/db/migration/V51__interview_turn_surface.sql` | 컬럼 추가 | 1 |
| `src/main/java/.../service/TurnSurfaceGuard.java` | `surface` 상한 확인(순수) | 1 |
| `…/entity/InterviewTurn.java`, `dto/WorkerQuestionRequest.java`, `dto/QuestionEvent.java`, `dto/InterviewResponse.java`, `service/InterviewService.java`, `service/InterviewStreamService.java`, `controller/InterviewWorkerController.java` | 저장·노출 | 1 |
| `netismaker-interview-service/src/runner/formExtract.ts` | 표기 파싱·폼 생성(순수) | 2 |
| `…/src/config.ts`, `src/runner/interviewMode.ts`, `src/runner/interviewRunner.ts`, `src/types.ts`, `src/index.ts` | 스위치·프롬프트·러너 연결 | 3 |
| `frontend/composables/a2uiForm.ts` | 검증·값·합성(순수) | 4 |
| `frontend/components/chat/A2uiSurface.vue` | 렌더러 | 5 |
| `frontend/composables/useInterviewStream.ts`, `components/InterviewPanel.vue`, `components/inbox/InboxTaskPane.vue`, `pages/inbox.vue` | 연결·처리함 보존 | 6 |
| `CLAUDE.md` | 기능 요약 | 7 |

---

### Task 1: API — `interview_turn.surface` 저장·노출

**Files:**
- Create: `src/main/resources/db/migration/V51__interview_turn_surface.sql`, `src/main/java/com/hamonsoft/netismaker/service/TurnSurfaceGuard.java`
- Modify: `entity/InterviewTurn.java`, `dto/WorkerQuestionRequest.java`, `dto/QuestionEvent.java`, `dto/InterviewResponse.java`(`TurnView`), `service/InterviewService.java`(`recordQuestion`), `service/InterviewStreamService.java`(`pushQuestion`·`replayEvents`), `controller/InterviewWorkerController.java`(`question`)
- Test: `src/test/java/com/hamonsoft/netismaker/service/TurnSurfaceGuardTest.java`(신규), `dto/WorkerQuestionRequestJsonTest.java`, `service/InterviewServiceTest.java`, `service/InterviewStreamServiceTest.java`, `dto/InterviewResponseTest.java`(기존 파일에 추가), `…/InterviewTurnSurfaceMigrationTest.java`(Testcontainers — 기존 `RequestBoardDevMigrationTest`와 같은 구성)

**Interfaces:**
- Produces: `TurnSurfaceGuard.sanitize(Map<String,Object> raw): Map<String,Object>` — 캡 안이면 같은 맵, null·구조 불량·캡 초과·순환이면 null(경고 로그 한 줄).
- Produces: `WorkerQuestionRequest` 13번째 컴포넌트 `Map<String,Object> surface`(기존 10·11·12개 인자 생성자 유지). `InterviewTurn#getSurface(): Map<String,Object>`, `InterviewTurn#withSurface(Map<String,Object>): InterviewTurn`. `QuestionEvent(int seq, String content, Map<String,Object> surface)`(2인자 생성자 유지, `@JsonInclude(NON_NULL)`). `InterviewStreamService#pushQuestion(Long, int, String, Map<String,Object>)`(3인자는 위임). `InterviewResponse.TurnView` 8번째 컴포넌트 `Map<String,Object> surface`(기존 6·7인자 생성자 유지, null이면 JSON에서 키 생략).

- [ ] **Step 1: 실패하는 시험 — `TurnSurfaceGuardTest`**

```java
@Test void passes_a_valid_surface_unchanged()        // §5.4 골든(아래 Task 2)을 Map으로 → sanitize(m) == m
@Test void null_in_null_out()
@Test void rejects_over_16kb_utf8()                  // components에 긴 한글 라벨 → null
@Test void rejects_41_components()
@Test void rejects_depth_5()                          // root→a→b→c→d→e 체인
@Test void rejects_13_options_in_one_choice_picker()
@Test void rejects_cycle_and_missing_createSurface_components() // children 순환 / "createSurface" 없음 / components가 배열 아님 → null
```

- [ ] **Step 2: 실행해 실패 확인** — `./gradlew test --tests '*TurnSurfaceGuardTest' --no-daemon` → FAIL(클래스 없음)
- [ ] **Step 3: `TurnSurfaceGuard` 구현** — 정적 메서드 하나. 크기는 `ObjectMapper`로 직렬화한 UTF-8 바이트, 깊이는 `components`의 `children`(id 배열)·`child`(id)를 따라 root에서 걷고(방문 집합으로 순환 감지), `ChoicePicker.options` 길이를 센다. **의미 검증은 하지 않는다**(§6).
- [ ] **Step 4: 통과 확인** — 같은 명령 PASS
- [ ] **Step 5: 실패하는 시험 — 저장·노출**
  - `WorkerQuestionRequestJsonTest`: `surface` 객체가 바인딩된다 / `surface` 없는 보고는 null.
  - `InterviewServiceTest`: `recordQuestion`이 질문 세션이 아닌 `kind=question`에서 `surface`를 턴에 저장 / 캡 초과면 `surface`만 null이고 턴은 저장·세션은 `AWAITING_INPUT` / `kind=design`이거나 질문 세션이면 `surface` 무시.
  - `InterviewStreamServiceTest`: `pushQuestion(id, 2, "q", surface)` 페이로드에 `surface` 키 / null이면 키 없음(`{"seq":2,"content":"q"}` 그대로) / `replayEvents`가 `surface` 있는 질문 턴에 키를 싣고 없는 턴·note는 그대로.
  - `InterviewResponseTest`: `TurnView`가 `surface`를 싣고 6인자 생성자는 null.
  - `InterviewTurnSurfaceMigrationTest`: V51 적용 뒤 컬럼이 있고 null 허용이며 JSON 왕복(저장→조회 `Map` 동일).
- [ ] **Step 6: 실행해 실패 확인** — `./gradlew test --tests '*WorkerQuestionRequestJsonTest' --tests '*InterviewServiceTest' --tests '*InterviewStreamServiceTest' --tests '*InterviewResponseTest' --no-daemon` → FAIL
- [ ] **Step 7: 구현** — ① V51 SQL(한 줄 `ALTER TABLE com.interview_turn ADD COLUMN surface JSONB NULL`, 맨 위 주석에 스펙 날짜) ② `InterviewTurn.surface`: `@JdbcTypeCode(SqlTypes.JSON) @Column(name = "surface", columnDefinition = "jsonb")` `Map<String,Object>`(`InterviewSession.mcpsExtra` 선례) ③ `recordQuestion`이 `!s.isQuestion() && "question".equals(kind)`일 때만 `TurnSurfaceGuard.sanitize(req.surface())`를 `appendTurn(...).withSurface(...)`로 저장 ④ `QuestionEvent`·`TurnView`·`replayEvents`·`pushQuestion`에 칸 추가(null이면 키 생략) ⑤ `InterviewWorkerController.question`이 `pushQuestion(id, seq, content, turn.getSurface())` 호출.
- [ ] **Step 8: 통과 확인** — Step 6 명령 PASS (Testcontainers 시험은 이 PC에서 건너뜀 — CI)
- [ ] **Step 9: Commit** — `git add` 위 파일들 → `feat(interview): 질문 턴 surface 칸(V51)을 저장하고 SSE·스냅샷에 싣는다`

### Task 2: 인터뷰 서비스 — `extractForm`·`buildSurface`

**Files:**
- Create: `netismaker-interview-service/src/runner/formExtract.ts`, `netismaker-interview-service/test/formExtract.test.ts`

**Interfaces:**
- Produces:
```ts
export const FORM_LIMITS = { maxQuestions: 5, minOptions: 2, maxOptions: 8, maxLabel: 200, maxText: 300 } as const;
export type FormKind = '단일' | '복수' | '서술';
export interface FormQuestion { n: number; text: string; kind: FormKind; options: string[] }
export interface A2uiSurfaceMessage { version: '1.0'; createSurface: { surfaceId: string; catalogId: string; components: Array<Record<string, unknown>>; dataModel: Record<string, unknown> } }
export interface ExtractedForm { content: string; surface: A2uiSurfaceMessage | null; reason: string | null; questions: number }
export function extractForm(text: string): ExtractedForm;
export function buildSurface(qs: FormQuestion[]): A2uiSurfaceMessage;
```

- [ ] **Step 0: 환경** — `New-Item -ItemType Junction -Path netismaker-interview-service\node_modules -Target C:\Users\mic\NetisMaker\commanCenter\netismaker-interview-service\node_modules`(이미 있으면 건너뜀)
- [ ] **Step 1: 실패하는 시험 (`test/formExtract.test.ts`)** — 입력 `INPUT = '소개 문장.\n\n**1. 인증 방식은?** \`단일\`\n- 세션\n- JWT\n\n**2. 그 밖에 알아야 할 점** \`서술\`\n\n맺음.'`:
  - `extractForm(INPUT).content`가 INPUT에서 두 표지(` \`단일\``·` \`서술\``)만 뺀 문자열과 같다.
  - `extractForm(INPUT).surface`가 아래 **골든**과 `toEqual`(이 객체는 프론트 Task 4의 `FORM_SURFACE_GOLDEN` 픽스처로 그대로 복사된다):
```ts
{ version: '1.0', createSurface: { surfaceId: 'form', catalogId: 'https://a2ui.org/specification/v1_0/catalogs/basic/catalog.json',
  components: [
    { id: 'root', component: 'Column', children: ['q1', 'q2', 'extra', 'submit'] },
    { id: 'q1', component: 'ChoicePicker', label: '1. 인증 방식은?', variant: 'mutuallyExclusive', options: [{ label: '세션', value: '1' }, { label: 'JWT', value: '2' }], value: { '@path': '/q1' } },
    { id: 'q2', component: 'TextField', label: '2. 그 밖에 알아야 할 점', variant: 'longText', value: { '@path': '/q2' } },
    { id: 'extra', component: 'TextField', label: '추가로 알려줄 것 (선택)', variant: 'longText', value: { '@path': '/extra' } },
    { id: 'submit', component: 'Button', child: 'submit-label', variant: 'primary', action: { event: { name: 'submit', context: { q1: { '@path': '/q1' }, q2: { '@path': '/q2' }, extra: { '@path': '/extra' } } } } },
    { id: 'submit-label', component: 'Text', text: '답변 보내기' } ],
  dataModel: { q1: [], q2: '', extra: '' } } }
```
  - `복수` → `variant: 'multipleSelection'`. 선택지 `value`는 질문 안 순번 문자열.
  - 거부(`surface === null`, `reason`에 해당 문구 포함, `questions`는 센 헤더 수) — `it.each`: 단일 선택지 1개 / 9개, 번호가 1부터 이어지지 않음(1,3), 질문 6개, 선택지 라벨 201자, 질문 문장 301자, **헤더와 첫 불릿 사이 빈 줄**(선택지 0개로 거부).
  - `서술` 아래 불릿은 무시되고 폼은 성공하며 그 TextField에 `options`가 없다. 그 불릿 줄은 `content`에 남는다.
  - 코드 펜스 안·`>` 인용 안의 헤더는 무시(헤더 0개 → `reason: '질문 헤더 없음'`, `content === 입력`).
  - 헤더가 없으면 `surface: null`, `content === 입력`. 거부된 경우에도 **매칭된 헤더의 표지는 지운다**.
  - **(Review Focus 1)** `1. **질문** \`단일\`` / `**1. 질문** \`단일선택\`` / 번호 없는 `**질문** \`단일\``은 헤더로 보지 않아 폼이 없고 `content === 입력`(표지 그대로).
  - **(Review Focus 5)** 같은 라벨 두 선택지 → 둘 다 보존, `value`는 `'1'`·`'2'`. 라벨 `**굵게** <b>x</b>`는 그대로 보존.
  - `\r\n` 입력에서도 같은 결과(표지 제거 후 줄 끝 `\r`은 입력대로 유지).
- [ ] **Step 2: 실행해 실패 확인** — `cd netismaker-interview-service; npx vitest run test/formExtract.test.ts` → FAIL
- [ ] **Step 3: 구현** — 스펙 §5.3 규칙 그대로. 헤더 정규식 `^\s*\*\*(\d+)\.\s+(.+?)\*\*\s*\`(단일|복수|서술)\`\s*$`, 선택지는 열 0의 `^-\s+(.+?)\s*$`, 헤더 다음 연속 줄만(빈 줄·다른 줄이 목록을 끝냄), 펜스(```)·`>` 줄 무시, 표지는 매칭된 헤더 줄 끝에서만 제거, 한도 위반은 폼 전체 포기(`reason`은 한국어 한 줄), `서술`의 불릿은 버린다. `buildSurface`는 위 골든 모양(id는 `q{n}`·`extra`·`submit`·`submit-label`).
- [ ] **Step 4: 통과 확인** — 같은 명령 PASS, 이어서 `npx tsc --noEmit`
- [ ] **Step 5: Commit** — `feat(interview): 질문 표기를 A2UI 폼으로 바꾸는 extractForm`

### Task 3: 인터뷰 서비스 — 스위치·프롬프트·러너 연결

**Files:**
- Modify: `src/config.ts`, `src/runner/interviewMode.ts`, `src/runner/interviewRunner.ts`(`RunnerDeps`·`promptFor`·`runTurn` 823행 부근), `src/types.ts`(`WorkerQuestionRequest`), `src/index.ts`
- Test: `test/config.test.ts`, `test/interviewMode.test.ts`, `test/interviewRunner.test.ts`

**Interfaces:**
- Consumes: Task 2 `extractForm`·`ExtractedForm`.
- Produces: `Config.formEnabled: boolean`; `RunnerDeps.formEnabled?: boolean`, `RunnerDeps.extractForm?: (text: string) => ExtractedForm`; `FORM_GUIDE: string`(`interviewMode.ts`); `promptFor`의 `prefixes.kickoffTail?: string`; `WorkerQuestionRequest.surface?: unknown`.

- [ ] **Step 1: 실패하는 시험**
  - `config.test.ts`: `INTERVIEW_FORM_ENABLED` 없음→`false`, `'true'`·`'TRUE'`→`true`, `'false'`·`'1'`·`''`→`false`.
  - `interviewMode.test.ts`: `FORM_GUIDE`가 `'\n\n[질문 표기]\n'`로 시작하고 `` `단일` ``·`` `복수` ``·`` `서술` ``과 `**1. 질문 문장**`을 담고 줄바꿈으로 끝나지 않는다.
  - `interviewRunner.test.ts`의 `describe('간단 인터뷰 턴 흐름 …')` 안에 `describe('입력 폼 (스펙 2026-12-03)')` — 기존 `runOne`·`said`·`capturingEach`·`OFF`·`freshClaim`·`resumeClaim` 재사용, `FORM_TEXT = '**1. 인증은?** \`단일\`\n- 세션\n- JWT'`:
    - 켬 상태(`{ formEnabled: true }`, `{ ...freshClaim, ...OFF }`): `prompts[0] === (formEnabled 끈 같은 claim의 prompts[0]) + FORM_GUIDE`.
    - `formEnabled` 미지정·false: 프롬프트가 FORM_GUIDE를 안 담고, `postQuestion` 인자는 `content === 원문`(표지 그대로)이며 `'surface' in body`가 false.
    - superpowers 켬 claim(`superpowersEnabled` true/undefined) + `formEnabled: true`: 가이드·surface 없음, `content === 원문`.
    - 끔 resume 턴 + `formEnabled: true`: 프롬프트는 가이드 없음(`SIMPLE_RESUME_PREFIX + 답변`), 질문 보고는 표지 제거 + `surface` 있음(§7 kickoff·resume 무관).
    - 계획 턴(`PLAN_TEXT`): `postPlan` 호출·`postQuestion` 없음.
    - 재요청 패스: 첫 응답 `DRAFT_TEXT`(near-miss) → 재요청 응답 `FORM_TEXT`일 때 `postQuestion`의 `content`·`surface`는 재요청 텍스트에서 나온다.
    - `extractForm` 주입이 던지면 `postQuestion`은 원문 `content`·`surface` 없음이고 `client.fail`은 호출되지 않는다.
- [ ] **Step 2: 실행해 실패 확인** — `npx vitest run test/config.test.ts test/interviewMode.test.ts test/interviewRunner.test.ts` → 신규만 FAIL
- [ ] **Step 3: 구현**
  - `config.ts`: `formEnabled: env.INTERVIEW_FORM_ENABLED?.trim().toLowerCase() === 'true'`. `index.ts`: `RunnerDeps.formEnabled`로 전달.
  - `interviewMode.ts`: `export const FORM_GUIDE` — 앞에 빈 줄(`\n\n`)·끝 줄바꿈 없음(`MOCKUP_GUIDE` 규칙). **본문은 시험(2026-12-03, 스펙 부록 B)에서 쓴 문구 그대로**: `[질문 표기]` / `질문은 아래 모양으로만 씁니다(번호 질문마다 입력 폼이 만들어집니다).` / 헤더·불릿 예시 세 개(`**1. 질문 문장** \`단일\``+`- 선택지` 둘, `**2. …** \`복수\``+선택지 둘, `**3. 질문 문장** \`서술\``) / `- 유형 표지: \`단일\`(하나만 고름), \`복수\`(여러 개 고름), \`서술\`(선택지 없이 글로 답).` / `- 선택지는 \`- \` 줄로 2~8개이고 \`서술\`에는 선택지 줄을 쓰지 않습니다. 질문은 최대 5개입니다.` / `- 질문 블록 앞뒤의 소개·맺음 글은 자유롭게 써도 됩니다.`
  - `promptFor`: `prefixes`에 `kickoffTail?: string`을 더하고 kickoff 끝(`processLine(...) + (superpowers ? MOCKUP_GUIDE : '')`) 뒤에 붙인다. 꺼짐(`kickoffTail` 없음)이면 바이트 동일.
  - `runTurn`: `const formOn = this.deps.formEnabled === true && !on;` kickoff 호출에 `kickoffTail: formOn ? FORM_GUIDE : ''`. `postQuestion` 직전(`harvested.ok` 분기 뒤)에서 `formOn`이면 `(this.deps.extractForm ?? extractForm)(assistantText)`를 try/catch로 부르고 `content`는 결과의 `content`, `surface`는 있을 때만 키를 싣는다. 실패는 `console.warn('[runner] 폼 추출 실패: session=… — …')` 후 원문. 성공·없음·규칙 위반은 `console.log('[runner] 폼 추출: …')` 한 줄. `types.ts`: `surface?: unknown`.
- [ ] **Step 4: 통과 확인** — 같은 명령 PASS, `npx vitest run`(전체) PASS, `npx tsc --noEmit`
- [ ] **Step 5: Commit** — `feat(interview): 간단 인터뷰 질문 보고에 입력 폼을 싣는다(INTERVIEW_FORM_ENABLED)`

### Task 4: 프론트 — `a2uiForm` 검증·값·합성

**Files:**
- Create: `frontend/composables/a2uiForm.ts`, `frontend/composables/a2uiForm.spec.ts`, `frontend/test/fixtures/formSurface.ts`(`FORM_SURFACE_GOLDEN` — Task 2 골든을 복사. `composables/`에 두지 않는다: Nuxt가 자동 import한다)

**Interfaces:**
- Produces:
```ts
export const FORM_TEXT_MAX = 2000
export const EXTRA_FIELD_ID = 'extra'
export type FormValues = Record<string, string | string[]>
export type FormNode =
  | { type: 'column'; id: string; children: FormNode[] }
  | { type: 'text'; id: string; text: string; caption: boolean }
  | { type: 'choice'; id: string; key: string; label: string; multiple: boolean; options: Array<{ label: string; value: string }> }
  | { type: 'field'; id: string; key: string; label: string; multiline: boolean; numeric: boolean; placeholder: string }
  | { type: 'button'; id: string; label: string; primary: boolean }
export interface ParsedSurface { root: FormNode }
export function parseSurface(raw: unknown): ParsedSurface | null   // 엄격, 하나라도 어긋나면 null
export function newValues(p: ParsedSurface): FormValues            // Object.create(null) 기반, choice→[], field→''
export function isFormEmpty(p: ParsedSurface, v: FormValues): boolean   // 모든 입력(질문·추가칸)이 비었을 때 true
export function composeAnswer(p: ParsedSurface, v: FormValues): string
```
- 합성 규칙: 트리를 위에서 아래로 훑어 입력 부품마다 한 줄 `{label} → {답}`. 선택은 고른 라벨을 **선택지 순서대로** ` / `로 잇고 없으면 `(선택 안 함)`. 서술은 앞뒤 공백을 뺀 글, 비면 `(답 없음)`. `id === EXTRA_FIELD_ID`인 칸은 비면 줄을 빼고, 줄 머리말은 고정 `추가로 알려줄 것`. 줄은 `\n`으로 잇는다.

- 검증 결정(이 계획): 도달 가능성은 `children`과 `Button.child`를 모두 따라 판정하고(그래서 `submit-label`은 root에서 닿는다), 제출 `Button`은 정확히 하나여야 한다.

- [ ] **Step 0: 환경** — `frontend/node_modules` 정션(Task 2 Step 0와 같은 방식)
- [ ] **Step 1: 실패하는 시험 (`a2uiForm.spec.ts`)**
  - `parses the service golden`: `parseSurface(FORM_SURFACE_GOLDEN)`이 root column 아래 choice(`multiple:false`, 옵션 2)·field×2·button(`primary:true`, label `답변 보내기`)을 돌려준다. 메시지가 배열(한 요소)로 와도 받지는 **않는다**(null).
  - 거부 `it.each`(모두 `parseSurface(...) === null`): `version`이 `'1.0'` 아님 / `createSurface`에 모르는 키(`sendDataModel`·`metadata`) / 허용 밖 부품(`Image`·`CheckBox`) / 표 밖 속성(`foo`) / `@checks`·`@accessibility` / 템플릿 `children`(객체) / `action.functionCall` / `variant: 'obscured'` / 문자열 칸이 `{'@path':…}` 객체 / `ChoicePicker.value`가 배열 리터럴 / `value` 키가 `/a/b`·`/1x`·`/q 1`·33자 / `/__proto__` / dataModel에 `__proto__` 키 / id 중복 / `root` 없음 / root가 Column 아님 / 없는 id 참조 / 순환 / root에서 닿지 않는 컴포넌트 / 깊이 5 / 컴포넌트 41개 / 선택지 13개 / 직렬화 16KB 초과 / 문자열 칸 501자 / Button 0개·2개.
  - 받는 것: 표의 "받되 무시" 속성(`weight`·`justify`·`align`·`displayStyle`)은 통과.
  - `newValues`: choice는 `[]`, field는 `''`, 결과 객체의 프로토타입이 null.
  - `isFormEmpty`: 모두 비면 true / 추가칸만 채워도 false / 공백만 있는 서술은 비어 있음.
  - `composeAnswer` — 골든에 `{ q1: ['2'], q2: '', extra: '하나 더' }` → `'1. 인증 방식은? → JWT\n2. 그 밖에 알아야 할 점 → (답 없음)\n추가로 알려줄 것 → 하나 더'`; 추가칸이 비면 마지막 줄이 없다; 선택 안 함 → `(선택 안 함)`; 복수는 옵션 순서대로 ` / `.
  - **(Review Focus 4)** 서술 값에 `'줄1\n**굵게** <script>alert(1)</script> 😀'` → 합성 글에 그대로(개행 포함, 이스케이프·절단 없음).
  - **(Review Focus 5)** 같은 라벨 두 선택지를 둘 다 고르면 그 라벨이 두 번 나온다.
- [ ] **Step 2: 실행해 실패 확인** — `cd frontend; npx vitest run composables/a2uiForm.spec.ts` → FAIL
- [ ] **Step 3: 구현** — 스펙 §7 허용 속성 표를 `ALLOWED_PROPS` 상수로 그대로 옮겨(부품별 필수·해석·무시 집합 + enum) 검증하고, 구조 검사(id 유일·root Column·존재·순환·도달 가능·깊이·개수·크기(`TextEncoder` 바이트)·키 정규식·세그먼트 하나)는 모두 통과해야 트리를 만든다. 문자열 칸은 리터럴 문자열·500자 이하만. 합성은 위 규칙.
- [ ] **Step 4: 통과 확인** — 같은 명령 PASS
- [ ] **Step 5: Commit** — `feat(interview): A2UI 폼 부분집합 검증·합성(a2uiForm)`

### Task 5: 프론트 — `A2uiSurface.vue` 렌더러

**Files:**
- Create: `frontend/components/chat/A2uiSurface.vue`, `frontend/components/chat/A2uiSurface.spec.ts`

**Interfaces:**
- Consumes: Task 4 `ParsedSurface`·`FormNode`·`FormValues`·`isFormEmpty`·`FORM_TEXT_MAX`.
- Produces: props `{ surface: ParsedSurface; modelValue: FormValues; disabled: boolean; sending: boolean }`, emits `update:modelValue(v: FormValues)`·`submit()`. `data-test`: `a2ui-form`(루트), `form-submit`, `form-empty-hint`, `form-choice-{id}`, `form-field-{id}`.

- [ ] **Step 1: 실패하는 시험** — `SessionSuggestCard.spec.ts`와 같은 `mount` 방식, 골든에서 `parseSurface`한 결과 사용:
  - 라벨·선택지·텍스트가 **평문**: 라벨 `<b>x</b>`가 글자 그대로 보이고 `find('b')`는 없다.
  - 단일 선택지를 누르면 `update:modelValue`가 `{ …, q1: ['2'] }`를 내고 다른 키는 유지, 복수는 토글, 서술 입력은 문자열 갱신, 입력은 `FORM_TEXT_MAX`로 `maxlength`가 걸린다.
  - 제출: 값이 모두 비면 `submit`을 내지 않고 `form-empty-hint`가 보인다 / 값이 있으면 `submit` 한 번.
  - **(Review Focus 3)** `sending=true`면 버튼을 두 번 눌러도 `submit` 0회(부모가 이미 전송 중) / `disabled=true`면 입력과 버튼이 동작하지 않는다.
  - 렌더된 요소의 class에 `xs|sm|md|lg|xl`·`gt-*`·`lt-*`·`*-hide`가 없다.
- [ ] **Step 2: 실행해 실패 확인** — `npx vitest run components/chat/A2uiSurface.spec.ts` → FAIL
- [ ] **Step 3: 구현** — `FormNode` 트리를 재귀로 그리는 `<script setup lang="ts">`(defineProps 타입은 파일 안에 둔다 — `.nuxt` 없이 vitest가 도는 규칙). column=세로 flex, choice 단일=`q-option-group type="radio"`·복수=`type="checkbox"`(값은 option `value` 배열), field=`q-input`(`multiline`이면 `type="textarea"`, `numeric`이면 `type="number"`, `maxlength`), button=`q-btn no-caps`(`primary`면 `color="primary"`), 텍스트는 `{{ }}` 보간만. 모바일에서 한 줄 컬럼·터치하기 쉬운 크기. 비었을 때 버튼은 막지 않고 클릭 시 안내를 보인다.
- [ ] **Step 4: 통과 확인** — 같은 명령 PASS
- [ ] **Step 5: Commit** — `feat(interview): A2UI 폼 렌더러(A2uiSurface)`

### Task 6: 프론트 — 스트림·패널 연결과 처리함 보존

**Files:**
- Modify: `frontend/composables/useInterviewStream.ts`, `frontend/components/InterviewPanel.vue`, `frontend/components/inbox/InboxTaskPane.vue`, `frontend/pages/inbox.vue`
- Test: `frontend/composables/useInterviewStream.spec.ts`, `frontend/components/InterviewPanel.spec.ts`, `frontend/test/inbox-pane-bodies.spec.ts`(기존 파일에 추가)

**Interfaces:**
- Consumes: Task 4 `parseSurface`·`composeAnswer`·`newValues`·`FormValues`, Task 5 `A2uiSurface`.
- Produces: `Turn.surface?: unknown`(`question` 이벤트·`hydrate`가 채움, 없으면 키 생략); `InterviewPanel` props `formDraft?: Record<number, FormValues>`(턴 seq → 값)·emit `update:formDraft(value: Record<number, FormValues>)`(`draft`/`update:draft`와 같은 규칙 — 주면 마운트 때 채우고 바뀔 때마다 알림, 안 주면 내부만); `InboxTaskPane` prop `formDrafts: Map<number, Record<number, FormValues>>`(세션 id별).

- [ ] **Step 1: 실패하는 시험**
  - `useInterviewStream.spec.ts`: `question` 이벤트가 `surface`를 싣고 오면 `turns[].surface`에 들어간다 / 없으면 `'surface' in turn`이 false / 같은 seq 재생이 중복을 만들지 않는다 / `hydrate`의 턴 `surface`가 반영된다.
  - `InterviewPanel.spec.ts`(`mountPanel`·`FakeEventSource`·`useApiMock` 재사용; 질문은 `emit('question', { seq: 3, content: '…', surface: GOLDEN })`):
    - 폼이 보인다(`[data-test="a2ui-form"]`): INTERVIEW + 가장 최근 질문 + 입력 가능.
    - 폼이 **없다**: `readonly: true` / `kind: 'QUESTION'` / 더 새로운 질문이 온 뒤의 옛 턴 / 상태 `QUEUED` / 유효하지 않은 `surface`(허용 밖 부품) — 마지막 경우에도 질문 글은 그대로 보인다.
    - 제출: 선택·입력 후 `form-submit` 클릭 → `useApiMock`이 `('/api/interviews/5/answer', { method: 'POST', body: { answer: '<합성 글>', replyToSeq: 3 } })`로 불리고 입력창(`textarea`)의 쓰던 글은 그대로다.
    - **(Review Focus 2)** 새 질문(seq 5, 다른 `surface`)이 오면 그 폼은 비어 있고, 이전 폼 값이 섞이지 않는다.
    - **(Review Focus 3)** 제출 요청이 진행 중일 때 같은 버튼을 다시 눌러도 요청은 한 번이고, 409 응답이면 값이 남는다.
    - `formDraft` 왕복: prop으로 준 값이 폼에 채워지고, 편집이 `update:formDraft`로 `{ 3: … }` 전체를 알린다. prop을 안 주면 emit이 없다.
  - `inbox-pane-bodies.spec.ts`: `InboxTaskPane`가 `InterviewPanel`에 `formDraft`(세션 id의 저장값)를 넘기고 `update:formDraft`를 `formDrafts`에 저장한다 / 값이 모두 비면 항목을 지운다(`answerDrafts` 규칙) / 작업을 바꿨다 돌아오면 값이 복원된다.
- [ ] **Step 2: 실행해 실패 확인** — `npx vitest run composables/useInterviewStream.spec.ts components/InterviewPanel.spec.ts test/inbox-pane-bodies.spec.ts` → 신규만 FAIL
- [ ] **Step 3: 구현**
  - `useInterviewStream.ts`: `Turn`·`InterviewSnapshot.turns[]`에 `surface?: unknown`; `onQuestion`이 `data.surface`가 있을 때만 키를 싣고, `hydrate`의 assistant question 분기도 같다.
  - `InterviewPanel.vue`: 턴별로 `parseSurface(t.surface)`를 한 번만 계산하는 `computed` 맵; `formFor(seq): ParsedSurface | null` = INTERVIEW(`!isQuestion`) && `!props.readonly` && `status === 'AWAITING_INPUT'` && `seq === lastQuestionSeq` && 파싱 성공. `hasFooter`가 `formFor`도 보고, footer 슬롯에 `<A2uiSurface v-if="formFor(t.seq)" … :sending="sending" :disabled="false" v-model="…" @submit="onFormSubmit(t.seq)" />`. `onFormSubmit(seq)`는 `sendAnswer({ text: composeAnswer(parsed, values) })` — 성공 시 그 seq의 값을 비우고 알린다. 값은 `reactive<Record<number, FormValues>>`(초기값 `props.formDraft`), 바뀔 때 `update:formDraft`(prop을 준 경우만).
  - `pages/inbox.vue`: `const formDrafts = reactive(new Map<number, Record<number, FormValues>>())`를 `answerDrafts`와 같은 방식으로 `InboxTaskPane`에 내려준다. `InboxTaskPane.vue`: `formDraftOf(id)`·`saveFormDraft(id, v)`(비면 삭제)로 `InterviewPanel`의 `:form-draft`·`@update:form-draft`에 연결(읽기를 추적하지 않는 `toRaw` 방식은 `draftOf`와 같다).
- [ ] **Step 4: 통과 확인** — 같은 명령 PASS, `npx vitest run`(전체) PASS
- [ ] **Step 5: Commit** — `feat(interview): 질문 턴 폼을 패널에 연결하고 처리함에서 값을 보존한다`

### Task 7: 문서·전체 검증

**Files:**
- Modify: `CLAUDE.md`(핵심 설계 제약에 "간단 인터뷰 입력 폼" 절 — `질문 세션 대화 중 제안` 절과 같은 모양: 요약·스위치 `INTERVIEW_FORM_ENABLED`·배포 순서·끄기·V51·한도·"모델은 JSON을 쓰지 않는다"; "자주 보는 코드" 표에 한 줄), 스펙 `docs/superpowers/specs/2026-12-03-interview-a2ui-form-design.md`의 상태 줄을 "구현됨"으로
- 점검: `frontend/scripts/hydration-smoke.mjs`

- [ ] **Step 1: 하이드레이션 스모크 점검** — 스크립트에 INTERVIEW 패널을 그리는 경로가 있는지 본다(`/api/interviews/{id}` 스냅샷 목). **있으면** 그 목의 질문 턴 하나에 `surface`(Task 4 골든)를 넣는다. **없으면** 새 경로를 만들지 않고 이 단계는 "해당 없음"으로 CLAUDE.md 절에 한 줄 적는다.
- [ ] **Step 2: 전체 시험** — `./gradlew test --no-daemon`(Testcontainers 제외 단위 시험 전체) / `cd netismaker-interview-service; npx vitest run; npx tsc --noEmit` / `cd frontend; npx vitest run; npm run lint` → 모두 통과, lint 경고는 늘지 않는다(기준선 오류 0)
- [ ] **Step 3: 프론트 빌드·스모크**(Step 1에서 목을 바꿨을 때만) — `cd frontend; npm run build; npm run test:hydration` → 하이드레이션 경고·예외 0
- [ ] **Step 4: 문서** — CLAUDE.md 절·표 한 줄 추가, 스펙 상태 줄 갱신
- [ ] **Step 5: 배포 뒤 수동 확인 절차를 CLAUDE.md 절에 적는다**(실행은 운영자): ① API·프론트 반영 후 인터뷰 서비스 env `INTERVIEW_FORM_ENABLED=true` → 인터뷰 서비스 재기동 ② 간단 인터뷰 작업 한 건에서 폼이 보이고 클릭 답변이 글 턴으로 쌓이는지 ③ `SELECT count(*) FILTER (WHERE surface IS NOT NULL), count(*) FROM com.interview_turn WHERE kind = 'question'`로 사용 비율
- [ ] **Step 6: Commit** — `docs(interview): 입력 폼 CLAUDE.md 절과 스펙 상태 갱신`
