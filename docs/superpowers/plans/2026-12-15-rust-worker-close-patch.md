# Rust 워커 종료 부분 패치 이식 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Rust 워커(`worker-rs`)가 claim의 `closePatch`를 Java `TaskCloser`·`workerdaemon/patch/*`와 같은 판정·내용·보고·실패 사유로 처리하고, `supports`에 `closePatch`를 알린다.

**Architecture:** 종료 이식(2026-12-01)과 같은 방식 — Java 시험이 `worker-rs/contract/`에 문구·상수·사례·고정 입력 파일을 쓰고, Rust 시험이 그것을 따른다. zip 읽기는 `zip` 크레이트가 아니라 Java `ZipFile`(중앙 디렉터리)·`ZipInputStream`(로컬 헤더 순차)과 같게 도는 작은 모듈을 직접 둔다. 패치 단계는 순수 모듈(`src/patch/*`) + 조립(`patch::build`) + 종료 흐름 연결(`close.rs`)로 나눈다. 기존 git·worktree·미리 빌드 코드는 **꺼내기·넓히기만** 한다.

**Tech Stack:** Rust(`x86_64-pc-windows-gnu`, C 컴파일러 없음) — 기존 `regex`·`sha2`·`serde_json`·`ureq 3`·`time`·`zip 2.x`(쓰기만), 새 직접 의존성 `flate2 1.1.x`(miniz_oxide). Java 21 / JUnit 5 / AssertJ(계약 시험). Nuxt 3 + Quasar(카탈로그 안내 한 줄).

**Spec:** `docs/superpowers/specs/2026-12-15-rust-worker-close-patch-design.md` (승인됨). 원설계 `2026-11-10-close-partial-patch-design.md`, 종료 이식 `2026-12-01-rust-worker-close-design.md`.

**권위 규칙:** 각 작업이 이름을 대는 Java 메서드가 동작의 기준이다. 이 계획의 설명과 Java 코드가 다르면 **Java가 이긴다**(다르다는 것을 보고서에 적는다). 계약 파일이 시험이다.

## Global Constraints

- 저장소는 **공개**다. 커밋하는 모든 파일(계약·고정 입력·문서·시험)에 실제 고객사·사이트 이름, 사내 IP, 사용자 이름이 든 경로, 토큰을 넣지 않는다. 고정 입력의 이름은 `app.war`·`lib/a.jar`처럼 지어낸 것만.
- 토큰·비밀은 로그·실패 사유·`PATCH-INFO.txt`·계약 파일에 나가지 않는다 — 실패 사유는 기존 `mask_reason`/`mask_note` 경로를 지난다.
- 라이브 체크아웃(운영 스택이 도는 저장소 원본 폴더)에서 빌드·시험하지 않는다. 이 worktree에서만. Gradle은 `--no-daemon`, `gradlew --stop` 금지.
- Rust 시험 명령: `cd worker-rs && cargo test --locked --features test-bins` (`--features test-bins` 없이는 일부 시험이 빠진다). Java 계약 갱신: `./gradlew test --tests '<클래스>' -Dcontract.update=true --no-daemon`, 확인은 같은 명령에서 `-D…` 없이.
- `zip` 크레이트는 2.x 고정. 새 크레이트를 더하면 `cargo tree -e normal`에 `windows-sys v0.6`이 없어야 한다. `flate2`는 잠금 파일의 1.1.x(miniz_oxide 백엔드)를 쓰고 Cargo.lock에 새 크레이트가 생기지 않아야 한다.
- **배포 동작 불변:** `src/prebuild.rs`·`src/worktree.rs`·`src/repo.rs`는 함수를 더하거나 기존 본문을 공용 private 함수로 꺼내기만 한다. `tests/prebuild.rs`·`tests/worktree.rs`·`tests/repo.rs`·`tests/deploy*.rs`·`tests/remote_tip.rs`는 **한 글자도 바꾸지 않는다**(각 작업 끝에 `git diff --stat <BASE> -- <그 파일들>`이 비어 있어야 한다). 새 시험은 새 파일에.
- **부분 패치가 아닌 종료 불변:** claim에 `closePatch`가 없거나 브랜치 유지 종료면 순서·보고 바디·시간·문구가 바이트까지 지금과 같다. 기존 종료 시험 중 바꿔도 되는 곳은 각 작업의 "허용된 기존 시험 변경"에 적힌 것뿐이다.
- Java 문자열 의미를 따른다: Java가 `TreeMap`·`TreeSet`·`sort`로 정렬하는 문자열은 **UTF-16 코드 단위 순**(Rust `str` 기본 순서는 코드 포인트 순이라 U+E000–FFFF와 보조 문자에서 갈린다), Java의 자르기 상한(꼬리 1500, detail 300)은 **UTF-16 단위**, `toLowerCase(Locale.ROOT)`는 Rust `to_lowercase`.
- **바이트까지 같은 범위(§6.1을 좁힘):** 고정 문구(PatchException 문구·병합 전 거절·업로드 실패 머리·`패치 빌드 실패(전|후): `·`부분 패치 실패: `)는 바이트까지 같다. 그 뒤에 붙는 **IO·JDK·OS 예외 설명**(`부분 패치 실패: <detail>`의 detail, 업로드 실패의 transport detail)은 단계와 머리만 같으면 된다 — JDK 예외 문장은 Rust가 재현할 수 없다.
- 시험은 고객 레포·라이브 MR·라이브 볼트·라이브 컨테이너·라이브 해시 목록 폴더(`%USERPROFILE%\netis-maker\close\patch-manifests`)·라이브 API를 건드리지 않는다. 임시 폴더만.
- 이 계획의 작업은 push·PR·병합·라이브 설정·원격 PC·GitLab 프로젝트를 건드리지 않는다. Task 12만 예외이고 단계마다 사용자 승인을 받는다.

## Review Focus

1. **UTF-8이 아닌 항목 이름**(EUC-KR로 만든 zip): 같은 단계·같은 머리로 실패해야 하고 조용히 건너뛰면 안 된다 → Task 2 고정 입력 `name-euckr.war`, Task 3·4 시험.
2. **CRC·크기가 깨진 중첩 jar:** Java `ZipInputStream`은 CRC를 검사해 실패한다(그렇게 기록되면). Rust가 검사를 빼면 깨진 jar가 정상 해시로 통과한다 → Task 2 `nested-badcrc.war`, Task 3 시험.
3. **이전 시도가 남긴 `patch-before-{id}`·`patch-after-{id}` worktree가 있는 재시도:** 강제 제거 뒤 새로 만들어 성공해야 한다 → Task 9 시험 `retry_with_leftover_worktrees_builds`.
4. **MERGED 뒤 툴체인이 사라진 재시도:** 병합 전 확인을 건너뛰므로(이미 병합됨) 빌드 단계에서 `패치 빌드 실패(전): 미리 빌드 도구 '…'가 이 워커에 설정되지 않음`으로 멈춰야 한다 → Task 10 시험 `merged_retry_without_toolchain_fails_at_build`.
5. **API가 업로드를 크기 상한으로 거절(413):** `부분 패치: 업로드 실패 — 서버 응답 413: …`로 종료실패하고 `PATCH_BUILT`를 보고하지 않아야 한다 → Task 9 시험 `upload_rejected_reports_failure`.

---

## File Structure

