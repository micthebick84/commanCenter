# usage-rs 켜기 전 후속 2건 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** usage-rs가 사내망에서 연결을 붙잡히지 않게 하고(헤더 읽기·유휴·동시 연결 제한), Java 사용량 SQL이 바뀌면 `db.rs` 확인 없이는 병합되지 않게 한다.

**Architecture:** `http::serve`의 `axum::serve`를 직접 연결 받는 루프(hyper `http1` + tokio 타이머 + 세마포어)로 바꾼다. Java 계약 시험이 사용량 클래스가 실제로 실행하는 SQL을 `usage-rs/contract/java-sql.json`으로 쓰고, Rust 시험이 그 파일을 검토 사본과 바이트 비교한다. CI 필수 체크 추가는 병합 뒤 사용자 확인으로 컨트롤러가 한다(이 계획의 작업 아님).

**Tech Stack:** Rust(axum 0.8.9, hyper 1.13, hyper-util 0.1.21, tokio), Java 21 / Spring JdbcTemplate / JUnit 5 / AssertJ / Jackson.

**Spec:** `docs/superpowers/specs/2026-12-03-usage-rs-hardening-design.md`

## Global Constraints

- 제한 값(상수): 헤더 읽기 **30초**, 유휴 keep-alive **60초**, 동시 연결 **64**. 요청당 `REQUEST_TIMEOUT` **60초**와 종료 유예 **10초**는 그대로.
- 라우트·layer·응답 본문·상태 코드·로그 줄 형식은 바뀌지 않는다(기존 `tests/http.rs` 전부 그대로 통과).
- 계약 파일 `usage-rs/contract/java-sql.json`, 검토 사본 `usage-rs/tests/data/java-sql.reviewed.json`. 둘 다 LF.
- Rust 시험 실패 문구(그대로): `Java 사용량 SQL이 바뀌었다 — src/db.rs가 같은 동작인지 확인하고 고친 뒤 contract/java-sql.json을 tests/data/java-sql.reviewed.json으로 복사하라`
- 공개 저장소: 내부 IP·고객사 이름·사용자 이름 경로·토큰을 커밋하지 않는다.
- 빌드·시험은 이 worktree에서만. 라이브 체크아웃(`C:\Users\mic\NetisMaker\commanCenter`)에서 빌드·시험 금지. `gradlew --stop` 금지, Gradle은 `--no-daemon`.
- cargo는 binutils 폴더를 PATH 앞에 두고 부른다(`usage-rs/README.md` 9~12행). 명령: `cargo fmt --check`, `cargo clippy --all-targets --features test-bins -- -D warnings`, `cargo clippy --all-targets -- -D warnings`, `cargo test --locked --features test-bins`. DB 시험은 `scripts/test-db.sh start`가 찍는 `USAGE_RS_TEST_DATABASE_URL`을 env로 주고 돌린 뒤 `stop`(README 64~71행).
- `Cargo.lock`의 기존 크레이트 버전을 올리지 않는다. 기능(feature) 추가만 하고 `--locked`가 통과해야 한다.
- 건드리지 않는 파일의 줄 끝을 다시 쓰지 않는다(커밋 전 `git status`의 변경 파일 수가 작업 범위와 맞는지 본다).
- 코드 질문은 먼저 `graphify query "<질문>"`(저장소 루트), 그다음에 grep.
- 커밋 끝줄: `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>`

## Review Focus

