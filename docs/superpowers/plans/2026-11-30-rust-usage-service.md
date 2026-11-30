# Rust 사용량 서비스(B) Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 관리자 사용량 보고서(요약·CSV·구독료)와 사용량 이벤트 수집을 비동기 Rust 서비스 `usage-rs`가 Java와 같은 결과로 처리하고, 스위치 세 개로 따로 켜고 끌 수 있게 한다.

**Architecture:** `usage-rs/`는 axum 서버 하나다. 순수 계산(기간·비용·구독료 몫·조립·CSV·수집 정리)은 DB·HTTP와 분리된 모듈에 두고 Java 시험이 만든 계약 사례로 맞춘다. DB는 같은 PostgreSQL을 sqlx로 직접 쓰고 스키마는 Java Flyway가 계속 만든다. Java 쪽은 워커의 전송 주소 설정 하나와 계약 시험만 더한다.

**Tech Stack:** Rust 1.100.1(`x86_64-pc-windows-gnu`), tokio, axum 0.8, sqlx 0.8(postgres, TLS 없음, 실행 때 검사하는 쿼리), jsonwebtoken 10(`rust_crypto`), 임의 정밀 십진수(큰 정수 기반), serde. Java 21·JUnit(계약 시험), Nuxt 3(프록시 규칙), PowerShell(기동 스크립트).

**Spec:** `docs/superpowers/specs/2026-11-30-rust-usage-service-design.md`(승인 2026-11-30). 앞 단계 기록: `docs/rust-pilot/phase2-results.md`.

## Global Constraints

- Java 코드가 기준이다. 숫자·문구·상태 코드·SQL 의미가 다르면 Rust가 틀린 것이다. 의도한 차이는 스펙에 적힌 것뿐이다.
- 금액은 부동소수점을 쓰지 않는다. `divide(x, 10, HALF_UP)`·`setScale(4, HALF_UP)`와 같은 결과를 **정확한** 나눗셈(큰 정수)으로 낸다. 응답의 금액은 소수 4자리 글자 그대로(`12.3400`).
- 시각은 서울(`+09:00`) 기준이다. "지금"은 함수 인자로 받는다(시험에서 고정할 수 있게, 라이브 서비스에 시계 고정 경로를 두지 않는다).
- 수집은 DB 쓰기가 실패하면 **2xx를 돌려주지 않는다**(워커는 2xx를 받으면 읽은 위치를 전진시킨다).
- 워커 키·DB 비밀번호·JWT·공개 키 응답은 로그·오류 본문·디버그 출력에 나가지 않는다. 비밀을 담는 구조체는 `Debug`를 손으로 쓴다.
- 여는 경로는 스펙 §2의 다섯 개와 `GET /health`뿐이다. 그 밖은 404.
- 스위치(`USAGE_RS_ENABLED`, 워커의 `USAGE_API_BASE_URL`, 프론트의 `NUXT_USAGE_PROXY_TARGET`)가 없으면 빌드 산출물과 라이브 동작이 지금과 같다.
- 공개 저장소다: 실제 고객·사이트 이름, 새 내부 IP, 사용자 이름 경로, 토큰을 넣지 않는다(시험 주소는 `127.0.0.1`·`192.0.2.x`).
- 라이브 체크아웃에서 빌드·시험하지 않는다. `start-public.ps1`·`stop-public.ps1`을 실행하지 않는다(메인 세션만, 사용자 승인 뒤). `gradlew --stop` 금지, Gradle은 `--no-daemon`. PowerShell 스크립트는 ASCII만.
- 계약 사례 시험은 종류별 개수를 정확히 확인한다(하한 금지). 플랫폼에 따라 달라지는 기대값은 플랫폼별로 적는다.
- 시험은 `127.0.0.1`의 임시 포트만 쓰고 프로세스·임시 폴더를 남기지 않는다. 시간에 기대는 시험은 "닫힌 포트 + 짧은 시간 제한" 대신 응답하지 않는 리스너를 쓴다.
- Rust 검증 명령: `cargo fmt --check`, `cargo clippy --all-targets --features test-bins -- -D warnings`, `cargo test --locked --features test-bins --no-fail-fast`(DB 시험은 Task 5의 방식). Java: `./gradlew test --tests '*UsageRs*' --no-daemon`.
- 커밋 끝 줄: `Co-Authored-By: Claude Fable 5.2 <noreply@anthropic.com>`.