| 파일 | 책임 | 작업 |
|---|---|---|
| `src/test/java/.../contract/WorkerRsPatchContractTest.java` (새) | 패치 문구·상수·진행 보고·API 호출 모양 계약 | 1 |
| `src/test/java/.../contract/WorkerRsPatchCasesTest.java` (새) | 순수 사례(기준 커밋·비교·glob·키·PATCH-INFO·무시 패턴 해석) | 1 |
| `src/test/java/.../contract/WorkerRsPatchScanCasesTest.java` (새) | 고정 입력 파일의 zip 읽기·스캔·꺼내기 기대값 | 2 |
| `src/test/java/.../contract/PatchFixtureGenerator.java` (새) | 고정 입력 zip 생성(명시 플래그일 때만) | 2 |
| `src/test/java/.../contract/WorkerRsCloseContractTest.java` | 진행 보고 "패치 칸 없음" 단언을 새 파일로 옮김, 단계 라벨 | 1 |
| `worker-rs/contract/patch-texts.json`·`patch-constants.json`·`close-progress-patch-*.json`·`patch-calls.json`·`cases/patch-*.json` (새, 생성물) | 계약 | 1 |
| `worker-rs/contract/patch-fixtures/*` (새, 이진 커밋) · `cases/zip-read.json`·`cases/patch-scan.json` | 고정 입력과 기대값 | 2 |
| `.gitattributes` | `worker-rs/contract/patch-fixtures/** binary` | 2 |
| `worker-rs/src/zipread.rs` (새) | Java식 zip 읽기 | 3 |
| `worker-rs/src/patch/{mod,javastr,base,diff,glob,scan,manifest,info,zipwrite}.rs` (새) | 순수 패치 모듈 | 4, 5 |
| `worker-rs/src/repo.rs`·`worktree.rs`·`prebuild.rs` | 함수 추가·꺼내기만 | 6 |
| `worker-rs/src/dto.rs`·`api.rs`·`config.rs` | 패치 DTO·API·설정 | 7 |
| `worker-rs/src/patch/build.rs` (새) | 패치 단계 조립(Java `PatchBuilder.build`) | 9 |
| `worker-rs/src/close.rs`·`runner.rs` | 병합 전 확인·baseSha·단계 연결·supports | 10 |
| `worker-rs/src/bin/patch_check.rs` (새) · `PatchRealArtifactCheck.java` | 실제 산출물 비교 도구 | 8 |
| API 컨트롤러 1개 + `frontend/pages/admin/repo-catalog.vue` + `hydration-smoke.mjs` | 전역 스위치 꺼짐 안내 | 11 |
| `CLAUDE.md`·`docs/rust-pilot/README.md` | 문서 | 10 |

---

### Task 1: Java 계약 — 패치 문구·상수·진행 보고·API 호출·순수 사례

**Files:**
- Create: `src/test/java/com/hamonsoft/netismaker/contract/WorkerRsPatchContractTest.java`, `WorkerRsPatchCasesTest.java`
- Modify: `src/test/java/com/hamonsoft/netismaker/contract/WorkerRsCloseContractTest.java` (`closeRequestBodiesAreReadableAndStable`의 "progress 파일에 `baseSha`·`patchEmpty`·`patchFileCount`가 없다" 단언은 기존 세 파일(`close-progress-merged/note/step.json`)에만 계속 걸고, 새 파일은 새 시험이 다룬다)
- Generated: `worker-rs/contract/patch-texts.json`, `patch-constants.json`, `close-progress-merged-base.json`, `close-progress-patch-built.json`, `close-progress-patch-empty.json`, `patch-calls.json`, `cases/patch-base.json`, `cases/patch-diff.json`, `cases/patch-glob.json`, `cases/patch-manifest.json`, `cases/patch-info.json`, `cases/patch-ignore.json`

**Interfaces:**
- Consumes: `WorkerRsContractTest`의 `checkJson`·`checkText`·`requestBody`, `WorkerRsCloseCasesTest`의 `Cases` 도우미 방식, 리플렉션(`ReflectionTestUtils.invokeMethod`) — 패키지 `com.hamonsoft.netismaker.workerdaemon.patch.`의 private·package-private 메서드(`PatchScanner.globToRegex`, `PatchManifestStore.key`, `PatchZipWriter.deletedText`)는 리플렉션으로 부른다. **Java 본 코드(main)는 바꾸지 않는다.**
- Produces (Rust가 읽는 파일 모양):
  - `patch-texts.json`: `{"fragments":[{"file":"<Java 파일>","text":"<문구>"}…]}` — `close-texts.json`과 같은 모양. 패치 관련 Java 문자열 리터럴 전부(`PatchBase`·`PatchDiff`·`PatchScanner`·`PatchBuilder`·`TaskCloser.requirePatchReady`·업로드 실패 머리). 시험이 각 조각이 그 Java 소스에 리터럴로 있는지 확인한다(`closeTextFragmentsAreCompleteJavaStringLiterals`와 같은 방식).
  - `patch-constants.json`: `{"ignoreDefault":["META-INF/MANIFEST.MF","META-INF/maven/**"],"uploadTimeoutSeconds":600,"keepManifests":20,"reasonTailUnits":1500,"detailUnits":300,"shaDepth":2,"branchDepth":50,"manifestsDir":"patch-manifests","workDir":"patch","envIgnore":"CLOSE_PATCH_IGNORE","envUploadTimeout":"CLOSE_PATCH_UPLOAD_TIMEOUT","zipInfoEntry":"PATCH-INFO.txt","zipDeletedEntry":"DELETED.txt","zipPatchPrefix":"patch/"}` — 값은 Java 상수·`ClosePatchWorkerProperties` 기본값에서 읽어 쓴다(손으로 적지 않는다).
  - `patch-calls.json`: 업로드(`PUT /worker/tasks/{id}/patch`, 쿼리 `workerId`·`fileCount`, 헤더 `X-Worker-API-Key`·`X-Artifact-Sha256`·`Content-Type: application/octet-stream`)와 조회(`GET /worker/tasks/{id}/patch`, 404 → 없음, 200 본문 → `PatchInfo`) — `artifact-upload.json`을 만든 `artifactUploadAndLookupCallsMatchWorkerHttpClient`와 같은 방식(가짜 서버로 `WorkerHttpClient`를 실제로 불러 기록).
  - 사례 파일은 `Cases` 형식(`{"cases":[{"name":…, "in":{…}, "out":…}]}`), 실패는 `out: {"error": "<Java 메시지>"}`.

- [ ] **Step 1: 계약 시험 작성.** 사례 목록(최소):
  - `patch-base.json`(`PatchBase.resolve`): 병합 커밋 빈 값, 부모 없음, 기록된 기준 = 첫 부모, 기록된 기준 ≠ 첫 부모(7자 줄임 두 개가 든 문구), 기록된 기준 = 병합 커밋(기록 없음으로 취급), 기록 없음 + 부모 1개(실패), 기록 없음 + 부모 2개(첫 부모), 7자 이하 sha의 줄임.
  - `patch-diff.json`(`PatchDiff.diff`): 추가·변경·삭제 섞임, 모양 불일치(문구), 변경 없음, **UTF-16 순서가 코드 포인트 순서와 갈리는 키**(`"a\uFF21"`과 `"a😀"`)가 든 결과 목록 순서.
  - `patch-glob.json`(`globToRegex` + `matcher(name).matches()`): 패턴마다 맞는·안 맞는 이름 — `**/x`, `a/**`, `*.jar`, `META-INF/maven/**`, 정규식 특수문자(`a+b(1).txt`), `\r`이 든 이름(`.*`가 Java에서 `\r`을 안 넘는지).
  - `patch-ignore.json`(`ClosePatchWorkerProperties` 생성자): `null`, `[]`, `["  "]`, `[" a/** ", ""]` → 해석 결과 목록.
  - `patch-manifest.json`: `PatchManifestStore.key` 입력(툴체인 `null` 포함 → `"null"`)과 결과, 저장 파일 이름(`<repoKey의 '/'→'+'>/<commit>-<key 앞 16>.json`) 사례.
  - `patch-info.json`: `PatchZipWriter.infoText`·`deletedText` 골든. 만든 시각 입력은 **세 가지**: 소수 초 0, 소수 초 끝이 0(`.120`), 소수 초 9자리. 시간대는 `+09:00` 고정. 빈 목록 절(`(없음)`), 한글 제목.
  - 진행 보고 세 파일: `CloseProgressRequest(…, MERGED, mergeSha, null, null, baseSha, null, null)`, `(…, PATCH_BUILT, …, null, false, 3)`, `(…, PATCH_BUILT, …, null, true, 0)`의 JSON.
