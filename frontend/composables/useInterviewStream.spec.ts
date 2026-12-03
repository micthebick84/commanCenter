import { describe, it, expect, vi } from 'vitest'
import { useInterviewStream } from './useInterviewStream'
import type { SessionSuggestion } from './sessionSuggest'
import { FakeEventSource } from '../test/mocks/eventsource'
import { authStub } from '../test/mocks/nuxt'
import { FORM_SURFACE_GOLDEN } from '../test/fixtures/formSurface'

describe('useInterviewStream — connect', () => {
  it('opens EventSource at /stream with access_token query', () => {
    authStub.accessToken = 'jwt-xyz'
    const s = useInterviewStream()
    s.open(42)
    const es = FakeEventSource.last()
    expect(es.url).toBe('/api/interviews/42/stream?access_token=jwt-xyz')
    s.close()
  })

  it('does not open when there is no access token', () => {
    authStub.accessToken = null as any
    const s = useInterviewStream()
    s.open(7)
    expect(FakeEventSource.instances.length).toBe(0)
    expect(s.error.value).toBe('인증 토큰이 없습니다')
  })

  it('opens EventSource under a custom apiBase (질문 세션: /api/questions)', () => {
    authStub.accessToken = 'jwt-xyz'
    const s = useInterviewStream()
    s.open(7, '/api/questions')
    expect(FakeEventSource.last().url).toBe('/api/questions/7/stream?access_token=jwt-xyz')
    s.close()
  })
})

describe('useInterviewStream — question events', () => {
  it('appends an assistant question turn and flips to AWAITING_INPUT', () => {
    authStub.accessToken = 'jwt'
    const s = useInterviewStream()
    s.open(1)
    FakeEventSource.last().emit('question', {
      seq: 1,
      content: '이 기능의 트리거는 무엇인가요?',
    })
    expect(s.turns.value).toHaveLength(1)
    expect(s.turns.value[0]).toMatchObject({
      seq: 1,
      role: 'assistant',
      kind: 'question',
      content: '이 기능의 트리거는 무엇인가요?',
    })
    expect(s.status.value).toBe('AWAITING_INPUT')
    s.close()
  })

  it('dedups questions by seq across reconnect replay', () => {
    authStub.accessToken = 'jwt'
    const s = useInterviewStream()
    s.open(1)
    const es = FakeEventSource.last()
    es.emit('question', { seq: 1, content: 'Q1' })
    es.emit('question', { seq: 1, content: 'Q1' })
    expect(s.turns.value).toHaveLength(1)
    s.close()
  })
})

