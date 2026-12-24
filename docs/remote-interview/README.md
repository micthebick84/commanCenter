# 인터뷰 서비스 여러 PC 운영 안내

질문 세션(QUESTION)을 API PC 밖의 다른 PC에서도 처리하게 하는 구성이다. 설계는 `docs/superpowers/specs/2026-12-18-interview-multi-pc-design.md`.
이 저장소는 공개이므로 실제 주소·PC 이름·사용자 이름·경로·토큰은 여기에 적지 않는다. 아래 `<…>`는 설치하는 사람이 채운다.

| 표기 | 뜻 |
|---|---|
| `<API PC 주소>` | API가 떠 있는 PC의 LAN 주소 |
| `<원격 Windows>` / `<원격 Mac>` | 인터뷰 서비스를 추가로 띄우는 PC |
| `<설치 폴더>` | 그 PC에서 원격 인터뷰 서비스를 두는 폴더(기존 원격 워커 폴더 옆) |

## 동작 요약

- API는 claim 요청의 TCP 상대 주소(`getRemoteAddr()`)가 루프백일 때만 "같은 PC"로 본다. 서비스가 스스로 알리는 설정은 없다.
- 같은 PC가 아닌 claim은 `remoteReady=true`(= 서비스에 `INTERVIEW_WORK_ROOT` 설정)여야 받는다. 아니면 204를 돌려주고 워커 id당 경고를 한 번 남긴다(옛 서비스·설정 누락이 세션을 가져가지 못하게 막는다).
- claim마다 `pinned_worker_id`를 기록하고 `claim_seq`를 올려 돌려준다. 옛 `claimSeq`의 보고는 409로 버린다.
- 이어 묻기는 고정된 PC만 가져간다. 이 배포 전에 시작한 세션(고정 없음, 기존 Claude 대화 있음)은 같은 PC(API PC) claim만 가져간다.
- 고정된 PC의 하트비트가 10분(`app.interview.takeover-heartbeat-minutes: 10`) 넘게 없으면 QUESTION 세션은 다른 PC가 이어받는다. 새 PC는 앞 문답을 다시 구성해(4만 자 상한, 첫 질문은 유지) 마지막 추가 질문에 답한다. API 기동 후 10분 동안은 이어받기가 없다. 작업 인터뷰(INTERVIEW) 세션은 이어받지 않는다.
- **API PC도 동작이 바뀐다.** 턴의 하트비트가 600초 끊기면 이제 실패가 아니라 대기(QUEUED, 고정 유지)로 돌아가 다시 답한다. 턴당 최대 2회(기동 재큐와 횟수를 같이 쓴다)이고 넘으면 실패다. 사유 메모:
  - 질문: `답변 중이던 PC가 응답하지 않아 다시 대기합니다. 다른 PC가 앞 문답을 이어받아 답할 수 있습니다.`
  - 인터뷰: `인터뷰를 진행하던 PC가 응답하지 않아 다시 대기합니다.`
- 원격 claim에는 평문 DB 접속정보를 싣지 않는다. 세션 단위 읽기 전용 토큰으로 API의 `POST /mcp/db/{id}`를 부른다. 토큰은 그 턴이 RUNNING인 동안만 유효하고 claim마다 비운다. 쓰기 허용 연결은 원격에 보내지 않는다.
- 원격은 첨부를 `GET /worker/interviews/{id}/attachments/{attachmentId}/{part}`(part = `original`·`text`·`slide-N`·`media-N`)로 받아 자기 루트 아래에 둔다.

## 먼저 확인할 것 (API PC)

1. API PC 인터뷰 서비스의 `API_BASE_URL`이 `localhost`(루프백)여야 한다. `scripts/start-public.ps1`이 `http://localhost:8090`으로 넣으므로, 인터뷰 서비스 env 파일에서 이 값을 덮어쓰지 않았는지 확인한다. LAN 주소로 붙으면 API PC도 원격으로 판정돼 `remoteReady`가 없는 한 아무 것도 못 받는다.
2. API 앞에 전달 헤더 처리(`server.forward-headers-strategy`, RemoteIpValve, 앞단 프록시가 상대 주소를 바꾸는 구성)를 켜지 않는다. 켜면 원격 요청이 루프백으로 보여 평문 DB 비밀번호가 원격으로 나간다.