- [ ] **Step 2: 갱신 실행** — `./gradlew test --tests '*WorkerRsPatchContractTest' --tests '*WorkerRsPatchCasesTest' --tests '*WorkerRsCloseContractTest' -Dcontract.update=true --no-daemon` → 파일 생성. 이어서 `-D…` 없이 같은 명령 → PASS.
- [ ] **Step 3: Rust 쪽이 깨지지 않는지** — `cd worker-rs && cargo test --locked --features test-bins` → PASS(새 파일은 아직 아무도 읽지 않는다). 단계 라벨: `WorkerRsCloseContractTest.STEP_LABELS`에 `부분 패치`가 없으면 이 작업에서 넣지 **않는다**(Task 10이 Rust 라벨과 함께 넣는다).
- [ ] **Step 4: 생성물에 금지 이름이 없는지** — 생성 파일을 훑어 실제 사이트 이름·경로가 없음을 확인.
- [ ] **Step 5: Commit** — `test(contract): 부분 패치 계약 — 문구·상수·진행 보고·순수 사례`

### Task 2: Java 계약 — zip 고정 입력과 읽기·스캔 기대값

**Files:**
- Create: `src/test/java/com/hamonsoft/netismaker/contract/PatchFixtureGenerator.java`, `WorkerRsPatchScanCasesTest.java`
- Create (이진, 커밋): `worker-rs/contract/patch-fixtures/*`
- Modify: `.gitattributes` — `worker-rs/contract/** text eol=lf` **아래 줄에** `worker-rs/contract/patch-fixtures/** binary` (없으면 zip이 줄끝 변환으로 깨진다)
- Generated: `worker-rs/contract/cases/zip-read.json`, `cases/patch-scan.json`

**Interfaces:**
- Consumes: `PatchTestZips`(`zipBytes(entries, time)`)·`PatchScannerTest.renameInZip` 방식.
- Produces:
  - **고정 입력은 생성기가 한 번 만들고 커밋한다.** `PatchFixtureGenerator`는 `-Dcontract.fixtures=true`일 때만 파일을 (다시) 쓰고, 평소(CI 포함)에는 아무것도 쓰지 않는다 — 압축 바이트·`ZipEntry.setTime`(기본 시간대)이 PC·JDK마다 달라 CI에서 다시 만들면 흔들리기 때문. 기대값 시험은 **커밋된 파일을 읽어** 기대값만 계산한다.
  - `zip-read.json` — 파일마다 두 방식으로 Java가 본 것: `central`(`new ZipFile(f).entries()` 순서대로 `{name, dir}` 목록, 또는 `{"error":"<예외 단순 이름>"}`), `stream`(`new ZipInputStream(new FileInputStream(f))`의 `getNextEntry` 순서대로 `{name, dir, sha256}` 목록 + 끝 `"end":"ok"|"error:<예외 단순 이름>"`, 오류 전까지 본 항목 포함).
  - `patch-scan.json` — 파일마다 `PatchScanner(ignoreDefault).scan` 결과 `{shape, hashes}` 또는 `{"error":"<메시지>", "kind":"patch|io|other"}`(PatchException → patch, IOException → io, 그 밖 → other), 그리고 꺼내기 사례(`extract(artifact, paths, dir)` → 꺼낸 파일 상대 경로와 sha256 목록 또는 오류).
- 고정 입력 목록(최소, 이름은 예시 — 지어낸 것만):
  - 단일: `single.war`(일반 파일 + `WEB-INF/lib/a.jar` 중첩), `single.jar`, `bundle.zip`(war 2개 + 일반 파일)
  - 중첩 jar: `nested-time-a.war`/`nested-time-b.war`(중첩 jar 항목 시각만 다름 → 같은 해시), `nested-diff-a.war`/`nested-diff-b.war`(항목 하나 다름), `nested-dup.war`(같은 이름 사본 2개 든 jar), `nested-prefixed.war`(앞에 스크립트 바이트 붙은 jar), `nested-empty.war`(빈 zip jar), `nested-notzip.war`(zip 아닌 `.jar`), `nested-allignored.war`(무시 패턴 항목만 든 jar), `nested-dd.war`(data descriptor 쓴 DEFLATED jar — JDK `ZipOutputStream` 기본), `nested-stored-dd.war`(STORED + data descriptor 플래그 — 손으로 바이트 조립), `nested-badcrc.war`(중첩 jar 항목 CRC 깨짐), `nested-badsize.war`(data descriptor 크기 깨짐)
  - 실패: `overlap.war`(같은 경로 두 번), `case.war`(대소문자만 다름), `dotdot.war`(`../x`), `abs.war`(`/x`·`C:x`), `dupwar.zip`(같은 이름 war 둘 — 다른 폴더), `x.tar.gz`, `x.txt`(지원 안 함), `notzip.jar`(바깥이 zip 아님)
  - 경계: `outer-prefixed.war`(바깥 war 앞에 바이트), `outer-empty.zip`, `name-euckr.war`(EUC-KR 이름, UTF-8 플래그 없음), `utf16-order.war`(`a\uFF21.txt`·`a😀.txt` — 해시 목록 순서), `zip64.war`(항목 수·크기 zip64 레코드 강제 — `ZipOutputStream`이 못 만들면 손으로 조립하거나 사례에서 빼고 보고서에 적는다)
- [ ] **Step 1: 생성기·기대값 시험 작성.** 손으로 조립하는 파일(STORED+DD, CRC·크기 깨짐, EUC-KR 이름)은 생성기 안의 작은 바이트 조립 함수로.
- [ ] **Step 2: 고정 입력 생성** — `./gradlew test --tests '*WorkerRsPatchScanCasesTest' -Dcontract.fixtures=true -Dcontract.update=true --no-daemon`. `git status`로 zip이 이진으로 잡히는지(`git diff --stat`에 `Bin`) 확인.
- [ ] **Step 3: 평소 실행** — 플래그 없이 같은 명령 → PASS, 고정 입력 파일 mtime·내용 그대로.
- [ ] **Step 4: 기대값 읽기** — `zip-read.json`·`patch-scan.json`에서 Java가 실제로 어떻게 했는지 보고서에 적는다: CRC 깨짐·크기 깨짐·STORED+DD·EUC-KR·바깥 앞 바이트·빈 zip 각각 오류인지·무슨 종류인지. (이 결과가 Task 3의 동작을 정한다.)
- [ ] **Step 5: Commit** — `test(contract): 부분 패치 zip 고정 입력과 읽기·스캔 기대값`

### Task 3: Rust zip 읽기 모듈

**Files:**
- Create: `worker-rs/src/zipread.rs`, `worker-rs/tests/zipread.rs`
- Modify: `worker-rs/src/lib.rs`(`pub mod zipread;`), `worker-rs/Cargo.toml`(`flate2` 직접 의존성, miniz_oxide 백엔드)

**Interfaces:**
- Consumes: `contract/cases/zip-read.json`, `contract/patch-fixtures/*`
- Produces:
  - `pub struct ZipError { pub kind: ZipErrorKind, pub message: String }`, `pub enum ZipErrorKind { NotZip, Malformed, Crc, Size, Unsupported, Io }`
  - `pub struct CentralEntry { pub name: String, pub is_dir: bool, /* 위치·크기·방법 등은 비공개 */ }`
  - `pub struct CentralZip<R: Read + Seek>` — `pub fn open(r: R) -> Result<Self, ZipError>`(Java `new ZipFile`), `pub fn entries(&self) -> &[CentralEntry]`(CEN 순서 그대로, 같은 이름 유지, zip64), `pub fn reader(&mut self, i: usize) -> Result<impl Read + '_, ZipError>`(Java `getInputStream`)
  - `pub struct StreamZip<R: Read>` — `pub fn new(r: R) -> Self`(Java `ZipInputStream`), `pub fn next_entry(&mut self) -> Result<Option<StreamEntry>, ZipError>`, `impl Read for StreamZip`(현재 항목 내용), `pub fn into_inner(self) -> R`
  - `pub struct StreamEntry { pub name: String, pub is_dir: bool }`
  - 이름은 UTF-8 엄격 해석(Java 기본 charset) — 실패는 Java 기대값의 종류대로.
