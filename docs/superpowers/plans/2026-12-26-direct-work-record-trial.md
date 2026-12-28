# 직접 작업 기록 — 사전 시험 결과

- 계획: [2026-12-26-direct-work-record.md](2026-12-26-direct-work-record.md) Task 1, 설계 §8
- 이 문서에는 주소·프로젝트 이름·토큰을 적지 않는다.

## 혼자 확인한 것 (2026-12-26)

| # | 확인할 것 | 되는가 | 확인한 방법 | 안 되면 바뀌는 곳 |
|---|---|---|---|---|
| A1 | 공개 프론트 주소로 보낸 `POST /api/work-records/ingest/v1/snapshots`(가짜 Bearer)에 API가 준 401이 오는가 | **된다** | 화면이 실제로 쓰는 공개 주소로 보냈다. 401과 함께 `WWW-Authenticate: Bearer error="invalid_token"`이 왔고, 같은 요청을 API에 바로 보낸 답과 같다(중간 장비가 만든 401이 아니다). 본문 65,049바이트도 같은 답이었다. `curl`과 Node(`https.request`, User-Agent 있음·없음) 모두 같다. 받는 주소는 아직 만들지 않았으므로 이 401은 경로와 `Authorization` 머리가 API까지 닿는다는 것까지만 보여 준다 | 멈추고 사용자와 전송 길을 다시 정한다 |
| A2 | 병합되고 원격 브랜치가 지워진 MR의 마지막 커밋(`sha`)으로 `repository/merge_base`가 답하는가 | **된다** | GET만 썼다. 프로젝트 4개, 브랜치가 지워진 병합 MR 13건에서 모두 200으로 답했다: `merge_base(sha, sha)`는 자기 자신 13/13, MR 안의 다른 커밋은 조상으로 4/4(커밋이 둘 이상인 MR만), MR에 없는 기준 브랜치 최신 커밋은 조상이 아님으로 13/13. 없는 커밋은 400 `Could not find ref`로 답한다. **표본에 스쿼시로 병합한 MR은 없었다.** 보충 조회(프로젝트 52개)에서도 0건이고, 52개 모두 병합 커밋 방식에 스쿼시는 기본 꺼짐이다. 대신 스쿼시 뒤처럼 커밋이 어느 브랜치에도 남지 않은 닫힌 MR 3건에서는 자기 자신·대상 브랜치에 없음·MR 커밋 목록이 모두 맞았다(3/3). 실제 스쿼시 병합은 확인하지 못했다 | Task 9의 조회를 `merge_requests/{iid}/commits`에 그 커밋이 있는지로 바꾼다(이 조회도 13/13에서 `sha`를 담고 있었다) |
| A3 | `claude plugin validate`가 Task 16의 매니페스트 모양을 받아들이는가 | **된다**(칸 둘 추가) | Claude Code 2.1.354에서 임시 폴더로 확인했다. Task 15 표의 훅 사건 8개(matcher까지 그대로, `Interrupt`만 `async` 없음), `userConfig`(`sensitive`), `.mcp.json`의 `alwaysLoad`와 `${user_config.*}`, 스킬 하나가 모두 통과한다. 검사 도구가 모양을 받아들인다는 뜻이고, 실제로 도는지는 B1~B9에서 본다. `--strict`는 `marketplace.json`의 `description`과 `plugin.json`의 `author`가 없으면 실패한다 | Task 16의 두 매니페스트에 `description`(마켓플레이스)과 `author.name`(플러그인)을 넣는다 |

A3에서 함께 본 것: 모르는 훅 이름은 플러그인 전체를 거부하지 않고 `unknown hook event; entry ignored at runtime`으로 그 항목만 버린다(2.1.354의 검사 도구가 한 말이고, 옛 버전에서 실제로 설치해 본 것은 아니다). README나 LICENSE가 없다는 지적은 공개 목록에 올릴 때만 해당하고 검사 결과를 바꾸지 않는다.

## 사용자와 함께 확인할 것

시험용 플러그인 설치는 사용자 승인 뒤에 한다.