1. 헤더를 한 바이트씩(100 ms 간격) 흘려 보내는 클라이언트 — 바이트마다 시간이 다시 시작되지 않고 헤더 전체 30초(시험 값)에 끊겨야 한다 → Task 1 `trickled_header_is_cut_at_header_read_limit`.
2. 유휴 감시가 **처리 중인** 요청의 연결을 끊으면 안 된다(유휴 한도보다 긴 요청도 200) → Task 1 `long_request_is_not_cut_by_idle_limit`.
3. 종료 때 놀고 있는 keep-alive 연결이 종료를 유예 시간만큼 붙잡으면 안 된다 → Task 1 `idle_connections_do_not_hold_shutdown`.
4. 상한까지 찬 연결 중 하나가 갑자기 끊기면(drop) 자리가 돌아와야 한다 → Task 1 `connection_cap_queues_extra_connections`(드롭으로 자리 반납).
5. 사용량 클래스에 새 SQL 메서드가 생기면 지문이 그것을 놓친다 → Task 2 `java_sql_capture_covers_every_public_method`.

---

### Task 1: 직접 연결 받는 루프와 제한

**Files:**
- Modify: `usage-rs/src/http.rs` (`serve`와 새 `ServeLimits`), `usage-rs/src/main.rs` (호출·`SHUTDOWN_GRACE` 제거·머리 주석), `usage-rs/Cargo.toml` (기능), `usage-rs/tests/http.rs` (`start_with`의 `serve` 호출만)
- Create: `usage-rs/tests/serve_limits.rs` (DB 없이 도는 시험)
- Docs: `CLAUDE.md`·`docs/rust-pilot/README.md`(3단계 "켜기 전에"·"켜기 전 조건" 문장을 "들어갔다"로), `usage-rs/README.md`(제한 값 한 단락)

**Interfaces:**
- Produces:
  - `pub struct ServeLimits { pub header_read: Duration, pub idle: Duration, pub max_connections: usize, pub grace: Duration }` (`Clone, Copy, Debug`)
  - `impl ServeLimits { pub const PRODUCTION: ServeLimits }` — 30초 / 60초 / 64 / 10초
  - `pub async fn serve(listener: TcpListener, app: Router, shutdown: impl Future<Output = ()> + Send + 'static, limits: ServeLimits) -> std::io::Result<()>` (마지막 인자가 `grace: Duration`에서 바뀜)

- [ ] **Step 1: 실패하는 시험을 쓴다** — `tests/serve_limits.rs`. 라우터는 시험 안에서 만든다: `GET /ping` → `200 "pong"`, `GET /slow?ms=N` → N ms 잠든 뒤 `200`. 서버는 `127.0.0.1:0`에 띄우고 원시 `TcpStream`으로 말한다. "끊김"은 `read`가 0을 돌려주거나 연결 오류인 것.

```rust
// header_read=300ms, idle=5s, max=8, grace=2s
#[tokio::test] async fn silent_connection_is_cut_at_header_read_limit()       // 아무것도 안 보냄 → 2초 안에 끊김
#[tokio::test] async fn partial_header_is_cut_at_header_read_limit()          // "GET /ping HTTP/1.1\r\nHost: t\r\n"만 → 2초 안에 끊김
#[tokio::test] async fn trickled_header_is_cut_at_header_read_limit()         // 헤더를 100ms마다 1바이트 → 2초 안에 끊김
// header_read=5s, idle=300ms
#[tokio::test] async fn idle_keep_alive_connection_is_cut_at_idle_limit()     // 요청 1개 200 받은 뒤 침묵 → 2초 안에 끊김
#[tokio::test] async fn keep_alive_second_request_still_works()              // 같은 연결로 /ping 두 번(사이 100ms) → 둘 다 200
#[tokio::test] async fn long_request_is_not_cut_by_idle_limit()              // /slow?ms=800 → 200
// max=2, header_read=5s, idle=5s
#[tokio::test] async fn connection_cap_queues_extra_connections()            // 침묵 연결 2개로 자리를 채움 → 세 번째의 /ping은 300ms 안에 응답 없음
                                                                             // → 하나를 drop → 세 번째가 2초 안에 200
// grace
#[tokio::test] async fn shutdown_waits_for_running_request()                 // grace=5s, /slow?ms=500 진행 중 종료 → 응답 200, serve는 Ok로 끝남
#[tokio::test] async fn shutdown_cuts_off_after_grace()                      // grace=300ms, /slow?ms=10000 진행 중 종료 → serve가 2초 안에 Ok로 끝남
#[tokio::test] async fn idle_connections_do_not_hold_shutdown()              // grace=5s, 침묵 keep-alive 연결 하나 열어 둔 채 종료 → serve가 1초 안에 끝남
#[tokio::test] async fn no_new_connections_after_shutdown()                  // 종료 뒤 새 /ping은 연결 거부 또는 응답 없이 끊김
```

