# 공용 레포 종료 노트 폴더를 작업마다 정하기 — 설계

날짜: 2026-12-09 · 이어지는 스펙: `2026-10-28-close-note-folder-by-repo-design.md`(레포 기준 폴더)

## 1. 왜

2026-12-08 제주도청 OTP 작업(작업 #62)의 종료 노트가 `HamonSoft/제주도청 공공와이파이/`가 아니라 `HamonSoft/라이나생명/`에 들어갔다. 작업이 올라간 레포는 카탈로그 8번 **Netis6.8**이고, 이 레포는 라이나생명뿐 아니라 여러 고객사가 함께 쓰는 공용 레포라 카탈로그 `note_folder`(`HamonSoft/라이나생명`)가 한 곳으로 고정돼 있었다. 레포 기준 폴더 규칙(2026-10-28)은 "레포 하나 = 폴더 하나"를 가정하는데 공용 레포에서는 그 가정이 깨진다.

규모(2026-12-09 확인): 카탈로그 8의 작업 21건 중 라이나생명이 아닌 것으로 확실한 것은 #62 하나. 카탈로그 7(Netis6.7)도 같은 구조.

## 2. 목표 / 비목표

목표
- 공용 레포는 **종료마다** 작업의 내용(제목·설명·계획)을 보고 고객사·현장 폴더를 고른다.
- 맞는 폴더가 없으면 루트 아래에 새 폴더를 만든다(사용자 결정: 추천안).
- Claude가 못 정하거나 실패해도 종료는 멈추지 않는다 — 카탈로그 폴더로 대체한다.

비목표
- 이미 끝난 작업의 노트를 옮기지 않는다(#62는 사람이 옮김).
- 일반 레포(레포 하나 = 고객사 하나)의 동작은 바꾸지 않는다. 표시를 켠 레포만 새 방식이다.
- 노트 파일 이름·프런트매터·본문, 진행상황 노트 위치(`CLOSE_NOTE_FOLDER` 한 곳)는 그대로.

## 3. 결정 규칙

카탈로그 `note_folder_per_task`(V52, 기본 꺼짐, 관리 화면 `노트 폴더: 작업마다 정함`)가 켜진 레포의 종료 노트 폴더:

1. 카탈로그 `note_folder`는 **대체 폴더**로만 쓴다(값 검증은 예전과 같다 — 잘못됐으면 노트 단계 실패).
2. 후보 = 볼트 루트(`CLOSE_NOTE_FOLDER`의 첫 단계) 아래 폴더 2단계까지(예전 2번과 같은 `candidates`). 후보가 없으면 Claude를 부르지 않고 대체한다.
3. Claude에게 레포(별칭·경로·설명), 작업(제목·설명 앞 1000자·확정 계획 앞 1500자), 후보 목록을 준다(자격증명 URL은 가림). 한 줄로 답하게 한다: 후보 경로 하나 / `NEW: 폴더이름` / `NONE`.
4. 해석: 후보와 정확히 같으면 그 폴더. `NEW: 이름`이면 `{루트}/{이름}` — 이름에 경로 구분자(`/`·`\`)가 들어 있거나 60자(UTF-16 단위)를 넘거나 정리하고 나서 비면 무효(`:`·`?`·`#`·`[` 같은 그 밖의 경로 문자는 `-`로 바꾼다, 별칭 폴더와 같은 정리), **같은 마지막 단계 이름의 후보가 이미 있으면 그 후보**를 쓴다(NFC·대소문자 무시; 같은 이름이 둘이면 무효).
5. 무효·`NONE`·후보 밖 답·Claude 실행 실패(exit≠0·예외)는 **대체**: 카탈로그 폴더 → `{루트}/{별칭}` → `CLOSE_NOTE_FOLDER`. 경고 로그만 남긴다(답 본문은 로그에 싣지 않는다). 실패해도 사용량은 종료 단계 사용량에 더한다.
6. **카탈로그에 기록하지 않는다**(`record=false`). 대신 NOTE_WRITTEN 보고를 받은 API가 이력 `노트 폴더(작업별 선택): {폴더}`를 남겨 잘못 골랐을 때 바로 보이게 한다. 공용 레포가 보낸 `noteFolder`(이 PR 이전 워커)는 카탈로그에 기록하지 않고 무시한다.

일반 레포(표시 꺼짐)는 예전 4단계(카탈로그 → Claude 선택 → 별칭 → 기본)를 그대로 따른다.

### 왜 실패해도 종료를 멈추지 않는가

예전 규칙은 Claude 폴더 고르기 실패를 노트 단계 실패로 멈춘다 — 그 결과가 **카탈로그에 굳어 영구히 남기** 때문이다. 작업마다 정하는 방식은 아무것도 기록하지 않으므로 잘못 골라도 그 노트 하나에 국한되고, 카탈로그 폴더로 대체한 노트도 사람이 옮기면 된다. 노트 본문을 만드는 같은 Claude가 죽어 있으면 어차피 곧바로 노트 단계에서 멈추므로 일시 장애는 이후 단계가 거른다.

## 4. 바뀌는 곳

### 서버
- **V52** `com.repo_catalog.note_folder_per_task BOOLEAN NOT NULL DEFAULT FALSE`.
- `RepoCatalogEntry`·`RepoCatalogDto`(View 끝 `boolean`, UpsertRequest 끝 `Boolean`)·`RepoCatalogService.applyNoteFolderPerTask`: 등록 기본 꺼짐, 수정은 **null=유지**(켜기/끄기 토글 같은 부분 바디가 표시를 지우지 않는다). 옛 생성자는 모두 남겼다.
- `CloseContext.noteFolderPerTask`: 끝 컴포넌트, `@JsonInclude(NON_DEFAULT)` — **꺼져 있으면 JSON에 키가 없다**(꺼진 레포의 claim·계약 파일 `claim-close*.json`은 예전과 바이트까지 같다). 옛 15개 인자 생성자 보존.
- `WorkerService`: NOTE_WRITTEN 보고에서 공용 레포이면 작업별 폴더 이력을 남기고, `noteFolder` 기록은 건너뛴다.

### 워커 — Java·Rust 같은 PR
- Java `CloseNoteFolderResolver.resolvePerTask`·`renderPerTask`·`proposedFolder`·`cut`.
- Rust `worker-rs/src/note.rs`의 `resolve_per_task`·`folder_prompt_per_task`·`proposed_folder`·`cut_with_note`, `dto.rs` `CloseContext.note_folder_per_task`(`null_as_default`).
- 프롬프트는 골든 파일 `worker-rs/contract/close-folder-prompt-per-task.txt`(Java `WorkerRsCloseContractTest.folderPromptPerTaskMatchesResolver`가 쓰고 Rust `per_task_folder_prompt_matches_the_contract_file`이 읽는다), 동작은 `cases/close-folder.json`의 `per-task-*` 사례 44개(Java가 쓰고 Rust가 재생)로 같다. 경고 로그 문구는 영어 한 줄이라 `close-texts.json`에 넣지 않았다(프롬프트는 골든이 덮는다).

### 화면
- `frontend/pages/admin/repo-catalog.vue`: `노트 폴더: 작업마다 정함` 토글(수정은 바꿨을 때만 보낸다), 목록 줄 `노트 폴더: 작업마다 정함 (대체: …)`.

## 5. 배포 순서와 주의

1. **API**(V52 — 병합 직전 `origin/main`의 가장 큰 번호를 다시 본다).
2. **종료를 맡은 워커** — 이 PC Java 워커, `WORKER_RS_KINDS`에 `CLOSE`가 있으면 Rust 워커(`public.env`의 키 이름만 확인). 진행 중 종료가 없을 때 재기동.
3. **프론트**(`.output` 재빌드).
4. 관리 화면에서 카탈로그 8(Netis6.8)·7(Netis6.7)의 표시를 켠다. **옛 워커가 남아 있을 때 켜지 말 것** — 옛 워커는 이 표시를 몰라 카탈로그 폴더로 쓴다(API가 `noteFolder` 기록은 무시하므로 해는 없지만 효과도 없다).

되돌리기: 카탈로그 표시를 끄면 즉시 예전 방식이다. API를 되돌려도 V52 칸은 남아 해가 없다(옛 API는 칸을 모르고 카탈로그 폴더로 쓴다).

## 6. 알려진 제한

- 판단의 품질은 실제 종료로만 확인된다 — 켠 뒤 처음 몇 건은 이력의 `노트 폴더(작업별 선택)`로 확인한다.
- 후보는 루트 아래 2단계까지다. 고객사 폴더 아래 더 깊은 구조는 고르지 못한다(2단계 폴더까지만 선택, 노트는 그 폴더 바로 아래).
- 새 폴더 이름은 Claude가 작업 글에서 읽은 그대로라 표기가 흔들릴 수 있다(같은 고객사를 다른 이름으로 두 번 만드는 경우) — 같은 이름이면 기존 폴더를 쓰지만 별칭·약칭은 다른 이름으로 본다. 흔들리면 후보 목록에 있는 쪽 이름을 쓰라는 프롬프트 규칙과 사람의 정리에 맡긴다.
- 공용 레포가 아니라 폴더 하나가 맞는 레포에 켜면 매 종료마다 Claude 호출이 늘고(최대 2분) 폴더가 흩어질 수 있다.
