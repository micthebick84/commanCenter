# symphony-record

Claude Code로 직접 한 작업을 심포니 작업 탭에 카드로 남기는 플러그인입니다. 훅이 저절로 기록하고, 끊긴 동안의 것은 PC에 두었다가 다시 보냅니다. 레포 카탈로그에 있는 레포의 작업만 카드가 됩니다.

필요한 것: Node 18 이상(`node -v`), git, 심포니 관리자 계정(토큰 발급은 관리자만 됩니다), 서버에서 기록 기능이 켜져 있을 것.

## 설치

아래 `symphony.example.com`은 심포니 주소로, `<소유자>/<저장소>`는 이 플러그인이 든 저장소로 바꿉니다.

1. 마켓플레이스를 등록합니다.

   ```
   claude plugin marketplace add <소유자>/<저장소>
   ```

2. **사용자 범위로** 설치합니다.

   ```
   claude plugin install symphony-record@symphony --scope user
   ```

3. 주소와 토큰을 넣습니다. 아래 명령의 `https://symphony.example.com`을 **먼저 심포니 주소로 바꿉니다**. 주소는 https여야 합니다. 순서가 중요합니다. 명령을 먼저 붙여 넣고, 토큰은 그 뒤에 복사합니다.

   1. PowerShell에 아래 한 줄을 붙여 넣고 Enter를 누릅니다. 명령이 입력을 기다립니다.

      ```powershell
      $null = Read-Host '관리 화면에서 토큰을 복사한 뒤 Enter'; $t = "$(Get-Clipboard)".Trim(); if ($t -clike 'swr_*') { @{ server_url = 'https://symphony.example.com'; token = $t } | ConvertTo-Json -Compress | claude plugin configure symphony-record@symphony --values-stdin } else { '클립보드에 토큰(swr_)이 없어 저장하지 않았습니다' }
      ```

   2. 심포니의 **관리 > 기록 연결**에서 `발급`을 눌러 이 PC의 토큰을 만들고 `복사`합니다. **PC마다 다른 이름**을 씁니다. 같은 계정에서 같은 이름으로 다시 발급하면 앞의 토큰은 못 씁니다.
   3. PowerShell로 돌아와 Enter를 누릅니다.

   bash나 zsh에서는 아래 한 줄을 붙여 넣고, `token:`이 나오면 복사한 토큰을 붙여 넣은 뒤 Enter를 누릅니다. 붙여 넣은 토큰은 화면에 보이지 않습니다.

   ```sh
   printf 'token: '; read -rs t; echo; t=${t%$'\r'}; case $t in swr_*) printf '{"server_url":"%s","token":"%s"}' 'https://symphony.example.com' "$t" | claude plugin configure symphony-record@symphony --values-stdin ;; *) echo 'swr_ 토큰이 아니어서 저장하지 않았습니다' ;; esac; unset t
   ```

   토큰을 글로 치거나 `--config`로 넘기지 않습니다(셸 기록과 프로세스 목록에 남습니다). `claude plugin configure symphony-record@symphony`를 값 없이 실행하면 칸마다 넣었는지(`set`/`unset`)만 보입니다.

4. Claude Code를 새로 열고 `/symphony-record:check`를 실행합니다. 서버 연결, 토큰, 지금 폴더의 레포, 못 보낸 기록을 알려 줍니다. 데스크톱 앱에서는 `/reload-plugins`만으로 도구가 붙지 않으니 새 세션을 엽니다.

5. **관리 > 기록 연결**에서 이 PC의 `마지막 신호`와 `플러그인 버전`이 보이는지 확인합니다.

## 갱신

```
claude plugin marketplace update symphony
claude plugin update symphony-record@symphony
```

플러그인의 버전이 올라갔을 때만 바뀝니다. 새 세션부터 적용됩니다.

## 끄기

```
claude plugin disable symphony-record@symphony
claude plugin enable symphony-record@symphony
```