- [ ] **Step 2: 시험이 실패하는지 본다** — `cargo test --locked --features test-bins --test serve_limits`. 기대: 컴파일 실패(`ServeLimits` 없음).

- [ ] **Step 3: `ServeLimits`와 새 `serve`를 `usage-rs/src/http.rs`에 만든다.**
  - 연결마다 `hyper::server::conn::http1::Builder`에 `timer(hyper_util::rt::TokioTimer::new())`, `header_read_timeout(limits.header_read)`, `keep_alive(true)`를 주고, 라우터는 `hyper_util::service::TowerToHyperService`로 감싼다. `Cargo.toml`: `hyper`에 `"server"`, `hyper-util`에 `"server"`·`"service"` 기능 추가.
  - 동시 연결: `Arc<Semaphore>(max_connections)`의 허가를 **accept 전에** 받고 연결 작업이 끝날 때 놓는다. 허가를 기다려야 하는 순간(빈자리 0)이 처음 올 때 `log::warn("connection limit reached ({max}) — new connections wait")`, 빈자리가 다시 생기기 전까지 반복하지 않는다.
  - 유휴: hyper의 헤더 읽기 타이머가 응답 뒤 다음 요청 대기에도 걸리면 그것으로 족하지만, 시험(`idle_keep_alive…`)은 header_read=5s·idle=300ms라 `idle`을 따로 지켜야 통과한다 — 연결 IO를 감싸 마지막 읽기·쓰기 뒤 `idle`이 지났고 **처리 중인 요청이 없으면** 연결에 graceful shutdown을 거는 방식.
  - accept 오류는 `log::warn` 한 줄 + 100 ms 쉬고 계속한다(serve를 끝내지 않음).
  - 종료: 신호가 오면 accept를 멈추고(리스너 drop), 열린 연결 모두에 graceful shutdown을 건 뒤 `limits.grace`까지 기다린다. 넘으면 남은 연결 작업을 끊고 기존 경고 줄 `shutdown: requests still running after the grace period were cut off`를 남기고 `Ok(())`.
  - `main.rs`는 `http::serve(listener, http::router(state), stop_signal(), http::ServeLimits::PRODUCTION)`. `tests/http.rs`의 `start_with`는 `ServeLimits { grace: Duration::from_secs(30), ..ServeLimits::PRODUCTION }`.

- [ ] **Step 4: 시험이 통과하는지 본다** — `--test serve_limits` 통과, 이어서 DB 포함 전체(`USAGE_RS_TEST_DATABASE_URL` 설정) `cargo test --locked --features test-bins`와 fmt·clippy 두 가지가 모두 통과. 기존 `graceful_shutdown_finishes_in_flight`도 그대로 통과해야 한다. `serve_limits`를 5번 연속 돌려 흔들리지 않는지 본다.

- [ ] **Step 5: 실행 파일로 직접 확인** — test-bins 없는 release가 아니어도 된다. 임시 DB로 `netis-usage-rs`를 임시 포트에 띄우고(README의 env), 아무것도 안 보내는 연결이 약 30초 뒤 끊기는지 Git Bash `exec 3<>/dev/tcp/127.0.0.1/<port>; time cat <&3`로 본다. 결과(초)를 보고서에 적는다.

