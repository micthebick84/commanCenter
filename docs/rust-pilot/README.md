# Rust 워커 시범

워커 데몬 일부를 Rust(`worker-rs/`)로 옮겨 보는 시범이다. 설계는 `docs/superpowers/specs/2026-11-28-rust-worker-skeleton-design.md`, 구현 계획은 `docs/superpowers/plans/2026-11-28-rust-worker-skeleton.md`.
이 문서는 시범의 목적, 단계, 다음 단계로 가는 판단 기준과 측정 방법, 남긴 후속 항목을 모은다. 측정 결과는 `docs/rust-pilot/phase1-results.md`(1단계)·`docs/rust-pilot/phase2-results.md`(2단계)·`docs/rust-pilot/worker-close-results.md`(종료 단계)·`docs/rust-pilot/phase3-results.md`(3단계)에 따로 적는다. 결과 문서는 그날 잰 기록이고, 지금 라이브에서 켜져 있는지는 아래 단계 표가 기준이다. 2단계 설계는 `docs/superpowers/specs/2026-11-29-rust-worker-deploy-design.md`, 계획은 `docs/superpowers/plans/2026-11-29-rust-worker-deploy.md`.

## 시범의 목적 (세 가지)

1. **메모리 확보** — 워커 JVM의 상주 메모리(약 315MB)를 줄인다. Java 워커를 완전히 내릴 때만 얻는다. 1단계에서는 Rust 프로세스만큼 오히려 늘어난다(목표: 30MB 이하).
2. **속도** — 기동 시간(초 단위 → 즉시)과 상주 메모리만 줄어든다. 작업 시간은 claude·git·docker·maven 하위 프로세스가 좌우하므로 작업 처리 속도 이득은 거의 없다.
3. **다른 서비스에 Rust를 들이기 전 시험** — 순수 Rust 의존성만으로 Windows(gnu 툴체인)와 CI에서 빌드·시험·운영이 되는지, Java와 계약 파일로 어긋남을 막을 수 있는지 먼저 본다.

## 단계

| 단계 | 범위 | 상태 |
|---|---|---|
| 1단계 | 뼈대 + 분석(ANALYSIS) 경로: 하트비트, 기동 알림, 폴링, git 캐시, claude 실행, 결과 파싱, 보고 재시도, 유실 보고 재전송, claude 로그인 판정. 기본은 꺼짐(`WORKER_RS_ENABLED=true`일 때만 기동) | 병합됨(라이브, 2026-11-28) |
| 2단계 | 배포(DEPLOY)·배포 중지(UNDEPLOY) 처리: 미리 빌드, Dockerfile 생성, 설정 파일 덮어쓰기, docker, 공개 주소(Cloudflare DNS). 기본은 꺼짐(`WORKER_RS_KINDS`에 `DEPLOY`를 넣어야 함) | 라이브(2026-11-30 배포 전담 전환, 첫 실제 배포 2026-12-02) |
| 종료 단계 | 종료(CLOSE) 처리: 병합(GitLab REST·GitHub `gh`), 배포 중지, 납품 산출물 보관, 노트, 브랜치·worktree 정리. Java `TaskCloser`를 읽고 옮겨 단계 순서·재시도 건너뛰기·실패 문구를 맞췄고(계약 파일 `worker-rs/contract/`의 종료 파일들은 본문·문구·사례만 지킨다 — 순서·사전 확인·설정 기본값은 지키지 않는다, 아래 "종료 단계"의 계약 절), 부분 패치도 만든다(2026-12-15, 설계 `docs/superpowers/specs/2026-12-15-rust-worker-close-patch-design.md`). 기본은 꺼짐(`WORKER_RS_KINDS`에 `CLOSE`를 넣어야 함). 설계 `docs/superpowers/specs/2026-12-01-rust-worker-close-design.md` | 라이브(2026-12-10 전환, 첫 실제 종료 2026-12-15, 부분 패치는 2026-12-16에 켬). 2단계 조건의 배포 10건이 차기 전(그때 배포완료 7건)에 사용자 결정으로 앞당겼다 |
| 3단계(B) | 사용량 이벤트 수집과 관리자 사용량 보고를 비동기 Rust 서비스(`usage-rs/`)로. 스위치 셋 모두 기본 꺼짐(아래 "3단계") | 라이브(2026-12-07, 스위치 셋 모두 켬) |
| 주기 작업 | 상태 대조·도커/DNS 정리·사용량 수집·worktree 정리·레포 캐시 정리. 기본은 꺼짐(`WORKER_RS_JOBS`가 빈 값이면 모두 Java, 아래 "주기 작업") | 라이브(2026-12-23 1단계, 2026-12-24 2~4단계 — 이 PC의 Java 워커는 띄우지 않는다) |
| 이후 | 구현·디자인 처리 여부 | 아직 정하지 않음 — 2단계·종료 단계 결과를 보고 결정(2026-12-24부터 구현·디자인은 다른 PC의 Java 워커가 맡는다) |

숨기지 않을 사실: 분석 경로는 현재 운영에서 거의 도달하지 않는다(작업 등록은 승인대기 → 인터뷰로 가고, 워커 분석 큐는 `분석실패` 재시도 때만 생긴다). 1단계의 분석은 가장 짧은 끝-끝 경로라서 고른 시험용 레일이고, 실제 일감 검증은 2단계(배포)부터다.

## 켜고 끄기

- 켜기: `public.env`에 `WORKER_RS_ENABLED=true`(선택: `WORKER_RS_ID`, `WORKER_RS_KINDS`, 기본 `win-rs-worker-1`·`ANALYSIS`) 추가 → `scripts\stop-public.ps1 -Only worker-rs` → 작업 스케줄러로 기동. worker-rs는 스위치에 더해 `start-public.ps1 -WithWorkers`일 때만 뜬다(작업 스케줄러 `netisMaker-public`은 이미 `-WithWorkers`를 넘긴다 — 손으로 띄울 때 빠뜨리지 말 것). 인터뷰 서비스 다음에 뜨고, 첫 빌드는 900초 안에 끝나야 하며, `WORKER_RS_ID`가 Java 워커의 `WORKER_ID`(기본 `win-worker-1`)와 같으면 띄우지 않는다. 스위치가 꺼져 있으면 시작 스크립트는 worker-rs에 대해 아무것도 하지 않는다.
- 끄기(worker-rs 자체를 끄는 절차): **`WORKER_RS_KINDS`에 무엇이 들어 있든 같다.** 진행 중 작업이 없을 때 `public.env`에서 ① `WORKER_JAVA_ENABLED=false`(주기 작업 4단계)가 있으면 그 줄을 먼저 지우고(아니면 Java 워커가 뜨지 않아 이 PC에 워커가 하나도 없다) ② `WORKER_RS_ENABLED=true` 줄을 지우고 ③ Java `WORKER_KINDS` 줄을 지운다(Java 워커가 모든 종류를 받는다) → `stop-public.ps1 -Only worker-rs,worker` → 작업 스케줄러(Java 워커가 다시 뜨며 `WORKER_RS_JOBS`에 있던 주기 작업도 Java가 맡는다). 하트비트 행은 "끊김"으로 남으니 필요하면 지운다. 아래 단계별 "되돌리기"는 worker-rs를 켠 채 맡긴 일만 돌려주는 절차라 끄는 방법이 아니다.
- 워커 DTO·비밀 env 목록·상태 이름·분석 프롬프트를 바꾸면 Java `WorkerRsContractTest`가 `worker-rs/contract/`와 달라 실패한다. 갱신: `./gradlew test --tests '*WorkerRsContractTest' -Dcontract.update=true --no-daemon`.

