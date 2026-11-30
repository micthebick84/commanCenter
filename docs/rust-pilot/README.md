# Rust 워커 시범

워커 데몬 일부를 Rust(`worker-rs/`)로 옮겨 보는 시범이다. 설계는 `docs/superpowers/specs/2026-11-28-rust-worker-skeleton-design.md`, 구현 계획은 `docs/superpowers/plans/2026-11-28-rust-worker-skeleton.md`.
이 문서는 시범의 목적, 단계, 다음 단계로 가는 판단 기준과 측정 방법, 남긴 후속 항목을 모은다. 측정 결과는 `docs/rust-pilot/phase1-results.md`(1단계)·`docs/rust-pilot/phase2-results.md`(2단계)에 따로 적는다. 2단계 설계는 `docs/superpowers/specs/2026-11-29-rust-worker-deploy-design.md`, 계획은 `docs/superpowers/plans/2026-11-29-rust-worker-deploy.md`.

## 시범의 목적 (세 가지)

1. **메모리 확보** — 워커 JVM의 상주 메모리(약 315MB)를 줄인다. Java 워커를 완전히 내릴 때만 얻는다. 1단계에서는 Rust 프로세스만큼 오히려 늘어난다(목표: 30MB 이하).
2. **속도** — 기동 시간(초 단위 → 즉시)과 상주 메모리만 줄어든다. 작업 시간은 claude·git·docker·maven 하위 프로세스가 좌우하므로 작업 처리 속도 이득은 거의 없다.
3. **다른 서비스에 Rust를 들이기 전 시험** — 순수 Rust 의존성만으로 Windows(gnu 툴체인)와 CI에서 빌드·시험·운영이 되는지, Java와 계약 파일로 어긋남을 막을 수 있는지 먼저 본다.

## 단계

| 단계 | 범위 | 상태 |
|---|---|---|
| 1단계 | 뼈대 + 분석(ANALYSIS) 경로: 하트비트, 기동 알림, 폴링, git 캐시, claude 실행, 결과 파싱, 보고 재시도, 유실 보고 재전송, claude 로그인 판정. 기본은 꺼짐(`WORKER_RS_ENABLED=true`일 때만 기동) | 병합됨(라이브, 2026-11-28) |
| 2단계 | 배포(DEPLOY)·배포 중지(UNDEPLOY) 처리: 미리 빌드, Dockerfile 생성, 설정 파일 덮어쓰기, docker, 공개 주소(Cloudflare DNS). 기본은 꺼짐(`WORKER_RS_KINDS`에 `DEPLOY`를 넣어야 함) | 구현됨, 라이브 전환은 사용자 결정 |
| 이후 | 종료·구현·디자인 처리 여부 | 2단계 결과를 보고 결정 |

숨기지 않을 사실: 분석 경로는 현재 운영에서 거의 도달하지 않는다(작업 등록은 승인대기 → 인터뷰로 가고, 워커 분석 큐는 `분석실패` 재시도 때만 생긴다). 1단계의 분석은 가장 짧은 끝-끝 경로라서 고른 시험용 레일이고, 실제 일감 검증은 2단계(배포)부터다.

## 켜고 끄기

- 켜기: `public.env`에 `WORKER_RS_ENABLED=true`(선택: `WORKER_RS_ID`, `WORKER_RS_KINDS`, 기본 `win-rs-worker-1`·`ANALYSIS`) 추가 → `scripts\stop-public.ps1 -Only worker-rs` → 작업 스케줄러로 기동. worker-rs는 스위치에 더해 `start-public.ps1 -WithWorkers`일 때만 뜬다(작업 스케줄러 `netisMaker-public`은 이미 `-WithWorkers`를 넘긴다 — 손으로 띄울 때 빠뜨리지 말 것). 인터뷰 서비스 다음에 뜨고, 첫 빌드는 900초 안에 끝나야 하며, `WORKER_RS_ID`가 Java 워커의 `WORKER_ID`(기본 `win-worker-1`)와 같으면 띄우지 않는다. 스위치가 꺼져 있으면 시작 스크립트는 worker-rs에 대해 아무것도 하지 않는다.
- 끄기: 스위치를 지우고 `stop-public.ps1 -Only worker-rs`. `WORKER_RS_KINDS`에 DEPLOY가 없으면(1단계 상태) Java 워커는 손대지 않았으므로 그것으로 원래 상태다. **DEPLOY가 들어 있으면(배포 전담 전환 뒤)** `public.env`의 Java `WORKER_KINDS` 줄도 지우고 Java 워커를 재기동해야 한다(아니면 배포·배포 중지를 맡는 워커가 없다) — 아래 "2단계 되돌리기"를 따른다. 하트비트 행은 "끊김"으로 남으니 필요하면 지운다.
- 워커 DTO·비밀 env 목록·상태 이름·분석 프롬프트를 바꾸면 Java `WorkerRsContractTest`가 `worker-rs/contract/`와 달라 실패한다. 갱신: `./gradlew test --tests '*WorkerRsContractTest' -Dcontract.update=true --no-daemon`.

## 2단계: 배포 전환·되돌리기·측정

Rust 워커가 배포·배포 중지를 처리한다. 배포를 받는 설정은 `WORKER_RS_KINDS`에 `DEPLOY`(와 `UNDEPLOY`)를 넣는 것뿐이고, 기본(`ANALYSIS`)에서는 1단계와 똑같이 동작한다.