- 알고리즘 메모(이것만 시험이 정하지 못한다): `StreamZip`은 되돌려 넣기 버퍼를 둔다. 로컬 헤더 서명이 아니면 `Ok(None)`(Java처럼 끝). DEFLATED 항목은 `flate2::Decompress`(raw deflate, zlib 머리 없음)에 버퍼째 넣고, 스트림 끝이 나면 **소비하지 않은 입력 바이트를 버퍼로 되돌린 뒤** data descriptor(플래그 비트 3)를 읽는다 — 서명 `0x08074b50`은 있을 수도 없을 수도 있고, 크기 필드 폭은 Java `ZipInputStream.readEnd`의 판정을 따른다. 항목이 끝나면 크기·압축 크기·CRC를 검사한다. STORED는 로컬 헤더의 크기만큼 읽는다. 정확한 판정·오류 조건은 JDK `java.util.zip.ZipInputStream`(`readLOC`·`readEnd`·`read`)과 `zip-read.json`이 이긴다. 큰 파일을 통째로 메모리에 올리지 않는다(`CentralZip`은 `Seek`, `StreamZip`은 스트림).

- [ ] **Step 1: 실패하는 시험** — `tests/zipread.rs::central_matches_java`·`stream_matches_java`: `zip-read.json`의 모든 고정 입력에 대해 `central`의 `{name, dir}` 목록 또는 오류 여부(종류 이름은 비교하지 않는다), `stream`의 `{name, dir, sha256}` 목록과 끝(`ok`/`error`)이 같다. 사례 수 하한 단언(파일 수 이상).
- [ ] **Step 2: 실행해 실패 확인** — `cargo test --locked --features test-bins --test zipread` → 컴파일 실패.
- [ ] **Step 3: 구현.** `Cargo.toml`에 flate2 추가 뒤 `cargo tree -e normal -i flate2`(miniz_oxide 백엔드), `cargo tree -e normal | grep "windows-sys v0.6"` → 없음, `git diff Cargo.lock`에 새 `[[package]]` 없음.
- [ ] **Step 4: 통과 확인** — 같은 명령 → PASS. 전체 `cargo test --locked --features test-bins` → PASS.
- [ ] **Step 5: Commit** — `feat(worker-rs): Java ZipFile·ZipInputStream과 같게 읽는 zip 모듈`

### Task 4: Rust 패치 순수 모듈 — Java 문자열·기준 커밋·비교·glob·스캔

**Files:**
- Create: `worker-rs/src/patch/mod.rs`, `javastr.rs`, `base.rs`, `diff.rs`, `glob.rs`, `scan.rs`; `worker-rs/tests/patch_cases.rs`, `worker-rs/tests/patch_scan.rs`
- Modify: `worker-rs/src/artifact.rs`(`cut_utf16`을 `patch::javastr::head_utf16`으로 옮긴 뒤 그것을 부르기만 — 동작 불변, `tests/artifact.rs` 무변경), `worker-rs/src/lib.rs`(`pub mod patch;`), `worker-rs/src/contract.rs`(`patch-texts.json`·`patch-constants.json` 내장: `pub fn patch_text(text: &str) -> &str`, `pub fn has_patch_text(text: &str) -> bool`, `pub fn patch_constants() -> &'static PatchConstants` — `close_text`와 같은 규칙: 없는 문구는 그대로 돌려준다)

**Interfaces:**
- Consumes: `zipread::{CentralZip, StreamZip}` (Task 3), `contract/cases/patch-{base,diff,glob,ignore}.json`, `cases/patch-scan.json`
- Produces:
  - `javastr`: `pub struct JavaString(pub String)` — `Ord`·`PartialOrd`를 UTF-16 단위 비교로(`Eq`·`Hash`는 문자열 그대로); `pub fn java_cmp(a: &str, b: &str) -> Ordering`; `pub fn head_utf16(s: &str, units: usize) -> String`(앞에서 자르기 — 지금 `artifact.rs`의 private `cut_utf16`을 여기로 옮겨 공용으로 쓰고 `artifact.rs`는 이것을 부른다; 쌍이 갈리는 서로게이트 처리도 그 함수 그대로), `pub fn tail_utf16(s: &str, units: usize) -> String`
  - `base::resolve(merge_sha: &str, recorded_base: Option<&str>, parents: &[String]) -> Result<String, String>` — Java `PatchBase.resolve`, 오류는 고정 문구
  - `diff::PatchTree { pub shape: String, pub hashes: BTreeMap<JavaString, String> }`, `diff::PatchDelta { pub added: Vec<String>, pub changed: Vec<String>, pub deleted: Vec<String> }` + `is_empty()`·`file_count()`, `diff::diff(before: &PatchTree, after: &PatchTree) -> Result<PatchDelta, String>`
  - `glob::Ignore` — `pub fn new(globs: &[String]) -> Ignore`(Java 생성자: null·빈칸 버림, strip), `pub fn is_ignored(&self, name: &str) -> bool`; 번역은 Java `globToRegex`를 따르되 Java 정규식 `.`이 `\n \r \u0085 \u2028 \u2029`를 안 넘는 것까지 같게(`regex` 크레이트의 `.`은 `\n`만 안 넘는다)
  - `glob::parse_ignore_env(raw: Option<&str>) -> Vec<String>` — Java `ClosePatchWorkerProperties` 해석(쉼표·strip·빈 값 버림·모두 비면 기본값)
  - `scan::Scanner` — `pub fn new(ignore: Ignore) -> Self`, `pub fn scan(&self, artifact: &Path) -> Result<PatchTree, ScanError>`, `pub fn extract(&self, artifact: &Path, paths: &[String], dest: &Path) -> Result<(), ScanError>`; `pub enum ScanError { Patch(String), Io(String) }` — Patch는 고정 문구(Java `PatchException`), Io는 Java에서 IOException·기타 예외였던 것(Task 9가 `부분 패치 실패: ` 머리를 붙인다). 바깥 산출물은 `CentralZip`, 묶음 안 war와 중첩 jar는 `StreamZip`(Java와 같은 구분). jar 해시의 줄 정렬은 `java_cmp`. 대소문자 겹침은 `to_lowercase`.
- [ ] **Step 1: 실패하는 시험** — `tests/patch_cases.rs`: `base_cases`, `diff_cases`, `glob_cases`, `ignore_env_cases`가 각 사례 파일을 돌려 `out`(또는 `error` 문구)과 바이트까지 같다. `tests/patch_scan.rs`: `scan_matches_java`(모든 고정 입력 — 성공이면 `shape`·`hashes` 순서까지 같고, 실패면 `kind=patch`는 문구 바이트까지, `io`/`other`는 Rust도 `ScanError::Io`인지만), `extract_matches_java`, `utf16_order_case`(utf16-order.war의 키 순서). 모든 패치 고정 문구가 `has_patch_text`로 계약에 있는지: `patch_literals_are_in_contract`(소스의 `patch_text("…")` 리터럴을 모아 대조 — `contract_texts.rs`의 종료 문구 방식).
- [ ] **Step 2: 실패 확인** — `cargo test --locked --features test-bins --test patch_cases --test patch_scan` → 컴파일 실패.
- [ ] **Step 3: 구현.**
- [ ] **Step 4: 통과 확인** — 같은 명령 → PASS, 전체 → PASS.
- [ ] **Step 5: Commit** — `feat(worker-rs): 부분 패치 순수 모듈 — 기준 커밋·비교·glob·스캔`

