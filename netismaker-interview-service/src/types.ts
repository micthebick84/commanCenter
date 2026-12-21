/** 세션 종류 — Java InterviewKind. QUESTION = Q&A 전용(superpowers 미로드, default-deny 게이트, plan 경로 없음). */
export type SessionKind = 'INTERVIEW' | 'QUESTION';

/** One persisted turn echoed back on the claim (plan 01 InterviewTurn). */
export interface InterviewTurn {
  seq: number;
  role: string;
  kind: string;
  content: string;
  replyToSeq: number | null;
  /**
   * 이 턴(user/answer)에 첨부된 파일 (스펙 2026-09-13 §5.1, QUESTION 전용). 신버전 Java는 non-null
   * 리스트를 보내지만 구버전 백엔드는 필드 자체가 없다 — 읽는 쪽은 Array.isArray 가드 (attachments 선례).
   */
  attachments?: AttachmentRef[];
}

/** Java TaskMcpSpec — one element of the mcps_extra JSONB array snapshot. */
export interface McpSpec {
  name: string;
  url: string;
  transport: string;
}

/** Java DbType (스펙 2026-10-02 §4). */
export type DbType = 'POSTGRESQL' | 'MYSQL' | 'MARIADB' | 'ORACLE';

/**
 * Java InterviewClaimResponse.DbConnectionRef — 복호화된 DB 접속정보(질문 세션 claim 전용).
 * ⚠️ password 평문: 로그·오류 메시지·SDK options의 stdio 서버 설정(명령줄로 나간다)에 넣지 말 것 —
 * dbMcp.ts가 메모리에서만 드라이버에 넘긴다(type:'sdk' 서버는 CLI에 이름만 간다).
 */
export interface DbConnectionRef {
  serverName: string;
  label: string;
  dbType: DbType;
  host: string;
  port: number;
  database: string;
  username: string;
  password: string;
}

/** Java InterviewClaimResponse.AttachmentRef — 등록 시 업로드된 첨부 1건. */
export interface AttachmentRef {
  id: number;
  fileName: string;
  /** 공유 FS 절대경로 (workDir과 동일한 단일 호스트 전제) — 에이전트가 Read로 직접 읽는다. */
  absolutePath: string;
  contentType: string | null;
  sizeBytes: number;
  /**
   * Tika sidecar(.txt) 절대경로 — 오피스 문서(docx/xlsx/pptx/hwp…) + 추출 성공 시만, 아니면 null
   * (스펙 2026-09-13 §5.1). 구버전 Java는 필드 자체가 없다 — optional (attachments 선례).
   */
  extractedTextPath?: string | null;
  /** pptx 슬라이드 그림 절대경로(순서대로, 최대 30장) — 없으면 빈 배열/필드 없음 (스펙 2026-10-27 §7). */
  slideImagePaths?: string[];
  /** 슬라이드 전체 쪽수 — 그림 수보다 크면 잘린 것. */
  slideTotalPages?: number | null;
  /** pptx 안에 든 원본 그림 절대경로. */
  mediaImagePaths?: string[];
  /** 렌더 실패·생략 사유 한 줄. */
  renderNote?: string | null;
  /** 질문에서 넘어온 첨부면 그 질문 세션 id. */
  inheritedFromQuestionId?: number | null;
}

/**
 * Java InterviewClaimResponse.ClaimRefRepo — 질문·작업 인터뷰의 읽기 전용 참조 repo 1개 (스펙 2026-10-22 §4.4, 2026-10-24 §4.4).
 * githubRepo = GitHub owner/repo 또는 GitLab 프로젝트 전체 경로(대상과 같은 규칙), dir = 체크아웃 절대경로
 * (API가 claim마다 `{루트}/_refs/{세션 id}/{카탈로그 id}`로 계산), sha = 처음 받아 고정한 커밋(아직 안 받았으면 null).
 * 필드 이름은 JSON 계약이다 — Java 쪽과 함께만 바꿀 것.
 */
export interface RefRepoClaim {
  catalogId: number;
  alias: string;
  githubRepo: string;
  gitUrl?: string | null;
  repoHost?: 'github' | 'gitlab' | null;
  branch: string;
  dir: string;
  sha?: string | null;
}

/**
 * Java WorkerQuestionRequest.RefState — 답변 보고에 싣는 참조 repo 준비 결과 (스펙 2026-10-22 §4.5).
 * sha = 이번 턴에 확인한 HEAD 커밋(성공), error = 자격증명을 가린 실패 사유(실패). API는 error를 있는 그대로
 * (빈 문자열이어도) 저장하므로 실패는 항상 비어 있지 않은 문구, 성공은 null이어야 한다.
 */
