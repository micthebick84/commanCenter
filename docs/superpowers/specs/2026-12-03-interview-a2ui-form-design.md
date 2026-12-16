# 간단 인터뷰 입력 폼 (A2UI 형식) 설계

- 날짜: 2026-12-03
- 상태: 구현됨 — 브랜치 `feature/interview-a2ui-form`에서 구현을 마쳤고 아직 병합·배포 전이다(기본 꺼짐 — §8). §10의 측정 게이트는 2026-12-03에 통과했다(부록 B)
- 범위: 인터뷰 서비스(Node) + 백엔드(Java, `api` 프로파일) + 프론트엔드(Nuxt). 워커(Java·Rust)는 바꾸지 않는다
- 선행 스펙: `2026-11-03-interview-superpowers-toggle-design.md`(간단 인터뷰 — 이 기능이 붙는 곳), `2026-11-03-interview-mockups-design.md`(에이전트가 만든 화면을 말풍선에 묶는 선례), `2026-11-22-question-session-suggest-design.md`(대화 중 카드·"제안만 하고 사용자가 확인" 선례)
- 외부 근거: A2UI 1.0 사양·스키마(a2ui.org, 2026-12-03 확인)

## 1. 목적

간단 인터뷰(superpowers 끔)는 계획을 쓰기 전에 꼭 사람이 정해야 하는 것만 **번호를 붙여 한 메시지에 모아 한 번** 묻는다. 지금 관리자는 그 답을 "1번은 JWT, 2번은 …"처럼 **입력창에 글로** 써야 한다. 번호를 잘못 매기거나 선택지를 다시 옮겨 적는 수고가 있고, 에이전트도 글을 해석해야 한다.

이 기능은 그 질문 아래에 **선택지와 입력칸이 있는 폼**을 붙여 관리자가 클릭으로 답하게 한다. 폼은 글 질문을 대신하지 않는다 — 입력 방법을 하나 더 주는 것이다. 폼으로 보낸 답은 평소 답변과 똑같이 **글**로 서버에 간다.

폼의 저장·렌더 형식으로 **A2UI 1.0 `createSurface` 메시지의 부분집합**을 쓴다. 에이전트가 화면을 "코드가 아니라 데이터(허용된 부품의 조합)"로 설명하고, 앱이 자기 부품으로 그리는 구조다. 외부 A2UI 에이전트나 클라이언트와 연동하는 것은 이번 목표가 아니다. 이 형식을 쓰는 이유는 (1) 부품·값 바인딩·액션의 모양을 새로 설계하지 않아도 되고, (2) 사양의 공식 도구로 미리 볼 수 있고, (3) 나중에 다른 종류의 카드를 같은 렌더러로 그릴 길이 열리기 때문이다.

## 2. 목표 · 비목표 · 반목표

**목표**
- 간단 인터뷰의 질문 턴에 번호 질문과 선택지가 있으면, 그 말풍선 아래에 클릭으로 답하는 폼이 나온다.
- 폼 제출 = 기존 `POST /api/interviews/{id}/answer`(글)이다. 서버의 답변 경로·상태 전이·권한은 그대로다.
- 글 질문은 언제나 본문에 있다. 폼이 없거나 깨지거나 꺼져 있어도 지금과 똑같이 글로 답할 수 있다.
- **모델은 A2UI JSON을 쓰지 않는다.** 모델은 정해진 표기로 질문을 쓰고, 러너(인터뷰 서비스)가 폼을 만든다(비용 때문 — §3 시험 결과).
- 기능이 꺼져 있으면 프롬프트·SDK 옵션·보고 바디·API 응답이 지금과 바이트까지 같다.

**비목표 (이번 범위 밖)**
- 켬(brainstorming) 인터뷰, 질문 세션(QUESTION), 계획 고쳐 달라기, 구현·디자인·배포·종료 단계의 폼. (켬 인터뷰는 2026-12-11에 별도 스위치로 붙였다 — `2026-12-11-interview-form-superpowers-design.md`.)
- 폼 값을 구조화된 필드로 서버·에이전트에 보내는 것(`AnswerRequest` 변경). 이번에는 글로 합쳐 보낸다.
- A2UI 전체 프로토콜: 양방향 함수 호출, `updateComponents`·`updateDataModel` 스트리밍, 한 화면에 여러 surface, 템플릿 children, `@checks`·`@call`·`formatString`.
- 외부 A2UI 에이전트·클라이언트 연동, A2A·AG-UI 등 전송 계층.
- Jev(TypeSafe) 등 외부 판정 서비스 사용 — 사용자 결정(2026-12-03). 질문 내용이 밖으로 나가는 경로는 만들지 않는다.

**반목표 (만들면 실패)**
- 폼 때문에 글 질문이 사라지거나 비는 것.
- 폼 추출·검증·저장의 실패가 **질문 보고 실패**나 **턴 실패**로 번지는 것. 폼은 덤이고 질문 턴이 먼저다.
- 에이전트가 쓴 글이 렌더러를 거쳐 외부 요청·스크립트 실행 채널이 되는 것.
- 폼 때문에 간단 인터뷰 질문 턴의 비용·지연이 눈에 띄게 늘어나는 것(§10 게이트).

## 3. 근거 · 제약 (코드와 시험에서 확인한 것)

**간단 인터뷰의 모양**
- `interviewMode.ts`의 `SIMPLE_PROCESS`: "꼭 사람이 정해야 하는 것이 있을 때만 그 질문들을 한 메시지에 번호를 붙여 모두 담아 한 번만" 묻는다. 이어지는 resume 턴은 `SIMPLE_RESUME_PREFIX`로 "질문은 끝, 더 묻지 말고 최종 계획"이다. 그래서 **폼은 대개 kickoff 턴에서 한 번** 나온다. 다만 resume 턴에서 계획을 못 얻으면 정규 형식 재요청(`interviewRunner.ts` 758~795행) 뒤에도 질문으로 보고될 수 있어(823행) 질문 턴이 다시 올 수 있다 — 그래서 추출은 턴 종류와 무관하게 질문 보고마다 돈다(§7). 계획 고쳐 달라기 턴에는 질문이 없다.
- 켬 판정은 `claim.superpowersEnabled === false`일 때만 끔이다(`superpowersOn`). 폼은 끔 + 작업 인터뷰(INTERVIEW)에만 붙인다.

