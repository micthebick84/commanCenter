# Rust 워커 2단계(배포·배포 중지) — 설계 (2026-11-29, 승인 대기)

## 의도

Rust 워커 시범의 2단계다. 1단계(`docs/superpowers/specs/2026-11-28-rust-worker-skeleton-design.md`, PR #153)는 뼈대와 운영에서 도달하지 않는 분석 경로였다. 2단계는 이 PC 워커의 실제 일감인 **배포(DEPLOY)와 배포 중지(UNDEPLOY)** 를 Rust 워커가 처리하게 한다. 범위는 사용자가 "배포와 배포 중지 전체를 한 번에"를 골랐다(2026-11-29).

끝나면: Rust 워커가 스위치를 바꿨을 때 실제 배포 작업을 받아 Java 워커와 같은 결과(같은 컨테이너 이름·이미지 태그·공개 주소·로그·실패 사유)를 내고, 두 구현은 계약 파일로 묶여 있으며, 실사용 배포로 검증한 기록이 있다.

숨기지 않을 사실:

- **2단계에도 메모리 이득은 없다.** 종료 단계(배포 중지·이미지 이름 규칙)와 컨테이너 정리·상태 대조가 Java 배포 코드를 계속 쓰므로 Java 워커와 그 코드는 남는다. 이득(약 350MB)은 종료·구현·디자인까지 옮겨 Java 워커를 내릴 때만 생긴다.
- **배포 기능을 앞으로 두 곳에서 고쳐야 한다.** 배포는 최근 한 달에 일곱 번 바뀐 영역이다. 이 부담을 계약 파일이 얼마나 줄이는지가 2단계가 보여 줄 것 가운데 하나다.
- 실제 배포 38건의 구성(2026-11-29 조회): 미리 빌드 27, claude의 Dockerfile 생성 27(레포 Dockerfile 8), 공개 주소 등록 35, 설정 파일 덮어쓰기 1. 도커는 원격 서버(ssh). **기능을 빼고는 실제 일감을 받을 수 없다** — 서버가 나눠 주는 단위는 종류와 `deployOverrides` 능력 토큰뿐이다.

## 목표 / 비목표 / 반목표

- 목표
  1. `worker-rs`가 DEPLOY·UNDEPLOY를 처리한다: 소스 준비(공유 캐시 + 배포 worktree), 미리 빌드, Dockerfile 생성(claude)·베이스 이미지 확인·후처리, 설정 파일 덮어쓰기, 도커 빌드·실행·헬스체크, 공개 주소(Traefik 라벨 + Cloudflare DNS), 로그 중계, 결과 보고, 배포 중지.
  2. 계약 파일을 배포 범위로 넓힌다 — 통신 본문뿐 아니라 **순수 함수의 Java 출력**(Dockerfile 후처리, properties 이스케이프, 도커 인자 조립, 준비 판정, 공개 주소 이름, 프롬프트 문구)까지.
  3. 전환은 스위치로 하고 되돌리기는 한 줄이다. 기본값은 지금과 같다(분석만).
  4. 격리 환경 확인 뒤 실사용 배포로 검증하고 결과를 남긴다.
- 비목표: 종료·구현·디자인, **상태 대조(`DeployReconcileJob`)와 도커·DNS 정리(`DockerGcJob`)** — Java 워커가 계속 한다. 앱 로그 보기(API가 직접 한다). 원격 워커 2대·macOS. Java 배포 코드 삭제나 리팩터링. API 동작 변경.
- 반목표
  - 구현하지 않은 능력을 `supports`로 알리는 것, 구현하지 않은 종류를 claim하는 것.
  - claim에 실려 오는 **평문 DB 비밀번호·env 값**이 로그·실패 사유·디버그 출력·계약 파일·오류 문구에 나가는 것.
  - 시험이 라이브 컨테이너·라이브 DNS·라이브 폴더를 건드리는 것.
  - 스위치를 바꾸지 않았는데 라이브 동작이 달라지는 것.

## 접근

범위는 사용자가 골랐다. 아래는 만드는 방법에 대한 작성자의 판단이다.

| 결정 | 선택 | 기각한 것과 이유 |
|---|---|---|
| 전환 방식(**사용자 결정** — 아래 "전환 방식" 절) | 추천 **전담**: Rust 워커가 배포·배포 중지를 받고 Java 워커에서는 그 둘을 뺀다 | **경쟁**(둘 다 받고 먼저 잡는 쪽이 처리) — Rust가 죽어도 Java가 받는 장점이 있지만, 이 PC에서 배포 두 건이 동시에 돌게 되고 Java 쪽 배포가 포트 충돌로 새로 실패할 수 있다 |
| 상태 대조·정리 작업 | Java에만 둔다 | Rust로도 옮기기 — 범위만 커지고, 같은 도커 서버에 둘이 돌면 이득이 없다 |
| DNS 레코드 소유 표시 | Rust가 만드는 레코드의 소유 태그를 **Java 워커 이름으로** 쓴다(설정 `DEPLOY_DNS_OWNER_ID`) | Rust 이름으로 쓰기 — Java의 정리 작업은 자기 이름 태그만 회수하므로 Rust가 만든 고아 레코드가 남는다 |
| HTTPS(Cloudflare API) | OS의 TLS를 쓰는 클라이언트(`native-tls`)를 Windows용 바인딩 버전을 고정해 쓴다. 이 PC에서 C 컴파일러 없이 빌드·요청까지 확인했다(2026-11-29) | 순수 Rust TLS — 암호 라이브러리가 C 컴파일러를 요구한다. `curl.exe` 하위 프로세스 — 동작하지만 의존성 없이 되는 길이 확인됐으므로 예비안으로만 둔다 |
| 포트 충돌 | **Java와 다르게**: "포트 사용 중"으로 실패하면 다음 포트로 최대 3번 다시 시도한다(§7) | Java와 같게(바로 실패) — 종료 단계나 다른 PC의 작업과 겹쳐도 한 번에 실패하지 않게 한다 |
| 계약 | 1단계 방식 그대로(Java 시험이 골든 파일을 만들고 지킴)에 순수 함수 사례 파일과 문구 조각 목록을 더한다(§10) | Java 로직을 Rust에서 다시 유도 — 정규식·이스케이프·인자 순서가 조용히 어긋난다 |
| 비밀 가리기 | **Java와 다르게**: claim에서 `secret`으로 표시된 env 값은 중계 로그·결과 로그·실패 사유에서 `•••`로 바꾼다(§2) | Java와 같게(인증 URL만 가림) — 앱 기동 오류 로그에 접속 문자열이 찍히면 비밀번호가 그대로 나간다 |

## 전환 방식 (사용자 결정)

| | 전담(추천) | 경쟁 |
|---|---|---|
| 설정 | Rust: `WORKER_RS_KINDS=ANALYSIS,DEPLOY,UNDEPLOY`. Java: `WORKER_KINDS=ANALYSIS,IMPLEMENTATION,DESIGN,CLOSE` | Rust만 위와 같이. Java는 그대로(전부) |
| 동시 실행 | 지금처럼 이 PC의 배포는 한 번에 한 건 | Java와 Rust가 각각 한 건씩 동시에 돌 수 있다 — 미리 빌드 두 건이 `~/.m2`를 같이 쓰고, claude·`docker build`가 겹치고, Java 쪽은 포트 충돌 재시도가 없어 **Java 배포가 새로 실패할 수 있다** |
| Rust 워커가 죽으면 | 배포대기·배포중지대기가 쌓인다. 알림은 없고 관리 화면의 워커 상태(끊김)와 대기 건수로만 보인다 | Java가 다 받는다 |
| 되돌리기 | 두 줄을 지우고 Java 워커와 Rust 워커를 재기동(진행 중 작업이 없을 때) | 한 줄을 지우고 Rust 워커만 재기동 |
| 검증 | 모든 배포가 Rust로 가므로 실패 원인이 분명하고 10건이 빨리 찬다 | Rust 몫이 우연에 달려 있고, 동시 실행에서 난 실패가 누구 탓인지 가르기 어렵다 |

추천은 전담이다. 지금 시스템이 전제하는 "이 PC의 배포는 직렬"을 그대로 지키고 검증이 분명해서다. 대가는 Rust 워커가 죽었을 때 자동으로 넘어가지 않는 것이라, 전환 직후 며칠은 배포 건을 직접 확인한다. 종료 단계의 배포 중지(`docker rm -f`)는 어느 방식에서든 Java가 계속 한다.

## 설계

**기준**(1단계와 같다): "Java와 같게"인 동작은 이 문서의 요약과 Java 코드가 다르면 **Java 코드가 기준**이다. 예외는 "Java와 다르게"라고 적은 곳뿐이다. 기준 파일: `workerdaemon/WorkerMainLoop.java`(`processDeploy`·`processUndeploy`·`cleanStaleDeployOverrides`), `DeployService.java`, `DeployPrebuilder.java`, `ProcessRunner.java`, `WorktreeService.java`(`createForDeploy`·`discard`), `GitRepoCache.java`(`fetchOnly`), `deploy/` 전체.

### 1. 종류와 능력

- 구현 집합이 `{ANALYSIS, DEPLOY, UNDEPLOY}`가 된다. 기본 `WORKER_RS_KINDS`는 그대로 `ANALYSIS`.
- claim 요청에 `supports=deployOverrides`를 **배포를 받도록 설정됐을 때만** 붙인다. 다른 토큰은 보내지 않는다(구현·디자인·종료용이다).
- `DEPLOY`를 받도록 설정했는데 필요한 설정이 없으면 기동을 거부한다(§9).

### 2. 배포 흐름 (Java `DeployService.deploy`와 같은 순서·같은 로그 줄·같은 실패 사유)

1. `headBranch`가 비었거나 `deployOverrides.error`가 있으면 git 작업 전에 실패.
2. 공유 캐시에서 head 브랜치만 받기(`fetchOnly`) → 배포 worktree 만들기(`<WORKTREE_ROOT>/<키>/deploy-<작업 번호>`, 있으면 강제 제거 후). 각각 1단계의 레포 잠금을 따로 잡는다(Java와 같다).
3. 빌드 커밋 확인(`git rev-parse HEAD`, 40자). 못 읽으면 기록된 `headSha`로 태그.
4. 미리 빌드(§4) — claim에 `prebuild`가 있을 때.
5. 레포에 Dockerfile이 없으면 claude로 생성(§5). 있으면 그대로.
6. 설정 파일 덮어쓰기 준비(§6) — `deployOverrides.files`가 있을 때.
7. 컨테이너 포트 결정(`EXPOSE` 첫 값 또는 기본 8080), env 구성(`deployOverrides`가 있으면 그 `env`가 `envVars`를 통째로 대체).
8. 도커 빌드·실행·헬스체크(§7), 공개 주소(§8).
9. 성공하면 배포 worktree 제거. 실패하면 남긴다(Java의 정리 작업이 치운다). 덮어쓰기 사본 폴더는 성공·실패 모두 지운다.
10. 보고: 성공 `DEPLOYED`(주소·컨테이너 id·포트·이미지·로그·빌드 커밋·걸린 시간), 실패 `DEPLOY_FAILED`(사유·로그).

**두 갈래의 로그**(Java와 같게 나눈다):

- **중계 로그**(화면에 실시간): 미리 빌드 출력, `$ docker …` 되비침과 빌드 출력, 헬스체크·재시작 정책 줄, 컨테이너 로그, DNS 줄. 줄마다 `POST /worker/tasks/{id}/deploy-log`(`{seq, content}`), `seq`는 배포마다 0부터, 내용은 줄 끝에 `\n`을 붙이고 가린 뒤 보낸다. 전송 실패는 무시한다(배포를 막지 않는다).
- **결과 로그**(보고의 `deployLog`): 배포 서비스가 쓰는 요약 줄(`[빌드 커밋] …`, `[Dockerfile 없음 → claude 생성]`, `[베이스 이미지] …`, `[로케일] …`, `[env 주입: N개 키]`, `[DB 연결] …`)과 claude 출력 꼬리 + 도커 단계 로그의 끝 8000자. 요약 줄은 중계로 보내지 않는다. 미리 빌드 출력은 `[미리 빌드`로 시작하는 줄만 결과 로그에 넣는다.

로그 줄과 실패 사유 문구는 Java와 글자까지 같게 한다 — 화면과 운영자가 이 문구에 익숙하다. Java의 묶음 처리에서 사유 앞에 붙는 예외 종류 이름(`ProcessException: `, `IOException: `, `IllegalStateException: ` 등)과 `처리 중 예외: <종류>: …`도 같은 문구로 낸다. 문구는 계약 파일로 고정한다(§10).

**비밀 가리기(Java와 다르게)**: 인증 URL 가림(1단계)에 더해, claim의 `envVars`와 `deployOverrides.env`에서 `secret`으로 표시된 값(6자 이상)이 중계 로그 줄·결과 로그·실패 사유에 그대로 나타나면 `•••`로 바꾼다. 설정 파일 덮어쓰기 항목(`files[].entries`)에는 비밀 표시가 없어 값 단위로 가릴 수 없다 — 이 값들은 로그에 쓰지 않는 것으로만 지키고, API가 표시를 실어 주는 것은 후속으로 남긴다.

### 3. 배포 중지

`docker rm -f netis-task-<번호>`(없어도 성공) → 공개 주소 DNS 삭제(실패는 경고만) → `PR_CREATED` 보고(로그 칸에 `container netis-task-<번호> 중지/제거`). 프로세스 오류·시간 초과만 실패이고 사유는 `중지 실패: 컨테이너 중지 실패: …`, 상태는 `DEPLOY_FAILED`.

### 4. 미리 빌드 (Java `DeployPrebuilder`와 같게)

- 도구 설정 `PREBUILD_JDK8_JAVA_HOME`·`PREBUILD_JDK8_PATH`(도구 이름 `jdk8-maven`), 상한 `DEPLOY_PREBUILD_TIMEOUT`(기본 20분). claim의 도구 이름이 설정에 없으면 실패.
- 명령은 Windows `cmd.exe /d /s /c "<명령>"`, 그 외 `sh -c`. env는 워커 env에서 비밀 이름을 빼고 `JAVA_HOME`·`PATH`를 얹는다(이름 비교는 대소문자 무시).
- 산출물은 패턴에 맞는 파일이 **정확히 하나**여야 하고 `.netis-prebuild/`로 복사한다. 납품 파일(`.netis-artifact/` 바로 아래 하나)은 `.netis-prebuild/artifact/`로.
- 출력은 줄 단위로 로그 중계에 흘린다. 실패 사유·꼬리 길이(8000자)는 Java와 같게.

### 5. Dockerfile 생성과 후처리 (Java `DeployService`·`DockerfileSupport`와 같게)

- claude 실행은 1단계의 실행기를 쓰되, **Dockerfile 생성에 한해** 권한 확인 건너뛰기 플래그를 붙인다(Java도 이 단계에만 쓴다). 모델·MCP 추가분 없음, 상한 `DEPLOY_DOCKERFILE_TIMEOUT`(기본 10분, 다시 생성 포함).
- 프롬프트 = 템플릿(`{github_repo}`, `{branch}`) + 미리 빌드 절 + 금지·베이스 이미지 규칙 + (덮어쓰기가 있으면) 설정 덮어쓰기 규칙 + (다시 생성이면) 다시 생성 절. 문구는 계약 파일에서 내장한다.
- 베이스 이미지 확인(생성한 Dockerfile만): `docker image inspect` → `docker manifest inspect`. 없으면 남은 시간이 1분 이상일 때 한 번 다시 생성.
- 후처리: JVM 로케일 블록 추가(이미 정했으면 그대로), 설정 덮어쓰기 블록(Tomcat 7 이하·8 이상 구분), 납품 파일 복사 블록, 미리 빌드가 있으면 `.dockerignore`를 산출물만 보내도록 교체.

### 6. 설정 파일 덮어쓰기 (Java `WarPropertiesOverride`와 같게)

- 조건 검사 순서와 실패 문구는 Java와 같게: 생성 전에 미리 빌드 필요 → WAR만 → 레포 Dockerfile 없음, 생성 뒤에 Tomcat 설정을 직접 건드린 Dockerfile 거부 → tomcat 이미지인지.
- WAR 안의 원본 파일 뒤에 `# Symphony 배포 덮어쓰기` 블록을 붙여 `<REPOS_DIR의 형제>/deploy-override/task-<번호>/`에 쓴다. 이스케이프는 Java `Properties.store` 규칙(사례를 계약 파일로 고정).
- 컨테이너에는 `docker create` → `docker cp <폴더>/. <컨테이너>:/opt/netis-override/` → `docker start`로 넣는다.
- 사본 폴더는 배포가 끝나면 항상 지운다(비어 있으면 부모 `deploy-override`도). 다른 워커가 같은 순간 부모 폴더를 지워 만들기가 실패하면 한 번 다시 시도한다. 기동 뒤 한 번, 이전 프로세스가 남긴 사본을 진행 중 작업 목록(`GET /worker/active-worktree-tasks`)과 대조해 지운다(목록을 못 받으면 아무것도 지우지 않고 다음 폴링에 다시).
- 이 폴더에는 평문 비밀번호가 든다. 값은 어떤 로그에도 찍지 않는다.

### 7. 도커 (Java `LocalDockerTarget`과 같은 명령·인자·순서)

- 모든 도커 호출은 CLI이고 워커 env의 `DOCKER_HOST`를 물려받는다. 이름 `netis-task-<번호>`, 이미지 `netis-task-<번호>:<커밋 7자|latest>`, 라벨 `netis-maker.task=<번호>`, 빌드 인자 `NETIS_GIT_SHA`.
- 포트: `DEPLOY_PORT_RANGE`(기본 19000-19099)에서 `docker ps`에 나온 포트를 피해 고른다. 원격 서버면 로컬 바인드 시험을 하지 않는다. **Java와 다르게** 포트 충돌이면 다시 시도한다:
  - 충돌 판정: 실행(`docker run`) 또는 덮어쓰기 경로의 시작(`docker start`)이 0이 아닌 코드로 끝나고 출력에 `port is already allocated`, `address already in use`, `ports are not available` 가운데 하나가 있을 때(대소문자 무시). 그 밖의 실패는 다시 시도하지 않는다.
  - 다시 시도 한 번 = 남은 컨테이너 `docker rm -f` → 이미 시도한 포트를 빼고 새 포트 고르기 → 실행(덮어쓰기 경로면 생성·복사·시작 전체). 최대 3번(처음 포함).
  - 세 번 다 충돌이면 마지막 오류를 Java가 그 오류를 냈을 때와 같은 문구로 실패 처리하고, 결과 로그에 시도한 포트를 한 줄 남긴다.
- 실행 뒤 헬스체크: 1초 간격으로 생존 확인 + `http://<DEPLOY_PUBLIC_HOST>:<포트><경로>` GET(2초 상한, 리다이렉트 안 따름). 404면 컨테이너 로그에서 기동 실패 표지를 찾는다. 통과 뒤 `docker update --restart unless-stopped`.
- 명령을 로그에 되비칠 때 `-e` 값은 가린다. 실패 메시지에 붙는 출력 꼬리도 가린다.
- **프로세스 실행 확장**: 1단계 실행기에 (a) stdout·stderr 합친 출력의 줄 단위 콜백, (b) env 빼기·얹기, (c) "0이 아닌 종료는 오류" 모드와 Java와 같은 오류 문구(`process failed (<코드>): …`, `process timeout (<N>s): …`)를 더한다.

### 8. 공개 주소 (Java `PublicRoute`·`DnsRegisteringDeployTarget`·`CloudflareDnsRegistrar`와 같게)

- `DEPLOY_PUBLIC_ACCESS_ENABLED=true`면 실행 인자에 네트워크와 Traefik 라벨을 붙이고 주소는 `https://task-<번호><접미어>.<기본 도메인>`. 아니면 `http://<공개 호스트>:<포트>`.
- `DEPLOY_PUBLIC_DNS_PROVIDER=cloudflare`면 헬스체크 통과 **뒤에** CNAME을 등록한다(있으면 PUT, 없으면 POST). 등록 실패는 배포 실패이고 컨테이너를 내린다. 배포 중지 때는 이름으로 찾아 지운다.
- 소유 태그 `netis-maker:<DEPLOY_DNS_OWNER_ID>`. 시작 스크립트가 이 값을 Java 워커 이름으로 준다. 고아 레코드 회수(목록 조회)는 Java의 정리 작업이 한다 — Rust는 등록·삭제만 한다.
- Cloudflare 호출은 HTTPS. 토큰은 오류 문구·로그에 나가지 않는다. 시험에서는 API 주소를 로컬 가짜 서버로 바꿀 수 있어야 한다(설정으로 주입, 운영 기본값은 공식 주소).
- 워커↔API 통신은 계속 `http://`만 받는다.

### 9. 설정(env, Java와 같은 이름)

`WORKTREE_ROOT`, `DEPLOY_PUBLIC_HOST`, `DEPLOY_PORT_RANGE`, `DEPLOY_DEFAULT_PORT`, `DEPLOY_BUILD_TIMEOUT`, `DEPLOY_DOCKERFILE_TIMEOUT`, `DEPLOY_PREBUILD_TIMEOUT`, `DEPLOY_HEALTHCHECK_SECONDS`, `DEPLOY_READINESS_SECONDS`, `DEPLOY_READINESS_PATH`, `DEPLOY_PUBLIC_ACCESS_ENABLED`, `DEPLOY_PUBLIC_BASE_DOMAIN`, `DEPLOY_PUBLIC_SLUG_SUFFIX`, `DEPLOY_PUBLIC_DNS_PROVIDER`, `CLOUDFLARE_API_TOKEN`·`CLOUDFLARE_ZONE_ID`·`CLOUDFLARE_TUNNEL_ID`, `PREBUILD_JDK8_JAVA_HOME`·`PREBUILD_JDK8_PATH`, 새로 `DEPLOY_DNS_OWNER_ID`(없으면 자기 이름).

`DEPLOY`를 받도록 설정됐을 때 기동 검사(어기면 `worker-rs fatal:`): `docker` 실행 파일을 찾을 수 있다, 포트 범위·시간 값이 읽힌다, DNS 제공자가 cloudflare면 공개 접근이 켜져 있고 접미어·토큰·영역·터널이 다 있다(Java와 같은 조건). 원격 도커인데 공개 호스트가 비었거나 localhost면 경고를 찍는다.

비밀이 든 값(Cloudflare 토큰, claim의 env·덮어쓰기)은 디버그 출력에서 가린다.

### 10. 계약 파일 확장 (`worker-rs/contract/`, Java 시험 `WorkerRsContractTest`가 만들고 지킴)

| 묶음 | 내용 |
|---|---|
| 통신 본문 | 배포 claim(미리 빌드·env 포함), 덮어쓰기가 실린 claim, 덮어쓰기 오류 claim, 배포 중지 claim, 결과 셋(`DEPLOYED`·`DEPLOY_FAILED`·배포 중지 `PR_CREATED`), 로그 조각 요청, 진행 중 작업 목록 응답 |
| 문구 | Dockerfile 프롬프트 템플릿과 붙는 규칙 절들, 후처리 블록(로케일·덮어쓰기 두 종·납품 복사·`.dockerignore`), 기동 실패 표지, 실패 사유·로그 줄 문구 |
| 순수 함수 사례(입력 → Java 출력) | 베이스 이미지 추출, `EXPOSE` 해석, 로케일·덮어쓰기 블록 붙이기, Tomcat 판정, properties 이스케이프·블록 조립, 도커 인자 조립(빌드·실행·생성·복사), 포트 고르기, 준비 판정, 공개 주소 이름·라벨·번호 되읽기, 미리 빌드 env·셸 명령·산출물 고르기, 명령 되비침 가림 |

계약 파일에는 **가짜 값만** 넣는다(가짜 호스트·가짜 비밀번호).

**Java 본 코드를 얼마나 건드리나**: 가시성 변경(패키지 안 공개)과, **동작을 바꾸지 않는 순수 함수·상수 추출**까지 허용한다(예: 메서드 안에 줄로 박힌 "명령 되비침 + `-e` 가림"을 정적 함수로 빼기). 추출은 기존 Java 시험이 그대로 통과해야 하고, 그 밖의 리팩터링은 하지 않는다.

**문구 조각**: 메서드 안에 리터럴로 흩어진 로그 줄·실패 문구는 조각 목록 파일로 두고, Java 시험이 "해당 Java 소스 파일에 그 조각이 그대로 있다"를 확인한다(소스가 바뀌면 시험이 실패한다). Rust는 같은 목록에서 문구를 가져다 쓴다.

**운영체제에 따라 다른 출력**: 골든 파일은 OS와 무관해야 한다(계약 시험은 리눅스 CI와 Windows PC 양쪽에서 돈다). 경로 구분자·셸·PATH 구분자를 인자로 받는 Java 함수는 두 경우를 모두 사례로 만들고, 구분자를 직접 쓰는 함수의 출력은 자리표시자(`<SEP>`)로 바꿔 저장한다. 파일 이름 대소문자 구분에 기대는 사례는 넣지 않는다.

### 11. 기동·정지

- 스크립트 구조는 그대로다. 배포를 켜는 것은 `public.env`의 `WORKER_RS_KINDS=ANALYSIS,DEPLOY,UNDEPLOY` 한 줄(전담이면 Java용 `WORKER_KINDS` 한 줄 더)이고, 시작 스크립트가 `DEPLOY_DNS_OWNER_ID`를 Java 워커 이름으로 넘긴다. 도커·미리 빌드·Cloudflare 설정은 `public.env`에서 Java 워커와 같은 값을 물려받는다.
- 재기동·정지로 배포가 끊기면 서버가 처리한다(기동 알림 때 `배포중` → `배포실패(재기동으로 중단)`, 하트비트 끊김 180초, 상한 70분). Rust 워커를 재기동할 때는 자기 이름으로 진행 중인 배포가 없는지 먼저 본다.
- 되돌리기: `WORKER_RS_KINDS` 줄을 지우고 `stop-public.ps1 -Only worker-rs` → 예약 작업. 전담이었다면 `WORKER_KINDS` 줄도 지우고 Java 워커도 재기동한다(진행 중 작업이 없을 때).

### 12. 시험과 검증

1. **단위·계약 시험**(CI, 윈도우·리눅스): §10의 모든 사례, 설정 검사, 가림.
2. **가짜 도구 시험**(CI): 가짜 `docker`·가짜 claude·가짜 Cloudflare 서버·로컬 git 저장소로 배포 흐름 전체 — 성공, 각 실패 사유, 포트 충돌 재시도, DNS 실패 시 컨테이너 정리, 덮어쓰기 사본 삭제, 로그 중계 순서, 시간 초과 시 프로세스 트리 종료, 끊긴 배포의 남은 사본 정리.
3. **격리 끝-끝**(이 PC, 실제 도커 서버 사용 — **라이브와 같은 서버이므로 아래 조건을 지킨다**):
   - 임시 DB의 작업 번호를 라이브와 겹칠 수 없는 큰 수(예: 9백만대)로 시작한다(같은 이름의 컨테이너를 실행 전에 지우기 때문).
   - 포트 범위를 라이브와 겹치지 않게 따로 준다. 공개 접근·DNS는 `public.env` 값이 물려오지 않게 **명시적으로 꺼서** 넘긴다.
   - 1단계의 격리 조건을 그대로 지킨다(임시 PostgreSQL, 환경을 비우고 데이터소스 주소 명시, Flyway `Database:` 줄 확인 뒤에만 진행, 임시 홈, 정리 잡 넷 끔). 큰 작업 번호를 쓰므로 **첨부 정리 잡을 끄는 것이 특히 중요하다**(안 끄면 그 잡이 라이브 첨부 폴더를 고아로 보고 지운다).
   - Rust 워커의 `REPOS_DIR`·`WORKTREE_ROOT`·`DEAD_LETTER_DIR`를 모두 임시 폴더로 준다. `REPOS_DIR`이 라이브와 같으면 기동 때의 덮어쓰기 사본 정리가 임시 API의 목록만 보고 **라이브 배포의 사본을 지운다**.
   - 경우: 레포 Dockerfile 배포, claude 생성 배포, 미리 빌드 배포(작은 공개 저장소), 배포 중지, 실패 경로 하나.
   - 끝나면 시험 컨테이너·이미지·worktree를 지우고 라이브 컨테이너 목록이 그대로인지 확인한다.
4. **라이브 전환**(병합 뒤, 사용자 승인 후): 스위치 → 실제 배포를 Rust 워커가 잡은 건으로 주소 접속·로그·공개 주소 등록·배포 중지를 확인. Cloudflare 등록·삭제는 여기서 처음 실제로 돈다.

### 13. 측정과 다음 판단

`docs/rust-pilot/phase2-results.md`에 적는다: Rust가 처리한 실제 배포 건수와 성공·실패(Java 처리분과 나란히), 걸린 시간 비교, 상주 메모리, 코드·시험 줄 수와 같은 범위 Java 줄 수, **2단계 동안 Java 배포 코드가 바뀌어 계약 시험이 잡아 준 횟수**.

다음(종료·구현·디자인 이식, 경쟁으로 시작했다면 Java에서 배포를 빼기)으로 가는 조건: Rust 처리 배포 10건 이상에서 Rust 탓의 실패 0, 격리 끝-끝 전 항목 통과, 양쪽 CI 통과. 안 되면 원인과 함께 보고하고 멈춘다.

## 사용자에게 승인받을 것

1. **전환 방식**: 전담(추천) 또는 경쟁 — 위 "전환 방식" 절.
2. **격리 끝-끝에서 라이브와 같은 도커 서버를 쓰는 것**(§12-3의 조건으로). 다른 서버가 있으면 그쪽을 쓴다.
3. **라이브에서 켜는 것**은 병합 뒤 따로 묻는다.

## 빌더에게 맡기는 것

모듈 나누기, 크레이트 선택(C 컴파일러 없이 빌드되는 범위에서 — WAR 읽기용 zip, TLS는 위 결정대로), 가짜 `docker`·가짜 Cloudflare의 만드는 방식, 계약 시험의 Java 쪽 구현 세부, 작업 순서.

## 후속으로 남기는 것

- 상태 대조·정리 작업의 이전. 설정 파일 덮어쓰기 항목에 비밀 표시를 실어 값 단위로 가리기(API 변경). Rust 워커가 죽었을 때 배포대기가 쌓이는 것을 알리는 장치.
- 리눅스에서의 TLS 빌드(시스템 OpenSSL 필요 여부)는 CI에서 확인하고, 안 되면 예비안(`curl`)을 쓴다.
- 1단계에서 남긴 Java 쪽 후속 세 가지는 그대로다.