export interface RefState {
  catalogId: number;
  branch: string;
  sha: string | null;
  error: string | null;
}

/**
 * Returned by POST /worker/interviews/claim?workerId=... — the Java `InterviewClaimResponse`
 * record. All pending state lives here — never in memory.
 */
export interface InterviewClaimResponse {
  sessionId: number;
  githubRepo: string;
  githubBranch: string;
  title: string;
  description: string;
  /** null => fresh brainstorming start; present => options.resume target */
  claudeSessionId: string | null;
  /** null on a fresh (never-questioned) claim; 'brainstorming' after first question; 'writing-plans' after plan.
   *  Java sets it only in recordQuestion/recordPlan, so claim() returns null until then. */
  currentPhase: 'brainstorming' | 'writing-plans' | null;
  /** Repo checkout dir; cwd for the SDK turn. Java assigns + persists this on first claim
   *  and returns the SAME value on every resume claim (resume is cwd-pinned, spike 02). */
  workDir: string;
  /** The newest user answer to inject this turn (null on the very first claim) */
  lastAnswer: string | null;
  /** seq of the answer above, for idempotency/logging */
  replyToSeq: number | null;
  /** Extra MCP servers to merge for this session (JSONB snapshot). Java never sends null — [] or populated. */
  mcpsExtra: McpSpec[];
  /** Prior turns (questions + answers) for context/logging */
  turns: InterviewTurn[];
  /** Java가 보내는 선택 모델/effort (NOT NULL — 기본 claude-opus-5-5/medium). */
  model: string;
  effort: 'low' | 'medium' | 'high' | 'xhigh' | 'max';
  /** 세션 누적 SHADOW 비용(이전 턴들까지). resume 턴에서 SDK total_cost_usd(세션 누적값)에서 빼 이번 턴 비용을
   *  구하는 기준(SessionCostMeter). Java는 NOT NULL — 신규 claim은 0. */
  totalCostUsd: number;
  /**
   * 등록 시 업로드된 첨부. 신버전 Java는 항상 []-이상을 보내지만 구버전 백엔드는 필드
   * 자체가 없다 — 읽는 쪽은 무조건 Array.isArray 가드 (스펙 §7/§11, mcpsExtra 선례).
   */
  attachments?: AttachmentRef[];
  /**
   * 세션 종류. 구버전 백엔드는 필드가 없다 — 미존재는 INTERVIEW로 취급(attachments 선례).
   * 러너는 `kind === 'QUESTION'`로만 판정한다.
   */
  kind?: SessionKind;
  /**
   * 세션 첨부 디렉토리 절대경로(`{attachment.dir}/question-{sid}`) — QUESTION이면 값, INTERVIEW면 null
   * (스펙 2026-09-13 §5.1). QUESTION Read 게이트의 두 번째 허용 루트(Read 전용 — Grep/Glob/Bash는 레포 한정).
   * 구버전 백엔드는 필드 자체가 없다 — optional, 미존재/null은 "추가 허용 루트 없음"(attachments 선례).
   */
  attachmentRoot?: string | null;
  /**
   * 정식 Git URL 스냅샷 + 호스트('github' | 'gitlab'). 구버전 백엔드는 필드가 없다 —
   * 미존재는 GitHub로 취급(kind/attachments 선례). clone URL 조립에만 쓴다.
   */
  gitUrl?: string | null;
  repoHost?: 'github' | 'gitlab' | null;
  /**
   * DB 접속정보 (스펙 2026-10-02 §5.4) — QUESTION만. 구버전 백엔드는 필드가 없다 → Array.isArray 가드.
   * dbConnections는 평문 비밀번호를 담는다(위 DbConnectionRef 주의).
   */
  dbConnectionIds?: number[];
  dbConnections?: DbConnectionRef[];
  dbNotices?: string[];
  /**
   * 질문 세션·작업 인터뷰의 읽기 전용 참조 repo (스펙 2026-10-22 §4.4, 2026-10-24 §4.4) — 참조가 없으면 [].
   * 보낼지는 API(refsFor)가 정하고 러너는 kind로 거르지 않는다. 구버전 백엔드는 필드 자체가 없다 → 읽는 쪽은
   * Array.isArray 가드 (dbConnections 선례).
   */
  refRepos?: RefRepoClaim[];
  /**
   * 작업 인터뷰에서 참조를 대화 중 모두 뺐는지 (스펙 2026-10-24 §4.4·§5.2) — true면 참조 절 대신 한 줄 안내를 매 턴 싣는다.
   * 참조를 고른 적 없는 세션·질문 세션은 false. 구버전 API는 필드가 없다 → `=== true`로만 판정한다.
   */
  refsCleared?: boolean;
  /**
   * 작업 타입 (스펙 2026-11-03 §5.1) — API가 claim 때 작업 행에서 읽어 enum 이름으로 싣는다. 타입 없음·질문 세션은 null,
   * 구버전 API는 필드 자체가 없다 → `undefined`·`null`을 둘 다 타입 없음으로 본다. 모르는 값(다른 버전의 새 타입)도 타입 없음으로
   * 읽는다(kickoffByType의 리터럴 비교) — 그래서 타입은 좁지만 읽는 쪽은 `unknown`처럼 다룬다.
   */
  taskType?: TaskTypeWire | null;
  /**
   * 구현 단계에서 개발 DB 쓰기가 열릴 연결의 표시 이름 (스펙 2026-11-03 §5.1) — claim DB 절과 같은 label(`이름 (DB 종류)`).
   * API가 쓰기 조건 1·3·4·5를 claim 때 계산해 싣는다. 인터뷰 중 DB는 여전히 읽기 전용이고, 이 값은 "구현 때 이 연결에 변경이 직접
   * 적용된다"는 한 줄 안내(`writableDbLine`)에만 쓴다. 목록이 비면(질문 세션·쓸 연결 없음·DB 접속정보를 못 불러온 인터뷰) 지금 문구,
   * 구버전 API는 칸이 없다 → 배열이 아니면 안내하지 않는다.
   */
  writableDbConnections?: string[];
  /**
   * superpowers 켬/끔 (스펙 2026-11-03 간단 인터뷰 §4) — API가 claim 때 세션 행에서 읽어 싣는다. **`false`일 때만 끔**(간단 인터뷰)이고,
   * 칸이 없거나(구버전 API) null이거나 true면 켬이라 지금과 같다 — `refsCleared === true` 선례와 같은 엄격 비교(`superpowersOn`).
   * 질문 세션은 이 값과 무관하다(원래 superpowers가 없다).
   */
  superpowersEnabled?: boolean | null;
  /**
   * 질문 세션 제안 후보 (대화 중 DB 연결·참조 repo 제안). 후보가 없으면 API가 칸을 비우고, 구버전 API는 칸이 없다 →
   * 없거나 두 목록이 모두 비면 제안 도구·절을 만들지 않는다.
   */
  suggest?: SuggestCandidates | null;
  /**
   * 질문 세션에 붙은 배포 작업 (스펙 2026-12-18 질문 세션 배포 작업 도구). API가 claim 때 싣고, 없으면 빈 배열(구버전 API는 칸이 없다).
   * `serverName`(`deploy-<taskId>`)마다 내장 MCP 서버를 하나 만든다. 질문 세션만 쓴다.
   */
  deployTargets?: DeployTargetRef[];
  /** 붙이려 했지만 못 붙인 배포 작업 알림(삭제·권한 변경 등) — 프롬프트에 한 줄씩 싣는다. */
  deployNotices?: string[];
  /**
   * 이 claim의 순번(다중 PC) — 세션 단위 보고(question·plan·heartbeat·fail·mockups·deploy-tools)에 `claimSeq`로 되돌려 보낸다.
   * 다른 PC가 세션을 이어받으면 API가 지난 순번의 보고를 409로 거절한다. 구버전 API는 칸이 없다 → 없으면 쿼리에 싣지 않는다.
   */
  claimSeq?: number;
  /** 이 claim이 API와 같은 PC(루프백)에서 왔는지. 다음 작업(원격 경로 다시 쓰기)이 쓴다. */
  sameHost?: boolean;
  /** 원격 PC가 세션 체크아웃 폴더를 정할 때 쓰는 안정 키. 다음 작업이 쓴다. */
  localKey?: string;
  /** 다른 PC가 하던 질문 세션을 이어받는 claim인지. 다음 작업(이어받기 프롬프트)이 쓴다. */
  takeover?: boolean;
  /**
   * 원격 PC용 읽기 전용 DB 프록시 토큰과 연결 목록(평문 접속정보 대신). 없으면 null/칸 없음. 다음 작업이 쓴다.
   * ⚠️ token은 비밀 — 로그·예외 메시지에 넣지 말 것.
   */
  dbMcp?: {
    token: string;
    connections: Array<{ connectionId: number; serverName: string; label: string; dbType: DbType }>;
  } | null;
}