### Task 5: Rust 패치 순수 모듈 — 해시 목록 저장소·PATCH-INFO·zip 쓰기

**Files:**
- Create: `worker-rs/src/patch/manifest.rs`, `info.rs`, `zipwrite.rs`; `worker-rs/tests/patch_store.rs`; `worker-rs/tests/data/patch-manifest-rust.json`(Rust가 쓴 파일 골든); `src/test/java/com/hamonsoft/netismaker/workerdaemon/patch/PatchManifestCrossReadTest.java`(같은 패키지 — package-private `load` 사용)
- Generated by Java (Task 1 시험 확장 또는 이 작업의 Java 시험): `worker-rs/contract/patch-manifest-java.json`(Java `PatchManifestStore.save`가 쓴 파일 그대로)

**Interfaces:**
- Consumes: `diff::{PatchTree, PatchDelta}`, `javastr` (Task 4), `cases/patch-manifest.json`·`cases/patch-info.json`·`patch-constants.json`
- Produces:
  - `manifest::key(command: Option<&str>, toolchain: Option<&str>, artifact: Option<&str>, ignore: &[String]) -> String` — Java `key`(`None` → `"null"`). 인자는 **claim `closePatch`의 값 그대로**다 — `PrebuildSpec`으로 바꾼 뒤의 값(빈 문자열)을 넣으면 Java 키와 갈린다
  - `manifest::ManifestStore` — `pub fn new(dir: PathBuf, keep: usize) -> Self`, `pub fn load(&self, repo_key: &str, commit: &str, key: &str) -> Option<PatchTree>`(오류는 모두 `None`), `pub fn save(&self, repo_key: &str, commit: &str, key: &str, tree: &PatchTree)`(실패는 경고만, 저장 뒤 레포당 최근 `keep`개만 — mtime 기준), `pub fn file_name(repo_key, commit, key) -> PathBuf`(규칙 공개 — 시험용)
  - `info::PatchInfoDoc { task_id: i64, title: String, repo_alias: String, before: String, after: String, created_at: time::OffsetDateTime, command: String, delta: PatchDelta, source_changes: Vec<String> }`, `info::info_text(&PatchInfoDoc) -> String`, `info::deleted_text(&[String]) -> String`, `info::format_created_at(OffsetDateTime) -> String`(Java `ISO_OFFSET_DATE_TIME` — 초는 늘 쓰고, 소수 초는 0이면 생략·끝 0 제거), `info::now_seoul() -> OffsetDateTime`(고정 `+09:00`, 지역 시간대 조회를 쓰지 않는다)
  - `zipwrite::write(zip: &Path, patch_dir: &Path, doc: &PatchInfoDoc) -> io::Result<()>`(항목 `PATCH-INFO.txt`·`DELETED.txt`·`patch/<상대 경로, '/'>`; `zip` 2.x 쓰기 사용 가능), `zipwrite::count_patch_files(zip: &Path) -> io::Result<u64>`(Java `verifyFileCount`가 세는 것과 같은 기준)
- [ ] **Step 1: 실패하는 시험** — `tests/patch_store.rs`: `manifest_key_cases`, `manifest_file_name_cases`, `reads_java_manifest`(`contract/patch-manifest-java.json`을 Rust `load`가 읽어 Java가 저장한 모양·해시와 같다), `writes_rust_manifest_golden`(고정 `PatchTree`를 저장한 파일이 `tests/data/patch-manifest-rust.json`과 같다 — 골든은 이 시험이 처음 만들고 커밋), `prunes_to_keep`(21개 저장 → 20개, 가장 오래된 것 삭제), `load_rejects_bad_commit`, `info_text_cases`·`deleted_text_cases`(`patch-info.json` 골든과 바이트까지 — 소수 초 세 경우 포함), `zip_has_same_entries_and_contents`(쓴 zip을 `zipread::CentralZip`으로 읽어 항목 이름 집합·내용 확인, `count_patch_files`). Java `PatchManifestCrossReadTest.readsRustManifest`: `worker-rs/tests/data/patch-manifest-rust.json`을 임시 저장소 폴더 규칙 위치에 복사하고 `load`가 같은 모양·해시를 돌려준다.
- [ ] **Step 2: 실패 확인** — `cargo test … --test patch_store` → 실패.
- [ ] **Step 3: 구현** + Java 골든 생성(`-Dcontract.update=true`).
- [ ] **Step 4: 통과 확인** — Rust 전체 + `./gradlew test --tests '*PatchManifestCrossReadTest' --tests '*WorkerRsPatch*' --no-daemon` → PASS.
- [ ] **Step 5: Commit** — `feat(worker-rs): 부분 패치 해시 목록·PATCH-INFO·zip 쓰기`

### Task 6: git·worktree·미리 빌드 꺼내기·넓히기

**Files:**
- Modify: `worker-rs/src/repo.rs`, `worker-rs/src/worktree.rs`, `worker-rs/src/prebuild.rs` (함수 추가와 private 공용 함수 꺼내기만)
- Create: `worker-rs/tests/patch_git.rs`, `worker-rs/tests/prebuild_build_only.rs`
- 바꾸지 않는 파일(작업 끝 diff 0): `tests/prebuild.rs`, `tests/worktree.rs`, `tests/repo.rs`, `tests/remote_tip.rs`, `tests/deploy*.rs`, `tests/git_prefix.rs`, `tests/long_paths.rs`

**Interfaces:**
- Consumes: 기존 `GitCache::with_repo_lock`·`git`(private)·`authenticated_url`·`git_argv`·`is_full_sha`, `Worktrees::discard_kind`·`KIND_PREFIXES`, `prebuild::execute`(private)·`delivery_files`·`resolve_artifact`
- Produces:
  - `GitCache::fetch_patch_commits(&self, r: &RepoRef, base_branch: &str, after_sha: &str) -> Result<PathBuf, String>` — Java `GitRepoCache.fetchPatchCommits`(깊이 `shaDepth` 2 → 실패·없음이면 `+refs/heads/<base>:refs/netis-refs/<base>` 깊이 `branchDepth` 50, `refs/remotes/origin/*`·HEAD 안 건드림, 레포 락 안, 무프롬프트·`core.longpaths` 접두는 기존 조립 함수로). 문구 `병합 커밋 정보가 올바르지 않습니다`·`기준 브랜치 정보가 없습니다`·`병합 커밋을 받지 못했습니다`는 `patch_text`로.
  - `GitCache::parents(&self, dir: &Path, sha: &str) -> Result<Vec<String>, String>` — Java `GitOpsService.parents`
  - `GitCache::diff_name_status(&self, dir: &Path, before: &str, after: &str) -> Result<Vec<String>, String>`
  - `worktree::PatchKind { Before, After }`(접두 `patch-before-`·`patch-after-` — `KIND_PREFIXES`의 값을 쓴다), `Worktrees::patch_dir(&self, local_key: &str, kind: PatchKind, task_id: i64) -> PathBuf`, `Worktrees::create_at_commit(&self, cache: &GitCache, repo_dir: &Path, local_key: &str, kind: PatchKind, task_id: i64, sha: &str) -> Result<PathBuf, String>` — Java `WorktreeService.createAtCommit`(전체 sha 아니면 `커밋 정보가 올바르지 않습니다`, 폴더가 있으면 경고 뒤 강제 제거, `worktree add --force --detach <dir> <sha>`), `Worktrees::discard_patch(&self, cache: &GitCache, repo_dir: &Path, local_key: &str, kind: PatchKind, task_id: i64)`(기존 `discard_kind` 위임)
  - `prebuild::build_only(spec: &PrebuildSpec, worktree: &Path, toolchains: &BTreeMap<String, Toolchain>, timeout: Duration, parent_env: &[(String, String)], mask: &dyn Fn(&str) -> String, sink: &mut dyn FnMut(&str)) -> Result<PathBuf, PrebuildError>` — Java `DeployPrebuilder.buildOnly`(`.netis-artifact/` 바로 아래 일반 파일 하나가 먼저, 2개 이상이면 기존 납품 오류 문구, 없거나 폴더 없음이면 `resolve_artifact`, 스테이징 없음, resolve 오류는 꼬리 붙여 다시). `run_masked`의 동작은 바꾸지 않는다.