- [ ] **Step 6: 문서** — `usage-rs/README.md`에 제한 값 단락, `docs/rust-pilot/README.md` 95행 "켜기 전에" 문장과 `CLAUDE.md`의 "켜기 전 조건: … 시간 제한을 넣는 후속 작업이 먼저 병합돼야 한다" 문장을 "들어갔다(값)"로 고친다. 방화벽·스위치 순서 문장은 그대로 둔다.

- [ ] **Step 7: 커밋** — `feat(usage-rs): 연결 받는 루프에 헤더 읽기·유휴·동시 연결 제한`

---

### Task 2: Java 사용량 SQL 지문

**Files:**
- Create: `src/test/java/com/hamonsoft/netismaker/contract/SqlRecorder.java`, `usage-rs/contract/java-sql.json`(생성), `usage-rs/tests/java_sql.rs`, `usage-rs/tests/data/java-sql.reviewed.json`(생성본 복사)
- Modify: `src/test/java/com/hamonsoft/netismaker/contract/UsageRsContractTest.java`, `.gitattributes`(`usage-rs/tests/data/** text eol=lf`), `CLAUDE.md`, `docs/rust-pilot/README.md`(3단계 계약 절), `usage-rs/README.md`

**Interfaces:**
- Produces: `SqlRecorder` — `DataSource dataSource()`(JDK 프록시: `Connection.prepareStatement(String …)` 모든 오버로드의 SQL을 순서대로 기록, `PreparedStatement`는 값 설정을 무시하고 `executeQuery`는 빈 `ResultSet`(`next()`=false), `executeUpdate`는 0, 그 밖은 기본값), `List<String> take()`(기록을 돌려주고 비움). 실제 `JdbcTemplate(recorder.dataSource())`에 꽂아 `ClaudeCodeUsageEventStore`·`ClaudeUsageReportRepository`를 그대로 부른다.
- `java-sql.json` 모양:

```json
{
  "statements" : [ { "source" : "ClaudeCodeUsageEventStore.upsert(1 event)", "sql" : "…" }, … ],
  "feeEntity" : { "table" : "com.usage_subscription_fee", "columns" : [ { "field" : "…", "column" : "…", "nullable" : false, … } ] },
  "feeRepositoryMethods" : [ "findAllByOrderByEffectiveFromDesc", "findByEffectiveFrom" ]
}
```

  `statements`의 `source` 순서와 이름(그대로): `ClaudeCodeUsageEventStore.upsert(1 event)`, `ClaudeCodeUsageEventStore.upsert(2 events)`, `ClaudeCodeUsageEventStore.touchCollector`, `ClaudeUsageReportRepository.aggregate(0 thresholds)`, `ClaudeUsageReportRepository.aggregate(1 threshold)`, `ClaudeUsageReportRepository.aggregate(2 thresholds)`, `ClaudeUsageReportRepository.collectors`, `ClaudeUsageReportRepository.earliestEventAt`. 한 호출이 여러 문장을 실행하면 같은 `source`로 순서대로 여러 개. `columns`는 필드 선언 순서, 어노테이션에 있는 속성만(`@Id`·`@GeneratedValue` 전략·`@Column`의 `name`(없으면 필드 이름)·`nullable`·`length`·`precision`·`scale`). 출력은 기존 `pretty()`·`checkText()`로(LF, 끝 줄바꿈).

- [ ] **Step 1: 실패하는 Java 시험을 쓴다** — `UsageRsContractTest`에:

```java
@Test void java_sql_matches_contract()                       // 위 모양을 만들어 checkText("java-sql.json", …)
@Test void java_sql_capture_covers_every_public_method()     // 두 클래스의 public 인스턴스 메서드 이름 집합이
    // {upsert, touchCollector} / {aggregate, collectors, earliestEventAt}와 같아야 한다 — 다르면
    // "사용량 SQL 클래스에 메서드가 생겼다/없어졌다 — java_sql_matches_contract에 그 호출을 더하라"
```