// 입력 폼(스펙 2026-12-03 §7) — question 이벤트·스냅샷이 surface를 싣고 오면 턴에 그대로 둔다. 검증은 패널(parseSurface)의 몫이다.
describe('useInterviewStream — question surface (A2UI 폼)', () => {
  it('question 이벤트의 surface가 턴에 들어간다', () => {
    authStub.accessToken = 'jwt'
    const s = useInterviewStream()
    s.open(1)
    FakeEventSource.last().emit('question', { seq: 1, content: 'Q1', surface: FORM_SURFACE_GOLDEN })
    expect(s.turns.value[0].surface).toEqual(FORM_SURFACE_GOLDEN)
    expect(s.status.value).toBe('AWAITING_INPUT')
    s.close()
  })

  it('surface가 없거나 null이면 키 자체를 두지 않는다', () => {
    authStub.accessToken = 'jwt'
    const s = useInterviewStream()
    s.open(1)
    const es = FakeEventSource.last()
    es.emit('question', { seq: 1, content: 'Q1' })
    es.emit('question', { seq: 2, content: 'Q2', surface: null })
    expect('surface' in s.turns.value[0]).toBe(false)
    expect('surface' in s.turns.value[1]).toBe(false)
    s.close()
  })

  it('같은 seq를 다시 재생해도 턴이 늘지 않고 첫 surface가 그대로다', () => {
    authStub.accessToken = 'jwt'
    const s = useInterviewStream()
    s.open(1)
    const es = FakeEventSource.last()
    es.emit('question', { seq: 1, content: 'Q1', surface: FORM_SURFACE_GOLDEN })
    es.emit('question', { seq: 1, content: 'Q1', surface: FORM_SURFACE_GOLDEN })
    expect(s.turns.value).toHaveLength(1)
    expect(s.turns.value[0].surface).toEqual(FORM_SURFACE_GOLDEN)
    s.close()
  })

  it('hydrate는 질문 턴의 surface를 싣고, 없는 턴에는 키를 만들지 않는다', () => {
    authStub.accessToken = 'jwt'
    const s = useInterviewStream()
    s.hydrate({
      statusName: 'AWAITING_INPUT',
      turns: [
        { seq: 1, role: 'assistant', kind: 'question', content: 'Q1' },
        { seq: 2, role: 'user', kind: 'answer', content: 'A1' },
        { seq: 3, role: 'assistant', kind: 'question', content: 'Q2', surface: FORM_SURFACE_GOLDEN },
      ],
      plan: null,
    })
    expect(s.turns.value.map((t) => 'surface' in t)).toEqual([false, false, true])
    expect(s.turns.value[2].surface).toEqual(FORM_SURFACE_GOLDEN)
  })

  it('hydrate 뒤 SSE replay가 같은 seq를 다시 보내도 중복 없이 surface가 남는다', () => {
    authStub.accessToken = 'jwt'
    const s = useInterviewStream()
    s.hydrate({
      statusName: 'AWAITING_INPUT',
      turns: [{ seq: 1, role: 'assistant', kind: 'question', content: 'Q1', surface: FORM_SURFACE_GOLDEN }],
      plan: null,
    })
    s.open(1)
    FakeEventSource.last().emit('question', { seq: 1, content: 'Q1', surface: FORM_SURFACE_GOLDEN })
    expect(s.turns.value).toHaveLength(1)
    expect(s.turns.value[0].surface).toEqual(FORM_SURFACE_GOLDEN)
    s.close()
  })
})

describe('useInterviewStream — status events', () => {
  it('reads the bare English enum-name status and auto-closes on terminal status', () => {
    authStub.accessToken = 'jwt'
    const s = useInterviewStream()
    s.open(1)
    const es = FakeEventSource.last()
    // Canonical wire payload: bare InterviewStatus.name() string, NOT a JSON object,
    // NOT the Korean dbValue.
    es.emit('status', 'RUNNING')
    expect(s.status.value).toBe('RUNNING')
    expect(s.connState.value).not.toBe('closed')
    es.emit('status', 'EXPIRED')
    expect(s.status.value).toBe('EXPIRED')
    expect(s.connState.value).toBe('closed')
  })

  it('ignores an unknown / non-enum status payload', () => {
    authStub.accessToken = 'jwt'
    const s = useInterviewStream()
    s.open(1)
    const es = FakeEventSource.last()
    es.emit('status', 'RUNNING')
    es.emit('status', '없는상태') // a stray Korean label must NOT clobber state
    expect(s.status.value).toBe('RUNNING')
    s.close()
  })
})

describe('useInterviewStream — design events', () => {
  it('upserts design sections by key and tracks approved', () => {
    authStub.accessToken = 'jwt'
    const s = useInterviewStream()
    s.open(1)
    const es = FakeEventSource.last()
    es.emit('design', { key: 'overview', title: '개요', body: '초안', approved: false })
    expect(s.designSections.value).toHaveLength(1)
    es.emit('design', { key: 'overview', title: '개요', body: '확정', approved: true })
    expect(s.designSections.value).toHaveLength(1)
    expect(s.designSections.value[0]).toMatchObject({ body: '확정', approved: true })
    es.emit('design', { key: 'data', title: '데이터', body: 'x', approved: false })
    expect(s.designSections.value).toHaveLength(2)
    s.close()
  })
})