## 2단계: 배포 전환·되돌리기·측정

Rust 워커가 배포·배포 중지를 처리한다. 배포를 받는 설정은 `WORKER_RS_KINDS`에 `DEPLOY`(와 `UNDEPLOY`)를 넣는 것뿐이고, 기본(`ANALYSIS`)에서는 1단계와 똑같이 동작한다.

**전환(전담 방식, 스펙 "전환 방식")** — 이 PC의 배포는 한 번에 한 건이어야 하므로 Java 워커는 배포를 내려놓는다. 진행 중인 작업이 없을 때 `public.env`에 두 줄을 넣고 두 워커를 재기동한다(`stop-public.ps1 -Only worker-rs`·`-Only worker` → 작업 스케줄러).

```
WORKER_RS_KINDS=ANALYSIS,DEPLOY,UNDEPLOY
WORKER_KINDS=ANALYSIS,IMPLEMENTATION,DESIGN,CLOSE
```

- 도커·미리 빌드·Cloudflare 설정은 `public.env`에서 Java 워커와 같은 값을 물려받는다(이름·기본값 동일, `worker-rs/README.md`의 표). 시작 스크립트는 `DEPLOY_DNS_OWNER_ID`를 Java 워커의 유효 이름(`WORKER_ID`, 기본 `win-worker-1`)으로 넘긴다 — Rust가 만든 DNS 레코드의 소유 태그가 Java의 것과 같아야 어느 쪽이 DNS 정리를 하든 고아 레코드를 회수한다.
- Rust 워커가 죽으면 배포대기·배포중지대기가 쌓인다(알림 없음, 관리 화면의 워커 상태와 대기 건수로만 보임). 전환 직후 며칠은 배포 건을 직접 확인한다. 재기동 전에는 자기 이름으로 진행 중인 배포가 없는지 본다.
- 상태 대조(reconcile)와 컨테이너·DNS GC는 `WORKER_RS_JOBS`에 있으면(`RECONCILE`·`DOCKER_GC`) Rust, 없으면 Java가 한다(아래 "주기 작업"). 구현·디자인은 Java다. 종료(CLOSE)는 `WORKER_RS_KINDS`에 `CLOSE`가 있으면 Rust가, 없으면 Java가 하며, 종료 단계의 배포 중지(`docker rm -f`)도 종료를 맡은 쪽이 한다.
- 덮어쓰기 사본(`deploy-override/task-<id>`) 청소는 Rust 워커 중 DEPLOY를 설정한 것만 시작 때 한다(배포 중인 작업의 사본은 API 목록으로 가려 남긴다). Java 워커는 설정과 무관하게 매 시작 때 청소한다. **DEPLOY를 켠 Rust 워커를 운영이 아닌 곳에서 띄울 때(손 실행·격리 끝-끝)는 `REPOS_DIR`을 반드시 임시 폴더로 준다.** 사본 폴더가 `REPOS_DIR` 옆이라, 운영 폴더를 쓰면 청소가 운영 배포의 사본을 지운다.

**되돌리기** — `public.env`에 `WORKER_JAVA_ENABLED=false`(주기 작업 4단계)가 있으면 그 줄을 먼저 지운다(아니면 Java 워커가 뜨지 않아 돌려줄 곳이 없다). 두 줄을 지우고 `stop-public.ps1 -Only worker-rs`·`-Only worker` 후 작업 스케줄러로 재기동(진행 중 작업이 없을 때). 서버는 재기동으로 끊긴 `배포중`을 `배포실패(재기동으로 중단)`로 돌린다.

**계약** — 배포 문구·Dockerfile 블록·기본값·시작 실패 표지는 `worker-rs/contract/`에 Java가 만든 목록으로 있고, Java 배포 코드를 바꾸면 `WorkerRsContractTest`·`WorkerRsDeployCasesTest`가 실패한다. 갱신은 `./gradlew test --tests '*WorkerRsContractTest' --tests '*WorkerRsDeployCasesTest' -Dcontract.update=true --no-daemon` 뒤에 `cd worker-rs && cargo test --locked --features test-bins`로 Rust 쪽이 새 문구를 따라가는지 확인한다. `worker-rs/tests/contract_texts.rs`는 문구 목록의 모든 조각이 Rust 소스에 그대로 있는지 대조하고, Java에만 남는 코드의 문구(미리 빌드 실행기 부재, 인터럽트)만 이유와 함께 제외한다.

**측정 항목** (`docs/rust-pilot/phase2-results.md`): Rust가 처리한 배포 건수와 성공·실패(Java 처리분과 나란히), 걸린 시간 비교, 상주 메모리, 코드·시험 줄 수와 같은 범위 Java 줄 수, 2단계 동안 Java 배포 코드가 바뀌어 계약 시험이 잡아 준 횟수.

**다음으로 가는 조건** (종료·구현·디자인 이식 등): Rust 처리 배포 10건 이상에서 Rust 탓의 실패 0, 격리 끝-끝 전 항목 통과, 양쪽 CI 통과. 안 되면 원인과 함께 보고하고 멈춘다.

## 종료 단계: 전환·되돌리기·주의

Rust 워커가 종료(CLOSE)를 처리한다. 2단계와 같은 전담 방식이라 Java 워커는 종료를 내려놓는다(두 워커가 같은 레포의 MR 병합·브랜치 삭제를 동시에 돌리면 겹친다). 전환 조건은 2단계 조건이 찼고 진행 중인 종료(`종료중`)가 없을 때이며, 사용자 승인으로 한다(실제로는 배포 10건이 차기 전에 앞당겨 전환했다 — 위 단계 표).

**전환** — 진행 중인 종료가 없을 때 `public.env`의 두 줄을 아래 값으로 바꾸고 두 워커를 재기동한다(`stop-public.ps1 -Only worker-rs`·`-Only worker` → 작업 스케줄러).

```
WORKER_RS_KINDS=ANALYSIS,DEPLOY,UNDEPLOY,CLOSE
WORKER_KINDS=ANALYSIS,IMPLEMENTATION,DESIGN
```