한 세션만 끄려면 환경 변수 `SYMPHONY_RECORD_OFF=1`을 두고 Claude Code를 엽니다. 훅이 아무것도 보내지 않습니다(`/symphony-record:check`는 그대로 서버에 묻습니다).

## 지우기

```
claude plugin uninstall symphony-record@symphony
claude plugin marketplace remove symphony
```

그리고 **관리 > 기록 연결**에서 이 PC의 토큰을 `폐기`합니다. 사용자 폴더의 `.symphony-record`에는 못 보낸 기록이 남습니다. 남겨 두면 다시 설치했을 때 같은 폴더의 작업이 같은 카드로 이어지고, 필요 없으면 지웁니다.

## 보내는 값

설정한 주소로만, 아래 값을 보냅니다. 토큰은 인증 머리글에 실립니다.

| 묶음 | 값 |
|---|---|
| 공통 | 형식 버전, 플러그인 버전, 순번 |
| 세션 | 세션 id, 레포 해시, 활동(작업 중·답 기다림·쉼)과 시각, 마지막으로 인터뷰·계획 작성·계획 실행·디자인을 시작한 시각, 기록 도구를 부른 시각, 새 일이라고 알린 시각, 계획·스펙 문서의 첫 제목, 기록 도구의 제목과 요약 |
| 줄(레포·브랜치마다) | 레포 해시, 체크아웃 id, 브랜치 이름, 마지막으로 고친 세션 id, 마지막 수정 시각, 커밋 안 한 수정이 있는지, 자기 커밋의 번호·시각·제목, 진행 수와 시각 |
| 점검 | 플러그인 버전, 지금 폴더의 레포 해시 |

- 레포 해시는 원격 주소를 `호스트/경로`로 줄여 만든 SHA-256이고, 체크아웃 id는 PC에서 만든 임의값과 경로를 함께 해시한 것입니다.
- 브랜치 이름과 제목·요약은 글 그대로 갑니다. 제목(200자)과 요약(300자)은 길이를 자르고, 토큰·비밀번호처럼 보이는 부분은 가립니다. 가리기가 모든 비밀을 알아보지는 못합니다.
- 카탈로그에 없는 레포도 처음 한 번은 위 값이 서버에 닿습니다. 서버가 모른다고 답하면 하루 동안 그 레포의 줄은 보내지 않습니다(세션의 시각과 제목은 레포 해시를 뺀 채 갈 수 있습니다).

**보내지 않는 것:** 질문, 답변, 파일 내용, 파일 이름, 폴더 경로, 명령, 도구 결과, 원격 주소, 환경 변수.

## 하지 말 것

- **프로젝트 범위로 설치하지 않습니다**(`--scope project`, 저장소의 `.claude/settings.json`에 넣기). 자동 실행에도 실려, 사람이 하지 않은 일이 카드가 됩니다.
- **`claude mcp add`로 기록 도구를 따로 등록하지 않습니다.** 같은 까닭입니다. 플러그인이 도구를 함께 가져옵니다.
- **서비스가 돌고 있는 체크아웃 폴더를 마켓플레이스로 등록하지 않습니다.** 폴더로 등록하면 그 안의 파일이 그대로 실행되어, 브랜치를 바꾸거나 당겨 올 때 플러그인이 따라 바뀝니다.

## 알아 둘 것

- Windows에서는 토큰이 `~/.claude/.credentials.json`에 글 그대로 저장됩니다. 새면 **관리 > 기록 연결**에서 폐기합니다.
- 데스크톱 앱에서는 `/reload-plugins`만으로 도구가 붙지 않습니다. 새 세션을 엽니다.
- 도구 권한 물음은 레포마다 한 번 나올 수 있습니다. 사용자 설정(`~/.claude/settings.json`)의 허용 규칙으로 없앨 수 있습니다.

  ```json
  { "permissions": { "allow": ["mcp__plugin_symphony-record_record__report_work"] } }
  ```

- 예약 작업이나 다른 세션이 보낸 글로 돌아가는 것도 "작업 중"으로 보입니다.