describe('useInterviewStream — plan_ready/done', () => {
  it('captures the plan OBJECT and sets PLAN_READY on plan_ready event', () => {
    authStub.accessToken = 'jwt'
    const s = useInterviewStream()
    s.open(1)
    // Canonical wire payload: a JSON OBJECT { designMarkdown, planMarkdown, planJson }
    // where planJson is itself a JSON STRING (the SDK service sends JSON.stringify(array)).
    // The composable parses the outer object, then JSON.parses the inner planJson string.
    FakeEventSource.last().emit('plan_ready', {
      designMarkdown: '# 설계',
      planMarkdown: '# 플랜',
      planJson: JSON.stringify([{ title: 'T1' }]), // planJson arrives as a JSON STRING
    })
    expect(s.status.value).toBe('PLAN_READY')
    expect(s.plan.value).toMatchObject({
      designMarkdown: '# 설계',
      planMarkdown: '# 플랜',
    })
    // planJson is parsed from the string into an array on receipt
    expect(Array.isArray(s.plan.value!.planJson)).toBe(true)
    expect(s.plan.value!.planJson).toEqual([{ title: 'T1' }])
    s.close()
  })

  it('closes the stream on done', () => {
    authStub.accessToken = 'jwt'
    const s = useInterviewStream()
    s.open(1)
    const es = FakeEventSource.last()
    es.emit('done', {})
    expect(s.connState.value).toBe('closed')
  })
})

describe('useInterviewStream — reconnect', () => {
  it('reconnects after a transient error', () => {
    vi.useFakeTimers()
    authStub.accessToken = 'jwt'
    const s = useInterviewStream()
    s.open(1)
    expect(FakeEventSource.instances).toHaveLength(1)
    FakeEventSource.last().triggerError()
    expect(s.connState.value).toBe('reconnecting')
    vi.advanceTimersByTime(1000)
    expect(FakeEventSource.instances).toHaveLength(2)
    s.close()
    vi.useRealTimers()
  })

  it('stops reconnecting after close()', () => {
    vi.useFakeTimers()
    authStub.accessToken = 'jwt'
    const s = useInterviewStream()
    s.open(1)
    FakeEventSource.last().triggerError()
    s.close()
    vi.advanceTimersByTime(30000)
    expect(FakeEventSource.instances).toHaveLength(1)
    vi.useRealTimers()
  })
})

