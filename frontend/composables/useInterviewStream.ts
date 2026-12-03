// SSE client for a conversational-analysis interview session.
// Mirrors the EventSource pattern in pages/tasks/[id].vue (auth via ?access_token=),
// adds reconnect + typed handlers for question/design/plan_ready/status/note/done.
import type { AttachmentView } from '~/composables/questions'
import { dropUnbound, upsertMockup, type MockupSummary } from '~/composables/interviewMockups'
import { upsertSuggestion, type SessionSuggestion } from '~/composables/sessionSuggest'

export type InterviewStatus =
  | 'QUEUED'
  | 'RUNNING'
  | 'AWAITING_INPUT'
  | 'PLAN_READY'
  | 'REGISTERED'
  | 'CANCELLED'
  | 'EXPIRED'
  | 'FAILED'

export type ConnState = 'idle' | 'connecting' | 'open' | 'reconnecting' | 'closed'

/** 턴에 붙는 첨부. 서버 확정분은 AttachmentView 그대로, 전송 직후의 낙관적 턴은 id 없이 fileName/sizeBytes만 (스펙 2026-09-13 §7). */
export type TurnAttachment = Pick<AttachmentView, 'fileName' | 'sizeBytes'> &
  Partial<Pick<AttachmentView, 'id' | 'contentType' | 'expired'>>

export interface Turn {
  seq: number
  role: 'assistant' | 'user' | 'system'
  kind: 'question' | 'answer' | 'design' | 'gate' | 'note'
  content: string
  /** user 턴만 — 사용자 말풍선 아래 칩. 없으면 키 자체를 두지 않는다. */
  attachments?: TurnAttachment[]
  /**
   * assistant 질문 턴만 — 간단 인터뷰의 입력 폼(A2UI 1.0 createSurface 메시지, 스펙 2026-12-03). 서버가 준 값을 그대로 둔다 —
   * 모델이 쓴 글에서 나온 값이라 믿지 않고, 그릴 때 parseSurface가 검증한다. 없으면 키 자체를 두지 않는다.
   */
  surface?: unknown
}

export interface DesignSection {
  key: string
  title: string
  body: string
  approved: boolean
}

export interface ActivityLine {
  label: string
  detail?: string
}

/** SSE activity 누적 상태 — 확정 question 도착 전의 transient 진행 미리보기. */
export interface PendingActivity {
  activities: ActivityLine[]
  narration: string
  thinking: string
}

export interface InterviewSnapshot {
  statusName?: string | null
  /** 인터뷰 방식 — false면 간단 인터뷰(superpowers 끔). 칸이 없거나 null이면 켬(구 API·질문 세션). 패널의 "계획 고쳐 달라기" 판정에만 쓴다. */
  superpowersEnabled?: boolean | null
  turns?: Array<{
    seq: number
    role: string
    kind: string
    content: string
    attachments?: AttachmentView[]
    /** 질문 턴의 입력 폼. 칸이 없거나 null이면 폼 없음(구 API·폼이 없는 질문). */
    surface?: unknown
  }>
  plan?: { designMarkdown?: string; planMarkdown?: string; planJson?: unknown } | null
  /** 인터뷰 목업 요약(html 없음). 칸이 없거나 null이면 무시한다(구 API·질문 세션). */
  mockups?: MockupSummary[] | null
  /** 질문 세션의 대화 중 제안(DB 연결·참조 레포). 칸이 없거나 null이면 무시한다(구 API·인터뷰 세션). */
  suggestions?: SessionSuggestion[] | null
}

export interface InterviewPlan {
  designMarkdown: string
  planMarkdown: string
  /** planJson arrives as a JSON string inside the plan_ready object; parsed to array on receipt. */
  planJson: unknown
}

const TERMINAL: InterviewStatus[] = ['REGISTERED', 'CANCELLED', 'EXPIRED', 'FAILED']

// Valid English enum names the server may push on the `status` event
// (InterviewStatus.name() — never the Korean dbValue).
const KNOWN_STATUSES: InterviewStatus[] = [
  'QUEUED',
  'RUNNING',
  'AWAITING_INPUT',
  'PLAN_READY',
  'REGISTERED',
  'CANCELLED',
  'EXPIRED',
  'FAILED',
]

export interface InterviewStreamOptions {
  /**
   * 끊겼다가(reconnecting) 다시 열렸을 때만 부른다 — 첫 연결은 아니다. 서버 replay는 턴·목업만 다시 보내므로
   * 끊긴 사이에 온 제안·상태 변경은 호출자가 스냅샷을 다시 받아 hydrateSuggestions로 채운다.
   */
  onReconnected?: () => void
}