**전환(전담 방식, 스펙 "전환 방식")** — 이 PC의 배포는 한 번에 한 건이어야 하므로 Java 워커는 배포를 내려놓는다. 진행 중인 작업이 없을 때 `public.env`에 두 줄을 넣고 두 워커를 재기동한다(`stop-public.ps1 -Only worker-rs`·`-Only worker` → 작업 스케줄러).

```
WORKER_RS_KINDS=ANALYSIS,DEPLOY,UNDEPLOY
WORKER_KINDS=ANALYSIS,IMPLEMENTATION,DESIGN,CLOSE
```

- 도커·미리 빌드·Cloudflare 설정은 `public.env`에서 Java 워커와 같은 값을 물려받는다(이름·기본값 동일, `worker-rs/README.md`의 표). 시작 스크립트는 `DEPLOY_DNS_OWNER_ID`만 Java 워커의 유효 이름(`WORKER_ID`, 기본 `win-worker-1`)으로 넘긴다 — Rust가 만든 DNS 레코드의 소유 태그가 Java의 것과 같아야 Java의 DNS 정리가 고아 레코드를 회수한다.
- Rust 워커가 죽으면 배포대기·배포중지대기가 쌓인다(알림 없음, 관리 화면의 워커 상태와 대기 건수로만 보임). 전환 직후 며칠은 배포 건을 직접 확인한다. 재기동 전에는 자기 이름으로 진행 중인 배포가 없는지 본다.
- 계속 Java가 하는 것: 상태 대조(reconcile), 컨테이너·DNS GC, 종료(CLOSE) 단계의 배포 중지(`docker rm -f`). 구현·디자인·종료도 Java다.
- 덮어쓰기 사본(`deploy-override/task-<id>`) 청소는 Rust 워커 중 DEPLOY를 설정한 것만 시작 때 한다(배포 중인 작업의 사본은 API 목록으로 가려 남긴다). Java 워커는 설정과 무관하게 매 시작 때 청소한다. **DEPLOY를 켠 Rust 워커를 운영이 아닌 곳에서 띄울 때(손 실행·격리 끝-끝)는 `REPOS_DIR`을 반드시 임시 폴더로 준다.** 사본 폴더가 `REPOS_DIR` 옆이라, 운영 폴더를 쓰면 청소가 운영 배포의 사본을 지운다.

**되돌리기** — 두 줄을 지우고 `stop-public.ps1 -Only worker-rs`·`-Only worker` 후 작업 스케줄러로 재기동(진행 중 작업이 없을 때). 서버는 재기동으로 끊긴 `배포중`을 `배포실패(재기동으로 중단)`로 돌린다.

**계약** — 배포 문구·Dockerfile 블록·기본값·시작 실패 표지는 `worker-rs/contract/`에 Java가 만든 목록으로 있고, Java 배포 코드를 바꾸면 `WorkerRsContractTest`·`WorkerRsDeployCasesTest`가 실패한다. 갱신은 `./gradlew test --tests '*WorkerRsContractTest' --tests '*WorkerRsDeployCasesTest' -Dcontract.update=true --no-daemon` 뒤에 `cd worker-rs && cargo test --locked --features test-bins`로 Rust 쪽이 새 문구를 따라가는지 확인한다. `worker-rs/tests/contract_texts.rs`는 문구 목록의 모든 조각이 Rust 소스에 그대로 있는지 대조하고, Java에만 남는 코드의 문구(미리 빌드 실행기 부재, 인터럽트, DNS GC)만 이유와 함께 제외한다.

**측정 항목** (`docs/rust-pilot/phase2-results.md`): Rust가 처리한 배포 건수와 성공·실패(Java 처리분과 나란히), 걸린 시간 비교, 상주 메모리, 코드·시험 줄 수와 같은 범위 Java 줄 수, 2단계 동안 Java 배포 코드가 바뀌어 계약 시험이 잡아 준 횟수.

**다음으로 가는 조건** (종료·구현·디자인 이식 등): Rust 처리 배포 10건 이상에서 Rust 탓의 실패 0, 격리 끝-끝 전 항목 통과, 양쪽 CI 통과. 안 되면 원인과 함께 보고하고 멈춘다.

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
Get-Process netis-worker-rs | Select-Object Id, @{n='PrivateMB';e={[int]($_.PrivateMemorySize64/1MB)}}, @{n='WorkingSetMB';e={[int]($_.WorkingSet64/1MB)}}
# Java 워커(JVM)는 같은 식으로 java 프로세스 중 워커 것을 골라 비교한다
Get-Process java | Select-Object Id, @{n='PrivateMB';e={[int]($_.PrivateMemorySize64/1MB)}}, @{n='WorkingSetMB';e={[int]($_.WorkingSet64/1MB)}}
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

- Java: 사용량이 든 유실 보고 줄을 다시 읽지 못할 가능성(확인 필요), `git rev-parse` 종료 코드 미검사, API의 분석 정체 회수 5분과 워커 분석 상한 10분의 불일치.
- 유닉스에서의 Java·Rust 레포 잠금 호환(원격 macOS 워커로 넓힐 때). 호환 실측은 Windows에서만 했고, 유닉스에서는 두 쪽의 잠금 방식이 달라 캐시 공유가 보장되지 않는다.
- 2단계 설계: 배포·배포 중지, `supports` 토큰, PC 단위 주기 작업(사용량 수집·worktree 정리·레포 캐시 정리·Docker GC·배포 정합)의 소유.
- `Worker RS (cargo test)`를 main 브랜치 보호의 필수 체크로 넣을지(저장소 설정, 사용자 결정).