- [ ] **Step 1: 실패하는 시험** — `tests/patch_git.rs`(로컬 bare 원격 + `common::git` 도우미): `fetch_by_sha_without_touching_origin_refs`(받은 뒤 `refs/remotes/origin/*`·HEAD 그대로), `fetch_falls_back_to_branch_depth`(sha fetch가 거부되는 원격 — `uploadpack.allowReachableSHA1InWant=false` 등으로 — 에서 기준 브랜치로 받음), `missing_commit_fails_with_fixed_text`, `rejects_short_sha_and_blank_branch`, `parents_of_merge_commit`(부모 2개 순서), `diff_name_status_lines`, `create_at_commit_detached`, `create_at_commit_replaces_leftover_dir`, `discard_patch_removes_dir`. `tests/prebuild_build_only.rs`: `delivery_file_wins`, `two_delivery_files_fail`, `falls_back_to_catalog_artifact`, `no_staging_dir_created`, `missing_toolchain_text`(`미리 빌드 도구 '…'가 이 워커에 설정되지 않음`).
- [ ] **Step 2: 실패 확인.**
- [ ] **Step 3: 구현** — 기존 함수 본문에서 공용 부분을 private 함수로 꺼낼 때 기존 공개 함수의 동작·로그 문구는 그대로.
- [ ] **Step 4: 통과·불변 확인** — 전체 `cargo test --locked --features test-bins` → PASS. `git diff --stat <BASE> -- worker-rs/tests/prebuild.rs worker-rs/tests/worktree.rs worker-rs/tests/repo.rs worker-rs/tests/remote_tip.rs worker-rs/tests/git_prefix.rs worker-rs/tests/long_paths.rs 'worker-rs/tests/deploy*.rs'` → 빈 출력. `tests/git_prefix.rs`(맨 `"git"` 금지)가 새 코드도 통과.
- [ ] **Step 5: Commit** — `feat(worker-rs): 패치용 git 받기·부모·diff, 커밋 지정 worktree, build_only`

### Task 7: DTO·API·설정

**Files:**
- Modify: `worker-rs/src/dto.rs`, `worker-rs/src/api.rs`, `worker-rs/src/config.rs`
- Create: `worker-rs/tests/patch_api.rs`
- 허용된 기존 시험 변경: `CloseConfig`를 구조체 리터럴로 만드는 세 곳(`tests/artifact.rs`의 `cfg`, `tests/close.rs` 약 253행, `tests/close_contract.rs` 약 353행)에 새 칸 한 줄씩(`patch: ClosePatchConfig::default()`). `TaskClaim.close_patch` 타입 변경으로 컴파일이 깨지는 곳의 최소 수정(값 비교는 그대로).

**Interfaces:**
- Consumes: `patch-calls.json`, `close-progress-merged-base.json`·`close-progress-patch-*.json`, `claim-close-patch.json`, `patch-constants.json`, `glob::parse_ignore_env` (Task 4)
- Produces:
  - `dto::ClosePatchSpec { pub command: Option<String>, pub toolchain: Option<String>, pub artifact: Option<String>, pub base_sha: Option<String> }`(camelCase, 모르는 칸 무시) — `TaskClaim.close_patch: Option<ClosePatchSpec>`(Debug는 지금처럼 있음/없음만)
  - `dto::PatchInfo { pub name: String, pub size_bytes: i64, pub sha256: String, pub file_count: i64 }`
  - `CloseProgressRequest`에 `base_sha: Option<String>`, `patch_empty: Option<bool>`, `patch_file_count: Option<u64>`(모두 None이면 직렬화 생략 — 기존 세 보고 바디 불변). 새 생성자 `merged_with_base(worker_id, merge_sha, base_sha: Option<String>)`, `patch_built(worker_id, empty: bool, file_count: u64)`. 기존 `merged`·`step`·`note_written`은 그대로(문서 주석의 "패치 칸은 보내지 않는다"만 고친다).
  - `ApiClient::current_patch(&self, task_id: i64) -> Result<Option<PatchInfo>, ApiError>`(404 → None), `ApiClient::put_patch(&self, task_id: i64, file_count: u64, sha256: &str, body: &mut dyn Read, timeout: Duration) -> Result<(), ApiError>`(`put_artifact`와 같은 구성)
  - `config::ClosePatchConfig { pub ignore: Vec<String>, pub upload_timeout: Duration, pub keep_manifests: usize }` + `Default`(계약 상수), `CloseConfig.patch: ClosePatchConfig` — env `CLOSE_PATCH_IGNORE`(`parse_ignore_env`), `CLOSE_PATCH_UPLOAD_TIMEOUT`(`DEPLOY_PREBUILD_TIMEOUT`과 같은 기간 해석기), `CloseConfig`의 손으로 쓴 Debug에 두 값 표시
- [ ] **Step 1: 실패하는 시험** — `tests/patch_api.rs`(기존 `common::http::FakeServer`): `upload_request_matches_contract`(메서드·경로·쿼리·헤더·원시 본문이 `patch-calls.json`과 같다), `lookup_404_is_none`, `lookup_parses_patch_info`, `progress_bodies_match_contract`(세 새 파일과 바이트 동일), `old_progress_bodies_unchanged`(기존 세 파일), `claim_close_patch_parses_spec`(`baseSha` 포함), `config_defaults_match_contract`, `config_ignore_env_cases`, `config_upload_timeout_env`.
- [ ] **Step 2: 실패 확인.**
- [ ] **Step 3: 구현.**
- [ ] **Step 4: 통과 확인** — 전체 → PASS.
- [ ] **Step 5: Commit** — `feat(worker-rs): 부분 패치 DTO·업로드/조회 API·설정`

### Task 8: 실제 산출물 비교 도구

**Files:**
- Create: `worker-rs/src/bin/patch_check.rs`
- Modify: `worker-rs/Cargo.toml`(`[[bin]] name = "netis-patch-check"`, 기능 제한 없음 — Java 워커를 내린 뒤에도 운영자가 켜기 전 확인에 쓴다), `src/test/java/com/hamonsoft/netismaker/workerdaemon/patch/PatchRealArtifactCheck.java`(선택 env `PATCH_CHECK_DUMP=<폴더>`가 있으면 A·B의 `PatchTree`를 해시 목록 저장 모양 `{"shape":…,"hashes":{…}}` JSON으로 `a.json`·`b.json`에 쓰고, 비교 결과를 `delta.json`에 쓴다 — 없으면 지금과 같은 동작)
- Create: `worker-rs/tests/patch_check_bin.rs`

**Interfaces:**
- Consumes: `scan::Scanner`, `glob::Ignore`·`parse_ignore_env`, `diff::diff` (Task 4)
- Produces: `netis-patch-check <A> <B> [--ignore g1,g2] [--out <폴더>]` — 표준 출력에 사람용 요약(모양·추가·변경·삭제 수와 목록), `--out`이면 `a.json`·`b.json`·`delta.json`을 Java 덤프와 같은 모양으로. 종료 코드: 차이 0 = 0, 차이 있음 = 1, 오류 = 2. 무시 패턴 기본은 계약 기본값.
- [ ] **Step 1: 실패하는 시험** — `tests/patch_check_bin.rs`: 고정 입력 두 개(`nested-diff-a/b.war`)로 실행 → 종료 코드 1, `delta.json`이 `patch-scan.json`에서 계산한 Java 비교와 같다; 같은 파일 두 번 → 0; 없는 파일 → 2.
- [ ] **Step 2: 실패 확인** → **Step 3: 구현** → **Step 4: 통과 확인**(Rust 전체 + `./gradlew compileTestJava --no-daemon`).
- [ ] **Step 5: Commit** — `feat(worker-rs): 부분 패치 실제 산출물 비교 도구`