- 종료 설정(`CLOSE_OBSIDIAN_VAULT_DIR`·`CLOSE_NOTE_FOLDER`·`CLOSE_MERGE_METHOD`·산출물 설정·`GITLAB_TOKEN` 등)은 Java 워커와 같은 `public.env` 값을 물려받는다(이름·기본값 동일, `worker-rs/README.md`의 표). 시작 스크립트는 바꾸지 않았다. `CLOSE_OBSIDIAN_VAULT_DIR`이 없거나 폴더가 아니면 시작 때 경고가 나오고, 종료는 병합 전에 노트 단계 확인에서 실패한다.
- **`CLOSE_TEST_ONLY_PROJECT`는 운영에서 반드시 비워 둔다.** 격리 끝-끝 시험 전용이라, 값이 있으면 그 프로젝트가 아닌 레포의 종료는 아무것도 하지 않고 실패한다.
- Rust 워커도 claim의 `supports`에 `closePatch`를 알린다(`CLOSE`를 맡으면 `closeKeepBranch`, `DEPLOY`가 있으면 `deployOverrides`, 끝에 `closePatch` — Java `WorkerHttpClient.SUPPORTS`의 순서). 서버는 부분 패치 종료를 `closePatch`를 알린 워커에게만 주므로 Rust도 받는다(아래 "부분 패치").
- Rust 워커가 죽으면 **종료대기가 쌓인다**. 알림은 없고 관리 화면의 워커 상태와 대기 건수로만 보인다. 전환 직후 며칠은 종료 건을 직접 확인한다. 재기동 전에는 자기 이름으로 진행 중인 종료가 없는지 본다.
- Rust가 종료를 맡아도 배포 상태 대조(reconcile)·컨테이너/DNS GC의 담당은 따로 정한다 — `WORKER_RS_JOBS`에 있으면 Rust, 없으면 Java다. 종료 단계의 배포 중지는 Rust가 한다(`docker rm -f`, DNS 레코드 삭제).

**되돌리기** — `public.env`에 `WORKER_JAVA_ENABLED=false`(주기 작업 4단계)가 있으면 그 줄을 먼저 지운다(아니면 Java 워커가 뜨지 않아 종료를 맡는 워커가 없다). 두 줄을 전환 전 값(`WORKER_RS_KINDS=ANALYSIS,DEPLOY,UNDEPLOY`, `WORKER_KINDS=ANALYSIS,IMPLEMENTATION,DESIGN,CLOSE`)으로 되돌리고 두 워커를 재기동한다(진행 중 작업이 없을 때). 종료는 단계 진행이 서버에 남으므로, 끊긴 종료는 다른 워커가 남은 단계부터 이어 한다.

**부분 패치(`CLOSE_PATCH_ENABLED`)** — Rust 워커도 부분 패치 종료를 Java `TaskCloser`·`PatchBuilder`와 같은 순서·문구로 처리한다. 종료를 Java로 되돌리지 않고 켤 수 있다.

- 병합 전 확인: 볼트 확인 다음에 rebase 병합(GitHub, `CLOSE_MERGE_METHOD`는 대소문자 무시)·빈 빌드 명령·이 워커에 없는 빌드 도구를 거부한다(`부분 패치는 rebase 병합을 지원하지 않습니다`·`부분 패치 빌드 명령이 비어 있습니다`·`부분 패치 빌드 도구가 워커에 설정되지 않았습니다: <이름>`, 이름이 비면 통과). 병합이 이미 끝난 재시도(`MERGED` 완료)는 Java처럼 확인을 건너뛰고, 빌드 도구가 없으면 패치 단계가 실패한다.
- 병합 직전에 기준 브랜치 끝을 읽어 `MERGED` 보고의 `baseSha`로 보낸다(못 읽었거나 병합 커밋과 같으면 보내지 않는다). `MERGED` 뒤·배포 중지 앞에 패치 단계(`부분 패치`: 전·후 빌드, 항목 해시 비교, zip 업로드)를 하고 `PATCH_BUILT`(`patchEmpty`·`patchFileCount`)를 보고한다. 패치 단계의 실패 사유는 그대로 종료실패 사유다(재시도 또는 관리자 `패치 없이 마무리`).
- 브랜치 유지 종료는 패치 지시를 무시한다(Java `patchPending = !keep && …`). 부분 패치가 아닌 종료는 예전과 같다 — 새 git 호출·새 진행 보고 칸이 없다.
- 해시 목록 폴더(`close/patch-manifests`)와 worktree 이름(`patch-before-<id>`·`patch-after-<id>`)은 Java와 같아서, 종료를 Java로 되돌려도 캐시와 정리가 이어진다.

**켜는 순서**(진행 중인 종료가 없을 때, 사용자 승인으로):

1. 병합 뒤 이 PC Rust 워커를 재기동한다(`stop-public.ps1 -Only worker-rs` → 작업 스케줄러). 재기동 출력(`.run\autostart.log`, 예약 작업이 매번 덮어씀 — UTF-16이라 Git Bash `grep`은 못 찾으니 PowerShell `Select-String -Path .run\autostart.log -Pattern 'worker-rs starting'`로 읽는다)의 `[..]   worker-rs starting - netis-worker-rs-<sha7>.exe`에서 `<sha7>`이 이 기능의 병합 커밋이거나 그 뒤 커밋인지 확인한다(`<sha7>`은 시작 스크립트가 빌드한 라이브 체크아웃 HEAD — 라이브 체크아웃에서 `git merge-base --is-ancestor <병합 커밋> <sha7>`의 종료 코드가 0이면 된다; 라이브 체크아웃 HEAD가 병합 커밋을 포함하는지 봐도 같다; 이름 끝에 `-dirty-<시각>`이 붙으면 커밋 안 된 변경으로 빌드한 것). 라이브 체크아웃을 pull하지 않고 재기동하면 옛 실행 파일이 떠서 `closePatch`를 알리지 않는다 — 그 상태로 3단계에서 스위치를 켜면 Rust가 `CLOSE`를 맡고 Java `WORKER_KINDS`에 `CLOSE`가 없는 설정에서는 패치 종료를 받을 워커가 없어 종료대기에 알림 없이 쌓인다. 기동 줄 `worker-rs started: id=… kinds=…`는 병합 전후가 같아 이 확인이 되지 않는다(`kinds`에 `CLOSE`가 있는지만 본다 — `CLOSE`를 맡은 새 Rust 워커는 claim마다 `supports`에 `closePatch`를 싣고 시험 `close_runner.rs`가 고정하지만, claim URL은 워커·API 어느 로그에도 찍히지 않는다). Rust 종료 경로를 위해서는 API·Java 워커를 바꿀 것이 없다(API가 이미 `closePatch` 가드를 갖고 있다).
   - (선택) 카탈로그 화면의 "전역 스위치 꺼짐" 안내는 이 브랜치의 API jar와 프론트 `.output` 재빌드가 있어야 보인다: API를 반영해 재기동하고(`stop-public.ps1 -Only api` → 작업 스케줄러), 프론트 `.output`을 평소 프론트 반영 절차대로 다시 빌드하고 프론트를 재기동한다(시작 스크립트로는 `-RebuildFront` — 작업 스케줄러 `netisMaker-public`은 이 인자를 넘기지 않아 재기동만으로는 옛 `.output`이 그대로 뜬다; 재빌드를 먼저 하고 `-Only front` → 작업 스케줄러). Rust 종료 경로 자체에는 필요 없다.