/** 질문에 붙은 배포 작업 한 건 — 라벨·상태·배포 브랜치·커밋은 프롬프트 안내용이다. */
export interface DeployTargetRef {
  serverName: string;
  taskId: number;
  label: string;
  status: string;
  headBranch: string | null;
  headSha: string | null;
}

/** 제안할 수 있는 DB 연결 — id·이름·종류만 온다(접속정보 없음). */
export interface SuggestDbCandidate { id: number; name: string; dbType: string }
/** 제안할 수 있는 참조 repo — 카탈로그 id·별칭·추천 키워드만 온다(description 없음). */
export interface SuggestRefCandidate { catalogId: number; alias: string; hint?: string | null }
export interface SuggestCandidates { dbCandidates?: SuggestDbCandidate[]; refCandidates?: SuggestRefCandidate[] }
/** 답변 보고에 싣는 제안 한 건 — Claude는 제안만 하고, 붙이는 일은 사용자가 API에서 한다. */
export type QuestionSuggestionInput =
  | { kind: 'DB'; reason: string; targets?: string[]; dbConnectionId?: number }
  | { kind: 'REF_REPO'; reason: string; repoCatalogId: number };

/** 작업 타입의 와이어 값 — Java `TaskType` enum 이름. */
export type TaskTypeWire = 'NEW_FEATURE' | 'FEATURE_CHANGE' | 'BUG_FIX' | 'DB_WORK';