### Task 9: 패치 단계 조립 (`patch::build`)

**Files:**
- Create: `worker-rs/src/patch/build.rs`, `worker-rs/tests/patch_build.rs`
- Modify: `worker-rs/src/patch/mod.rs`

**Interfaces:**
- Consumes: Task 3–7 전부. `ApiClient::{current_patch, put_patch}`, `GitCache::{fetch_patch_commits, parents, diff_name_status}`, `Worktrees::{create_at_commit, discard_patch}`, `prebuild::build_only`, `ManifestStore`, `Scanner`, `zipwrite`, `info`, `artifact::{sha256_hex, upload_failure}`
- Produces:
  - `patch::build::Outcome { pub empty: bool, pub file_count: u64 }`
  - `patch::build::PatchDeps<'a>` — 패치에 필요한 것만 빌려 오는 묶음(필드 구성은 구현자 몫: api·cache·worktrees·툴체인·미리 빌드 상한·부모 env·종료 작업 폴더 루트·해시 목록 저장소·무시 패턴·업로드 상한)
  - `patch::build::build(deps: &PatchDeps, task: &TaskClaim, merge_sha: Option<&str>) -> Result<Outcome, String>` — Java `PatchBuilder.build`와 같은 순서·문구. 반환 `Err`는 이미 가린(마스크) 최종 사유: 고정 문구는 그대로, IO·기타는 `부분 패치 실패: <가린 detail, 앞 300 UTF-16 단위>`, 빌드 실패는 `패치 빌드 실패(전|후): <가린 메시지>` + 꼬리가 있으면 `\n<꼬리, 1500단위 넘으면 "…"+뒤 1500>`, 업로드 실패는 `부분 패치: 업로드 실패 — <upload_failure>`. 작업 폴더 `close/task-{id}/patch`·두 worktree는 성공·실패 모두 정리, 부모 `close/task-{id}`는 비었을 때만 지운다.
- [ ] **Step 1: 실패하는 시험** — `tests/patch_build.rs`: 로컬 bare 원격(기준 브랜치 + 병합 커밋), 가짜 API(`FakeServer`), 빌드 명령은 시험 전용 작은 명령(시험이 만든 스크립트가 커밋 내용으로 `target/app.war`를 만든다 — 기존 `tests/prebuild.rs`가 쓰는 방식을 참고하되 그 파일은 고치지 않는다). 시험:
  - `changed_build_uploads_zip` — 업로드 바디의 zip 항목 집합·내용, `X-Artifact-Sha256`, `fileCount`, `Outcome{empty:false, file_count}`, 정리됨
  - `no_change_reports_empty_without_upload`
  - `existing_patch_is_reused`(조회가 PatchInfo → 빌드·업로드 없이 `Outcome{false, 그 수}`)
  - `lookup_failure_text`(조회 500 → `부분 패치: 보관 여부 조회 실패 — …`)
  - `blank_merge_sha_fails_with_base_text`
  - `base_mismatch_fails_before_build`(기록된 기준 ≠ 첫 부모 → 빌드 명령 실행 0회)
  - `manifest_reuse_skips_before_build`(같은 레포 두 번째 종료: 첫 종료의 병합 커밋이 둘째의 "전" → "전" 빌드 0회)
  - `retry_of_same_task_rebuilds_both`(같은 병합 커밋으로 두 번 → 두 번째도 전·후 빌드 — 재사용 안 함)
  - `build_failure_reason_has_masked_tail`(빌드 출력에 토큰 모양 문자열 → 가려짐, 1500단위 넘는 출력 → `…` + 뒤 1500)
  - `upload_rejected_reports_failure`(413 → `부분 패치: 업로드 실패 — 서버 응답 413: …`) — Review Focus 5
  - `retry_with_leftover_worktrees_builds`(두 worktree 폴더를 미리 만들어 둠) — Review Focus 3
  - `file_count_mismatch_is_refused` — `build.rs`의 공개 순수 함수 `check_file_count(expected: u64, actual: u64) -> Result<(), String>`을 직접 불러 문구 `패치 파일 수가 맞지 않습니다: 기대 N, 실제 M` 확인(`build`는 `count_patch_files` 결과를 이 함수에 넣는다)
  - `source_changes_failure_is_empty_list`
  - `cleans_up_on_failure`(실패 뒤 작업 폴더·worktree 없음)
- [ ] **Step 2: 실패 확인** → **Step 3: 구현** → **Step 4: 통과 확인**(전체 PASS).
- [ ] **Step 5: Commit** — `feat(worker-rs): 부분 패치 단계 조립`

### Task 10: 종료 흐름 연결·supports·문서

**Files:**
- Modify: `worker-rs/src/close.rs`, `worker-rs/src/runner.rs`, `worker-rs/src/contract.rs`(단계 라벨에 `부분 패치`가 필요하면), `src/test/java/.../contract/WorkerRsCloseContractTest.java`(`STEP_LABELS`에 `부분 패치` — 필요할 때만), `CLAUDE.md`, `docs/rust-pilot/README.md`
- Create: `worker-rs/tests/close_patch.rs`, `worker-rs/tests/patch_texts.rs`
- 허용된 기존 시험 변경(이것만):
  - `tests/close.rs`의 부분 패치 거절 시험 블록(약 690–716행): 거절이 사라지므로 **뒤집는다** — 브랜치 유지 claim에 패치 지시가 있으면 패치를 무시하고 지금의 브랜치 유지 종료와 같게 끝난다; 볼트 확인이 병합 전 패치 확인보다 먼저다; `MERGED,PATCH_BUILT` 완료 claim은 그대로 종료된다.
  - `tests/close_runner.rs`의 supports 단언(약 151·161–187·283·624행): `CLOSE`만 → `closeKeepBranch,closePatch`, `DEPLOY,CLOSE` → `closeKeepBranch,deployOverrides,closePatch`(Java `WorkerHttpClient.SUPPORTS`의 상대 순서), claim URL 문자열 두 곳. "closePatch를 보내지 않는다" 단언은 삭제.
  - `tests/close_contract.rs`의 closePatch 언급(약 56·146행): 거절 문구 대신 새 동작.
  - `tests/contract_texts.rs`: 종료 문구의 "Rust가 내지 않는 문구" 목록에 `부분 패치: 워커에 패치 빌더가 없습니다`(Java: 패치 빌더 빈이 없을 수 있음, Rust 워커는 늘 있음)를 더할 필요가 있으면 여기에(그 문구가 `close-texts.json`에 들어가 있다면).

**Interfaces:**
- Consumes: `patch::build::{build, Outcome, PatchDeps}` (Task 9), `CloseProgressRequest::{merged_with_base, patch_built}` (Task 7), `GitCache::remote_branch_tip`(기존), `CloseConfig.patch`
- Produces:
  - `close.rs`: Java `TaskCloser.process`와 같은 순서 — `patch_pending = !keep && task.close_patch.is_some() && !done(PatchBuilt)`; 볼트 확인 → (`patch_pending` && !MERGED) `require_patch_ready`(문구: `부분 패치는 rebase 병합을 지원하지 않습니다`(GitLab이 아니고 병합 방식이 rebase일 때), `부분 패치 빌드 명령이 비어 있습니다`, `부분 패치 빌드 도구가 워커에 설정되지 않았습니다: <이름>` — 빈 툴체인 이름은 통과) → 브랜치 유지 확인 → 병합 전 `remote_branch_tip`(못 읽으면 None) → 병합 → 끝 = 병합 커밋이면 None → `merged_with_base` 보고 → `patch_pending`이면 단계 `부분 패치`(`build` — `Err`는 그대로 종료실패 사유) → `patch_built` 보고 → 배포 중지…(기존 그대로). `PATCH_REFUSED`와 그 검사 삭제. 재시도에서 MERGED가 이미 끝났으면 병합 커밋은 `closeContext.mergeCommitSha`, 기준은 claim `closePatch.baseSha`(Java와 같다).
  - `runner.rs`: `pub const PATCH_SUPPORTS: &str = "closePatch";` — `supports_for`는 CLOSE면 `closeKeepBranch`, DEPLOY면 `deployOverrides`, 그리고 CLOSE면 마지막에 `closePatch`. 주석 "never closePatch" 정리.
  - `tests/patch_texts.rs::patch_texts_match_the_contract_both_ways` — `patch-texts.json`의 모든 문구가 Rust 소스의 `patch_text("…")`·`close_text("…")` 리터럴로 쓰이고, 반대도 성립(Rust가 내지 않는 문구는 사유와 함께 예외 목록에).