describe('useInterviewStream — hydrate (refresh resume)', () => {
  it('system/note 턴(예: 사용자 취소)은 assistant 질문이 아니라 system 노트로 시드한다', () => {
    // 새로고침 후 "사용자 취소"가 AI 말풍선으로 그려지던 표시 결함(2026-09-06 모바일 QA 부수 발견).
    authStub.accessToken = 'jwt'
    const s = useInterviewStream()
    s.hydrate({
      statusName: 'CANCELLED',
      turns: [
        { seq: 0, role: 'assistant', kind: 'question', content: 'Q1' },
        { seq: 1, role: 'system', kind: 'note', content: '사용자 취소' },
      ],
      plan: null,
    })
    expect(s.turns.value).toHaveLength(2)
    expect(s.turns.value[1]).toMatchObject({ seq: 1, role: 'system', kind: 'note', content: '사용자 취소' })
  })

  it('seeds turns (incl. user answers), status, and plan from a REST snapshot', () => {
    authStub.accessToken = 'jwt'
    const s = useInterviewStream()
    s.hydrate({
      statusName: 'AWAITING_INPUT',
      turns: [
        { seq: 1, role: 'assistant', kind: 'question', content: 'Q1' },
        { seq: 2, role: 'user', kind: 'answer', content: 'A1' },
        { seq: 3, role: 'assistant', kind: 'question', content: 'Q2' },
        { seq: 4, role: 'assistant', kind: 'design', content: '설계초안' },
      ],
      plan: { designMarkdown: '# 설계', planMarkdown: '# 플랜', planJson: JSON.stringify([{ title: 'T' }]) },
    })
    expect(s.turns.value.map((t) => t.content)).toEqual(['Q1', 'A1', 'Q2'])
    expect(s.turns.value.find((t) => t.role === 'user')).toMatchObject({ content: 'A1' })
    expect(s.designSections.value).toHaveLength(1)
    expect(s.designSections.value[0]).toMatchObject({ key: 'design-4', title: '설계', body: '설계초안' })
    expect(s.status.value).toBe('AWAITING_INPUT')
    expect(s.plan.value).toMatchObject({ designMarkdown: '# 설계', planMarkdown: '# 플랜' })
    expect(s.plan.value!.planJson).toEqual([{ title: 'T' }])
  })

  it('does not duplicate turns/designs when SSE replay re-sends the same seqs after hydrate', () => {
    authStub.accessToken = 'jwt'
    const s = useInterviewStream()
    s.hydrate({
      statusName: 'AWAITING_INPUT',
      turns: [
        { seq: 1, role: 'assistant', kind: 'question', content: 'Q1' },
        { seq: 4, role: 'assistant', kind: 'design', content: '설계초안' },
      ],
      plan: null,
    })
    s.open(1)
    const es = FakeEventSource.last()
    es.emit('question', { seq: 1, content: 'Q1' })
    es.emit('design', { key: 'design-4', title: '설계', body: '설계초안', approved: false })
    expect(s.turns.value).toHaveLength(1)
    expect(s.designSections.value).toHaveLength(1)
    s.close()
  })

  it('no-ops on a null/empty snapshot (fresh session)', () => {
    authStub.accessToken = 'jwt'
    const s = useInterviewStream()
    s.hydrate(null as any)
    s.hydrate({})
    expect(s.turns.value).toHaveLength(0)
    expect(s.status.value).toBeNull()
    expect(s.plan.value).toBeNull()
  })

  it('keeps a hydrated PLAN_READY status when SSE replay re-emits prior questions', () => {
    authStub.accessToken = 'jwt'
    const s = useInterviewStream()
    s.hydrate({
      statusName: 'PLAN_READY',
      turns: [
        { seq: 1, role: 'assistant', kind: 'question', content: 'Q1' },
        { seq: 2, role: 'user', kind: 'answer', content: 'A1' },
        { seq: 3, role: 'assistant', kind: 'design', content: '설계초안' },
      ],
      plan: { designMarkdown: '# 설계', planMarkdown: '# 플랜', planJson: '[]' },
    })
    expect(s.status.value).toBe('PLAN_READY')
    s.open(1)
    const es = FakeEventSource.last()
    // open()의 replay가 이미 답변된 이전 질문(seq 1)을 재전송 — status를 덮으면 안 됨
    es.emit('question', { seq: 1, content: 'Q1' })
    expect(s.status.value).toBe('PLAN_READY') // 회귀 가드: AWAITING_INPUT로 떨어지면 안 됨
    expect(s.plan.value).not.toBeNull()
    s.close()
  })

  it('flips to AWAITING_INPUT when a genuinely new question arrives live', () => {
    authStub.accessToken = 'jwt'
    const s = useInterviewStream()
    s.hydrate({ statusName: 'RUNNING', turns: [], plan: null })
    s.open(1)
    FakeEventSource.last().emit('question', { seq: 1, content: '새 질문' }) // 신규 seq
    expect(s.status.value).toBe('AWAITING_INPUT')
    s.close()
  })
})