| # | 확인할 것 | 되는가 | 확인한 방법 | 안 되면 바뀌는 곳 |
|---|---|---|---|---|
| B1 | Windows 데스크톱 앱에서 `"command":"node"`+`args`+`async` 훅이 도는가 | **된다** | 시험용 플러그인(훅이 받은 사건 이름과 칸 이름만 파일에 적고 아무 데도 보내지 않는다)을 사용자 승인 뒤 이 PC에 설치하고 데스크톱 앱 세션에서 보았다(2026-12-28). `SessionStart`·`UserPromptSubmit`·`PostToolUse`·`Stop`이 오고, 비동기 훅이 끝까지 돌았다. 이미 열려 있던 세션에는 `SessionStart` 없이 붙는다. 하위 에이전트의 수정에는 `agent_id`가 붙고 `session_id`는 본 세션의 것이다. 배경 작업의 알림도 `UserPromptSubmit`으로 온다. claude가 꺼지면 돌던 비동기 훅도 함께 끝난다 | Task 16 `hooks.json`의 `command`를 설정값(node 절대 경로)으로, 그래도 안 되면 멈추고 사용자에게 알린다 |
| B2 | Claude가 부른 스킬은 `PostToolUse(Skill)`, 사람이 친 `/superpowers:brainstorming`은 `UserPromptExpansion`으로 오는가 | 반은 된다 | Claude가 부른 스킬은 `PostToolUse(Skill)`로 오고 `tool_input.skill`이 `superpowers:<이름>`이다(2026-12-28). 사람이 친 `/superpowers:brainstorming`은 **아직 보지 못했다** — 켜기 전에 확인한다 | 오지 않는 쪽은 `UserPromptSubmit`에서 첫 낱말이 `/superpowers:`인지만 본다(저장·전송 안 함) |
| B3 | 이 레포에서 세션·워커를 열 때 루트 `.claude-plugin/marketplace.json` 때문에 플러그인이 저절로 붙지 않는가 | 문서로는 된다(설치할 때 눈으로 확인) | 플러그인이 붙는 길은 넷이다(설치 + `enabledPlugins`, `--plugin-dir`류의 실행 인자, `.claude/skills/` 아래의 플러그인 폴더, claude.ai 계정). 레포 루트의 `.claude-plugin/marketplace.json`은 여기에 없다 — 목록을 등록하고 설치해야 붙는다. 대신 이 레포의 `.claude/settings.json`에 `extraKnownMarketplaces`·`enabledPlugins`를 넣지 않는다 | 파일을 `claude-plugin/` 안으로 옮기고 README의 등록 명령을 바꾼다 |
| B4 | 비밀 설정값이 async 훅까지 오고, 데스크톱 앱이나 `claude plugin configure`로 넣을 수 있는가 | **된다** | `claude plugin configure … --values-stdin`으로 넣은 주소와 비밀 칸이 앱 세션의 비동기 훅과 기록 도구 서버의 환경변수까지 왔다(값은 적지 않고 길이만 견줬다, 2026-12-28) | 플러그인 자료 폴더의 파일에서 읽는다(README에 만드는 법) |
| B5 | 기록 도구의 권한 물음이 레포마다 한 번을 넘지 않는가 | 반은 된다 | 기록 도구를 부르면 훅에 `mcp__plugin_symphony-record_record__report_work`라는 이름으로 온다(2026-12-28). 권한을 몇 번 묻는지는 **아직 보지 못했다** — 켜기 전에 확인한다 | 사용자에게 묻고, 원치 않으면 Task 16에서 `report_work`를 뺀다 |
| B6 | 워커·인터뷰 서비스가 띄운 claude에서 신호가 0건인가(`CLAUDE_CODE_ENTRYPOINT`가 `sdk-`로 시작하는가) | 된다 | 세션 기록 파일의 `entrypoint` 값만 셌다(1,899개, 2026-12-27): 워커 작업 폴더의 세션 `sdk-cli` 34개, 인터뷰 체크아웃 폴더의 세션 `sdk-ts` 41개, 데스크톱 앱의 세션 `claude-desktop`. 훅이 보는 `CLAUDE_CODE_ENTRYPOINT`가 기록의 값과 같음은 앱 세션에서 확인했다. 그 밖에 워커는 `--setting-sources project`, 인터뷰 서비스는 `settingSources: []`라 사용자 범위로 설치한 플러그인은 애초에 붙지 않는다 | 두 서비스의 claude 자식 env에 `SYMPHONY_RECORD_OFF=1`을 넣고 훅이 그것을 본다 |
| B7 | 서브에이전트가 만든 임시 worktree를 `agent_id`와 폴더·브랜치 이름으로 알아볼 수 있는가(실제 이름을 적는다) | 이름으로는 된다 | 서브에이전트 하나를 임시 worktree로 띄워 보았다(2026-12-27): 폴더 `<본 저장소>/.claude/worktrees/agent-<16진수 17자>`, 브랜치 `worktree-agent-<같은 값>`. 워크플로가 띄운 것은 폴더 `wf_<실행 번호>-<순번>`, 브랜치 `worktree-wf_<같은 값>`이다. 바꾼 것이 없으면 끝나고 둘 다 저절로 사라진다. 훅 입력의 `agent_id`는 문서의 공통 칸에 있고 실제 값은 설치할 때 함께 본다 | 알려진 한계로 README에 적는다 |
| B8 | `ExitPlanMode`를 matcher에 넣으면 `/plan`의 동작이 달라지는가 | 달라진다(문서로 확인) | 문서가 답한다: 플러그인의 훅이 이 이름을 matcher에 적어 두면, 사이드바로 열리던 `/plan`이 예전 계획 모드로 열린다. 화면에서 견줘 보지는 않았다. 그래서 뺐다 | matcher에서 뺀다 — 계획 모드 승인은 카드를 만들지 않고 첫 수정이 만든다 |
| B9 | `Stop`이 끊김·오류 때 안 오고 `Interrupt`·`StopFailure`가 오는가. 다른 PC의 CLI 버전이 모르는 훅 이름 때문에 플러그인 전체를 거부하지 않는가 | 반은 된다 | 오류로 끝난 턴에는 `Stop` 대신 `StopFailure`가 왔다(CLI, 2026-12-28). 모르는 훅 이름은 그 항목만 버려진다(위 A3). 사람이 멈춘 턴의 `Interrupt`는 **아직 보지 못했다** — 켜기 전에 확인한다 | 거부하면 README에 최소 CLI 버전을 적고 `check`가 알려 준다 |
| B10 | 다른 PC에도 `.superpowers/sdd/<계획>/progress.md`가 생기는가 | | | 진행 수는 도구 보고만 쓴다 |