## 설치

### 빌드 묶음 만들기

저장소의 `netismaker-interview-service/`에서 만든다.

1. `npm ci` → `npm run build`. `tsconfig.json`의 `rootDir`가 패키지 폴더라서 결과는 `dist/src/`(서비스)와 `dist/test/`(시험)로 나뉜다.
2. `dist/src/`, `package.json`, `package-lock.json`을 묶는다(`dist/test/`는 필요 없다). `node_modules`는 두 방법 중 하나로 마련한다.
   - **Mac, 그리고 API PC와 운영체제·CPU 구조가 다른 PC:** 그 PC에서 `npm ci --omit=dev`를 돌린다. 일부 패키지가 플랫폼별이라 `node_modules`를 복사하면 안 된다.
   - **API PC와 운영체제·CPU 구조가 같은 Windows 원격:** API PC 빌드의 `node_modules`를 묶음에 담아 복사해도 된다(스펙 §5.9의 묶음 방식). 맞지 않으면 위 방법(`npm ci --omit=dev`)으로 대신한다.
   - `npm ci`는 npm 레지스트리에 접근할 수 있는 네트워크가 필요하다. 복사가 허용되는 것은 API PC와 운영체제·CPU 구조가 같은 Windows 원격뿐이고, 그 밖의 모든 PC(Mac 포함)는 레지스트리 접근이 있어야 설치할 수 있다.
3. 실행은 `node dist/src/index.js`(`npm start`와 같다). Node는 22를 쓴다.

인터뷰 서비스 코드가 바뀌면 원격 PC도 같은 커밋으로 다시 묶어 교체한다.

### 원격 Windows

- 기존 원격 워커 설치 폴더 옆 `<설치 폴더>\interview\`에 빌드 묶음을 두고 `node_modules`는 **API PC 빌드의 것을 복사**한다(운영체제·CPU 구조가 같을 때). 맞지 않거나 어긋나면 그 폴더에서 `npm ci --omit=dev`(레지스트리 접근 필요)로 대신한다. Node는 그 PC에 설치된 22를 쓴다.
- env 파일(`KEY=VALUE`)은 `<설치 폴더>\interview\` 안에 두고 권한을 관리자와 SYSTEM의 읽기만 남긴다(`icacls`로 상속 제거).
- 부팅 시 실행하는 예약 작업을 만든다(기존 원격 워커와 같은 계정 방식). env 파일을 읽어 환경변수로 올린 뒤 `node dist\src\index.js`를 띄운다.
- 중지 스크립트는 프로세스 트리째 끝낸다(`taskkill /PID <pid> /T /F`). Node만 끝내면 자식 `claude`·`git`이 남는다.

### 원격 Mac

- 기존 원격 워커 폴더 옆 `<설치 폴더>/interview/`에 둔다. Node 22는 설치 폴더 안의 것을 쓴다. `node_modules`는 그 Mac에서 `npm ci --omit=dev`로 만든다(레지스트리 접근 필요, 복사하지 않는다).
- 시작은 LaunchAgent(`~/Library/LaunchAgents`)로 한다. 중지 스크립트도 자식 프로세스까지 끝낸다.
- LaunchAgent는 화면 로그인 세션 안에서만 산다(원격 워커와 같은 제약). 로그아웃·재부팅 뒤 로그인이 없으면 서비스가 없다.

## env 목록

| 이름 | 설명 | 원격 Windows | 원격 Mac |
|---|---|---|---|
| `API_BASE_URL` | `http://<API PC 주소>:8090` (원격은 LAN 주소) | 필수 | 필수 |
| `WORKER_API_KEY` | API와 같은 워커 키. 화면·로그에 찍지 않는다 | 필수 | 필수 |
| `CLAUDE_CODE_OAUTH_TOKEN` | 같은 구독의 setup-token | 필수 | 필수 |
| `GITHUB_PAT` / `GITLAB_TOKEN` | clone용 git 토큰. API PC와 같은 범위 | 필요한 것만 | 필요한 것만 |
| `WORKER_ID` | PC마다 다르게(예: `interview-<pc>-1`). 고정·이어받기·기동 정합의 기준 | 필수 | 필수 |
| `INTERVIEW_KINDS` | 받는 종류(쉼표). 기본 `QUESTION,INTERVIEW` | `QUESTION` | `QUESTION` |
| `INTERVIEW_CONCURRENCY` | 동시 턴 수 | `2` | `1` |
| `INTERVIEW_MIN_FREE_MB` | 가용 메모리가 이보다 적으면 claim하지 않음. 기본 `0` = 확인 안 함. macOS는 `vm_stat`의 free+inactive+speculative 페이지로 센다 | `2048` | `1536` |
| `INTERVIEW_WORK_ROOT` | 절대 경로. **원격 PC에만 설정**하며 이것이 `remoteReady`를 켠다. 그 PC의 사용량 수집 경로 안에 둔다 | 필수 | 필수 |
| `SUPERPOWERS_PLUGIN_PATH` | superpowers 플러그인 폴더. 질문만 받아도 넣는다(아래) | 필수 | 필수 |
| `CLAUDE_CLI` | claude 실행 파일의 절대 경로(2.1.280 이상, Opus 5.6·Sonnet 5.6을 고른 세션까지 받으려면 2.1.354 이상). 없으면 홈의 `.local/bin/claude`·`.claude/local/claude`, `/opt/homebrew/bin`·`/usr/local/bin`·`/usr/bin`을 본 뒤 PATH의 `claude`를 쓴다. Windows는 확장자 없는 이름만 보므로 사실상 PATH뿐이라, 서비스를 띄우는 계정의 PATH에 없으면 넣어야 한다. 원격 워커 env와 같은 값을 쓰면 된다 | 필요할 때 | 필요할 때 |