**러너(`netismaker-interview-service/src/runner/interviewRunner.ts`, origin/main `8b8bd366` 기준 줄 번호)**
- 질문 보고는 `postQuestion({content: assistantText, …})` 한 곳(823행 부근)이다. 그 앞에서 handoff(727행)·정규 형식 재요청(783행)이 `assistantText`를 **다시 대입**하므로, 최종 `assistantText`에서 폼을 뽑으면 버려진 패스의 내용이 섞이지 않는다. 계획이 나온 턴(`harvested.ok`)은 `postPlan`으로 가므로 폼을 뽑지 않는다.

**API(Java)**
- 질문 턴은 `InterviewService.recordQuestion` → `appendTurn(sessionId, "assistant", kind, content)` 한 곳에서 저장된다. `interview_turn` 칸은 `id, session_id, seq, role, kind, content(TEXT), reply_to_seq, created_at`뿐이다.
- 턴은 세 경로로 화면에 간다: 라이브 SSE `question`(`InterviewStreamService.pushQuestion` — 페이로드 `QuestionEvent{seq, content}`), 접속 때 replay(`replayEvents` — 같은 모양), 스냅샷(`InterviewResponse.TurnView`). 프론트는 `question` 이벤트에서 `data.seq`·`data.content`만 읽으므로(`useInterviewStream.onQuestion`) **페이로드에 칸이 더 있어도 옛 프론트는 영향이 없다**.
- 답변은 글뿐이다: `AnswerRequest(@NotBlank String answer, Integer replyToSeq, List<RefRepoInput> refRepos)`.
- JSONB 칸 선례: `interview_session.ref_repos`(V31).
- 마이그레이션: origin/main 최대 `V50`, 열린 PR 없음 → 이 기능은 **V51**(병합 직전 다시 확인).
- `WorkerQuestionRequest`는 모르는 필드를 보내도 구 API가 무시한다(새 칸을 끝에 더하는 방식은 `refStates`·`suggestions` 때와 같다).

**프론트(`frontend/`)**
- `InterviewPanel.vue`: 말풍선(`ChatBubble`)의 `footer` 슬롯에 카드를 건다(`hasFooter`). `sendAnswer(extra)`는 `extra.text`가 문자열이면 입력창 글 대신 그 글을 **고정 문장**으로 보내고 입력창 글은 지우지 않는다(제안 받아들이기 선례). 가장 최근 질문 턴은 `lastQuestionSeq`, 입력 가능 조건은 `canInput`(= `AWAITING_INPUT` **또는** 계획 고쳐 달라기 중 — 폼은 `status === 'AWAITING_INPUT'`로 직접 막는다), 열람 전용은 `readonly` prop이다. 처리함(`/inbox`)은 `InboxTaskPane.vue`가 작업을 바꿀 때마다 패널을 `:key`로 다시 마운트하고, 입력창 글만 `pages/inbox.vue`의 맵(`draft`/`update:draft`)이 보존한다 — 처리함 스펙(`2026-11-23-task-inbox-design.md`)의 반목표는 "건 전환 때문에 쓰던 답변이 사라지는 것"이다.
- 코드 규칙(`CLAUDE.md`): 에이전트가 쓴 글은 `renderMarkdown` 또는 텍스트 보간으로만 그린다(`v-html` 새 경로 금지 — 이미지 자동 요청으로 데이터가 새는 채널을 2026-09-30에 막았다). 클래스 이름에 Quasar 반응형 헬퍼 이름(`xs sm md lg xl`, `gt-*`, `lt-*`, `*-hide`)을 쓰지 않는다. 새 요청 API·새 응답 칸이 생기면 `scripts/hydration-smoke.mjs`의 목도 같이 넣는다.
- Rust 워커 계약 파일(`worker-rs/contract/`)에서 확인한 범위에는 인터뷰 질문 DTO가 없다(종료 관련뿐). Java 워커도 인터뷰를 다루지 않는다(인터뷰는 Node 서비스).

**A2UI 1.0 사양에서 확인한 것 (a2ui.org 사양·스키마, 2026-12-03)**
- 메시지는 `"version": "1.0"` + 아래 키 중 정확히 하나다. `createSurface`는 `surfaceId`만 필수이고 `catalogId`·`components`·`dataModel`을 인라인으로 담을 수 있다.
- 컴포넌트는 평평한 목록이고 `id`로 서로를 가리킨다(`children`은 id 배열, 중첩 금지). 루트는 `id: "root"`.
- `ChoicePicker`: 필수 `component, options, value`. `options`는 `[{label, value}]`(둘 다 필수, 추가 속성 금지), `value`는 **문자열 배열**에 바인딩(단일 선택도 배열), `variant`는 `mutuallyExclusive`(기본)|`multipleSelection`.
- `TextField`: 필수 `component, label, value`, `variant`는 `shortText`|`longText`|`number`|`obscured`.
- `Button`: 필수 `component, child(Text의 id), action`; `action.event`는 `{name, userMessage?, context?}`이고 context 값은 리터럴 또는 `{"@path": "/키"}`.
- 값 바인딩은 `{"@path": "/키"}`(JSON Pointer). 렌더러가 에이전트로 돌려주는 `action`은 `name, surfaceId, sourceComponentId, timestamp, context`가 필수다.
- 사양 사이트의 `catalog.json`이 `common_types.json`을 상대 경로로 찾는 위치가 어긋나 있다(그 경로는 404). 그래서 공개 스키마를 그대로 런타임에 쓰지 않고 **우리가 쓰는 부분집합을 직접 검증**한다(§7). 스키마는 시험·참고용이다.

**시험 결과 (2026-12-03, 지어낸 작업 6건, `claude -p --tools ""`, 아래 부록)**
- 모델이 A2UI JSON을 **직접 쓰게 한** 12건(Opus 6·Sonnet 6)은 모두 실제 스키마 + 우리 부분집합 검증을 통과했고, 글 질문도 빠지지 않았다.
- 그러나 Opus 기준 평균 출력 토큰이 590(글만) → 2,495(폼 포함), 소요가 8초 → 22초로 늘었다. Sonnet은 1,556토큰·11초.
- Sonnet 1건에서 root가 참조하지 않는 입력칸(끊긴 컴포넌트)이 나왔다. 모델이 JSON을 쓰면 이런 오류가 가능하다.
- 이 시험은 단일 턴·코드 블록 출력이었고 실제 도구 호출 방식과 다르다(한계는 부록).

## 4. 접근 (고려한 것과 고른 것)

**폼을 어떻게 만드나**