2. 켤 레포마다 같은 커밋을 운영자가 두 번 빌드하고(카탈로그 미리 빌드 명령 그대로, 임시 폴더에 꺼낸 두 체크아웃에서 — 레포 캐시·`~/.m2`·`public.env` 툴체인은 읽기만 한다) 두 산출물을 `netis-patch-check <A> <B>`로 비교한다(라이브 체크아웃(또는 worktree)의 `worker-rs/`에서 실행한다 — 라이브 체크아웃이면 시작 스크립트가 쓰는 `worker-rs/target`에 빌드된다; 실행 파일, `cargo run --release --locked --bin netis-patch-check -- <A> <B>` — 빌드는 하지 않고 비교만 한다). 종료 코드 0 = 차이 없음, 1 = 차이(`--ignore`로 무시 패턴을 시험해 보고 `CLOSE_PATCH_IGNORE`에 더한다), 2 = 오류.
3. `public.env`에 `CLOSE_PATCH_ENABLED=true`를 넣고 API를 재기동한다(`stop-public.ps1 -Only api` → 작업 스케줄러). 스위치는 카탈로그 `부분 패치 만들기`가 켜진 모든 레포에 적용되므로, 2단계를 끝내지 않은 레포는 `부분 패치 만들기`를 꺼 둔다(확인 안 된 레포는 병합 뒤 패치 단계가 실패하거나 패치에 잡파일이 섞일 수 있다).
4. 첫 패치 종료는 관리자가 지켜본다: 진행 보고 `MERGED`(`baseSha`) → `PATCH_BUILT` → 배포 중지 → …, 작업 상세의 `부분 패치` 내려받기 또는 `변경 없음`, Rust 워커 로그의 `부분 패치:` 줄.
5. 되돌리기: 스위치 줄을 지우고 API를 재기동한다. 패치 모드가 이미 정해진 종료대기·종료실패는 그대로 Rust가 처리하거나 관리자가 `패치 없이 마무리`로 끝낸다. 종료 자체를 Java로 되돌리는 것은 위 "되돌리기"이고, Java 워커도 `closePatch`를 알리므로 패치 종료는 남은 단계부터 이어진다.

**Java와 다르게 한 것**(의도한 차이, 목록은 `worker-rs/README.md` "Task close"): 예상 못 한 오류의 실패 사유에 Java 예외 클래스 이름이 없다(`<단계> 실패: <원인>`). 실패 사유·로그·노트 본문의 토큰은 길이를 자르기 전에 가리고, 설정된 토큰과 토큰 모양 문자열도 가린다(Java는 자른 뒤 가려 반쪽짜리 자격 증명 URL이 남을 수 있다). head sha가 비어 있으면 MR이 이미 병합됐어도 거부한다. 부분 패치의 `PATCH-INFO.txt` `빌드 명령:` 줄은 설정된 토큰·URL 자격 증명·토큰 모양 문자열을 가려 쓴다(Java는 그대로 쓴다). 사용량 비용은 JSON 숫자 글자 그대로 둔다.

**계약** — `worker-rs/contract/`의 종료 파일은 Java가 만든다. 지키는 것은 본문·문구·사례다: claim·진행 보고·결과·산출물 업로드 요청의 본문, 고정 문구 조각(`close-texts.json` — 목록에 있는 리터럴마다 Java 소스에 나오는 횟수), 노트·폴더 프롬프트 전문, 순수 함수 사례(노트 쓰기·메타·정리, 폴더 고르기, 사용량 합, 배포한 적 없음, 산출물 고르기, 맨 토큰 가리기, GitLab·`gh` 요청 사례). 부분 패치는 `patch-texts.json`·`patch-constants.json`·`patch-calls.json`·`patch-manifest-java.json`·`cases/`의 패치 사례(`WorkerRsPatchContractTest`·`WorkerRsPatchCasesTest`·`WorkerRsPatchScanCasesTest`)가 같은 방식으로 지키고, `worker-rs/tests/patch_texts.rs`가 패치 문구를 Rust 소스와 양방향으로 대조한다. 이것들이 다루는 Java 코드를 바꾸면 `WorkerRsCloseContractTest`·`WorkerRsCloseCasesTest`·`WorkerRsCloseRequestCasesTest`·`WorkerRsPatch*`가 실패한다. **지키지 않는 것**: `TaskCloser.process`의 단계 순서·건너뛰기·사전 확인, 종료 설정 이름과 기본값(`application-worker.yml`의 `CLOSE_*`·`BRANCH_PREFIX`), `WorktreeService.discard`의 worktree 종류, `ClaudeExecAdapter.NO_TOOLS_ARGS`, `ArtifactPublisher`의 꺼내기 순서(`create` → `cp` → `rm -f`)와 시간 상한, 문구 목록에 없는 새 문구 — 이것들은 Rust 코드와 시험이 Java를 읽고 옮긴 것이라 Java가 바뀌어도 Java 시험은 초록이다. 그래서 Java 종료 코드(부분 패치 `workerdaemon/patch/*`·`DeployPrebuilder.buildOnly`·`GitRepoCache.fetchPatchCommits`·`WorktreeService.createAtCommit` 포함)를 바꾸는 PR은 같은 PR에서 `worker-rs`를 맞추고 `Worker RS (cargo test)` 잡(**필수 체크**, 2026-12-03부터)이 초록인 것을 보고 병합한다(`CLAUDE.md`). 그 잡이 필수라 Rust 종료 코드가 깨진 채 병합되지는 않지만, Java 종료 코드만 바뀐 PR은 계약 파일이 안 바뀌어 이 잡이 초록이다. 그 남은 빈틈(Java 쪽에 소스 지문·흐름 golden·새 문구 검사·설정 기본값 golden을 더하는 것)은 종료를 Rust로 전환하기 전에 하려던 후속 작업인데, 하지 않은 채 2026-12-10에 전환했고 아직 남아 있다. 갱신은 `./gradlew test --tests '*WorkerRsContractTest' --tests '*WorkerRsDeployCasesTest' --tests '*WorkerRsCloseContractTest' --tests '*WorkerRsCloseCasesTest' --tests '*WorkerRsCloseRequestCasesTest' --tests '*WorkerRsPatch*' -Dcontract.update=true --no-daemon` 뒤에 `cd worker-rs && cargo test --locked --features test-bins`. CI `Worker RS (cargo test)` 잡은 같은 `cargo test --locked --features test-bins`에 `--no-fail-fast`를 더해 돌리므로 새 시험 파일도 따로 설정 없이 돈다.

## 주기 작업: 담당·켜는 순서·되돌리기·점검

설계 `docs/superpowers/specs/2026-12-22-rust-worker-periodic-jobs-design.md`. Java 워커의 주기 작업 다섯 개를 worker-rs도 할 수 있게 했다. **병합만으로는 아무것도 켜지지 않는다** — `WORKER_RS_JOBS`가 비어 있으면 다섯 작업 모두 Java가 한다.

| `WORKER_RS_JOBS` 이름 | 작업 | 실행 때 | Java에서 끄는 스위치 |
|---|---|---|---|
| `RECONCILE` | 배포 상태 대조 | 5분마다(첫 회차는 5분 뒤) | `DEPLOY_RECONCILE_ENABLED` |
| `DOCKER_GC` | 컨테이너·이미지·DNS 레코드 정리 | 60분마다(첫 회차는 60분 뒤) | `DEPLOY_GC_ENABLED` |
| `USAGE` | claude 사용량 수집 | 5분마다(첫 회차는 60초 뒤) | `USAGE_COLLECT_ENABLED` |
| `WORKTREE_CLEANUP` | 오래된 작업 폴더 삭제 | 매일 02:30 | `WORKTREE_CLEANUP_ENABLED` |
| `REPO_CACHE_CLEANUP` | 안 쓰는 레포 캐시 삭제 | 매일 03:00 | `REPO_CACHE_CLEANUP_ENABLED` |