- `INTERVIEW_WORK_ROOT`를 그 PC의 사용량 수집 경로(`USAGE_COLLECT_SYMPHONY_ROOTS`에 걸리는 곳) 안에 두는 이유는, 원격 세션의 claude 사용량이 Symphony 사용으로 집계되게 하기 위해서다.
- 원격 경로는 루트 아래로 다시 쓴다: `{루트}/{localKey}/session-{id}`, `{루트}/_refs/{sid}/{카탈로그 id}`, 첨부 사본 `{루트}/_attachments/{sid}/{attId}/{part}{확장자}`(짧은 경로).
- 하루 한 번 청소기가 돈다(기동 10분 뒤 첫 실행). API가 승인한 폴더만 지우고 진행 중 세션은 건드리지 않으며 링크를 따라가지 않는다.
- `SUPERPOWERS_PLUGIN_PATH`는 질문(QUESTION)만 받는 PC에도 넣는다. 서비스가 기동할 때 이 값이 비어 있으면 `Missing required env: SUPERPOWERS_PLUGIN_PATH`로 바로 끝난다. 질문 세션은 플러그인을 읽지 않고 기동 때도 값이 있는지만 보지만, 나중에 작업 인터뷰를 켤 것에 대비해 그 PC에 실제로 있는 플러그인 폴더(원격 워커 env에 있는 값)를 넣는다.
- API PC에는 `INTERVIEW_WORK_ROOT`를 넣지 않는다. 경로는 바뀌지 않지만(API PC의 claim은 루프백이라 다시 쓰지 않는다), 넣으면 원격 PC용 체크아웃 청소기가 API PC에서도 돌아 그 루트 아래 폴더를 원격 판정으로 지운다. API PC의 체크아웃은 API의 정리 잡(`InterviewCheckoutCleanupJob`)이 따로 맡는다.

## 확인 순서