| 안 | 요약 | 비용·위험 | 결정 |
|---|---|---|---|
| ① 압축 표기 + 러너 변환 | 모델이 질문을 **정해진 글 표기**로 쓰고, 러너가 파싱해 A2UI JSON을 만든다 | 측정(부록 B): 글만 쓸 때 대비 출력 토큰 Opus 1.05~1.14배·소요 동일, 입력 +272토큰. JSON 오류가 구조적으로 안 생김. 표기를 어기면 폼 없이 글만 나가고 이는 지금과 같음 | **채택** (게이트 §10) |
| ② 모델이 MCP 도구로 JSON 작성 | `show_form` 같은 내장 도구에 A2UI 메시지를 넘김 | 측정: 검증 12/12 통과, 그러나 Opus 출력 약 4배·소요 약 3배. 도구가 검증 오류를 모델에 돌려줘 스스로 고치게 할 수 있음 | **폴백** — ①이 게이트를 못 넘을 때 |
| ③ 두 번째 모델 호출로 변환 | 질문 글을 다른 모델 호출이 폼으로 바꿈 | 호출 두 번, 지연·비용 추가 | 기각 |

외부 판정 서비스(Jev)로 문항 유형을 판정하는 안은 사용자 결정으로 제외했다.

**폼 JSON을 어디에 싣나**

| 안 | 재연결·replay | 다른 곳의 `content` 읽기 | 옛 프론트 | 작업량 | 결정 |
|---|---|---|---|---|---|
| 전용 테이블 + 새 SSE 이벤트 | 스냅샷·replay를 따로 구현 | 영향 없음 | 영향 없음 | 가장 큼 | 기각 |
| **`interview_turn`의 nullable JSONB 칸** | 턴과 함께 재생·seq 중복 제거 | 영향 없음 | 모르는 칸은 무시 | 작음 | **채택** |
| `content` 글 안의 코드 블록 | 자동 | 화면·기록에 JSON이 섞임 | 원시 JSON이 보임 | 가장 작음 | 기각 |

①이 게이트를 못 넘어 ②로 가더라도 **저장 칸·API·렌더러·검증은 그대로**이고 생성부만 바뀐다.

## 5. 동작

### 5.1 흐름

1. 관리자가 작업을 승인할 때 `superpowers 인터뷰`를 끔(간단 인터뷰)으로 두고, 인터뷰 서비스에서 폼 기능이 켜져 있다(§8).
2. kickoff 프롬프트의 간단 인터뷰 지시 뒤에 **질문 표기 절**(§5.2)이 붙는다.
3. 에이전트가 질문을 그 표기로 쓴다. 질문이 없으면(할 일이 분명해 바로 계획을 낸 경우) 폼도 없다.
4. 러너가 최종 `assistantText`에서 질문 블록을 파싱한다(§5.3). 전부 규칙에 맞으면 A2UI 메시지(§5.4)를 만들고, 본문에서는 **유형 표지만 지운다**.
5. 러너가 `postQuestion`에 `surface`를 싣는다. API는 상한만 확인해 턴 행에 저장하고, SSE·replay·스냅샷에 싣는다.
6. 프론트는 **가장 최근 질문 턴**이고 입력 가능할 때만 그 말풍선 아래에 폼을 그린다. 관리자가 고르고 입력해 `답변 보내기`를 누르면 답변 글(§5.5)이 합성되어 `sendAnswer({ text })`로 나간다.
7. 이후는 지금과 같다 — 세션이 재큐되고 resume 턴이 그 글을 답으로 받아 계획을 낸다.

### 5.2 질문 표기 절 (모델에게 주는 형식)

kickoff에만 붙는 짧은 절이다. 문구는 아래 뜻을 담는다(정확한 한국어 문장은 만드는 사람이 다듬는다).

```
질문은 아래 모양으로만 씁니다(번호 질문마다 폼이 만들어집니다).
**1. 질문 문장** `단일`
- 선택지
- 선택지
**2. 질문 문장** `복수`
- 선택지
- 선택지
**3. 질문 문장** `서술`
```
- 유형 표지: `단일`(하나만 고름), `복수`(여러 개 고름), `서술`(선택지 없이 글로 답).
- 선택지는 `- ` 줄로 2~8개이고 `서술`에는 선택지 줄이 없다. 질문은 최대 5개.
- 질문 블록 앞뒤의 소개·맺음 글과, 질문 사이의 설명 문장은 자유다.
- 질문과 계획을 한 메시지에 섞지 않는다는 기존 간단 인터뷰 규칙은 그대로다.

### 5.3 파싱 규칙 (러너, 순수 함수)

`extractForm(text) → { content, surface | null, reason? }`.
- 질문 헤더 줄: `**{번호}. {문장}** \`{단일|복수|서술}\`` — 줄 전체가 이 모양일 때만. 코드 펜스·인용 안의 줄은 무시한다.
- 헤더 다음의 연속한 `- ` 줄이 그 질문의 선택지다(빈 줄 또는 다음 헤더에서 끝).
- **하나라도 규칙을 벗어나면 폼 전체를 포기한다**(부분 폼은 번호와 화면이 어긋나 혼란스럽다): `단일`·`복수`인데 선택지가 2개 미만 또는 9개 이상, 번호가 1부터 이어지지 않거나 중복, 질문 6개 이상, 선택지 라벨이 비었거나 200자 초과, 문장이 300자 초과, 만든 `surface` JSON이 UTF-8 16KB 초과(API 가드와 같은 상한 — 한도를 꽉 채운 합법적 폼은 30KB쯤 되므로 보내 봐야 가드가 버린다).
- **`서술` 질문 아래의 `- ` 줄은 선택지로 보지 않고 무시한다**(본문에는 남는다). 측정에서 모델이 `서술` 질문 아래에 예시·힌트를 불릿으로 단 경우가 있었고(Sonnet 1/18, 부록 B) 그것만으로 폼 전체를 포기하지 않게 했다.
- 질문 헤더가 하나도 없으면 폼 없음(실패가 아니라 정상 — 질문 없는 턴).
- **표지 제거는 폼 성공·실패와 무관하게** 한다: 매칭된 헤더 줄 끝의 ` \`단일\`` 같은 표지만 지운다(모델이 표기를 일부 어겨도 사용자 글에 표지가 남지 않게). 그 외 본문은 한 글자도 바꾸지 않는다.
- 예외는 모두 잡아 로그만 남기고 폼 없이 원문으로 보고한다.

### 5.4 만드는 A2UI 메시지 (러너가 생성)