- [ ] **Step 2: 실패를 본다** — `./gradlew test --tests '*UsageRsContractTest' --no-daemon` → `java-sql.json 없음`으로 실패.

- [ ] **Step 3: `SqlRecorder`와 시험 본문을 구현하고 계약 파일을 만든다** — `./gradlew test --tests '*UsageRsContractTest' -Dcontract.update=true --no-daemon` 뒤 다시 갱신 없이 돌려 통과. 생성된 SQL을 `usage-rs/src/db.rs`의 대응 SQL과 눈으로 대조하고(같은 표·열·조건·GREATEST·정렬), 다른 점이 의도된 차이(`$n` 자리표시, `RETURNING`, 형 변환)뿐인지 보고서에 적는다.

- [ ] **Step 4: Rust 시험을 쓴다** — `usage-rs/tests/java_sql.rs`:

```rust
const CONTRACT: &str = include_str!("../contract/java-sql.json");
const REVIEWED: &str = include_str!("data/java-sql.reviewed.json");
fn check_reviewed(contract: &str, reviewed: &str) -> Result<(), String>  // 같으면 Ok, 다르면 Global Constraints의 실패 문구
#[test] fn java_usage_sql_matches_the_reviewed_copy()  // check_reviewed(CONTRACT, REVIEWED).unwrap()
#[test] fn mismatch_names_db_rs_and_the_copy_step()     // check_reviewed("a", "b")의 Err가 실패 문구와 같음
```

  `tests/data/java-sql.reviewed.json`이 아직 없으니 먼저 실패(컴파일 실패)를 본 뒤, Step 3의 생성본을 바이트 그대로 복사하고 통과를 본다. `.gitattributes`에 `usage-rs/tests/data/** text eol=lf`.

- [ ] **Step 5: 문서** — `CLAUDE.md` "Rust 사용량 서비스" 문단의 "usage-rs가 켜져 있는 동안 Java 사용량 SQL(…)을 바꾸면 같은 PR에서 `usage-rs/src/db.rs`도 바꾼다 — 계약 시험은 SQL을 비교하지 않는다"를 지문 흐름(Backend가 갱신 요구 → 갱신 → Usage RS가 `db.rs` 확인·검토 사본 복사 요구)으로 바꾸고, `docs/rust-pilot/README.md` 3단계 계약 설명과 `usage-rs/README.md`에 같은 내용 한 단락. 같은 두 문서와 `CLAUDE.md`(Worker RS·Usage RS 줄)의 "필수 체크 아님 — 자동 병합이 기다리지 않는다"는 "**필수 체크**(2026-12-03부터)"로 고치되, 종료 쪽 "Java 종료 코드만 바뀐 PR은 Worker RS가 초록"이라는 남은 빈틈은 한 문장으로 남긴다(설계 "남는 것").

- [ ] **Step 6: 시험 전체** — Gradle `*UsageRsContractTest`·`*WorkerRsContractTest`(갱신 없이) 통과, Rust 전체(DB 포함)·fmt·clippy 두 가지 통과.

- [ ] **Step 7: 커밋** — `feat(usage-rs): Java 사용량 SQL 지문으로 db.rs 확인을 강제`

---

## 컨트롤러 몫(작업 아님)

- 최종 전체 검토 → 수정 묶음 → 푸시·PR(사용자 승인) → CI 7개 → 병합(사용자 승인).
- 병합 뒤 사용자 확인을 받고 main 필수 체크에 `Usage RS (cargo test) (ubuntu-latest)`·`Usage RS (cargo test) (windows-latest)`·`Worker RS (cargo test) (ubuntu-latest)`·`Worker RS (cargo test) (windows-latest)` 추가(`gh api` PATCH, 기존 3개 유지) → 메모리 `commancenter-main-branch-protection` 갱신.
- usage-rs 라이브 켜기는 이 계획 밖(별도 승인).