describe('useInterviewStream — activity events (진행 미리보기)', () => {
  it('tool 라인·narration·thinking 델타를 pending에 누적한다', () => {
    authStub.accessToken = 'jwt'
    const s = useInterviewStream()
    s.open(1)
    const es = FakeEventSource.last()
    es.emit('activity', {
      events: [
        { seq: 1, type: 'tool', label: 'Read', detail: 'src/pages/login.vue' },
        { seq: 2, type: 'text', content: '이제 ' },
      ],
    })
    es.emit('activity', {
      events: [
        { seq: 3, type: 'text', content: '인증 흐름을 확인합니다' },
        { seq: 4, type: 'thinking', content: 'auth flow…' },
      ],
    })
    expect(s.pending.value).not.toBeNull()
    expect(s.pending.value!.activities).toEqual([{ label: 'Read', detail: 'src/pages/login.vue' }])
    expect(s.pending.value!.narration).toBe('이제 인증 흐름을 확인합니다')
    expect(s.pending.value!.thinking).toBe('auth flow…')
    s.close()
  })

  it('tool 라인은 최근 30건만 유지한다(오래된 것 제거)', () => {
    authStub.accessToken = 'jwt'
    const s = useInterviewStream()
    s.open(1)
    const es = FakeEventSource.last()
    const events = Array.from({ length: 31 }, (_, i) => ({
      seq: i + 1,
      type: 'tool',
      label: `T${i + 1}`,
    }))
    es.emit('activity', { events })
    expect(s.pending.value!.activities).toHaveLength(30)
    expect(s.pending.value!.activities[0].label).toBe('T2') // T1 탈락
    s.close()
  })

  it('신규 question 도착 시 pending 소거 — replay 중복 question은 소거하지 않는다', () => {
    authStub.accessToken = 'jwt'
    const s = useInterviewStream()
    s.open(1)
    const es = FakeEventSource.last()
    es.emit('question', { seq: 1, content: 'Q1' })
    es.emit('activity', { events: [{ seq: 1, type: 'text', content: '다음 질문 준비…' }] })
    expect(s.pending.value).not.toBeNull()
    es.emit('question', { seq: 1, content: 'Q1' }) // replay dup — pending 유지
    expect(s.pending.value).not.toBeNull()
    es.emit('question', { seq: 2, content: 'Q2' }) // 신규 — 소거
    expect(s.pending.value).toBeNull()
    s.close()
  })

  it('plan_ready·터미널 status·done에서 pending 소거', () => {
    authStub.accessToken = 'jwt'
    const s = useInterviewStream()
    s.open(1)
    const es = FakeEventSource.last()
    es.emit('activity', { events: [{ seq: 1, type: 'text', content: 'x' }] })
    es.emit('plan_ready', { designMarkdown: '#d', planMarkdown: '#p', planJson: '[]' })
    expect(s.pending.value).toBeNull()
    es.emit('activity', { events: [{ seq: 2, type: 'text', content: 'y' }] })
    es.emit('status', 'FAILED') // 터미널 → close() 경유 소거
    expect(s.pending.value).toBeNull()
  })

  it('깨진 activity 페이로드는 무시한다', () => {
    authStub.accessToken = 'jwt'
    const s = useInterviewStream()
    s.open(1)
    const es = FakeEventSource.last()
    es.emit('activity', 'not-json{')
    es.emit('activity', { nothing: true })
    expect(s.pending.value).toBeNull()
    s.close()
  })
})

describe('useInterviewStream — note 이벤트 · 턴 첨부 (스펙 2026-09-13 §5.3·§7)', () => {
  it('note 이벤트({seq,content})는 system/note 턴으로 쌓이고 status·pending은 건드리지 않는다', () => {
    authStub.accessToken = 'jwt'
    const s = useInterviewStream()
    s.open(1, '/api/questions')
    const es = FakeEventSource.last()
    es.emit('status', 'QUEUED')
    es.emit('activity', { events: [{ seq: 1, type: 'text', content: '읽는 중' }] })
    es.emit('note', { seq: 3, content: 'MCP 도구 변경: github' })
    expect(s.turns.value).toEqual([
      { seq: 3, role: 'system', kind: 'note', content: 'MCP 도구 변경: github' },
    ])
    expect(s.status.value).toBe('QUEUED')
    expect(s.pending.value).not.toBeNull()
    s.close()
  })

  it('note는 seq로 dedup되어 replay(재연결·hydrate 뒤)에 중복되지 않고, 깨진 페이로드는 무시한다', () => {
    authStub.accessToken = 'jwt'
    const s = useInterviewStream()
    s.hydrate({
      statusName: 'AWAITING_INPUT',
      turns: [{ seq: 3, role: 'system', kind: 'note', content: 'MCP 도구 변경: github' }],
    })
    s.open(1, '/api/questions')
    const es = FakeEventSource.last()
    es.emit('note', { seq: 3, content: 'MCP 도구 변경: github' })
    es.emit('note', 'not-json{')
    es.emit('note', { content: 'seq 없음' })
    expect(s.turns.value).toHaveLength(1)
    expect(s.status.value).toBe('AWAITING_INPUT')
    s.close()
  })

  it('hydrate는 user 턴의 attachments를 그대로 싣고, 첨부 없는 턴에는 키를 만들지 않는다', () => {
    authStub.accessToken = 'jwt'
    const s = useInterviewStream()
    const att = { id: 5, fileName: '설계.docx', contentType: null, sizeBytes: 2048 }
    s.hydrate({
      statusName: 'AWAITING_INPUT',
      turns: [
        { seq: 1, role: 'assistant', kind: 'question', content: 'Q1' },
        { seq: 2, role: 'user', kind: 'answer', content: 'A1', attachments: [att] },
        { seq: 3, role: 'user', kind: 'answer', content: 'A2', attachments: [] },
      ],
      plan: null,
    })
    expect(s.turns.value[1]).toEqual({
      seq: 2,
      role: 'user',
      kind: 'answer',
      content: 'A1',
      attachments: [att],
    })
    expect(s.turns.value[0]).not.toHaveProperty('attachments')
    expect(s.turns.value[2]).not.toHaveProperty('attachments')
  })
})