저장하는 값은 메시지 객체 하나다.
```json
{"version":"1.0","createSurface":{
  "surfaceId":"form",
  "catalogId":"https://a2ui.org/specification/v1_0/catalogs/basic/catalog.json",
  "components":[
    {"id":"root","component":"Column","children":["q1","q2","extra","submit"]},
    {"id":"q1","component":"ChoicePicker","label":"1. 질문 문장","variant":"mutuallyExclusive",
     "options":[{"label":"선택지 A","value":"1"},{"label":"선택지 B","value":"2"}],"value":{"@path":"/q1"}},
    {"id":"q2","component":"TextField","label":"2. 질문 문장","variant":"longText","value":{"@path":"/q2"}},
    {"id":"extra","component":"TextField","label":"추가로 알려줄 것 (선택)","variant":"longText","value":{"@path":"/extra"}},
    {"id":"submit","component":"Button","child":"submit-label","variant":"primary",
     "action":{"event":{"name":"submit","context":{"q1":{"@path":"/q1"},"q2":{"@path":"/q2"},"extra":{"@path":"/extra"}}}}},
    {"id":"submit-label","component":"Text","text":"답변 보내기"}
  ],
  "dataModel":{"q1":[],"q2":"","extra":""}}}
```
- 부품은 `Column`·`Text`·`ChoicePicker`·`TextField`·`Button` 다섯 개뿐이다. `단일`→`mutuallyExclusive`, `복수`→`multipleSelection`, `서술`→`TextField(longText)`.
- 선택지 `value`는 `"1"`, `"2"`…(질문 안의 순번)이고, 합성 글에는 라벨이 쓰인다.
- 맨 아래 선택 입력칸 `extra`는 코드가 항상 더한다(모델이 쓰지 않는다).
- `surfaceId`는 고정 문자열이다. 사양은 surface id가 렌더러 수명 동안 유일하기를 요구하는데, 이 앱은 **턴마다 렌더러 인스턴스를 따로** 만들므로 문제가 없다(턴 seq로 구분).
- `action.event`와 `context`는 사양 모양을 따르기 위해 채운다. 이번 제출은 이 값을 쓰지 않고 화면의 값으로 글을 합친다.

### 5.5 제출 글 합성 (프론트)

트리를 위에서 아래로 훑어 입력 부품(`ChoicePicker`·`TextField`)마다 한 줄을 만든다.
```
1. 질문 문장 → 선택지 A
2. 다른 질문 문장 → 선택지 B / 선택지 C
3. 서술 질문 문장 → (사용자가 쓴 글)
추가로 알려줄 것 → (사용자가 쓴 글)
```
- 복수 선택은 고른 라벨을 ` / `로 잇는다. 고르지 않았으면 `(선택 안 함)`, 서술이 비었으면 `(답 없음)`. 추가 입력칸이 비면 그 줄을 뺀다.
- **모든 질문이 비어 있으면 보내기를 막고** 칸 아래에 짧은 안내를 보인다(모든 칸이 비었는데 보내는 것은 실수다).
- 서버 `answer`에는 길이 상한이 없고(`@NotBlank`뿐, 컬럼 TEXT) **이 기능도 서버 상한을 새로 넣지 않는다**(글 답변 경로를 바꾸지 않는다). 프론트가 서술 칸과 추가 입력칸을 각 2,000자로 막는다(질문 5개 + 추가칸이면 합성 글은 최대 12KB 안팎).
- 합성한 글은 사용자가 입력창에 쓴 것과 똑같은 `user/answer` 턴으로 쌓이고, 에이전트는 기존 resume 프롬프트로 그것을 답으로 받는다(프롬프트 변경 없음).
- 입력창에 쓰던 글은 지우지도 보내지도 않는다(`sendAnswer({text})` 규칙).

### 5.6 폼이 보이는 조건

- 폼은 **가장 최근 질문 턴이고, 세션이 `AWAITING_INPUT`이고, 열람 전용(`readonly`)이 아니고, 질문 세션(QUESTION)이 아닐 때만** 그린다(API도 질문 세션의 `surface`는 받지 않는다 — §6). 그 밖(이미 답했거나, 지난 턴이거나, 열람만 하는 사용자)은 폼을 그리지 않고 글 질문과 사용자 답변 글만 대화 기록으로 남는다.
- 입력창은 그대로 쓸 수 있다. 폼과 입력창 중 편한 쪽으로 보내면 되고, 같은 질문에 대한 중복 답변은 서버가 기존 규칙(`replyToSeq`)으로 처리한다.
- 폼에 쓰던 값은 새로고침하면 사라지지만(저장하지 않는다), **처리함에서 건을 오가도는 유지한다**: `InterviewPanel`에 `formDraft`(값 맵) prop과 `update:formDraft` 이벤트를 `draft`/`update:draft`와 같은 규칙으로 더한다 — 주면 마운트 때 그 값으로 채우고 바뀔 때마다 알리며, 안 주면(작업 상세·질문 화면) 컴포넌트 안에서만 쓴다. `InboxTaskPane.vue`→`pages/inbox.vue`가 세션별로 쥔다(처리함 스펙의 반목표를 폼에도 적용).

## 6. 백엔드 (API)

- **V51 `interview_turn.surface`**: `ALTER TABLE com.interview_turn ADD COLUMN surface JSONB NULL`. 기본값 없음, 기존 행은 null.
- **`InterviewTurn`**: `surface` 칸(JSON 매핑은 `ref_repos` 선례를 따른다)과 이를 받는 팩토리. 기존 시그니처는 유지한다.
- **`WorkerQuestionRequest`**: 끝에 `surface`(JSON 객체) 칸을 더한다. 기존 10·11·12개 인자 생성자는 호환용으로 유지하고 `WorkerQuestionRequestJsonTest`가 가드한다.
- **`recordQuestion`**: 질문 세션이 아니고 `kind == question`일 때만 `surface`를 받는다. 상한 확인(크기 ≤ 16KB, 컴포넌트 ≤ 40, 깊이 ≤ 4, 선택지 ≤ 12개/질문)을 통과하지 못하거나 JSON 객체가 아니면 **surface만 버리고** 질문 턴은 정상 저장한다(경고 로그 한 줄). 내용의 의미 검증은 하지 않는다 — 렌더러가 최종 방어선이다(§7).
- **노출**: `QuestionEvent`에 `surface`(null이면 키 생략), `replayEvents`, `InterviewResponse.TurnView`에 같은 칸. 인터뷰 조회·SSE의 권한은 기존 그대로다.
- 이 칸에는 질문·선택지 글뿐이고 접속정보·비밀은 없다.