**담당 정하기** — 시작 스크립트가 `WORKER_RS_JOBS` 하나로 두 워커의 환경을 만든다. 목록의 작업은 worker-rs에 `WORKER_JOBS`로 넘기고 Java 워커에는 위 표의 스위치를 `false`로 넘긴다. `WORKER_RS_ENABLED`가 `true`가 아니면 목록을 무시한다. 모르는 이름은 `[warn]`을 찍고 Java가 계속 맡는다. `public.env`에 직접 넣은 `..._ENABLED=false`(또는 cron `-`)는 두 워커 모두 하지 않는다는 뜻이다. 한쪽 워커만 재기동하면 `[warn] …: started with other WORKER_RS_JOBS`가 나온다. 맡긴 작업이 있는데 worker-rs가 뜨지 못하면 `[FAIL] worker-rs: jobs waiting until it is fixed: …`가 나오고 고칠 때까지 아무도 하지 않는다. 떠 있던 worker-rs가 나중에 죽는 것은 아무도 알려 주지 않는다. 맡은 작업은 worker-rs 기동 줄 `worker-rs started: … jobs=…`(`.run\worker-rs.log`)로 확인한다.

`WORKER_JAVA_ENABLED=false`를 넣으면 `-WithWorkers`여도 Java 워커를 띄우지 않는다. 떠 있는 것은 끄지 않는다(`stop-public.ps1 -Only worker`). 이때 다섯 작업 중 맡은 쪽이 없는 것이 있으면 `[FAIL] jobs without an owner: …`로 스크립트가 실패로 끝난다(다른 서비스는 뜬다). 스크립트는 주기 작업만 본다. 분석·배포·종료 같은 작업 종류는 보지 않는다.

**켜는 순서** — 단계마다 사용자 승인을 받는다. 병합만으로 켜지는 단계는 없다. 이 PC에 진행 중인 작업(분석·구현·디자인·배포·종료)이 없을 때 `public.env`를 고치고 재기동한다. 1–3단계는 두 워커를 함께(`stop-public.ps1 -Only worker,worker-rs` → 작업 스케줄러), 4단계는 Java 워커만(`stop-public.ps1 -Only worker` → 작업 스케줄러) 재기동한다 — worker-rs는 `WORKER_JAVA_ENABLED`에 따라 받는 환경이 달라지지 않는다. 4단계에서 Java 워커를 멈출 때 구현 중이던 작업은 구현대기로 돌아가지 않고 몇 분 뒤 구현실패가 된다(그 워커의 기동 정합이 다시 돌지 않는다).

| 단계 | `public.env` | 켜기 전 | 켠 뒤 확인 |
|---|---|---|---|
| 0 | `WORKER_RS_JOBS` 없음 | 병합·재기동 | 기존 동작 그대로. 다섯 작업은 Java |
| 1 | `WORKER_RS_JOBS=RECONCILE,DOCKER_GC` | 점검 도구의 `docker` 목록을 눈으로 확인. 도커 서버가 있는 원격 PC의 워커에서 도커 정리·상태 대조가 꺼져 있는지 확인(원격 조회는 그때 승인받는다) | 하루: `reconcile: 확인 … · 보고 … · 모름 …`(시간마다)과 `GC: 컨테이너 …` 줄이 끊기지 않음, 라이브 컨테이너·이미지 목록, 잘못된 배포중단됨 0건 |
| 2 | 1단계 + `USAGE` | 같은 기록을 Java와 Rust 수집기에 넣은 결과의 차이 0(설계 §7.3). 도구는 `worker-rs/tests/usage_real_check.rs`와 `ClaudeUsageRealCheck`이고 명령은 두 파일의 머리 주석에 있다. 2026-12-22 이 PC 결과: 파일 2,347개·이벤트 52,706건에서 차이 0, 라이브 상태 파일 사본으로는 처음부터 다시 읽는 것 0. 그 뒤 어느 쪽 수집기가 바뀐 경우에만 켜기 전에 다시 돌린다 | 첫 회차가 이어 읽기인지(`새 줄`이 평소 수준), 보고 화면의 PC 이름이 같은지, 하루 동안 `거절`·`못 읽은 줄` |
| 3 | 다섯 이름 모두 | 점검 도구 `worktrees`·`repos`는 그날 새벽 Java 회차가 지운 뒤에 돌리게 되므로 지운 개수는 비교할 수 없다. Java 요약 줄의 남긴 사유별 개수(Java는 남긴 합계를 적지 않는다)와 도구 요약의 사유별 개수가 맞는지(도구의 `사용 중(락)`은 늘 0이다), 기한을 넘겼는데 Java가 이유 없이 남긴 것을 도구가 지우겠다고 내지 않는지 본다(회차 뒤에 기한을 넘긴 것은 낼 수 있다). `WORKTREE_CLEANUP_CRON`·`REPO_CACHE_CLEANUP_CRON`을 넣었다면 `초 분 시 * * *` 또는 `-`인지 — 다른 모양이면 worker-rs 전체가 뜨지 않는다 | 이틀 밤: 02:30·03:00의 `worktree 정리 완료`·`레포 캐시 정리 완료` 줄, 지운 캐시가 30일 넘게 안 쓴 것인지 |
| 4 | 3단계 + `WORKER_JAVA_ENABLED=false` | `WORKER_RS_KINDS`에 `ANALYSIS,DEPLOY,UNDEPLOY,CLOSE`가 있음. Java 워커의 유실 보고가 비었음(`dead-letter`의 `<WORKER_ID>.jsonl`). 구현·디자인은 원격 워커만 맡게 되므로 **원격 워커가 살아 있고 `IMPLEMENTATION,DESIGN`을 받는지 사람이 확인** | 메모리 전후, 다음 구현이 원격에서 시작되는지 |

4단계에 남는 위험은 사용자가 그때 판단한다: 원격 PC 두 대가 모두 꺼지면 구현이 대기열에서 기다린다. DB 작업은 원격 워커에서 처음 도는 것이 된다. 관리 화면의 워커 목록에는 이 PC Java 워커가 꺼진 것으로 남는다. 3단계 뒤에 멈춰도 되며, 그때는 메모리 이득이 없고 Java 워커는 계속 떠 있다.

**되돌리기** — 1–3단계: `WORKER_RS_JOBS`에서 그 이름을 빼고 두 워커를 재기동한다. 4단계를 켠 뒤에 작업을 되돌릴 때는 `WORKER_JAVA_ENABLED=false` 줄을 먼저 지운다(남겨 두면 뺀 작업을 맡는 워커가 없다). 4단계만 되돌리기: `WORKER_JAVA_ENABLED` 줄을 지우고 작업 스케줄러로 기동한다(Java 워커가 뜬다). 사용량 이어 읽기 파일과 잠금 파일은 Java와 같이 쓰므로 넘길 때와 되돌릴 때 준비할 것이 없다.

**점검 도구(읽기 전용)** — `netis-jobs-check worktrees|repos|docker`는 지금 돌리면 지울 것을 보여 준다. 지우거나 만들거나 잠그지 않고, API·Cloudflare에는 GET만, docker에는 `ps`·`images`·`inspect`만 보낸다. 워커가 받는 것과 같은 환경이 필요하다. **새 PowerShell 창**(이미 있는 환경 변수가 파일보다 우선한다)을 열고 라이브 체크아웃의 저장소 루트에서 아래를 돌린다. 끝나면 창을 닫는다(비밀값이 그 창에 남는다).