describe('useInterviewStream — mockup 이벤트 (스펙 2026-11-03 인터뷰 목업)', () => {
  const m = (over: Record<string, unknown> = {}) => ({
    id: 1,
    n: 1,
    name: 'a',
    version: 1,
    title: 'A안',
    description: null,
    turnSeq: null,
    turnKind: null,
    ...over,
  })

  it('스냅샷 mockups로 시드하고 replay와 id로 합쳐진다', () => {
    authStub.accessToken = 'jwt'
    const s = useInterviewStream()
    s.hydrate({ mockups: [m({ turnSeq: 4, turnKind: 'question' })] } as any)
    expect(s.mockups.value).toHaveLength(1)
    s.open(1)
    FakeEventSource.last().emit('mockup', m({ turnSeq: 4, turnKind: 'question' }))
    expect(s.mockups.value).toHaveLength(1)
    const t = useInterviewStream()
    t.hydrate({ statusName: 'QUEUED' })
    t.hydrate({ mockups: null })
    expect(t.mockups.value).toEqual([])
    s.close()
  })

  it('mockup 이벤트: 같은 id면 turnSeq를 갱신한다', () => {
    authStub.accessToken = 'jwt'
    const s = useInterviewStream()
    s.open(1)
    const es = FakeEventSource.last()
    es.emit('mockup', m())
    es.emit('mockup', m({ turnSeq: 4, turnKind: 'question' }))
    expect(s.mockups.value).toHaveLength(1)
    expect(s.mockups.value[0].turnSeq).toBe(4)
    s.close()
  })

  it('status 이벤트가 오면 묶이지 않은 목업을 지운다', () => {
    authStub.accessToken = 'jwt'
    const s = useInterviewStream()
    s.open(1)
    const es = FakeEventSource.last()
    es.emit('mockup', m())
    es.emit('status', 'QUEUED')
    expect(s.mockups.value).toEqual([])
    s.close()
  })

  it('묶인 목업은 status 뒤에도 남는다', () => {
    authStub.accessToken = 'jwt'
    const s = useInterviewStream()
    s.open(1)
    const es = FakeEventSource.last()
    es.emit('mockup', m({ turnSeq: 4, turnKind: 'question' }))
    es.emit('status', 'QUEUED')
    expect(s.mockups.value).toHaveLength(1)
    s.close()
  })
})