## 7. 인터뷰 서비스와 프론트 — 검증과 렌더

**러너 (`netismaker-interview-service`)**
- `src/runner/formExtract.ts`(순수): `extractForm`(§5.3), `buildSurface`(§5.4). 생성물을 한 번 더 확인하는 `validateSurface`는 **만들지 않았다** — 생성물은 골든 객체 시험(`formExtract.test.ts`)과 프론트 `parseSurface` 시험이 고정하고, API 가드가 상한을 확인하며, 렌더러가 최종 방어선이다.
- `interviewRunner.ts`: 폼이 켜져 있고(§8) 끔 인터뷰이며 계획 턴이 아닐 때(`!harvested.ok`) `postQuestion` 직전에 `extractForm(assistantText)`를 부른다 — **kickoff·resume을 가리지 않고 질문을 보고하는 모든 턴**에서 돈다(resume 턴에서 계획을 못 얻어 질문으로 보고될 때도 표지가 새지 않게. 표기 절은 kickoff에만 붙으므로 resume에서는 대개 폼이 없다). `content`는 표지가 제거된 글이고 `surface`는 있을 때만 바디에 싣는다(없으면 키 생략 — 지금과 같다). 추출 중 예외는 잡아 로그만.
- `types.ts`: 질문 보고 바디에 `surface?`(`api/javaClient.ts`는 바디를 그대로 넘기므로 바뀌지 않았다).
- 활동 스트림(`activityPoster`)에는 폼을 싣지 않는다. 폼 내용은 질문 글과 같으므로 숨길 것은 없다.

**프론트 렌더러 — 최종 방어선**
- 검증은 **이 앱이 쓰는 부분집합을 직접 확인**한다(공개 JSON Schema에 의존하지 않는다 — §3). 하나라도 어긋나면 **폼 전체를 그리지 않는다**(글만 보인다).
  - 허용 부품: `Column`, `Text`, `ChoicePicker`, `TextField`, `Button`. 그 밖의 부품(`Image`·`Video`·`AudioPlayer`·`Icon`·`Modal`·`Tabs`·`List`·`CheckBox` 등)은 거부한다.
  - **허용 속성 표** — 이 표 밖의 속성은 거부한다(생성기가 내는 것이 아니라 사양 카탈로그의 선택 속성 중 이 앱이 안전하게 받을 수 있는 것까지 허용하므로, 폴백 ②에서 모델이 쓴 JSON도 같은 표로 검증된다). 문자열 칸(`label`·`text`·선택지 `label` 등)은 **리터럴만** 받고(`@path`·`@call` 객체 거부), `@path`는 입력 부품의 `value`에만 쓴다.

    | 부품 | 필수 | 선택 — 해석함 | 선택 — 받되 무시 |
    |---|---|---|---|
    | `Column` | `id, component, children` | — | `justify, align, weight` |
    | `Text` | `id, component, text` | `variant`(`caption`\|`body`) | `weight` |
    | `ChoicePicker` | `id, component, options, value` | `label, variant`(`mutuallyExclusive`\|`multipleSelection`) | `displayStyle, filterable, weight` |
    | `TextField` | `id, component, label, value` | `variant`(`shortText`\|`longText`\|`number`), `placeholder` | `weight` |
    | `Button` | `id, component, child, action` | `variant`(`default`\|`primary`\|`borderless`) | `weight` |

    `TextField.variant: "obscured"`(비밀번호 입력)는 거부한다. `Button.action`은 `{event: {name, userMessage?, context?}}`만 받고 `functionCall`은 거부한다. `@checks`·`@accessibility`·`@metadata`·`@catalogId`·`@call`·템플릿 `children`도 거부한다.
  - 구조: `id` 유일, `root` 존재(Column), 모든 `children`·`child`가 존재하는 id, 순환 없음, root에서 닿지 않는 컴포넌트는 거부, 깊이 ≤ 4, 컴포넌트 ≤ 40, 선택지 ≤ 12개/질문, 전체 ≤ 16KB.
  - 바인딩: 입력 부품의 `value`는 `{"@path": "/키"}` 하나뿐이고 키는 `^[A-Za-z][A-Za-z0-9_-]{0,31}$`, 포인터는 세그먼트 하나(`/q1`)만 허용한다. 데이터 모델은 `Object.create(null)` 또는 `Map`으로 다뤄 `__proto__`·`constructor` 같은 키가 통하지 않게 한다. `ChoicePicker.value`는 문자열 배열, `TextField.value`는 문자열이다.
- 렌더: 라벨·선택지·텍스트는 **텍스트 보간으로만** 그린다(마크다운 해석도 하지 않는다 — 사양은 간단 마크다운을 허용하지만 이 앱은 평문). `v-html`·외부 URL·이미지를 만들지 않는다.
- 형태: 모바일(390px)에서 한 줄 컬럼, 선택지는 터치하기 쉬운 크기, 라벨-입력칸 연결(접근성), 키보드로 조작 가능. 클래스 이름 규칙(Quasar 반응형 헬퍼 이름 금지)을 지킨다.
- 파일 배치(안): `composables/a2uiForm.ts`(검증·합성 — 순수 함수), `components/chat/A2uiSurface.vue`(렌더러), `InterviewPanel.vue`의 `footer` 슬롯 조건에 폼 추가와 `formDraft`/`update:formDraft`(§5.6), `components/inbox/InboxTaskPane.vue`·`pages/inbox.vue`의 세션별 보존, `useInterviewStream.ts`의 `Turn`·`onQuestion`·`hydrate`에 `surface`.
- 같은 turn의 SSE와 스냅샷이 겹쳐도 `pushTurn`이 seq로 중복을 막는다. 두 경로 모두 같은 `surface`를 싣는다.

## 8. 안전 · 운영