```powershell
. .\scripts\public-proc.ps1
Import-PublicEnv (Join-Path $env:USERPROFILE 'netis-maker\public.env')
# the same values start-public.ps1 gives the workers
$env:API_BASE_URL = 'http://localhost:8090'
if (-not $env:WORKER_API_KEY) { $env:WORKER_API_KEY = 'dev-only-change-me' }
$env:DEPLOY_DNS_OWNER_ID = Get-EffectiveWorkerId $env:WORKER_ID 'win-worker-1'
Set-Location .\worker-rs
& "$env:USERPROFILE\.cargo\bin\cargo.exe" run --release --locked --bin netis-jobs-check -- docker
# then the same line with: -- worktrees   and   -- repos
$LASTEXITCODE
```

- 목록을 믿기 전에 첫 줄들(`worktree-root`·`repos-dir` 경로, `API`, `docker 데몬`, `DNS 소유자`)을 라이브 설정과 대조한다. 다른 곳을 본 결과일 수 있다.
- 종료 코드 0 = 모두 읽음, 2 = **확인하지 못한 것이 있음**(또는 오류). 2면 빈 목록을 "지울 것 없음"으로 읽지 않는다.
- `cargo`가 빌드하지 못하면 종료 코드는 0도 2도 아니며 아무것도 확인하지 않은 것이다.
- 실제 회차는 지우기 직전에 다시 확인하므로 목록보다 적게 지울 수 있다. 잠금을 잡지 않으므로 "사용 중(락)"은 보이지 않는다. `docker`는 이름 없는(dangling) 이미지를 보여 주지 않는다.
- `..._ENABLED=false`나 cron `-`로 꺼 둔 작업은 점검하지 않고 오류로 알린다.

**계약** — 주기 작업의 요청 본문과 판단 사례는 `worker-rs/contract/`에 Java가 만든다(`WorkerRsJobsCasesTest`·`WorkerRsJobsUsageCasesTest`·`WorkerRsCleanupCasesTest`). Java 주기 작업을 바꾸는 PR은 같은 PR에서 `worker-rs`를 맞춘다. 갱신은 `./gradlew test --tests '*WorkerRsJobs*' --tests '*WorkerRsCleanupCasesTest' -Dcontract.update=true --no-daemon` 뒤에 `cd worker-rs && cargo test --locked --features test-bins`. 실행 주기·설정 이름·기본값은 이 계약이 지키지 않는다.

## 3단계: 사용량 서비스(usage-rs) 전환·되돌리기·장애 영향

설계 `docs/superpowers/specs/2026-11-30-rust-usage-service-design.md`, 계획 `docs/superpowers/plans/2026-11-30-rust-usage-service.md`. A(워커)가 쓰지 않은 비동기 웹 스택(axum·tokio·sqlx·JWT)을 실제 트래픽으로 시험하는 자리다. 메모리 이득은 없다(API JVM은 그대로이고 프로세스가 하나 는다). 빌드는 이 PC에 둔 binutils가 필요하다(`docs/rust-pilot/build-tools.md`). 빌드·실행·시험 방법은 `usage-rs/README.md`.

옮기는 경로는 다섯 개다: 수집 `POST /worker/usage/claude-code-events`(워커 키)와 보고 `GET /api/usage/summary`·`GET /api/usage/summary.csv`·`GET`/`POST /api/usage/subscription-fees`(JWT 관리자). 사이드바 구독 한도 패널(`/api/usage/claude`)과 한도 수집(`/worker/usage/rate-limits`)은 Java에 남고, 표 마이그레이션도 계속 Java Flyway가 한다. **Java의 사용량 경로는 지우지 않았다** — 스위치를 지우면 예전 경로로 돌아간다.

**스위치 셋** (모두 기본 꺼짐, 따로 켜고 따로 되돌린다)

| 스위치 | 어디에 | 하는 일 |
|---|---|---|
| `USAGE_RS_ENABLED=true` | API PC `public.env` | `start-public.ps1`이 `-WithWorkers`와 무관하게 다른 서비스를 다 띄운 뒤 usage-rs를 빌드(`cargo build --release --locked`, 900초 상한, 이 빌드만 PATH 앞에 binutils 폴더 — 없으면 `[FAIL]`)하고 `%USERPROFILE%\netis-maker\run\bin\netis-usage-rs-<sha7>.exe` 사본으로 띄운다. 준비 줄 `usage-rs started:`, 로그 `.run\usage-rs.log`, 빌드 로그 `.run\usage-rs-build.log`. 스위치가 없으면 시작·정지 스크립트는 usage-rs에 대해 아무 줄도 찍지 않는다 |
| `USAGE_API_BASE_URL=http://<API PC>:8095` | 각 워커 PC(이 PC `public.env`, 원격 워커 `worker.env`) | 사용량 수집을 맡은 워커의 이벤트 전송만 이 주소로. Java 워커(`netis-maker.worker.usage-collect.api-base-url`), 이 PC의 `WORKER_RS_JOBS`에 `USAGE`가 있으면 worker-rs. 비면 `API_BASE_URL`. 그 워커의 기동 로그 `사용량 전송 주소: …`로 확인. 키는 같은 `WORKER_API_KEY` |
| `NUXT_USAGE_PROXY_TARGET=http://localhost:8095` | API PC `public.env`, **프론트 빌드 때** 읽음 | 보고 경로 세 개(`/api/usage/summary`, `/api/usage/summary.csv`, `/api/usage/subscription-fees`)만 usage-rs로 보내는 프록시 규칙을 빌드에 넣는다(`frontend/config/usageProxyRules.ts`). 비면 산출물이 예전과 같다. 실행 중에 바꿔도 소용없고 `start-public.ps1 -RebuildFront`로 다시 빌드해야 반영된다 |

usage-rs가 받는 설정: 시작 스크립트가 `WORKER_API_KEY`(API가 보는 값 그대로 — 없으면 같은 개발용 값), `USAGE_RS_JWKS_URL=http://localhost:9000/oauth2/jwks`, `USAGE_RS_ISSUER=<공개 auth 주소>`를 넘기고, `SPRING_DATASOURCE_URL`·`USERNAME`·`PASSWORD`, `USAGE_RS_PORT`(기본 8095), `USAGE_COUNT_FROM`은 API처럼 `public.env`에서 물려받는다. **usage-rs에는 DB 비밀번호 기본값이 없다**(API는 `application.yml` 값으로 물러나지만 usage-rs는 실행 파일에 비밀번호를 넣지 않는다) — `SPRING_DATASOURCE_PASSWORD`가 비어 있으면 시작 스크립트가 띄우지 않고 `[FAIL] usage-rs: SPRING_DATASOURCE_PASSWORD is not set …`를 찍는다(값은 어디에도 찍지 않는다). 서비스는 사내망의 모든 주소에서 받는다(원격 워커가 직접 보내므로).