export function useInterviewStream(options: InterviewStreamOptions = {}) {
  const auth = useAuthStore()

  const connState = ref<ConnState>('idle')
  const status = ref<InterviewStatus | null>(null)
  const turns = ref<Turn[]>([])
  const designSections = ref<DesignSection[]>([])
  const plan = ref<InterviewPlan | null>(null)
  const pending = ref<PendingActivity | null>(null)
  const mockups = ref<MockupSummary[]>([])
  const suggestions = ref<SessionSuggestion[]>([])
  const error = ref<string | null>(null)

  let es: EventSource | null = null
  let sessionId: number | null = null
  let reconnectTimer: ReturnType<typeof setTimeout> | null = null
  let attempts = 0
  let basePath = '/api/interviews'

  // Literal `/api` prefix proxied through Nitro devProxy — identical convention to
  // pages/tasks/[id].vue's log stream and the useApi() REST wrapper. We deliberately do
  // NOT read runtimeConfig.public.apiBaseUrl (it may hold an absolute origin, which would
  // bypass the SSE proxy path).
  function streamUrl(id: number): string {
    return `${basePath}/${id}/stream?access_token=${encodeURIComponent(
      auth.accessToken as string,
    )}`
  }

  // apiBase: 질문 세션은 '/api/questions' (스펙 2026-08-30 §7). 재연결(onError→connect)에서도 유지되도록 클로저에 보관.
  function open(id: number, apiBase = '/api/interviews') {
    sessionId = id
    basePath = apiBase
    error.value = null
    if (!auth.accessToken) {
      error.value = '인증 토큰이 없습니다'
      connState.value = 'closed'
      return
    }
    connect()
  }

  function connect() {
    teardown()
    connState.value = attempts === 0 ? 'connecting' : 'reconnecting'
    es = new EventSource(streamUrl(sessionId as number))
    es.onopen = () => {
      const reconnected = connState.value === 'reconnecting'
      attempts = 0
      connState.value = 'open'
      if (reconnected) options.onReconnected?.()
    }
    es.addEventListener('status', (e) => onStatus(e as MessageEvent))
    es.addEventListener('question', (e) => onQuestion(e as MessageEvent))
    es.addEventListener('design', (e) => onDesign(e as MessageEvent))
    es.addEventListener('activity', (e) => onActivity(e as MessageEvent))
    es.addEventListener('plan_ready', (e) => onPlanReady(e as MessageEvent))
    es.addEventListener('note', (e) => onNote(e as MessageEvent))
    es.addEventListener('mockup', (e) => onMockup(e as MessageEvent))
    es.addEventListener('suggestion', (e) => onSuggestion(e as MessageEvent))
    es.addEventListener('done', () => close())
    es.onerror = () => onError()
  }

  // `status` payload is a BARE English enum-name string (InterviewStatus.name()),
  // e.g. "AWAITING_INPUT" / "PLAN_READY" / "EXPIRED" — NOT a JSON object, NOT the
  // Korean dbValue. Terminal detection keys off this English name.
  function onStatus(e: MessageEvent) {
    const name = (e.data ?? '').trim() as InterviewStatus
    if (!KNOWN_STATUSES.includes(name)) return
    // 끊긴 턴(재기동·실패)의 목업은 턴에 묶이지 않은 채 남는다 — 상태가 바뀌면 지운다.
    mockups.value = dropUnbound(mockups.value)
    status.value = name
    if (TERMINAL.includes(name)) close()
  }

  function onQuestion(e: MessageEvent) {
    const data = parse(e)
    if (!data) return
    const added = pushTurn({
      seq: data.seq,
      role: 'assistant',
      kind: 'question',
      content: data.content,
      // 폼이 없는 질문은 키를 두지 않는다(null도 없음으로 본다) — 예전 턴과 같은 모양
      ...(data.surface != null ? { surface: data.surface } : {}),
    })
    // 새로 도착한 질문일 때만 입력 대기로 전환 + 진행 미리보기 소거(확정 턴이 대체).
    // replay된(이미 있는 seq) 질문은 status도 pending도 건드리지 않는다.
    if (added) {
      status.value = 'AWAITING_INPUT'
      pending.value = null
    }
  }

  // `note` 페이로드 = {seq, content} — 대화 중 MCP 변경 등 role=system,kind=note 턴의 라이브 전달 + replay
  // (스펙 2026-09-13 §5.3: 서버 replay도 system 턴을 question이 아니라 note로 보낸다). status·pending은 건드리지 않는다 —
  // 노트는 진행 상태가 아니고, 확정 질문이 아니므로 진행 미리보기도 대체하지 않는다.
  function onNote(e: MessageEvent) {
    const data = parse(e)
    if (!data || typeof data.seq !== 'number') return
    pushTurn({ seq: data.seq, role: 'system', kind: 'note', content: data.content ?? '' })
  }

  // `mockup` 페이로드 = InterviewMockupSummary(html 없음). 같은 목업이 올라올 때(turnSeq null)와
  // 묶일 때 두 번 오므로 id로 덮어쓴다.
  function onMockup(e: MessageEvent) {
    const data = parse(e)
    if (!data || typeof data.id !== 'number') return
    mockups.value = upsertMockup(mockups.value, data as MockupSummary)
  }

  // `suggestion` 페이로드 = SuggestionView 하나. 상태가 바뀔 때마다(PENDING → ACCEPTED 등) 다시 오므로 id로 덮어쓴다.
  // 재연결 replay와 스냅샷이 겹쳐도 중복 없이 합쳐지고, 모양이 틀린 페이로드는 버린다.
  function onSuggestion(e: MessageEvent) {
    const data = parse(e)
    if (!data || typeof data !== 'object' || typeof data.id !== 'number') return
    suggestions.value = upsertSuggestion(suggestions.value, data as SessionSuggestion)
  }

  function onDesign(e: MessageEvent) {
    const data = parse(e)
    if (!data || !data.key) return
    upsertDesign({
      key: data.key,
      title: data.title ?? data.key,
      body: data.body ?? '',
      approved: !!data.approved,
    })
  }

  // key로 upsert (replay/hydrate 중복 방지). onDesign과 hydrate가 공유.
  function upsertDesign(section: DesignSection) {
    const idx = designSections.value.findIndex((d) => d.key === section.key)
    if (idx >= 0) {
      const next = designSections.value.slice()
      next[idx] = section
      designSections.value = next
    } else {
      designSections.value = [...designSections.value, section]
    }
  }

  const MAX_ACTIVITY_LINES = 30

  // activity 페이로드 = {events:[{seq,type,label,detail,content}]} — transient 진행 미리보기.
  // 확정 question/plan_ready/터미널이 도착하면 pending은 소거되고 확정 턴이 대체한다.
  function onActivity(e: MessageEvent) {
    const data = parse(e)
    if (!data || !Array.isArray(data.events)) return
    const p: PendingActivity = pending.value ?? { activities: [], narration: '', thinking: '' }
    for (const ev of data.events) {
      if (ev?.type === 'tool' && typeof ev.label === 'string') {
        p.activities.push({
          label: ev.label,
          detail: typeof ev.detail === 'string' ? ev.detail : undefined,
        })
        if (p.activities.length > MAX_ACTIVITY_LINES) p.activities.shift()
      } else if (ev?.type === 'text' && typeof ev.content === 'string') {
        p.narration += ev.content
      } else if (ev?.type === 'thinking' && typeof ev.content === 'string') {
        p.thinking += ev.content
      }
    }
    pending.value = { ...p } // 새 객체 할당으로 watch 트리거 보장
  }

  // plan_ready 이벤트와 REST 스냅샷의 plan은 동일 형태({designMarkdown,planMarkdown,planJson})다.
  // 두 경로가 드리프트하지 않도록 파싱을 공유한다. planJson은 JSON 문자열일 수 있다(SDK가 JSON.stringify(array)).
  function toPlan(raw: { designMarkdown?: string; planMarkdown?: string; planJson?: unknown }): InterviewPlan {
    let parsedPlanJson: unknown = null
    try {
      parsedPlanJson =
        typeof raw.planJson === 'string' ? JSON.parse(raw.planJson) : (raw.planJson ?? null)
    } catch {
      parsedPlanJson = null // guard against malformed JSON in planJson
    }
    return {
      designMarkdown: raw.designMarkdown ?? '',
      planMarkdown: raw.planMarkdown ?? '',
      planJson: parsedPlanJson,
    }
  }

  function onPlanReady(e: MessageEvent) {
    // plan_ready 데이터는 {designMarkdown, planMarkdown, planJson} JSON 객체이며 planJson은
    // 그 자체로 JSON 문자열이다. toPlan이 외부 객체+내부 planJson 문자열을 함께 처리한다.
    const obj = parse(e)
    if (!obj) return
    plan.value = toPlan(obj)
    status.value = 'PLAN_READY'
    pending.value = null
  }

  // REST 스냅샷(GET /api/interviews/{id})으로 상태 시드 — 새로고침 후 대화 복원.
  // kind==='design' → designSections(key=design-{seq}, 백엔드 DesignEvent와 동일)
  // role==='user'   → turns(user/answer) / role==='system' → turns(system/note) / 그 외 → turns(assistant/question)
  // pushTurn이 seq로 dedup하므로 직후 SSE replay와 안전하게 병합된다.
  function hydrate(snapshot: InterviewSnapshot | null | undefined) {
    if (!snapshot) return
    const name = (snapshot.statusName ?? '') as InterviewStatus
    if (KNOWN_STATUSES.includes(name)) status.value = name
    for (const t of snapshot.turns ?? []) {
      if (t.kind === 'design') {
        // 백엔드 SSE replay(InterviewStreamService)와 동일한 DesignEvent 형태로 시드:
        // key=design-{seq}, title='설계', approved=false. 직후 open() replay가 같은 값으로 upsert하므로
        // 정보 손실 없음(백엔드는 design 턴에 별도 title/approved를 저장하지 않는다).
        upsertDesign({ key: `design-${t.seq}`, title: '설계', body: t.content, approved: false })
      } else if (t.role === 'user') {
        // 추가 질문에 붙인 첨부(스펙 2026-09-13 §7) — 있을 때만 키를 둔다 (빈 배열 → 키 없음, 낙관적 턴과 동일 형태)
        pushTurn({
          seq: t.seq,
          role: 'user',
          kind: 'answer',
          content: t.content,
          ...(t.attachments?.length ? { attachments: t.attachments } : {}),
        })
      } else if (t.role === 'system') {
        // system 노트(사용자 취소·MCP 변경 등)는 AI 말풍선이 아니라 가운데 노트 칩(ChatBubble role=system)으로.
        // 서버 SSE replay도 이 턴을 note 이벤트로 보내며(2026-09-13 수정), seq dedup으로 병합된다.
        pushTurn({ seq: t.seq, role: 'system', kind: 'note', content: t.content })
      } else {
        // 라이브 question 이벤트와 같은 모양 — surface는 있을 때만 싣는다
        pushTurn({
          seq: t.seq,
          role: 'assistant',
          kind: 'question',
          content: t.content,
          ...(t.surface != null ? { surface: t.surface } : {}),
        })
      }
    }
    if (snapshot.plan) {
      plan.value = toPlan(snapshot.plan)
    }
    if (Array.isArray(snapshot.mockups)) {
      for (const m of snapshot.mockups) mockups.value = upsertMockup(mockups.value, m)
    }
    hydrateSuggestions(snapshot)
  }

  // 스냅샷(또는 ask 응답)의 제안만 id로 덮어쓴다. 재연결·ask 응답에서 hydrate 전체를 다시 부르지 않는 이유:
  // 낙관적 내 말풍선(seq x.5)이 서버의 실제 user 턴(정수 seq)과 dedup되지 않아 두 번 보이고, status·plan도 스트림보다 늦은 값으로 덮일 수 있다.
  function hydrateSuggestions(snapshot: InterviewSnapshot | null | undefined) {
    if (!snapshot || !Array.isArray(snapshot.suggestions)) return
    for (const g of snapshot.suggestions) {
      if (!g || typeof g !== 'object' || typeof g.id !== 'number') continue
      // 상태는 PENDING에서 벗어나기만 한다 — GET이 도는 사이 SSE로 먼저 온 결정을 늦게 온 옛 PENDING이 되돌리지 않게
      const have = suggestions.value.find((x) => x.id === g.id)
      if (g.status === 'PENDING' && have && have.status !== 'PENDING') continue
      suggestions.value = upsertSuggestion(suggestions.value, g)
    }
  }

  // Dedup by seq so SSE replay-on-reconnect does not duplicate turns.
  // Returns true if a new turn was appended, false if it was a duplicate (already-present seq).
  function pushTurn(t: Turn): boolean {
    if (turns.value.some((x) => x.seq === t.seq)) return false
    turns.value = [...turns.value, t].sort((a, b) => a.seq - b.seq)
    return true
  }

  function onError() {
    if (!es) return
    connState.value = 'reconnecting'
    attempts += 1
    const delay = Math.min(1000 * 2 ** (attempts - 1), 15000)
    reconnectTimer = setTimeout(() => {
      if (sessionId != null) connect()
    }, delay)
  }

  function parse(e: MessageEvent): any | null {
    try {
      return JSON.parse(e.data)
    } catch {
      return null
    }
  }

  function teardown() {
    if (es) {
      es.close()
      es = null
    }
  }

  function close() {
    if (reconnectTimer) {
      clearTimeout(reconnectTimer)
      reconnectTimer = null
    }
    teardown()
    sessionId = null
    pending.value = null
    connState.value = 'closed'
  }

  onUnmounted(() => close())

  return {
    connState,
    status,
    turns,
    designSections,
    plan,
    pending,
    mockups,
    suggestions,
    error,
    open,
    close,
    hydrate,
    hydrateSuggestions,
  }
}