- **기본 꺼짐.** 인터뷰 서비스 env `INTERVIEW_FORM_ENABLED=true`(+ 인터뷰 서비스 재기동)에서만 질문 표기 절이 붙고 추출이 돈다. 켜짐 판정은 `enabled && 끔 인터뷰 && INTERVIEW`다. 프론트와 API는 `surface`가 오면 그릴 뿐 스위치를 보지 않는다.
- **꺼짐일 때 바이트 동일**: kickoff 프롬프트(`KICKOFF_GOLDEN` 등), `postQuestion` 바디(키 생략), API 응답(`surface` null이면 키 생략 — `TurnView`는 null 칸이 한 개 늘어나는 것을 시험이 허용하는 형태로 맞춘다)는 가드 시험이 고정한다. SDK 옵션은 코드를 건드리지 않아 같을 뿐 시험이 고정하는 것은 아니다. 켠 간단 인터뷰 kickoff는 새 골든을 추가한다.
- **배포 순서 (만드는 쪽을 마지막에)**: ① API(V51) → ② 프론트(`.output` 재빌드) → ③ 인터뷰 서비스(재기동만, `npm ci` 불필요). 어느 순서로 어긋나도 안전하다 — 구 API는 모르는 `surface`를 버리고, 구 프론트는 모르는 칸을 무시한다. 워커(Java·Rust)는 재기동하지 않는다. 단건 재기동은 `.\scripts\stop-public.ps1 -Only <이름>` → `Start-ScheduledTask -TaskName netisMaker-public`.
- **끄기**: env를 지우고(또는 `false`) 인터뷰 서비스 재기동 — 새 폼이 안 나온다. 저장된 `surface`는 그대로고 이미 답한 턴에는 어차피 폼을 그리지 않는다. 다만 이미 `FORM_GUIDE`를 받고 시작한 끔 세션을 끈 뒤에 resume하면 모델은 후속 질문에도 유형 표지(`단일` 등)를 쓰는데, 꺼진 동안에는 추출과 표지 제거가 돌지 않아 표지가 글에 그대로 보인다(꺼짐은 바이트까지 같아야 해서 코드로 막지 않았다 — 글로 답하면 되고 새 세션에는 안 붙는다).
- **API 되돌리기**: V51 칸이 남아 있어도 해가 없다(구 API는 칸을 읽지 않는다).
- **관측**: 러너가 `폼 추출: 성공/없음/규칙 위반(사유)`를 한 줄 로그로 남긴다. `성공`은 `surface` JSON이 16KB 이하라는 뜻까지 담는다(넘으면 러너가 `규칙 위반`으로 먼저 거른다). 구조가 어긋난 `surface`는 API 가드가 자기 경고 로그로 따로 버린다. 사용 비율은 SQL로 본다 — 분모를 간단 인터뷰(INTERVIEW·superpowers 끔) 세션의 질문 턴으로 좁히고(질문 세션의 답변이나 켬 인터뷰가 섞이면 비율이 묽어진다) 켠 시각 이후만 본다: `SELECT count(*) FILTER (WHERE t.surface IS NOT NULL) AS with_form, count(*) AS total FROM com.interview_turn t JOIN com.interview_session s ON s.id = t.session_id WHERE t.kind = 'question' AND s.kind = 'INTERVIEW' AND s.superpowers_enabled = false AND t.created_at >= '<켠 시각>'`.
- **외부 전송 없음.** 질문·폼은 어떤 외부 서비스에도 가지 않는다.
- Testcontainers 시험은 이 PC에서 건너뛰고 CI가 돌린다(기존 규칙). 하이드레이션 스모크(`frontend/scripts/hydration-smoke.mjs`)에는 지금 INTERVIEW 세션 스냅샷 목(`/api/interviews/{id}`)이 없고 질문 세션 상세 목만 있다. 폼은 질문 세션에 그리지 않으므로 거기에 `surface`를 넣지 않는다. 스모크가 INTERVIEW 패널을 그리는 경로를 이미 갖고 있으면 그 목에 `surface` 하나를 더하고, 없으면 **새 하이드레이션 경로를 이번에 만들지 않고** vitest 컴포넌트 시험으로 갈음한다(폼 데이터는 SSE·스냅샷으로 클라이언트에서 도착하므로 SSR 출력에는 나오지 않을 것으로 보이나, 만드는 사람이 확인한다).

## 9. 시험 (만들 때 필요한 가드)

- **러너**: `extractForm` 표(정상 단일·복수·서술 혼합, 헤더 모양 변형, 코드 펜스 안의 가짜 헤더, 선택지 1개·9개, 번호 불연속, 서술 아래 불릿(무시되고 폼은 성공), 질문 6개, 표지 제거만 일어나는 경우, 빈 입력, 아주 긴 줄), `buildSurface` 결과가 §3의 A2UI 필드 모양과 같음, 꺼짐 골든 바이트 동일, 켠 골든, resume 턴의 질문 보고에서도 추출·표지 제거, 예외 시 원문 보고.
- **API**: V51 마이그레이션, 칸이 없는 보고·상한을 넘는 `surface`·객체가 아닌 `surface`는 질문 턴만 저장, 질문 세션의 `surface` 무시, SSE·replay·스냅샷에 칸이 실림·null이면 키 없음, `WorkerQuestionRequestJsonTest`.
- **프론트**: `a2uiForm` 적대적 입력(허용 밖 부품, 모르는 속성, 큰 입력, 깊이 초과, 순환, 없는 id, root에서 닿지 않는 컴포넌트, `__proto__` 키, 바인딩 아닌 값, 배열이 아닌 ChoicePicker 값), 합성 글 규칙, `A2uiSurface` 렌더·입력·모든 칸이 빈 제출 막기, `InterviewPanel`의 폼 표시 조건(최근 질문·`AWAITING_INPUT`(계획 고쳐 달라기 아님)·`readonly`·QUESTION 세션 아님)과 `formDraft` 보존(처리함에서 건을 오가도 값 유지), `useInterviewStream`의 `surface` 병합, 하이드레이션 스모크.
- 시험에 쓰는 질문·선택지·작업 설명은 지어낸 것만 쓴다(실제 고객·사이트 이름 금지).

## 10. 측정 게이트 — 구현보다 먼저

①(압축 표기 + 러너 변환)은 코드를 만들기 전에 아래를 확인하는 단계였고, **2026-12-03에 통과했다**(결과는 이 절 끝과 부록 B). 같은 방법으로 다시 확인할 때를 위해 방법과 기준을 남긴다.