/** SSE activity 와이어 계약의 활동 type (스펙 §4.1). */
export type ActivityEventType = 'tool' | 'text' | 'thinking';

/** relay → ActivityPoster 콜백 입력 (seq는 poster가 부여). */
export interface ActivityInput {
  type: ActivityEventType;
  /** tool 전용: 'Read'|'Grep'|'Glob'|'Skill'|'환경 준비'… */
  label?: string;
  /** tool 전용: 파일경로/패턴 (workDir prefix 제거, 120자 절단) */
  detail?: string;
  /** text/thinking 전용: 델타 텍스트 청크 */
  content?: string;
}

/** 와이어 ActivityEvent = ActivityInput + 워커 run() 내 단조증가 seq. */
export interface ActivityEvent extends ActivityInput {
  seq: number;
}

/** Body for POST /worker/interviews/{id}/activity — 배치 최대 100건 (Java @Size와 동기). */
export interface WorkerActivityRequest {
  events: ActivityEvent[];
}

/** Body for POST /worker/interviews/{id}/mockups — 인터뷰 목업 게시 (스펙 2026-11-03 인터뷰 목업 §4). */
export interface WorkerMockupRequest {
  name: string;
  title: string;
  description?: string | null;
  html: string;
}

/** POST /worker/interviews/{id}/mockups 2xx 응답. n = 세션 안 목업 번호. */
export interface WorkerMockupResponse {
  id: number;
  n: number;
  version: number;
}

/** Body for POST /worker/interviews/{id}/question */
export interface WorkerQuestionRequest {
  content: string;
  claudeSessionId: string;
  kind: 'question' | 'design' | 'gate' | 'note';
  /** SHADOW cost for this turn (quota accounting, not dollars). */
  costUsd: number;
  inputTokens: number;
  outputTokens: number;
  cacheCreationTokens: number;
  cacheReadTokens: number;
  /** 마지막 최상위 assistant 메시지의 컨텍스트 토큰(input+cache_creation+cache_read). 없으면 null (스펙 2026-09-05 §4.2). */
  contextTokens: number | null;
  /** result.modelUsage 주 모델의 contextWindow. 없으면 null. */
  contextWindow: number | null;
  /**
   * 이번 턴의 참조 repo 준비 결과 (스펙 2026-10-22 §4.5, 2026-10-24 §5.3 — 작업 인터뷰도 같다). 참조가 없으면 생략한다 —
   * 구버전 API·참조 없는 질문·인터뷰의 바디는 지금과 같다. API는 catalogId+branch가 같은 원소에만 반영하고, sha는 처음 한 번만 고정한다.
   */
  refStates?: RefState[];
  /** 이번 턴에 Claude가 남긴 제안(받은 순서). 없으면 키를 생략한다 — 구버전 API·제안 없는 답변의 바디는 지금과 같다. */
  suggestions?: QuestionSuggestionInput[];
  /**
   * 질문을 입력 폼으로 그리기 위한 A2UI `createSurface` 메시지(스펙 2026-12-03 §5.4) — 간단 인터뷰 질문 턴에서 폼을 만들 수 있을 때만 싣는다.
   * 없으면 키를 생략한다(꺼짐·폼 없음·구버전 API의 바디는 지금과 같다). 모양 검증은 API(상한)와 프론트(엄격 재검증)가 한다.
   */
  surface?: unknown;
}