describe('useInterviewStream — suggestion 이벤트 (질문 세션 대화 중 제안)', () => {
  const sg = (over: Partial<SessionSuggestion> = {}): SessionSuggestion => ({
    id: 5,
    turnSeq: 2,
    kind: 'DB',
    status: 'PENDING',
    reason: '확인 필요',
    targets: [],
    dbConnectionId: null,
    repoCatalogId: null,
    repoAlias: null,
    defaultBranch: null,
    dbOptions: [],
    dbSlotsLeft: 3,
    refSlotsLeft: 3,
    ...over,
  })

  it('스냅샷의 suggestions로 채운다', () => {
    authStub.accessToken = 'jwt'
    const s = useInterviewStream()
    s.hydrate({ suggestions: [sg({ id: 5 }), sg({ id: 6, kind: 'REF_REPO' })] })
    expect(s.suggestions.value.map((g: SessionSuggestion) => g.id)).toEqual([5, 6])
    s.open(1)
    // replay가 같은 id를 다른 상태로 보내면 덧붙지 않고 교체된다 — 스냅샷에서 온 6은 그대로 남는다
    FakeEventSource.last().emit('suggestion', sg({ id: 5, status: 'ACCEPTED' }))
    expect(s.suggestions.value.map((g: SessionSuggestion) => `${g.id}:${g.status}`)).toEqual(['5:ACCEPTED', '6:PENDING'])
    const t = useInterviewStream()
    t.hydrate({ suggestions: null })
    t.hydrate({ statusName: 'QUEUED' })
    expect(t.suggestions.value).toEqual([])
    s.close()
  })

  it('끊겼다가 다시 열릴 때만 onReconnected를 부른다', () => {
    vi.useFakeTimers()
    authStub.accessToken = 'jwt'
    const onReconnected = vi.fn()
    const s = useInterviewStream({ onReconnected })
    s.open(1)
    FakeEventSource.last().triggerOpen() // 첫 연결 — 부르지 않는다
    expect(onReconnected).not.toHaveBeenCalled()
    FakeEventSource.last().triggerError()
    vi.advanceTimersByTime(1000)
    FakeEventSource.last().triggerOpen()
    expect(s.connState.value).toBe('open')
    expect(onReconnected).toHaveBeenCalledTimes(1)
    s.close()
    vi.useRealTimers()
  })

  it('hydrateSuggestions는 제안만 덮어쓰고 턴·상태는 건드리지 않는다', () => {
    authStub.accessToken = 'jwt'
    const s = useInterviewStream()
    s.hydrate({ statusName: 'QUEUED', turns: [{ seq: 1, role: 'assistant', kind: 'question', content: 'Q1' }], suggestions: [sg()] })
    s.hydrateSuggestions({
      statusName: 'AWAITING_INPUT',
      turns: [{ seq: 2, role: 'user', kind: 'answer', content: 'A1' }],
      suggestions: [sg({ status: 'ACCEPTED' }), sg({ id: 9 })],
    })
    expect(s.suggestions.value.map((g: SessionSuggestion) => `${g.id}:${g.status}`)).toEqual(['5:ACCEPTED', '9:PENDING'])
    expect(s.turns.value).toHaveLength(1)
    expect(s.status.value).toBe('QUEUED')
    s.hydrateSuggestions(null)
    s.hydrateSuggestions({ suggestions: null })
    expect(s.suggestions.value).toHaveLength(2)
  })

  it('hydrateSuggestions는 이미 결정된 제안을 늦게 온 PENDING으로 되돌리지 않는다', () => {
    authStub.accessToken = 'jwt'
    const s = useInterviewStream()
    s.open(1)
    FakeEventSource.last().emit('suggestion', sg({ status: 'DISMISSED' }))
    s.hydrateSuggestions({ suggestions: [sg(), sg({ id: 9 })] })
    expect(s.suggestions.value.map((g: SessionSuggestion) => `${g.id}:${g.status}`)).toEqual(['5:DISMISSED', '9:PENDING'])
    s.close()
  })

  it('suggestion 이벤트가 같은 id를 교체한다', () => {
    authStub.accessToken = 'jwt'
    const s = useInterviewStream()
    s.open(1)
    const es = FakeEventSource.last()
    es.emit('suggestion', sg())
    es.emit('suggestion', sg({ status: 'ACCEPTED' }))
    expect(s.suggestions.value).toHaveLength(1)
    expect(s.suggestions.value[0].status).toBe('ACCEPTED')
    s.close()
  })

  it('모양이 틀린 suggestion 이벤트는 무시한다', () => {
    authStub.accessToken = 'jwt'
    const s = useInterviewStream()
    s.open(1)
    const es = FakeEventSource.last()
    es.emit('suggestion', 'not-json-object')
    es.emit('suggestion', null)
    es.emit('suggestion', { id: 'x' })
    es.emit('suggestion', [1])
    expect(s.suggestions.value).toEqual([])
    s.close()
  })
})