1. **기동 줄**: 서비스 로그에 `kinds=QUESTION minFreeMb=<값> workRoot=있음`이 있는지. `workRoot=없음`이면 원격으로는 아무 것도 받지 못한다.
2. **워커 헬스**: 관리 화면 워커 헬스에 `WORKER_ID` 행이 뜨고 claude 로그인이 OK인지.
3. **질문 1건**: 평소처럼 질문을 하나 올려 원격이 받았는지 본다(`interview_session.pinned_worker_id`가 그 `WORKER_ID`). API PC가 먼저 가져갈 수 있으므로 몰릴 때 보는 것이 쉽다.
4. **이어 묻기**: 같은 세션에 추가 질문을 보내 같은 PC로 가는지 확인한다.

## 되돌리기

원격 처리만 멈추려면 원격 서비스를 중지하면 된다(중지 스크립트). 원격에 고정된 대기 세션은 고정 PC 하트비트가 10분 끊긴 뒤 API PC가 이어받고, 새 질문은 API PC가 받는다.

**API를 이 배포 전 버전으로 되돌릴 때는 원격 인터뷰 서비스를 모두 먼저 중지한다.** 옛 API는 루프백 판정·`remoteReady`·`kinds`·`sameHost`를 몰라, 원격 claim에도 복호화한 평문 DB 접속정보를 싣고 작업 인터뷰(INTERVIEW)도 원격에 넘기며, 원격 서비스는 API PC의 절대 경로로 돌게 된다. 원격을 멈춰도 남는 한계가 하나 있다: 옛 API는 고정을 몰라 원격에서 답한 질문 세션의 추가 질문을 API PC에 넘기는데, API PC에는 그 Claude 대화가 없어 이어 가지 못하고 실패할 수 있다(새 질문으로 다시 묻는다). DB 칸(V54)은 추가뿐이라 그대로 두어도 옛 API가 깨지지는 않는다.

## 배포 순서

1. API(`V54__interview_multi_pc.sql`: `pinned_worker_id`·`claim_seq`·`db_mcp_token_hash`). 파라미터 없는 claim은 예전 동작이고 API PC는 루프백이라 단독 배포해도 안전하다.
2. API PC 인터뷰 서비스. **원격보다 반드시 먼저** 새 버전이어야 한다. 옛 러너는 `takeover` 표지를 몰라 이어받은 세션의 첫 질문을 다시 묻는다.
3. 원격 Windows 설치 → 확인 순서 → 켬.
4. 원격 Mac 설치 → 확인 순서 → 켬.

원격 PC 작업(설치·재기동)은 매번 사용자 승인을 받는다.

## 알려진 제약

- 카탈로그 MCP 중 주소가 `localhost`인 것은 원격 PC에서 그 PC 자신을 가리켜 동작하지 않는다. 원격에서 쓸 MCP는 LAN 주소로 접근 가능해야 한다.
- Mac은 로그인된 화면 세션이 있어야 LaunchAgent가 돈다.
- 공용 PC는 다른 작업도 메모리를 쓴다. `INTERVIEW_MIN_FREE_MB`와 동시 수는 운영하며 조정한다. 고정된 PC가 바쁘면 이어 묻기는 그 PC가 빌 때까지 기다린다(이어받기는 하트비트 두절 때만).
- 원격 PC에 고객 소스·첨부 사본이 남는다(청소기가 7일 뒤 지움).
- 구독 사용량 한도는 모든 PC가 함께 쓴다.

## 원격에서 작업 인터뷰(INTERVIEW)를 켜기 전에 할 일

지금은 `INTERVIEW_KINDS=QUESTION`만 쓴다. 이어받기가 QUESTION 전용이므로 INTERVIEW를 켜면 원격이 죽을 때 세션이 이어지지 않고 대기만 한다. 켜기 전에 다음을 검토한다.

- superpowers 인터뷰 경로(스킬 플러그인 `SUPERPOWERS_PLUGIN_PATH`, 계획 파일, 입력 폼, 목업)가 원격 경로 규칙(`INTERVIEW_WORK_ROOT`)에서 그대로 동작하는지.
- 계획 파일 위치와 확정 때 API가 읽는 경로가 원격 PC에서도 맞는지.
- 이어받기를 INTERVIEW까지 넓힐지 여부.