## Review Focus

1. **DB가 죽었을 때의 수집**: 연결 실패·제약 위반·시간 초과에서 2xx가 나가면 이벤트가 영구히 빠진다 → 5xx와 "아무것도 반쯤 쓰이지 않음"(묶음은 한 트랜잭션).
2. **같은 키의 동시 묶음**: 두 워커가 같은 `event_key`를 동시에 보내도 칸별 최댓값이 남고 교착·오류 없이 끝난다.
3. **기간 경계**: 월말·주 경계·세기 시작일 이전·진행 중 기간의 "지금까지" 창, 이전 기간의 "같은 경과 시간" 창.
4. **인증 서버가 없거나 키가 바뀜**: 공개 키를 못 받으면 조회는 503, 수집은 계속 받는다. 모르는 키 id가 쏟아져도 인증 서버를 두드리지 않는다(간격 제한).
5. **큰·이상한 입력**: 1000건 초과, 8MB 초과, NUL이 든 키, 음수 토큰, 형식이 틀린 날짜 — Java와 같은 상태 코드, 프로세스는 살아 있다.

---

### Task 0: 빌드 도구 (메인 세션, 사용자 승인 필요)

**Files:** Create `docs/rust-pilot/build-tools.md`

- [ ] **Step 1:** 내려받을 MinGW binutils 배포판 후보를 조사해 받을 곳·파일·크기·해시를 사용자에게 제시하고 승인받는다.
- [ ] **Step 2:** `%USERPROFILE%\netis-maker\tools\` 아래 전용 폴더에 푼다(전역 PATH는 바꾸지 않는다). `as.exe`·`dlltool.exe`와 필요한 DLL만 보이는 폴더를 만든다.
- [ ] **Step 3:** 세션 scratchpad의 시험 프로젝트(axum·tokio·sqlx·jsonwebtoken, 고정 없음)가 `cargo build --release`로 빌드되고 실행되는지 확인한다. 링크는 툴체인 내장 방식으로 남아야 한다(전용 폴더에 `gcc`가 없어야 한다). 통과한 방식(환경변수 이름과 값의 형태)을 `build-tools.md`에 적는다.
- [ ] **Step 4:** 안 되면 스펙의 물러남: 고정 7개(`tokio 1.47.1`·`mio 1.0.4`·`socket2 0.6.0`·`home 0.5.9`·`parking_lot 0.12.3`·`parking_lot_core 0.9.10`·`chrono 0.4.39`)로 진행하고 그 사실을 문서와 원장에 적는다.
- [ ] **Step 5:** Commit `docs: build tools for the Rust pilot on this PC`.

**Interfaces — Produces:** 빌드 때 줄 환경(이하 "빌드 환경") — Task 3부터 모든 `cargo` 호출과 Task 9의 스크립트·CI가 쓴다.

### Task 1: 계약 — 값과 본문 모양 (Java)

**Files:** Create `src/test/java/com/hamonsoft/netismaker/contract/UsageRsContractTest.java`, `usage-rs/contract/{values.json, ingest-request.json, ingest-response.json, summary-response.json, fee-request.json, fee-view.json}`; Modify `.gitattributes`(`usage-rs/contract/** text eol=lf`)

**Interfaces — Produces:** `values.json` = `{ prices: {<모델>: {input, output, cacheWrite5m, cacheWrite1h, cacheRead, fastMultiplier?, longContext?: {threshold, …}}}, countFromDefault, limits: {key, model, speed, tier, entrypoint, session, machine, batch}, categories, datasourceDefaults: {url, username} }` — 금액은 **문자열**(십진수 그대로). 갱신은 `-Dcontract.update=true`(`WorkerRsContractTest`와 같은 방식).

- [ ] **Step 1: 실패하는 시험** — `values_match_application_yml_and_code`(가격표는 `UsageProperties`를 실제 yml에서 바인딩해 만든다), `ingest_request_round_trips`, `ingest_response_shape`(`received`·`inserted`·`updated`·`skipped`), `summary_response_shape`(금액 4자리·시각 `+09:00`·null 칸 포함한 예 하나), `fee_bodies_shape`.
- [ ] **Step 2~4:** 실패 확인 → 구현 → `-Dcontract.update=true`로 파일 생성 → 다시 돌려 통과.
- [ ] **Step 5:** Commit `test: usage-rs contract values and body shapes`.

### Task 2: 계약 — 사례 (Java)

**Files:** Create `src/test/java/com/hamonsoft/netismaker/contract/UsageRsCasesTest.java`, `usage-rs/contract/cases/{sanitize,period,cost,fee-share,assemble,csv}.json`; Modify(필요할 때만, 동작 그대로) `usage/*` 가시성

**Interfaces — Produces:** 각 파일은 `[{name, input, expected}]`. 시험이 종류별 개수를 상수로 확인한다.

- [ ] **Step 1: 실패하는 시험과 사례 목록**(최소):
  - `sanitize`: 빈 묶음, 키 없음·공백·201자·NUL, 범주 밖, 시각 없음, 모델 빈 값 → `unknown`, 길이 자르기 5칸, 음수 → 0, 같은 키 3건 합침, 정렬 순서, `lastEventAt`.
  - `period`: 단위 3개 × (월 중간·월말 31일·2월·월요일·일요일·연말), `previous`, `inProgress` 경계(시작 정각·끝 정각), `fullWindow`/`elapsedWindow`/`previousComparable`(세기 시작일로 잘림, 빈 창), `buckets` 개수(24·7·28~31), `parse` 실패 2종(`알 수 없는 기간: …`, `날짜 형식이 틀렸습니다: …`).
  - `cost`: 기본, 장문 문턱 초과·이하, fast 배수 있음·없음(→ null), 날짜 접미사 모델 키, 가격 없는 모델.
  - `fee-share`: 구독료 없음, 창 전체 적용, 중간에 요금 변경, 없는 날 섞임, 하루 일부(시·분·나노), 빈 창, 2월·31일 달.
  - `assemble`: 범주·모델 합계와 순서, fast 모델 라벨, 가격 없는 모델 목록, 버킷별 비용, `series`(빈 버킷 0).
  - `csv`: 머리글(BOM 포함), 일 단위(시간 버킷)·월 단위, 쉼표·따옴표가 든 모델 이름, 비용 빈 칸.
- [ ] **Step 2~4:** 실패 확인 → 사례 생성(`-Dcontract.update=true`) → 통과. Backend 전체 시험 수가 앞뒤로 같은지 확인.
- [ ] **Step 5:** Commit `test: usage-rs contract cases from the Java implementation`.

### Task 3: 크레이트 뼈대 · 설정 · 십진수 · 기간

**Files:** Create `usage-rs/{Cargo.toml, Cargo.lock, rust-toolchain.toml, README.md}`, `usage-rs/src/{lib.rs, config.rs, contract.rs, dec.rs, period.rs, log.rs}`, `usage-rs/tests/{config.rs, period.rs}`

**Interfaces — Produces:**
- `config::Config::from_env_with(env: &HashMap<String,String>) -> Result<Config, String>`; `Config { port: u16, db: DbConfig, worker_key: Secret, jwks_url: String, issuer: String, count_from: NaiveDate }`; `DbConfig { host, port, database, username, password: Secret }`(JDBC 주소 해석, 기본값은 `contract::values().datasource_defaults`). `Secret`의 `Debug`·`Display`는 값을 찍지 않는다. 받는 환경 이름: `USAGE_RS_PORT`, `SPRING_DATASOURCE_URL`·`_USERNAME`·`_PASSWORD`, `WORKER_API_KEY`, `USAGE_RS_JWKS_URL`, `USAGE_RS_ISSUER`, `USAGE_COUNT_FROM`.
- `contract::{values() -> &'static Values, PriceBook}`; `PriceBook::{resolve_key(&str) -> Option<&str>, price(&str) -> &ModelPrice, thresholds() -> Vec<i64>}`.
- `dec::Dec`(임의 정밀 십진수) + `dec::div_half_up(a: &Dec, b: &Dec, scale: u32) -> Dec`, `dec::money4(v: &Dec) -> String`.
- `period::{Unit, Period, Window, BadRequest}`: `Unit::parse(Option<&str>)`, `Unit::{wire(), bucket_unit()}`, `period::parse_date(Option<&str>, now)`, `Period::{containing, previous, start_at, end_at, in_progress, full_window, elapsed_window, previous_comparable, buckets}`, `Window { from, to }::is_empty()`.

- [ ] **Step 1: 실패하는 시험** — `tests/period.rs`가 `cases/period.json` 전부(개수 확인), `tests/config.rs`: `defaults_come_from_contract`, `jdbc_url_is_parsed`, `missing_worker_key_or_jwks_or_issuer_refuses`, `bad_port_or_date_refuses`, `secrets_never_in_debug_or_error`; `dec` 단위 시험: `div_half_up_matches_java_examples`(계약 `fee-share`·`cost`에서 뽑은 값), `money4_rounds_half_up_and_keeps_trailing_zeros`.
- [ ] **Step 2~4:** 빌드 환경으로 `cargo test`·fmt·clippy.
- [ ] **Step 5:** Commit `feat(usage-rs): crate skeleton, config, exact decimals and period windows`.

### Task 4: 순수 계산 — 정리 · 비용 · 구독료 몫 · 조립 · CSV

**Files:** Create `usage-rs/src/{dto.rs, sanitize.rs, cost.rs, fee.rs, assemble.rs}`, `usage-rs/tests/{sanitize.rs, cost.rs, fee.rs, assemble.rs}`

**Interfaces — Consumes:** Task 3. **Produces:**
- `dto::{IngestRequest, RawEvent, Event, IngestResponse, Tokens, AggRow, SummaryResponse(+하위 구조), FeeRequest, FeeView, FeeEntry}` — 직렬화 결과가 Task 1의 본문 파일과 글자 그대로 같다.
- `sanitize::sanitize(Vec<RawEvent>) -> Sanitized { events: Vec<Event>, skipped: usize, last_event_at: Option<DateTime> }`, `sanitize::machine(&str) -> String`.
- `cost::cost(&ModelPrice, &Tokens, fast: bool, long_context: bool) -> Option<Dec>`.
- `fee::between(&[FeeEntry], &Window) -> FeeShare { share: Dec, missing_days: bool, any_fee: bool }`, `fee::ratio(cost: &Dec, &FeeShare) -> Option<Dec>`.
- `assemble::{assemble(&[AggRow], &PriceBook, &[i64]) -> Assembled, series(&Period, &BTreeMap<NaiveDateTime, Dec>) -> Vec<SeriesPoint>, csv(&[AggRow], &PriceBook, &[i64], Unit) -> String}`.

- [ ] **Step 1: 실패하는 시험** — 네 파일이 각 사례 파일 전부(개수 확인) + `summary_response_serializes_like_java`(Task 1 본문과 글자 비교) + `ingest_request_accepts_unknown_fields_and_nulls`.
- [ ] **Step 2~5:** Commit `feat(usage-rs): sanitize, cost, fee share, assembly and CSV matching Java`.

### Task 5: DB 계층

**Files:** Create `usage-rs/src/db.rs`, `usage-rs/tests/{common/mod.rs, common/pg.rs, db.rs}`, `usage-rs/scripts/test-db.{ps1,sh}`

**Interfaces — Consumes:** Task 3·4. **Produces:** `db::Db::{connect(&DbConfig, max: u32) -> Result<Db, String>, check_schema(), ingest(machine: &str, unreadable: Option<i32>, &Sanitized) -> Result<UpsertCounts, DbError>`(upsert + 수집기 갱신을 **한 트랜잭션**으로)`, aggregate(&Window, bucket_unit: &str, &[i64]) -> Vec<AggRow>, collectors(), earliest_event_at(not_before), fees() -> Vec<FeeRow>, save_fee(effective_from, monthly_fee: &Dec, user: &str) -> FeeView}`. SQL은 `ClaudeCodeUsageEventStore`·`ClaudeUsageReportRepository`·`UsageSubscriptionFeeService`와 같은 의미(문은 스펙 §2대로 Java와 같게).

- DB 시험 방식: `USAGE_RS_TEST_DATABASE_URL`이 있으면 그 DB에 시험마다 새 스키마 이름으로 `V42__claude_usage.sql`(레포의 실제 마이그레이션 파일을 읽어)을 적용한다. 없으면 **실패한다**(조용히 건너뛰지 않는다). 로컬은 `scripts/test-db`가 `initdb` 임시 클러스터를 띄우고 주소를 알려 준다. `cargo` 기능 `db-tests`로 묶어 DB가 없는 다리에서는 기능을 끄고, 꺼졌다는 것을 CI 단계 이름에 드러낸다.
- [ ] **Step 1: 실패하는 시험** — `schema_check_names_the_missing_table_or_column`, `ingest_inserts_then_updates_only_when_larger`(응답 수치가 Java 규칙), `ingest_is_one_transaction`(중간 실패 시 아무것도 안 남음), `concurrent_batches_with_the_same_key_keep_the_max`(Review Focus 2), `empty_batch_touches_the_collector`, `aggregate_buckets_in_seoul_time_and_flags_thresholds`, `aggregate_window_is_half_open`, `fees_latest_first_and_save_upserts_by_date`, `db_down_is_an_error_not_a_panic`.
- [ ] **Step 2~5:** Commit `feat(usage-rs): PostgreSQL layer with the Java upsert and aggregation`.

### Task 6: 인증 · HTTP · 실행 파일

**Files:** Create `usage-rs/src/{auth.rs, http.rs, summary.rs, main.rs}`, `usage-rs/src/bin/fake_auth.rs`(기능 `test-bins`), `usage-rs/tests/{http.rs, auth.rs}`

**Interfaces — Consumes:** 전부. **Produces:**
- `auth::JwtVerifier::new(jwks_url, issuer)`, `verify(&self, bearer: &str) -> Result<Claims, AuthError>`(`Claims { user: String, authorities: Vec<String> }`, user는 `username` → `sub` → `user_id`); 공개 키 캐시, 모르는 키 id는 30초에 한 번만 다시 받는다. `auth::worker_key_ok(provided: Option<&str>, expected: &Secret) -> bool`(상수 시간).
- `summary::{summary(&Db, &PriceBook, count_from, period: Option<&str>, date: Option<&str>, now) -> Result<SummaryResponse, ApiError>, csv(…) -> Result<CsvFile, ApiError>}`, `CsvFile { file_name: String, body: Vec<u8> }`(파일 이름 `claude-usage-{period}-{기간 시작일}.csv`), `ApiError`는 상태 코드와 Java와 같은 문구를 가진다.
- `http::router(State) -> Router`, `main`: 설정 → 스키마 확인 → 준비 줄 `usage-rs started: port=<p>` → 종료 신호에 정상 종료. 치명 오류는 `usage-rs fatal: …` 한 줄.
- `fake-auth`: RSA 키를 만들어 `/oauth2/jwks`를 내고, 인자로 받은 사용자·권한으로 서명한 토큰을 표준 출력에 낸다(Task 11에서 Java API와 Rust가 함께 쓴다).

- [ ] **Step 1: 실패하는 시험**(`tests/http.rs`, 실제 DB + 가짜 인증 서버):
  - 수집: `ingest_ok_counts`, `ingest_without_or_wrong_key_is_rejected_like_java`, `ingest_validation_400`(기기 없음·1001건), `ingest_body_over_limit_is_413`, `ingest_db_down_is_5xx`(Review Focus 1), `ingest_bad_events_are_skipped_not_400`.
  - 조회: `summary_requires_admin`(토큰 없음 401, 관리자 아님 403), `summary_bad_period_or_date_is_400_before_db`, `summary_matches_contract_for_a_closed_period`, `csv_headers_and_filename`, `fees_list_and_save`(입력자 claim 순서), `fee_validation_400`(0 이하·자릿수).
  - 인증: `expired_or_wrong_issuer_or_bad_signature_is_401`, `jwks_unreachable_is_503_for_reports_and_ingest_still_works`, `unknown_kid_refetches_at_most_once_per_interval`, `token_and_key_never_in_logs_or_bodies`.
  - 그 밖: `unknown_path_is_404`, `health_is_up_without_auth`, `graceful_shutdown_finishes_in_flight`.
- [ ] **Step 2~4:** 3회 연속 통과, 남는 프로세스 없음.
- [ ] **Step 5:** Commit `feat(usage-rs): auth, HTTP routes and the service binary`.

### Task 7: Java 워커의 전송 주소

**Files:** Modify `workerdaemon/WorkerHttpClient.java`(또는 사용량 전송만 맡는 작은 클라이언트), `workerdaemon/UsageCollectProperties.java`, `src/main/resources/application-worker.yml`; Test `src/test/java/.../workerdaemon/*Usage*Test.java`

**Interfaces — Produces:** 설정 `netis-maker.worker.usage-collect.api-base-url`(env `USAGE_API_BASE_URL`, 기본 빈 값 = `API_BASE_URL`). 사용량 이벤트 전송만 이 주소로 간다. 다른 `/worker/*` 호출과 한도 보고는 그대로.

- [ ] **Step 1: 실패하는 시험** — `usage_events_go_to_the_override_when_set`, `blank_override_uses_the_api_base`, `other_worker_calls_ignore_the_override`, `trailing_slash_is_tolerated`, 기동 로그 한 줄(`사용량 전송 주소: …`, 키는 찍지 않음).
- [ ] **Step 2~5:** Commit `feat(worker): optional separate base URL for usage events`.

### Task 8: 프론트 프록시 규칙

**Files:** Modify `frontend/nuxt.config.ts`; Create `frontend/test/usage-proxy-config.spec.ts`; Modify `frontend/scripts/hydration-smoke.mjs`(필요하면)

- [ ] **Step 1: 먼저 실측** — 빌드한 `.output`에서 `/api/usage/summary` 같은 더 구체적인 `routeRules`가 `/api/**`보다 먼저 적용되는지 가짜 대상 두 개로 확인한다(쿼리 문자열·`summary.csv`·POST 포함). 안 되면 멈추고 보고한다(스펙의 물러남: Java API가 세 경로를 넘김 — 별도 작업).
- [ ] **Step 2: 실패하는 시험** — 규칙을 만드는 순수 함수 `usageProxyRules(target?: string)`: `no_target_adds_nothing`(산출 규칙이 지금과 같음), `target_adds_exactly_three_paths`, `claude_panel_path_is_not_routed`.
- [ ] **Step 3~5:** Commit `feat(frontend): build-time proxy rules for the usage report paths`.

### Task 9: 기동 스크립트 · CI · 문서

**Files:** Modify `scripts/{start-public.ps1, stop-public.ps1, public-proc.ps1}`, `scripts/tests/public-proc.test.ps1`, `.github/workflows/ci.yml`, `CLAUDE.md`, `docs/rust-pilot/README.md`, `usage-rs/README.md`

- [ ] **Step 1: 스크립트** — 서비스 `usage-rs`(`USAGE_RS_ENABLED=true`일 때만, `-WithWorkers`와 무관). 빌드는 Task 0의 빌드 환경으로, 사본 `run\bin\netis-usage-rs-<sha7>.exe`, 준비 줄 `usage-rs started:`, 로그 `.run\usage-rs.log`. 넘기는 값: 스크립트가 API에 주는 것과 같은 워커 키 변수, `USAGE_RS_JWKS_URL = http://localhost:9000/oauth2/jwks`, `USAGE_RS_ISSUER = $AuthOrigin`, DB 변수(있을 때만). 워커에는 `USAGE_API_BASE_URL`을 `public.env` 값 그대로. 꺼져 있으면 아무것도 찍지 않는다. `stop-public.ps1 -Only usage-rs`.
- [ ] **Step 2: CI** — `Usage RS (cargo test)` 잡: 리눅스는 PostgreSQL 서비스 컨테이너 + `--features test-bins,db-tests`, 윈도우는 러너의 PostgreSQL을 띄울 수 있으면 같게, 아니면 `test-bins`만(단계 이름에 "DB 시험 없음"). 기존 잡은 그대로. 필수 체크는 바꾸지 않는다.
- [ ] **Step 3: 문서** — `CLAUDE.md`: 가격표 변경 절차(계약 다시 쓰기 + usage-rs 재기동), usage-rs 단락(스위치 셋, 켜는 순서와 되돌리는 순서, 내려갔을 때의 영향), `docs/rust-pilot/README.md` 3단계 절.
- [ ] **Step 4:** 스크립트 ASCII·문법·`public-proc.test.ps1`, yml 들여쓰기, Rust·Java 계약 시험.
- [ ] **Step 5:** Commit `chore: usage-rs in the start scripts, CI and docs`.

### Task 10: 비교 도구

**Files:** Create `usage-rs/src/bin/usage_compare.rs`(기능 `test-bins` 밖 — 운영 도구), `usage-rs/tests/compare.rs`

**Interfaces — Produces:** `usage-compare --java <base> --rust <base> --token-env <이름> [--from <날짜>] [--to <날짜>]`: 끝난 기간(일·주·월)마다 `summary`와 `summary.csv`를 양쪽에서 받아 글자 그대로 비교하고, 진행 중 기간은 "지금"에 따라 변하지 않는 칸만 비교한다. 차이가 있으면 기간·경로·처음 다른 위치를 찍고 0이 아닌 코드로 끝난다. 토큰은 환경변수로만 받고 찍지 않는다.

- [ ] **Step 1: 실패하는 시험** — 가짜 서버 둘: `identical_is_zero_exit`, `one_byte_difference_is_reported_with_period_and_path`, `in_progress_period_ignores_now_dependent_fields`, `token_never_printed`, `server_error_is_a_failure_not_a_match`.
- [ ] **Step 2~5:** Commit `feat(usage-rs): side-by-side comparison tool`.

### Task 11: 격리 끝-끝과 결과 (메인 세션이 직접)

**Files:** Create `docs/rust-pilot/phase3-results.md`

- [ ] **Step 1:** 임시 PostgreSQL에 라이브 사용량 표 세 개의 사본(읽기 전용 트랜잭션으로 떠서)과 Java가 요구하는 나머지 스키마(임시 API의 Flyway)를 준비한다. 임시 Java API는 A 2단계의 격리 조건 전부(빈 환경, 데이터소스 명시, Flyway `Database:` 줄 확인, 홈 임시, 정리 잡·렌더링·앱 로그 끔) + `fake-auth`의 공개 키 주소·발급자.
- [ ] **Step 2:** `usage-rs`를 같은 임시 DB·같은 `fake-auth`로 띄우고 `usage-compare`로 세기 시작일부터 어제까지 전 기간 비교 → 차이 0.
- [ ] **Step 3:** 수집: Java 워커의 수집기를 임시 홈·임시 서비스 주소로 한 회차(작은 가짜 기록 파일) → 응답 수치·수집기 표·재전송 시 중복 없음. 서비스가 죽은 동안 보낸 회차가 다음 회차에 다시 가는지.
- [ ] **Step 4:** 측정(스펙 §10): 상주 메모리, 요약 응답 시간(같은 요청 Java·Rust), 실행 파일 크기·기동 시간, 줄 수. 정리 뒤 라이브 프로세스·포트가 그대로인지 확인.
- [ ] **Step 5:** `phase3-results.md`에 결과·확인하지 못한 것. Commit `docs: usage-rs phase 3 isolated e2e results`.