- [ ] **Step 1: 실패하는 시험** — `tests/close_patch.rs`(기존 `tests/close.rs`의 가짜 환경 방식을 새 파일에서 재사용 — 공용 도우미가 `tests/close.rs` 안에만 있으면 `tests/common/`으로 옮기지 말고 새 파일에 필요한 만큼 둔다):
  - `patch_close_full_order`(진행 보고 순서 MERGED(`baseSha` 있음) → PATCH_BUILT → UNDEPLOYED → … → BRANCH_DELETED, 결과 CLOSED)
  - `base_sha_dropped_when_equal_to_merge`(병합은 됐고 MERGED 보고 전 끊긴 재시도 흉내)
  - `rebase_on_github_refused_before_merge`, `blank_command_refused`, `missing_toolchain_refused`(병합 호출 0회, 배포 중지 0회)
  - `merged_retry_skips_ready_check_and_builds`(`MERGED` 완료 claim — 병합 커밋은 closeContext, 기준은 claim)
  - `merged_retry_without_toolchain_fails_at_build` — Review Focus 4
  - `patch_failure_is_close_failed_with_reason`(빌드 실패 → 종료실패, PATCH_BUILT 보고 없음, 배포 중지 없음)
  - `keep_branch_ignores_patch_order`
  - `non_patch_close_unchanged`(기존 골든 claim으로 진행 보고 바디가 바이트까지 예전과 같음 — `baseSha` 키 없음)
- [ ] **Step 2: 실패 확인** → **Step 3: 구현**(close.rs·runner.rs, 위 허용 목록의 기존 시험 수정).
- [ ] **Step 4: 통과 확인** — `cargo test --locked --features test-bins` 전체 PASS, `cargo clippy --locked --features test-bins --all-targets -- -D warnings`(CI가 돌리면), Java `./gradlew test --tests '*WorkerRs*' --no-daemon` PASS. 배포 시험 파일 diff 0 재확인.
- [ ] **Step 5: 문서** — `CLAUDE.md` "다중 워커 운영"의 "Rust 워커는 `closePatch`를 `supports`에 보내지 않는다 … 먼저 종료를 Java로 되돌린다" 문장을 "Rust 워커도 `closePatch`를 알린다 — 켜는 순서는 `docs/rust-pilot/README.md`"로, "Java 종료 코드를 바꾸는 PR은 …" 목록에 `workerdaemon/patch/*`·`DeployPrebuilder.buildOnly`·`GitRepoCache.fetchPatchCommits`·`WorktreeService.createAtCommit` 추가, 종료 계약 갱신 명령에 `--tests '*WorkerRsPatch*'` 추가. `docs/rust-pilot/README.md` 종료 절에 같은 내용 + 켜는 순서(스펙 §8: Rust 워커 재기동·claim URL 확인 → 켤 레포마다 `netis-patch-check`로 같은 커밋 두 번 빌드 차이 0 → `CLOSE_PATCH_ENABLED=true` + API 재기동 → 첫 종료 지켜보기 → 되돌리기).
- [ ] **Step 6: Commit** — `feat(worker-rs): 종료에 부분 패치 연결, supports에 closePatch`

### Task 11: 카탈로그 화면 — 전역 스위치 꺼짐 안내

**Files:**
- Modify: API — `controller/RepoCatalogController.java`에 관리자 전용 `GET /api/admin/repo-catalog/close-patch-switch` → `{"enabled": <ClosePatchProperties.enabled()>}`; `frontend/pages/admin/repo-catalog.vue`(`부분 패치 만들기` 체크 옆·목록의 `부분 패치` 칩 옆), `frontend/scripts/hydration-smoke.mjs`(새 API 목)
- Create/Modify tests: 컨트롤러 시험(관리자 200·일반 사용자 403·값 반영), 프론트 vitest(꺼져 있으면 안내 문구가 보이고 켜져 있으면 없음 — 기존 `repo-catalog` spec이 있으면 거기에)

**Interfaces:**
- Consumes: `service/ClosePatchProperties.enabled()`
- Produces: 화면 문구(정확히): `전역 스위치(CLOSE_PATCH_ENABLED)가 꺼져 있어 지금은 효과가 없습니다` — 체크가 켜졌거나 목록 행이 `patchEnabled`일 때만, 조회 실패면 안내를 그리지 않는다(잘못된 경고보다 없음).
- [ ] **Step 1: 실패하는 시험** → **Step 2: 실패 확인** → **Step 3: 구현** → **Step 4: 통과 확인**(`./gradlew test --tests '*RepoCatalogController*' --no-daemon`, `cd frontend && npx vitest run <spec>`; 하이드레이션 스모크는 이 PC에서 돌릴 수 있으면 `npm run build && npm run test:hydration`, 못 돌리면 보고서에 적는다).
- [ ] **Step 5: Commit** — `feat: 카탈로그 부분 패치 — 전역 스위치 꺼짐 안내`

### Task 12: 실제 산출물 대조·격리 끝-끝 (메인 세션, 사용자 승인 뒤)

서브에이전트에 맡기지 않는다. 단계마다 시작 전에 사용자 승인을 받는다(공개 저장소 규칙 — 결과 기록에 레포·사이트 이름을 남기지 않는다).

- [ ] **Step 1 (승인 필요): 실제 산출물 대조(스펙 §7.2)** — 부분 패치가 체크된 레포 중 하나를 골라 두 커밋을 임시 폴더에 꺼내 빌드(라이브 레포 캐시·`~/.m2`·툴체인 읽기만). ① 같은 두 산출물에 Java(`PATCH_CHECK_A/B` + `PATCH_CHECK_DUMP`)와 `netis-patch-check --out`을 돌려 `a.json`·`b.json`·`delta.json`이 같은지 ② 같은 커밋 두 번 빌드 → 차이 0. 결과(숫자만)를 원장에.
- [ ] **Step 2 (승인 필요): 격리 끝-끝(스펙 §7.3)** — 종료 이식 Task 14의 격리 조건 그대로(임시 PostgreSQL·API·홈·`REPOS_DIR`·`WORKTREE_ROOT`, 큰 작업 번호, `CLOSE_TEST_ONLY_PROJECT`, 공개 접근·DNS 끔, 다른 워커 키). 시험용 GitLab 프로젝트(재사용 또는 새로 — 사용자 결정)에 작은 war 빌드와 MR을 두고 5가지 경우: 변경 있음(zip 내려받아 확인)·변경 없음·빌드 실패 → `패치 없이 마무리`·연속 종료("전" 빌드 생략)·일반 종료 불변.
- [ ] **Step 3:** 결과를 PR 본문 초안에 적고, 정리(임시 폴더·컨테이너·DB)를 확인한다. 푸시·PR은 별도 승인.

---

## 실행 메모

- 작업 순서는 번호대로. Task 8과 11은 Task 7 뒤 어느 때나 가능하지만 한 번에 한 구현자만 돈다.
- 각 작업 끝의 커밋 전에 Rust 전체 시험과(Java를 바꾼 작업은) 해당 Java 시험을 돌린다. 생성물은 Java 시험이 만든 그대로 커밋하고 손으로 고치지 않는다.
- 작업 끝마다 `graphify update .`(AST만, 비용 없음).