/**
 * Body for POST /worker/interviews/{id}/plan.
 * planJson is a **serialized JSON string** — Java stores it as TEXT/JSONB and the frontend
 * parses it on use. The TS service must call JSON.stringify(harvest.planJson) before sending.
 */
export interface WorkerPlanRequest {
  designMarkdown: string;
  planMarkdown: string;
  /** Serialized JSON string (Array<{task,title}>). Java stores as text; frontend parses on use. */
  planJson: string;
  /** SHADOW cost for this turn (quota accounting, not dollars). */
  costUsd: number;
  inputTokens: number;
  outputTokens: number;
  cacheCreationTokens: number;
  cacheReadTokens: number;
  durationMs: number;
  /**
   * 계획 턴의 참조 repo 준비 결과 (스펙 2026-10-24 §4.5·§5.3, 질문 보고의 refStates와 같은 원소). 참조가 없으면 생략한다 —
   * 참조 없는 인터뷰·구버전 API의 바디는 지금과 같다. 없으면 마지막 답변에서 더한 참조가 계획 턴에 처음 받아져도 커밋이 고정되지 않는다.
   */
  refStates?: RefState[];
  /**
   * 이 계획을 낸 Claude 세션 id (스펙 2026-11-03 간단 인터뷰 §3·§4.1) — **superpowers 끔 세션이고 id가 비어 있지 않을 때만** 싣는다.
   * 켬 바디에는 키 자체가 없다(지금과 같다). 세션 id는 질문 보고(`/question`)에서만 저장되므로, 첫 턴에 바로 계획을 낸 간단 인터뷰는
   * 이 값이 없으면 "계획 고쳐 달라기"가 같은 대화를 잇지 못하고 새 kickoff로 처음부터 다시 쓴다(고칠 점이 버려진다). 구 API는 모르는 칸을 무시한다.
   */
  claudeSessionId?: string;
}

/**
 * SDK SDKRateLimitInfo 부분집합 (@anthropic-ai/claude-agent-sdk@0.2.117 sdk.d.ts:2923).
 * relay는 그대로 넘기고, 정규화는 runner/rateLimitReport.ts가 한다 (스펙 2026-09-05 §4.3).
 */
export interface RateLimitInfo {
  status?: 'allowed' | 'allowed_warning' | 'rejected';
  resetsAt?: number;
  rateLimitType?: 'five_hour' | 'seven_day' | 'seven_day_opus' | 'seven_day_sonnet' | 'overage';
  /** 구형(flat) 이벤트에만 존재. 실측(CLI 2.1.261)에서는 없고 unifiedWindows 안에 창별로 온다. */
  utilization?: number;
  isUsingOverage?: boolean;
  /**
   * sdk.d.ts 미선언 — 실측(test/fixtures/RATE_LIMIT_FINDINGS.md ①): 한 이벤트에 five_hour/seven_day 창이 동봉되고
   * 각 창의 utilization(0..1 분수)/resetsAt(epoch 초)은 여기에만 있다. 키는 rateLimitType 유니온과 같은 문자열.
   */
  unifiedWindows?: Record<string, { utilization?: number; resetsAt?: number } | undefined>;
}

/**
 * Body for POST /worker/heartbeat (Java WorkerHeartbeatRequest) — 관리 화면 "워커 헬스"의 한 줄(스펙 2026-11-02 §5).
 * claudeSessionOk·claudeAuthMethod·claudeAuthExpiresAt = claude 로그인 판정(src/claudeAuth.ts), 판정 못 하면 셋 다 null.
 */
export interface WorkerHeartbeatRequest {
  workerId: string;
  hostname: string;
  version: string;
  claudeSessionOk: boolean | null;
  vpnStatus: null;
  mcps: string[];
  lostReportCount: number;
  claudeAuthMethod: string | null;
  /** ISO-8601 또는 null. */
  claudeAuthExpiresAt: string | null;
}

/** Body for POST /worker/usage/rate-limits?workerId=… (Java WorkerRateLimitRequest). */
export interface WorkerRateLimitRequest {
  limitType: string;
  status: string;
  /** 0..1 분수 (정규화 완료). */
  utilization: number;
  /** ISO-8601 또는 null. */
  resetsAt: string | null;
  isUsingOverage: boolean;
}