- **방법**: 부록의 지어낸 작업 6건에 간단 인터뷰 kickoff + §5.2 표기 절을 붙여 모델에게 질문만 쓰게 한다(시험에 쓴 것과 같은 `claude -p --tools ""` 방식, 모델은 Opus를 기본으로 하고 가능하면 Sonnet도). 파서 초안과 `validateSurface`는 시험용으로만 만든다.
- **측정**: ① 파싱 성공 건수와 실패 사유 ② 평균 출력 토큰·소요 시간을 글만 쓰는 기준선과 비교 — 기준선은 **부록 A의 같은 입력으로 다시 잰다**(부록의 590토큰·8초는 참고값이다) ③ 만들어진 폼과 글 질문이 일치하는지 사람이 훑어봄.
- **통과 기준(내 제안 — 조정 가능)**: Opus 6건 중 5건 이상 파싱 성공, 평균 출력 토큰이 기준선의 1.5배 이하.
- **실패하면**: 표기 절을 고쳐 한 번 더 시도하고, 그래도 넘지 못하면 ②(MCP 도구, §4)를 쓸지 **사용자와 다시 정한다**. ②를 쓰면 도구 이름은 질문 세션 게이트의 변경 동사 규칙(`create`·`update`·`set`·`send`·`run` 등을 이름 조각으로 가진 도구 거부 — `permissions.ts`)을 피해야 하고, 도구 검증 오류를 모델에 돌려줘 끊긴 컴포넌트 같은 오류를 스스로 고치게 한다.
- **결과(2026-12-03): 통과.** Opus 12/12 파싱 성공(두 번 반복 각 6/6), 평균 출력 토큰은 글만 624 → 표기 657·709(1.05·1.14배, 기준 1.5배 이하), 소요는 9초로 같다. Sonnet은 5/6이었고 실패 1건은 `서술` 질문 아래 힌트 불릿이라 §5.3에서 무시하도록 고쳤다(그 규칙이면 18/18). 숫자·한계는 부록 B.

## 11. 사용자 결정 · 내 결정

**사용자가 정한 것**
- A2UI 형식으로 입력 폼을 만드는 방향으로 스펙을 쓴다(2026-12-03).
- Jev 등 외부 판정 서비스는 쓰지 않는다(2026-12-03).
- 이해한 모양: AI의 질문에 사용자가 글로 쓰는 대신 AI가 내놓은 폼에서 골라 답한다(2026-12-03 대화에서 확인).

**내가 정한 것 (검토 요망)**
1. **범위는 간단 인터뷰(끔)의 질문 턴만.** 한 번에 모아 묻는 구조라 폼과 잘 맞고, 켬(한 번에 한 질문)은 이득이 작다. 폼은 대개 세션당 한 번(kickoff 턴)이라 **쓰임새가 크지는 않다** — 쓸모는 배포 뒤 사용 비율로 판단한다.
2. 생성은 **압축 표기 + 러너 변환**(§10 게이트 통과), 폴백은 MCP 도구.
3. 저장은 **`interview_turn` JSONB 칸**(전용 테이블·본문 코드 블록 기각).
4. A2UI 1.0 `createSurface` **부분집합**(부품 5개)을 우리 코드가 만든다. 외부 연동 없음.
5. 제출은 **기존 `answer` 글**이다(구조화 값 필드 없음).
6. 폼은 가장 최근 질문·입력 가능·비열람 전용일 때만 보인다.
7. 질문은 최대 5개, 선택지는 2~8개, 전체가 비면 보내기 막음, 게이트 수치.
8. 이 기능이 폼으로 보낸 답인지 글로 보낸 답인지는 **구분하지 않는다**(구분 표지를 넣지 않는다 — 에이전트에게 노이즈). 채택 정도는 `surface`가 있는 질문 턴의 비율로만 본다.
9. **처리함에서도 폼 값을 보존한다**(`formDraft`, §5.6). 처리함 스펙의 반목표를 폼에도 적용한 것이고, 부모 배선과 시험이 늘어난다. 단순화하려면 "건을 오가면 사라진다"를 받아들일 수 있다.
10. **서버 `answer`에 상한을 새로 넣지 않는다**, 프론트만 2,000자 상한(§5.5).
11. 추출은 **kickoff·resume 구분 없이 질문 보고마다** 돈다(§7). 렌더러는 **질문 세션(QUESTION)에는 그리지 않는다**(§5.6).
12. 렌더러의 **허용 속성 표**(§7)는 생성기가 내는 속성이 아니라 사양 카탈로그의 선택 속성 중 이 앱이 받을 수 있는 것까지로 넓혔다(폴백 ②의 모델 JSON도 같은 표로 검증).
13. 측정 게이트의 **기준선은 같은 입력으로 다시 쟀다**(§10, 부록 A의 입력 — 결과는 부록 B).
14. **`서술` 질문 아래 불릿은 무시한다**(§5.3). 게이트 측정에서 나온 실패 1건을 보고 처음 규칙(폼 전체 포기)을 바꾼 것이다.
15. **구현 중 정한 것**(모두 더 엄격한 쪽): 파서는 `단일`·`복수` 아래 라벨이 빈 선택지 불릿(`-`만 있는 줄)을 규칙 위반으로 보아 폼 전체를 포기한다(§5.3의 "라벨이 비었거나"); `catalogId`는 선택이지만 있으면 기본 카탈로그 URL과 같아야 한다; 렌더러는 `Object.prototype` 이름(`constructor`·`toString` …)인 id·키와 같은 `value`가 겹치는 선택지를 거부한다; 문자열 칸은 500자 이하다.

## 12. 만드는 사람에게 맡기는 것

- 질문 표기 절·`FORM_GUIDE`의 한국어 문장, 폼 안내 문구, 로그 문구.
- 선택지·질문 길이 상한 세부(서술·추가 입력칸 2,000자는 §5.5가 정했다).
- `surface`의 Java 쪽 타입(JsonNode 또는 Map)과 JSONB 매핑 방식(`ref_repos` 선례).
- 폼의 시각 세부(간격·색·선택지 표시 방식 — 라디오/체크 vs 칩), 제출 뒤 화면 전환.
- 시험의 구성과 이름, 하이드레이션 스모크 목의 위치.
- 끔 인터뷰 kickoff 조립부(`promptFor`)에서 표기 절을 붙이는 정확한 위치(`processLine(false)` 뒤).

## 부록 A — 2026-12-03 시험

**방법**: `claude -p --tools "" --strict-mcp-config --setting-sources project --no-session-persistence --output-format json --effort medium`, 빈 작업 폴더, 모델 `claude-opus-5-5`·`claude-sonnet-5-5`. 프롬프트는 간단 인터뷰 kickoff 요지 + (폼 조건에서) A2UI JSON을 코드 블록으로 덧붙이라는 지시와 예시. 검증은 공개 스키마(`agent_to_renderer.json`·`common_types.json`·`catalog.json`을 한 벌로 등록)와 이 문서 §7의 부분집합 규칙.

**시험 스크립트는 저장소에 없다**(임시 폴더에서만 썼다). §10의 측정에서는 아래 입력을 그대로 써서 다시 만든다.

