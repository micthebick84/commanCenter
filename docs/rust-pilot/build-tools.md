# Rust 시범 — 이 PC의 빌드 도구 (2026-11-30)

## 왜 필요한가

이 PC의 Rust는 `x86_64-pc-windows-gnu` 툴체인이고 C 컴파일러를 따로 설치하지 않았다. 툴체인 안에 링커와 `dlltool.exe`는 들어 있지만(`lib\rustlib\x86_64-pc-windows-gnu\bin\self-contained\`), `dlltool`이 내부에서 부르는 **어셈블러 `as.exe`가 없다**. 그래서 `raw-dylib` 방식으로 Windows API를 가져오는 크레이트(`windows-sys` 0.61 이상, `windows-link`)가 빌드되지 않았다:

```
error: error calling dlltool 'dlltool.exe': program not found
```

툴체인의 `self-contained` 폴더를 PATH에 넣으면 `dlltool`은 찾지만 `as`를 못 찾아 `CreateProcess`에서 실패하고, 그 폴더의 `gcc`가 보이면서 링크 방식까지 바뀌어 다른 크레이트의 링크가 깨진다. `-C dlltool=<경로>`로 경로만 줘도 같은 `CreateProcess` 실패다.

A 단계(`worker-rs`)는 이 문제를 버전 고정(`native-tls`·`schannel`·`zip`)으로 피했다. B 단계(`usage-rs`)의 비동기 스택은 고정이 7개까지 늘어(tokio·mio·socket2·home·parking_lot·parking_lot_core·chrono) 도구를 설치하기로 했다(사용자 결정 2026-11-30).

## 설치한 것

| 항목 | 값 |
|---|---|
| 출처 | GitHub `brechtsanders/winlibs_mingw` 릴리스 `16.2.0posix-14.0.0-msvcrt-r2`(2026-09-29) |
| 파일 | `winlibs-x86_64-posix-seh-gcc-16.2.0-mingw-w64msvcrt-14.0.0-r2.zip`(274,281,827바이트) |
| SHA-256 | `1b90ec73c96e6905a913746b56fb6b20122422787029810d3afc6a3b440f2322`(GitHub 표기와 대조함) |
| 꺼낸 것(7개) | `mingw64/bin/`의 `as.exe`, `dlltool.exe`와 그 둘이 필요로 하는 `libintl-8.dll`, `libiconv-2.dll`, `libwinpthread-1.dll`, `libzstd.dll`, `zlib1.dll` |
| 둔 곳 | `%USERPROFILE%\netis-maker\tools\binutils-2.47-winlibs-r2\` |
| 버전 | GNU Binutils 2.47 |

**일부러 넣지 않은 것**: `gcc`, `ld`. 이 폴더에 `gcc`가 있으면 rustc가 툴체인 내장 링크 대신 그것을 쓰려 한다.

압축 파일 전체는 설치하지 않았고 확인 뒤 지웠다. 전역 PATH·시스템 설정은 바꾸지 않았다.

## 쓰는 법 — 빌드 때만 보이게

`cargo`를 부르는 그 명령에서만 PATH 앞에 도구 폴더를 둔다.

```bash
# Git Bash
export PATH="$HOME/.cargo/bin:$USERPROFILE/netis-maker/tools/binutils-2.47-winlibs-r2:$PATH"
cargo build --release --locked
```

```powershell
# PowerShell (기동 스크립트가 빌드할 때)
$env:PATH = "$env:USERPROFILE\netis-maker\tools\binutils-2.47-winlibs-r2;$env:PATH"
```

확인(2026-11-30): 고정 없이 최신으로 풀린 axum 0.8·tokio 1.54·sqlx 0.8(postgres)·jsonwebtoken 10(`rust_crypto`)·chrono 0.4.45(`windows-sys` 0.61.2, `windows-link` 0.2.1 포함)가 `cargo build --release`로 빌드되고 실행됐다. 링크는 툴체인 내장 방식 그대로다.

## 다른 PC·CI

- GitHub 러너(Windows·Ubuntu)에는 binutils가 이미 있어 이 설정이 필요 없다.
- 이 폴더가 없는 Windows PC에서 `usage-rs`를 빌드하면 위 오류가 난다. 같은 7개 파일을 같은 위치에 두거나, MinGW binutils를 설치해 `as.exe`·`dlltool.exe`가 보이게 한다(`gcc`가 함께 보이면 링크 방식이 달라질 수 있다).

## 도구를 쓸 수 없을 때의 물러남

아래 고정 조합은 도구 없이 빌드·실행이 확인됐다(같은 날): `tokio 1.47.1`, `mio 1.0.4`, `socket2 0.6.0`, `home 0.5.9`, `parking_lot 0.12.3`, `parking_lot_core 0.9.10`, `chrono 0.4.39`.

## 남은 일

`worker-rs`의 고정 3개(`native-tls`·`schannel`·`zip`)는 이 도구로 풀 수 있을 것으로 보이지만 확인하지 않았다(별도 작업).