**연결 제한(들어갔다)**: 서비스에 헤더 읽기·유휴 연결 시간 제한과 동시 연결 상한이 들어갔다(`http::ServeLimits::PRODUCTION`) — 요청 머리는 30초 안에 다 와야 하고(연결 직후와 응답 뒤 다음 요청을 기다릴 때 모두, 바이트를 조금씩 보내도 늘지 않는다 — 그래서 다음 요청을 기다리는 keep-alive 연결은 약 30초에 끊긴다), 진행 중 요청도 오가는 바이트도 없이 60초가 지난 연결은 graceful shutdown을 받고, 그 뒤 60초 동안에도 조용하면 버려진다(소켓을 닫음 — 응답을 읽지 않는 클라이언트도 최대 약 120초에 끊긴다), 동시 연결은 64개까지다(차면 새 연결은 자리가 날 때까지 운영체제 대기열에서 기다리고, 처음 찰 때 경고 한 줄). 그래서 키도 토큰도 없는 사내망 클라이언트가 연결만 열어 두거나 응답을 읽지 않는 방식으로 연결 하나를 재기동까지 붙잡지는 못한다. 그러나 **클라이언트별 상한이 없다** — 연결을 계속 다시 열거나(연결마다 최대 30초), 30초 안쪽 간격으로 요청을 계속 보내거나, 응답을 천천히라도 계속 읽는 클라이언트는 그동안 자리를 차지하므로 키 없는 호스트 하나가 64자리를 모두 채울 수 있다(그동안 다른 연결은 운영체제 대기열에서 기다린다. 워커의 사용량 전송은 늦어질 뿐 빠지지 않는다 — 다음 회차에 같은 파일 위치부터 다시 보낸다). 그래서 아래 1단계에서 방화벽 규칙의 원격 주소를 좁힌다(켜기 조건). 2026-12-03 실행 파일로 확인: 아무것도 안 보내는 연결·머리를 반만 보낸 연결·응답 뒤 놀고 있는 연결은 모두 30초에, 요청을 파이프라인으로 보내며 응답을 읽지 않는 연결은 120초에 끊겼다.

**켜는 순서** (병합 뒤, 단계마다 사용자 승인)

1. **방화벽(서비스 첫 기동 전에)**: API PC에 서비스 포트(기본 8095)의 사내망 인바운드 규칙을 **먼저** 넣는다. **켜기 조건**: 규칙의 원격 주소를 **원격 워커 PC 주소로만** 좁힌다(주소는 문서에 적지 않는다, 이 PC 워커·프론트는 localhost라 필요 없다) — 좁히지 않으려면 먼저 클라이언트별 상한을 코드에 넣는다(위 "연결 제한"). 기동 때 "Windows 보안 경고" 창이 떠도 **취소하지 않는다** — 실행 파일 경로(`run\bin\netis-usage-rs-<sha7>.exe`)가 커밋마다 바뀌는데, 취소하면 그 경로의 차단 규칙이 생기고 차단 규칙은 포트 허용 규칙보다 우선한다. 그러면 원격 워커의 전송만 조용히 실패한다(이 PC 워커·프론트는 localhost라 그대로 돌아 알아채기 어렵다).
2. **서비스**: `public.env`에 `USAGE_RS_ENABLED=true` → `stop-public.ps1 -Only usage-rs` → 작업 스케줄러(`Start-ScheduledTask -TaskName netisMaker-public`). `[ok] usage-rs ready`를 확인하고, 아직 아무도 쓰지 않는 동안 비교 도구로 끝난 기간의 요약·CSV가 Java와 글자 그대로 같은지 본다(스펙 §8).
3. **수집**: 워커마다 `USAGE_API_BASE_URL=http://<API PC>:8095`. 이 PC 워커 먼저(`stop-public.ps1 -Only worker,worker-rs` → 작업 스케줄러, 진행 중인 작업이 없을 때 — `USAGE`를 맡은 쪽이 새 주소를 읽어야 한다) 한 회차 확인(수집기 표 `com.claude_usage_collector`의 마지막 보고 시각) → 원격 워커 두 대(jar 갱신 + `worker.env`).
4. **조회**: `public.env`에 `NUXT_USAGE_PROXY_TARGET=http://localhost:8095` → 프론트 `.output`을 평소 프론트 반영 절차대로 다시 빌드하고 프론트를 재기동한다(시작 스크립트로는 `-RebuildFront` — 작업 스케줄러 `netisMaker-public`은 이 인자를 넘기지 않는다; 빌드는 이 값이 든 환경에서 해야 한다). 보고서 화면에서 직접 확인.

**되돌리기는 켠 순서의 반대로**: 4는 `NUXT_USAGE_PROXY_TARGET` 줄을 지우고 프론트를 다시 빌드·재기동, 3은 각 워커의 `USAGE_API_BASE_URL` 줄을 지우고 `USAGE`를 맡은 워커를 재기동(이 PC는 `stop-public.ps1 -Only worker,worker-rs` → 작업 스케줄러. Java 워커만 재기동하면 worker-rs가 멈춘 주소로 계속 보낸다). 3에서 그동안 못 보낸 것은 다음 회차에 API로 간다. 2는 `USAGE_RS_ENABLED` 줄을 지우고 `stop-public.ps1 -Only usage-rs`, 1은 방화벽 규칙 삭제(서비스를 멈춘 뒤). **3이나 4가 켜진 채로 서비스만 끄지 않는다.** Java 경로는 그대로 있으므로 스위치만 지우면 예전 상태다.

**usage-rs가 내려가 있을 때** (스위치는 켜져 있는데 죽었거나, 재기동 때 빌드가 실패한 경우 — 이전 실행 파일로 넘어가지 않는다):

- 워커의 사용량 전송이 실패한다. 수집기는 읽은 위치를 그대로 두고 다음 회차에 **같은 파일 위치부터** 다시 보내므로 늦어질 뿐 빠지지 않는다(같은 줄이 두 번 가도 upsert가 막는다).
- 4를 켠 뒤라면 관리자 보고서 화면(요약·CSV·구독료)이 오류가 된다.
- 사이드바 사용량 패널(`/api/usage/claude`)과 그 밖의 모든 화면·작업은 그대로 돈다.
- 알아채는 곳: 시작 스크립트의 `[FAIL] usage-rs`, `.run\usage-rs.log`의 `usage-rs fatal:` 줄, 수집기 표의 마지막 보고 시각. 이것이 Java 하나로 돌 때보다 늘어나는 운영 부담이다.

**가격표가 바뀔 때**: 가격표는 `usage-rs/contract/values.json`을 거쳐 실행 파일에 컴파일돼 들어간다. yml을 고친 PR에서 `./gradlew test --tests '*UsageRsContractTest' --tests '*UsageRsCasesTest' -Dcontract.update=true --no-daemon`으로 계약 파일을 다시 쓰고 Rust 시험을 돌린 뒤, 병합하고 **API와 usage-rs를 둘 다** 재기동한다(`CLAUDE.md` "Claude 사용량 수집·비용 보고").

