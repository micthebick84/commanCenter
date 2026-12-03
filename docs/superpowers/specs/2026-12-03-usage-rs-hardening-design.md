# usage-rs 켜기 전 후속 2건 — 연결 시간 제한과 Java SQL 지문 (짧은 설계)

상태: 승인됨(2026-12-03, 사용자 "승인, 계획 세우기") · 선행: `docs/superpowers/specs/2026-11-30-rust-usage-service-design.md`, PR #155

## 왜

usage-rs(PR #155)는 스위치 셋을 모두 끈 채 병합됐다. 최종 검토가 켜기 전에 막아야 할 두 가지를 남겼다(원장 결정 P13·P14).

1. **연결 시간 제한(m1)**: `http::serve`가 `axum::serve`를 쓰는데 axum 0.8은 hyper 연결에 타이머를 주지 않아 hyper의 기본 헤더 읽기 제한(30초)이 꺼진다. 요청당 60초 제한(`REQUEST_TIMEOUT`)은 처리 코드부터만 걸리므로, 헤더를 아주 천천히 보내거나 연결만 열어 둔 클라이언트는 재기동 전까지 남는다. 동시 연결 상한도 없다. 서비스는 원격 워커가 보내도록 사내망에서 받으므로 방화벽을 열기 전에 막아야 한다.
2. **계약 가드의 빈틈(I1)**: Java 계약 시험은 사용량 SQL을 보지 않는다. Java 쪽 사용량 SQL만 바뀐 PR은 Java 시험도 Rust 시험도 초록이라, 두 서비스가 다른 숫자를 내는 채로 병합될 수 있다. 게다가 `Usage RS` 잡은 필수 체크가 아니어서 빨개도 자동 병합이 기다리지 않는다.

## 목표 / 비목표

- 목표: ① 헤더 읽기·유휴 연결 시간 제한과 동시 연결 상한, ② Java 사용량 SQL이 바뀌면 `db.rs`를 사람이 확인해야만 병합되게, ③ `Usage RS`·`Worker RS` CI 잡을 main 필수 체크로.
- 비목표: usage-rs 스위치 켜기·방화벽(별도 운영 단계), 종료(CLOSE) 쪽 Java 코드 지문(아래 "남는 것"), 제한 값의 환경변수화.
- 반목표: 지금 동작하는 요청(워커 수집 배치, 관리자 보고서·CSV·구독료)의 응답·숫자가 바뀌는 것. 종료 신호 뒤 진행 중 요청을 10초까지 마무리하는 동작이 사라지는 것.

## 방식

- ①은 방법이 하나다: `axum::serve`를 직접 연결 받는 루프로 바꾼다(작성자 판단 — axum에는 연결 타이머를 줄 방법이 없고, 요청 처리 단계의 시간 제한 layer로는 헤더 읽기 전 단계를 막을 수 없다).
- ②·③은 사용자가 고른 **A**: Java SQL 지문 + 필수 체크.

  | 방식 | 막는 범위 | 기각 이유 |
  |---|---|---|
  | **A 지문 + `Usage RS`·`Worker RS` 필수(선택됨)** | Java SQL 변경 → Backend(필수)가 계약 갱신을 요구 → 갱신하면 Usage RS(필수)가 `db.rs` 확인을 요구 | — |
  | 필수 체크만 | Rust 코드가 바뀐 PR만 | Java만 바뀐 PR은 Rust 시험이 그대로라 초록 |
  | SQL 글자 비교 | — | Java와 Rust SQL은 글자가 다르다(`?`/`$1`, `RETURNING`, 형 변환), 구독료 저장은 Java가 JPA라 SQL 글이 없다 |

## 설계

### ① 연결 받는 루프 (`usage-rs/src/http.rs`의 `serve`)

- `TcpListener`에서 직접 받고, 연결마다 hyper `http1` 연결을 tokio 타이머와 함께 만든다(axum 라우터는 서비스로 감싸 그대로 쓴다 — 라우트·layer·응답은 바뀌지 않는다).
- 값(상수, 작성자 판단):
  - 헤더 읽기 제한 **30초**(hyper 기본값과 같다) — 연결 직후 아무것도 안 보내는 경우와 헤더를 천천히 보내는 경우 모두.
  - 유휴 keep-alive 연결은 **60초** 안에 끊긴다(응답 뒤 다음 요청이 오지 않는 연결). hyper의 헤더 읽기 제한이 다음 요청 대기에도 걸리는지는 구현에서 시험으로 확인하고, 걸리지 않으면 연결 단위 유휴 감시를 더한다.
  - 동시 연결 상한 **64**. 차면 새 연결을 받지 않고(운영체제 대기열에 둔다) 자리가 나면 받는다. 상한에 처음 닿을 때 경고 한 줄(같은 상태가 이어지는 동안 반복하지 않음).
  - 요청당 60초(`REQUEST_TIMEOUT`)와 종료 유예 10초(`SHUTDOWN_GRACE`)는 그대로.
- 종료: 신호가 오면 새 연결을 받지 않고, 열린 연결마다 graceful shutdown을 걸어 진행 중 요청을 마무리하게 하고, 10초가 지나면 남은 연결을 끊는다(지금의 경고 줄 유지).
- 시험이 짧게 돌도록 `serve`는 제한 값을 묶은 인자(예: `ServeLimits`)를 받고, 실행 파일은 위 상수로 부른다. 시험: 아무것도 안 보내는 연결이 끊김, 헤더를 끝내지 않는 연결이 끊김, 응답 뒤 놀고 있는 keep-alive 연결이 끊김, 상한 2에서 세 번째 연결은 하나가 끝난 뒤에야 응답받음, 정상 요청·keep-alive 두 번째 요청은 그대로 됨, 기존 graceful shutdown 시험 통과.

### ② Java 사용량 SQL 지문

- Java 계약 시험(`UsageRsContractTest`에 추가, 다른 계약 파일과 같은 `-Dcontract.update=true` 갱신 규칙)이 `usage-rs/contract/java-sql.json`을 쓴다. 담는 것:
  - `ClaudeCodeUsageEventStore`의 SQL 상수 전부(이벤트 upsert 머리·꼬리, 수집기 갱신 등).
  - `ClaudeUsageReportRepository`가 **실제로 실행하는** SQL — 집계 쿼리는 기준값 개수에 따라 글이 달라지므로 0·1·2개일 때를 각각(SQL을 기록만 하는 가짜 `JdbcTemplate` 등으로 뽑는다), 수집기·최초 시각 조회.
  - 구독료 저장에 쓰이는 매핑: `UsageSubscriptionFee`의 표·열 이름·정밀도(어노테이션에서)와 `UsageSubscriptionFeeRepository` 메서드 이름.
  - 줄 끝은 LF, 들여쓰기 공백은 그대로(글자가 바뀌면 바뀐 것으로 본다).
- Rust 시험(`usage-rs/tests/java_sql.rs`)은 `contract/java-sql.json`이 `usage-rs/tests/data/java-sql.reviewed.json`과 바이트까지 같은지 본다. 다르면 실패 문구: "Java 사용량 SQL이 바뀌었다 — `src/db.rs`가 같은 동작인지 확인하고 고친 뒤 `contract/java-sql.json`을 `tests/data/java-sql.reviewed.json`으로 복사하라". 두 파일의 차이가 곧 바뀐 SQL이라 검토가 쉽다.
- 흐름: Java SQL을 바꾸면 → Backend(필수) 계약 시험 실패 → 갱신 명령으로 `java-sql.json` 다시 씀 → Usage RS(필수) 실패 → `db.rs` 확인·수정 + 검토 사본 갱신 → 초록. `db.rs`만 바꾸는 PR은 지금처럼 Rust 시험·DB 시험이 지킨다.
- CLAUDE.md의 "usage-rs가 켜져 있는 동안 Java 사용량 SQL을 바꾸면 같은 PR에서 `db.rs`도" 문장은 이 장치를 가리키도록 고친다.

### ③ 필수 체크

- main 브랜치 보호의 필수 체크에 `Usage RS (cargo test) (ubuntu-latest)`·`(windows-latest)`, `Worker RS (cargo test) (ubuntu-latest)`·`(windows-latest)`를 더한다(지금 3개 → 7개). 두 잡은 경로 필터가 없어 모든 PR에서 돌고, 최근 main 실행에서 1~3분이라 지금 필수인 Frontend(6분)보다 빠르다.
- 저장소 설정 변경이라 PR 병합 뒤, 실행 직전에 사용자 확인을 한 번 더 받는다. CLAUDE.md·`docs/rust-pilot/README.md`의 "필수 체크 아님 — 자동 병합이 기다리지 않는다" 문장과 메모리를 함께 고친다.

## 남는 것

- **종료(CLOSE) 쪽 빈틈은 절반만 닫힌다.** `Worker RS`가 필수가 되면 Rust 종료 코드가 깨진 채 병합되지 않지만, Java 종료 코드(`TaskCloser` 등)만 바뀐 PR은 계약 파일이 안 바뀌어 Worker RS가 초록이다. 같은 방식의 Java 종료 코드 지문은 종료 전환 전에 따로 정한다.
- usage-rs 켜기(방화벽 → 서비스 → 워커 3대 → 프론트 재빌드)는 이 작업 뒤 별도 승인.

## 시험과 확인

- `cd usage-rs && cargo test --locked --features test-bins`(binutils PATH, `usage-rs/README.md`), fmt·clippy.
- `./gradlew test --tests '*UsageRsContractTest' --no-daemon`(갱신 때 `-Dcontract.update=true`), Backend 전체는 CI.
- 직접 확인: 실행 파일을 임시 포트로 띄워, 아무것도 안 보내는 연결과 헤더를 반만 보낸 연결이 30초 뒤 끊기는지 본다(라이브 서비스는 꺼져 있으므로 라이브와 무관).