**작업 6건(지어낸 것 — 유형 / 제목 / 설명)**
1. 신규 개발 / 공지사항 팝업 / 로그인하면 새 공지가 있을 때 팝업으로 보여줬으면 좋겠어요. 다시 안 보기도 필요합니다.
2. 버그 픽스 / 목록 엑셀 내려받기가 가끔 빈 파일 / 주문 목록에서 엑셀 내려받기를 누르면 가끔 헤더만 있는 파일이 받아집니다. 조건은 잘 모르겠어요.
3. 기능 수정 / 비밀번호 만료 안내 변경 / 비밀번호 만료 안내를 7일 전부터 보여주고 있는데 좀 더 일찍 알려주고 싶어요.
4. DB 작업 / 거래처 코드 테이블 정리 / 거래처 코드 테이블에 사용 안 하는 코드가 많아서 정리하고, 사용 여부 컬럼을 추가하고 싶습니다.
5. 신규 개발 / 월별 처리 건수 차트 / 대시보드에 월별 처리 건수를 보여주는 차트를 넣어주세요.
6. 기능 수정 / 첨부파일 업로드 용량 제한 변경 / 지금 10MB 제한인데 늘려야 한다고 합니다.

**기준 프롬프트(글만 조건 — 이 뒤에 작업 블록)**: "당신은 소프트웨어 작업 등록 인터뷰를 진행하는 도우미입니다. 아래 작업 설명만 보고(코드는 볼 수 없습니다) 계획을 쓰기 전에 꼭 확인해야 할 것을 한 번에 모아 묻습니다. 질문은 번호를 붙여 한국어로 쓰고, 추측으로 정할 수 있는 것은 묻지 않습니다. 질문은 최대 5개입니다." 이어서 `[작업]` 아래에 `유형:`·`제목:`·`설명:` 세 줄. 폼 조건은 여기에 A2UI JSON을 코드 블록으로 덧붙이라는 지시와 예시 하나를 더했다. §10의 새 시험은 그 지시 대신 §5.2의 표기 절을 붙인다.

| | 글만(Opus, 3건) | 폼 직접 생성(Opus, 6건) | 폼 직접 생성(Sonnet, 6건) |
|---|---|---|---|
| 검증 통과 | - | 6/6 | 6/6 |
| 출력 토큰 평균 | 590 | 2,495 | 1,556 |
| 소요 평균 | 8초 | 22초 | 11초 |
| 환산 비용/건 | $0.019 | $0.063 | $0.027 |
| 입력 토큰 합계 | 3,440 | 4,425 | 4,353 |

**한계**: 작업 6건에 조건당 1회뿐이라 통계적 결론이 아니다. 실제 구현의 MCP 도구 호출과 달리 코드 블록으로 받았다. 첨부·코드를 읽는 실제 인터뷰 턴이 아니라 첫 질문 한 턴만 봤다. 추론 강도는 medium 하나다. 구독 사용량(%p)은 재지 않았다. **압축 표기 안(①)은 이 시험에 없다** — 부록 B에서 측정했다.

## 부록 B — 2026-12-03 측정 게이트 (압축 표기 안)

**방법**: §10 그대로다. 부록 A의 작업 6건과 기준 프롬프트에 §5.2 표기 절을 붙여 모델이 질문만 쓰게 했다(`claude -p --tools ""`, 부록 A와 같은 옵션). 시험용 파서 초안은 §5.3·§5.4를 옮긴 것이고, 만든 폼은 실제 A2UI 스키마와 §7 부분집합으로 검증했다. 기준선(글만)은 같은 입력으로 다시 쟀다. Opus 표기 조건은 6건씩 두 번(A·B) 반복했다.

| 조건 | 건수 | 파싱 성공 | 출력 토큰 평균 | 소요 평균 | 입력 합계 평균 |
|---|---|---|---|---|---|
| Opus 글만 | 6 | - | 624 | 9초 | 3,429 |
| Opus 표기 A | 6 | 6/6 | 657 | 9초 | 3,701(A·B 평균) |
| Opus 표기 B | 6 | 6/6 | 709 | 9초 | ↑ |
| Sonnet 글만 | 6 | - | 606 | 7초 | 3,357 |
| Sonnet 표기 | 6 | 5/6 (규칙 변경 뒤 6/6) | 626 | 7초 | 3,629 |

**통과 기준(§10) 판정**: Opus 파싱 성공 5/6 이상 → A 6/6, B 6/6 통과. 평균 출력 토큰 기준선의 1.5배 이하 → 1.05배(A)·1.14배(B) 통과. 모델이 A2UI JSON을 직접 쓸 때(부록 A, Opus 2,495토큰)와 비교하면 약 3.5~3.8배 적다.

**그 밖에 본 것**
- 질문 90개(18건×5)의 유형은 `단일` 50·`복수` 18·`서술` 22이고 선택지는 질문당 평균 4.2개다. 표지가 본문에 남은 건 없고, 만들어진 폼은 모두 스키마·부분집합 검증을 통과했다.
- 입력 토큰은 표기 절로 평균 +272(부록 A의 JSON 직접 생성 지시는 약 +1,000). Opus 추론(thinking) 토큰은 기준선 평균 80 → 표기 17~23으로 늘지 않았다.
- Sonnet 실패 1건(작업 6)은 `서술` 질문 5번 아래에 "(예: …)" 힌트를 불릿으로 단 것이다. 처음 규칙은 이를 선택지로 보고 폼 전체를 포기했다. §5.3을 "무시"로 바꾸고 같은 출력을 다시 파싱하니 18/18이 되었다(모델 재호출 없음).
- 표본 하나(DB 작업)를 사람이 훑었다: 질문 5개가 폼 5칸에 정확히 대응했고, 기준을 묻는 질문은 복수, 처리 방식은 단일, DB 종류 같은 열린 질문은 서술로 나왔다.

**한계**: 작업 6건에 조건당 1~2회라 통계적 결론이 아니다. **모든 실행이 질문 5개(프롬프트의 상한)를 꽉 채웠다** — 실제 간단 인터뷰는 "꼭 필요할 때만" 묻도록 지시하고 코드·첨부를 읽은 뒤라 질문 수와 모양이 다를 수 있다. 기준 프롬프트는 실제 kickoff가 아니다(타입 절·첨부 안내·참조·DB 절·도구 없음). 파서는 시험용 초안이지 제품 코드가 아니다. 사람이 폼을 쓰는 사용성은 시험 대상이 아니다. 구독 사용량(%p)은 재지 않았다. Sonnet은 표본 6건이다.