**Java SQL 지문**: 계약 시험은 본문·값만 지키던 것에 더해 Java 사용량 SQL도 지킨다. `UsageRsContractTest.java_sql_matches_contract`가 `ClaudeCodeUsageEventStore`·`ClaudeUsageReportRepository`가 실제로 실행하는 SQL(진짜 `JdbcTemplate`에 SQL 기록용 가짜 DataSource `SqlRecorder`를 꽂아 뽑는다 — 집계는 기준값 0·1·2개)과 구독료 `UsageSubscriptionFee`의 표·열 매핑·저장소 메서드 이름을 `usage-rs/contract/java-sql.json`에 쓰고, Rust `usage-rs/tests/java_sql.rs`가 그 파일을 `usage-rs/tests/data/java-sql.reviewed.json`과 바이트까지 대조한다. Java SQL을 바꾸면 Backend 계약 시험이 갱신을 요구하고(`-Dcontract.update=true`), 갱신하면 Usage RS가 실패해 `src/db.rs`가 같은 동작인지 확인·수정한 뒤 `java-sql.json`을 검토 사본으로 복사해야 초록이 된다(두 파일의 차이가 곧 바뀐 SQL). `db.rs`만 바꾸는 PR은 Rust 시험·DB 시험이 지킨다. 다만 지문은 캡처한 문장의 안전망일 뿐이라 Java 사용량 SQL을 바꾸면 여전히 같은 PR에서 `src/db.rs`도 바꾼다 — 두 클래스 밖에 사용량 SQL을 더하거나, 구독료 저장소의 상속 메서드를 새로 쓰거나, 캡처 호출이 지나지 않는 분기를 만들면 장치가 알아채지 못하므로 그 호출도 `java_sql_matches_contract`에 더한다.

**CI**: `Usage RS (cargo test)` 잡(Windows·Ubuntu, **필수 체크**, 2026-12-03부터). 두 다리 모두 버리는 PostgreSQL로 DB 시험(`--features test-bins,db-tests`)까지 돈다 — 리눅스는 도커 `postgres:16`(trust 인증), Windows는 러너에 깔린 PostgreSQL로 `usage-rs/scripts/test-db.sh`.

**측정 항목** (`docs/rust-pilot/phase3-results.md`, 스펙 §10): 상주 메모리, 요약 응답 시간(Java와 같은 DB·같은 요청, 중앙값과 95%), 실행 파일 크기와 기동 시간, 코드·시험 줄 수와 같은 범위 Java 줄 수, 비교에서 나온 차이와 원인, 2주 운영 동안 수집 거절·오류 수, 계약 시험이 잡은 변경 횟수, 빌드 도구·의존성에서 겪은 일.

## 2단계로 가는 판단 기준 (다섯 가지, 스펙 §13)

하나라도 안 되면 원인과 함께 보고하고 멈춘다.

1. 상주 메모리 30MB 이하.
2. 계약 시험이 양쪽 CI(Java Backend 잡, `Worker RS (cargo test)` 잡)에서 통과.
3. Java와 Rust의 레포 잠금 호환 확인(구현 초기에 실측해 성립을 확인함). 실측은 Windows에서만 했다 — 유닉스에서는 두 쪽이 서로 다른 잠금 방식을 쓰므로 같은 레포 캐시를 함께 써도 된다는 보장이 없다(아래 "후속으로 남긴 것").
4. 격리 끝-끝 성공(임시 API·임시 DB·실제 claude로 작은 공개 레포 분석 → `분석완료`와 결과·사용량 저장).
5. 라이브에서 기동·정지 3회 이상 문제 없음.

## 측정 방법

PC는 Windows, 셸은 PowerShell이다. 아래 명령은 `worker-rs/`(Rust)와 저장소 루트(Java 줄 수)에서 돌린다.

상주 메모리(켠 지 1시간 뒤 한 번, Java 워커와 나란히):

```powershell
# 저장소 루트에서. 실행 파일 이름에 커밋이 붙으므로(netis-worker-rs-<sha7>.exe) 프로세스 이름 대신
# 시작 스크립트가 남긴 .run\<이름>.json의 appPid(래퍼가 아닌 실제 프로세스)로 찾는다
$mem = { param($n) Get-Process -Id (Get-Content ".run\$n.json" -Raw | ConvertFrom-Json).appPid | Select-Object Id, ProcessName, @{n='PrivateMB';e={[int]($_.PrivateMemorySize64/1MB)}}, @{n='WorkingSetMB';e={[int]($_.WorkingSet64/1MB)}} }
& $mem worker-rs
& $mem worker   # Java 워커(JVM). 떠 있을 때만 .run\worker.json이 있다
```

판단 기준의 "상주 메모리"는 확보 메모리(`PrivateMB`)로 본다.

빌드 시간(처음은 `cargo clean` 뒤, 증분은 소스 한 줄을 고친 뒤):

```powershell
cd worker-rs
cargo clean
Measure-Command { cargo build --release --locked }
# 증분
Measure-Command { cargo build --release --locked }
(Get-Item target\release\netis-worker-rs.exe).Length / 1MB   # 실행 파일 크기(MB)
```

줄 수(Rust 코드·시험 대 같은 범위의 Java 클래스):

```powershell
# Rust: 코드 + 시험(contract 골든 파일은 제외)
Get-ChildItem worker-rs\src, worker-rs\tests -Recurse -Filter *.rs | Get-Content | Measure-Object -Line
# Java: 이 시범이 옮긴 범위의 클래스
$java = 'ClaudeAuthProbe','ClaudeExecAdapter','DeadLetterReplayJob','GitRepoCache','PromptResultParser','ResultReporter','SilentLossTracker','WorkerMcpSupport'
Get-ChildItem src\main\java\com\hamonsoft\netismaker\workerdaemon -Filter *.java | Where-Object { $java -contains $_.BaseName } | Get-Content | Measure-Object -Line
```

끝-끝 분석 한 건의 단계별 시간(레포 준비·claude·파싱·보고)은 격리 끝-끝 확인 때 워커 로그의 시각으로 읽는다.

## 유닉스에서 도는지

시험은 `.exe`·`taskkill` 같은 Windows 전용 부분을 `cfg(windows)`/`cfg(unix)`로 나눠 두었지만 이 PC에서는 리눅스를 못 돌린다. 실제 증거는 PR의 CI 결과(`ubuntu-latest`)다. CI 명령은 모두 `--features test-bins`를 붙인다(없으면 가짜 claude를 쓰는 시험이 조용히 빠진다).

## 후속으로 남긴 것 (이 단계에서 고치지 않음)

- Java: `git rev-parse` 종료 코드 미검사, API의 분석 정체 회수 5분과 워커 분석 상한 10분의 불일치.
- (고침, 2026-12-25) Java 워커가 사용량이 든 유실 보고 줄을 다시 읽지 못해 재전송 없이 바로 `<WORKER_ID>.dead.jsonl`로 옮기던 문제 — `SilentLossTracker`가 모르는 속성을 무시하고 읽는다. Java 워커마다 새 jar로 바꾸고 재기동해야 반영되고, 그 전에 dead 파일로 간 줄은 다시 보내지 않는다.
- 유닉스에서의 Java·Rust 레포 잠금 호환(원격 macOS 워커로 넓힐 때). 호환 실측은 Windows에서만 했고, 유닉스에서는 두 쪽의 잠금 방식이 달라 캐시 공유가 보장되지 않는다.
- 구현·디자인 이식(PC 단위 주기 작업의 담당은 위 "주기 작업"에서 정했다).
- (고침, 2026-12-03) `Worker RS (cargo test)`·`Usage RS (cargo test)`를 main 브랜치 보호의 필수 체크로 넣었다.
