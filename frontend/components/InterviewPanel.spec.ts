import { mount, flushPromises } from '@vue/test-utils'
import { describe, it, expect, afterEach, vi } from 'vitest'
import { h } from 'vue'
import InterviewPanel from './InterviewPanel.vue'
import { FakeEventSource } from '../test/mocks/eventsource'
import { authStub, useApiMock } from '../test/mocks/nuxt'
import { FORM_SURFACE_GOLDEN } from '../test/fixtures/formSurface'
import { parseSurface } from '../composables/a2uiForm'

// 폼 검증이 입력·재렌더마다 다시 도는지 세려고 parseSurface만 감싼다 — 동작은 그대로 통과시킨다.
vi.mock('../composables/a2uiForm', async (importOriginal) => {
  const actual = await importOriginal<typeof import('../composables/a2uiForm')>()
  return { ...actual, parseSurface: vi.fn(actual.parseSurface) }
})

async function mountPanel(
  sessionId = 5,
  snapshot: any = { statusName: null, turns: [], plan: null },
  props: Record<string, unknown> = {},
) {
  authStub.accessToken = 'jwt'
  useApiMock.mockResolvedValueOnce(snapshot) // onMounted의 GET /{id}가 소비
  const w = mount(InterviewPanel, { props: { sessionId, ...props } })
  await flushPromises() // 마운트 스냅샷 GET 해소 + hydrate 완료
  return w
}

describe('InterviewPanel — transcript', () => {
  it('renders assistant question turns from the stream', async () => {
    const w = await mountPanel()
    FakeEventSource.last().emit('question', { seq: 1, content: '트리거가 뭔가요?' })
    await flushPromises()
    expect(w.text()).toContain('트리거가 뭔가요?')
    w.unmount()
  })
})

describe('InterviewPanel — design sections', () => {
  it('shows a check icon for approved sections', async () => {
    const w = await mountPanel()
    FakeEventSource.last().emit('design', {
      key: 'overview',
      title: '개요',
      body: '확정안',
      approved: true,
    })
    await flushPromises()
    expect(w.text()).toContain('개요')
    expect(w.html()).toContain('check_circle')
    w.unmount()
  })
})

describe('InterviewPanel — answer flow', () => {
  it('POSTs the answer with replyToSeq, optimistically appends a user turn, clears input', async () => {
    const w = await mountPanel(9)
    FakeEventSource.last().emit('question', { seq: 3, content: '범위는?' })
    await flushPromises()

    await w.find('textarea').setValue('대시보드만 추가합니다')
    await w.find('[data-test="send-answer"]').trigger('click')
    await flushPromises()

    expect(useApiMock).toHaveBeenCalledWith('/api/interviews/9/answer', {
      method: 'POST',
      body: { answer: '대시보드만 추가합니다', replyToSeq: 3 },
    })
    expect(w.text()).toContain('대시보드만 추가합니다')
    expect((w.find('textarea').element as HTMLTextAreaElement).value).toBe('')
    w.unmount()
  })

  it('disables send when not AWAITING_INPUT', async () => {
    const w = await mountPanel(9)
    // Canonical wire payload: bare English enum name.
    FakeEventSource.last().emit('status', 'RUNNING')
    await flushPromises()
    const btn = w.find('[data-test="send-answer"]')
    expect(btn.attributes('disabled')).toBeDefined()
    w.unmount()
  })
})

describe('InterviewPanel — confirm flow', () => {
  it('enables 구현 진행 only at PLAN_READY and emits confirmed with taskId', async () => {
    const w = await mountPanel(9)
    const es = FakeEventSource.last()

    // Before plan_ready: button is disabled.
    es.emit('design', { key: 'a', title: 'A', body: 'b', approved: true })
    await flushPromises()
    let reg = w.find('[data-test="confirm"]')
    expect(reg.attributes('disabled')).toBeDefined()

    es.emit('plan_ready', { designMarkdown: 'd', planMarkdown: 'p', planJson: JSON.stringify([]) })
    await flushPromises()
    reg = w.find('[data-test="confirm"]')
    expect(reg.attributes('disabled')).toBeUndefined()

    const vm = w.vm as unknown as { $q: { notify: (opts: unknown) => void } }
    const notifySpy = vi.spyOn(vm.$q, 'notify')

    useApiMock.mockResolvedValueOnce({ taskId: 123 }) // 이제 다음 useApi 호출(confirm POST)이 소비
    await reg.trigger('click')
    await flushPromises()

    expect(useApiMock).toHaveBeenCalledWith('/api/interviews/9/confirm', {
      method: 'POST',
      body: { designRequested: false, implementationMode: 'REVIEW' },
    })
    expect(notifySpy).toHaveBeenCalledWith({ type: 'positive', message: '확정 완료 — 구현 큐에 진입했습니다' })
    expect(w.emitted('confirmed')?.[0]).toEqual([123])
    notifySpy.mockRestore()
    w.unmount()
  })

  it('sends designRequested: true when the 디자인 단계 포함 toggle is on', async () => {
    const w = await mountPanel(9)
    const es = FakeEventSource.last()
    es.emit('plan_ready', { designMarkdown: 'd', planMarkdown: 'p', planJson: JSON.stringify([]) })
    await flushPromises()

    await w.find('.q-toggle').trigger('click')
    await flushPromises()

    const vm = w.vm as unknown as { $q: { notify: (opts: unknown) => void } }
    const notifySpy = vi.spyOn(vm.$q, 'notify')

    useApiMock.mockResolvedValueOnce({ taskId: 124 })
    await w.find('[data-test="confirm"]').trigger('click')
    await flushPromises()

    expect(useApiMock).toHaveBeenCalledWith('/api/interviews/9/confirm', {
      method: 'POST',
      body: { designRequested: true, implementationMode: 'REVIEW' },
    })
    expect(notifySpy).toHaveBeenCalledWith({ type: 'positive', message: '확정 완료 — 디자인 큐에 진입했습니다' })
    notifySpy.mockRestore()
    w.unmount()
  })

  it('알림은 확정을 보낸 시점의 토글 값을 따른다 — 응답 대기 중 토글을 꺼도 디자인 큐 알림', async () => {
    const w = await mountPanel(9)
    const es = FakeEventSource.last()
    es.emit('plan_ready', { designMarkdown: 'd', planMarkdown: 'p', planJson: JSON.stringify([]) })
    await flushPromises()

    await w.find('.q-toggle').trigger('click') // 켬
    await flushPromises()

    const vm = w.vm as unknown as { $q: { notify: (opts: unknown) => void } }
    const notifySpy = vi.spyOn(vm.$q, 'notify')

    let resolveConfirm!: (v: { taskId: number }) => void
    useApiMock.mockReturnValueOnce(new Promise((resolve) => { resolveConfirm = resolve })) // 응답 전까지 대기
    await w.find('[data-test="confirm"]').trigger('click')
    await flushPromises()
    expect(useApiMock).toHaveBeenCalledWith('/api/interviews/9/confirm', {
      method: 'POST',
      body: { designRequested: true, implementationMode: 'REVIEW' },
    })

    await w.find('.q-toggle').trigger('click') // 응답 전에 끔
    await flushPromises()
    resolveConfirm({ taskId: 126 })
    await flushPromises()

    expect(notifySpy).toHaveBeenCalledWith({ type: 'positive', message: '확정 완료 — 디자인 큐에 진입했습니다' })
    expect(notifySpy).not.toHaveBeenCalledWith({ type: 'positive', message: '확정 완료 — 구현 큐에 진입했습니다' })
    expect(w.emitted('confirmed')?.[0]).toEqual([126])
    notifySpy.mockRestore()
    w.unmount()
  })

  it('sends the chosen implementation mode (default REVIEW, switchable to SDD)', async () => {
    const w = await mountPanel(9)
    const es = FakeEventSource.last()
    es.emit('plan_ready', { designMarkdown: 'd', planMarkdown: 'p', planJson: JSON.stringify([]) })
    await flushPromises()
    expect(w.find('[data-test="impl-mode-description"]').text()).toContain('리뷰 1회')

    await w.find('[data-test="impl-mode-SDD"]').trigger('click')
    await flushPromises()
    useApiMock.mockResolvedValueOnce({ taskId: 125 })
    await w.find('[data-test="confirm"]').trigger('click')
    await flushPromises()

    expect(useApiMock).toHaveBeenCalledWith('/api/interviews/9/confirm', {
      method: 'POST',
      body: { designRequested: false, implementationMode: 'SDD' },
    })
    w.unmount()
  })

  it('hides the mode picker for read-only viewers', async () => {
    const w = await mountPanel(9, { statusName: null, turns: [], plan: null }, { readonly: true })
    expect(w.find('[data-test="impl-mode-picker"]').exists()).toBe(false)
    w.unmount()
  })
})

describe('InterviewPanel — plan_ready design display', () => {
  it('renders plan.designMarkdown when plan_ready arrives', async () => {
    const w = await mountPanel(9)
    FakeEventSource.last().emit('plan_ready', {
      designMarkdown: '# 설계본문XYZ',
      planMarkdown: '# 플랜',
      planJson: JSON.stringify([]),
    })
    await flushPromises()
    expect(w.text()).toContain('설계본문XYZ')
    expect(w.text()).toContain('설계 문서')
    w.unmount()
  })
})

describe('InterviewPanel — terminal states', () => {
  it('shows an expired banner from the bare EXPIRED status', async () => {
    const w = await mountPanel(9)
    // Canonical wire payload: bare English enum name.
    FakeEventSource.last().emit('status', 'EXPIRED')
    await flushPromises()
    expect(w.text()).toContain('만료')
    w.unmount()
  })

  it('renders the Korean badge label (not the raw English enum) for AWAITING_INPUT', async () => {
    const w = await mountPanel(9)
    FakeEventSource.last().emit('status', 'AWAITING_INPUT')
    await flushPromises()
    const txt = w.text()
    expect(txt).toContain('입력 대기') // Korean label, display-only
    expect(txt).not.toContain('AWAITING_INPUT') // raw enum name must not surface
    w.unmount()
  })

  it('shows a failed banner from the bare FAILED status', async () => {
    const w = await mountPanel(9)
    FakeEventSource.last().emit('status', 'FAILED')
    await flushPromises()
    expect(w.text()).toContain('인터뷰 실패')
    w.unmount()
  })

  // doFail은 터미널 전이라 FAILED 세션의 마지막 턴은 항상 그 실패 노트다 — 배너는 그걸 그대로 쓴다.
  it('shows the failure reason from the note the server pushes before FAILED', async () => {
    const w = await mountPanel(9)
    FakeEventSource.last().emit('note', { seq: 0, content: '인터뷰 실패: OAuth 세션 만료' })
    FakeEventSource.last().emit('status', 'FAILED')
    await flushPromises()
    expect(w.text()).toContain('OAuth 세션 만료')
    expect(w.text()).not.toContain('알 수 없는 오류')
    w.unmount()
  })

  it('shows the failure reason after a reload (hydrated snapshot, no live events)', async () => {
    const w = await mountPanel(9, {
      statusName: 'FAILED',
      turns: [{ seq: 0, role: 'system', kind: 'note', content: '인터뷰 실패: 디스크 부족' }],
      plan: null,
    })
    expect(w.text()).toContain('디스크 부족')
    expect(w.text()).not.toContain('알 수 없는 오류')
    w.unmount()
  })

  // 배너가 실패 노트를 보여주는 동안 대화 칩까지 같은 문장을 반복하지 않는다 (라이브 검증 2026-09-22에서 발견).
  it('does not repeat the failure note as a transcript chip while the banner shows it', async () => {
    const w = await mountPanel(9, {
      statusName: 'FAILED',
      turns: [
        { seq: 0, role: 'assistant', kind: 'question', content: '범위는?' },
        { seq: 1, role: 'system', kind: 'note', content: '인터뷰 실패: 디스크 부족' },
      ],
      plan: null,
    })
    expect(w.text().split('디스크 부족').length - 1).toBe(1) // 배너 1회만
    expect(w.findAll('.system-note')).toHaveLength(0)
    expect(w.text()).toContain('범위는?') // 나머지 대화는 그대로
    w.unmount()
  })

  it('keeps ordinary system notes (e.g. MCP change) as chips while the session is alive', async () => {
    const w = await mountPanel(9)
    FakeEventSource.last().emit('question', { seq: 0, content: '범위는?' })
    FakeEventSource.last().emit('note', { seq: 1, content: 'MCP 변경: obsidian 추가' })
    await flushPromises()
    expect(w.findAll('.system-note')).toHaveLength(1)
    expect(w.text()).toContain('MCP 변경: obsidian 추가')
    w.unmount()
  })

  it('falls back to the generic message when a FAILED session carries no note', async () => {
    const w = await mountPanel(9)
    FakeEventSource.last().emit('question', { seq: 0, content: '범위는?' })
    FakeEventSource.last().emit('status', 'FAILED')
    await flushPromises()
    expect(w.text()).toContain('알 수 없는 오류')
    w.unmount()
  })
})

describe('InterviewPanel — typing indicator', () => {
  it('shows the typing indicator while RUNNING and hides it once AWAITING_INPUT', async () => {
    const w = await mountPanel()
    FakeEventSource.last().emit('status', 'RUNNING')
    await flushPromises()
    expect(w.find('[data-test="typing-indicator"]').exists()).toBe(true)

    FakeEventSource.last().emit('question', { seq: 1, content: '범위는?' })
    await flushPromises()
    expect(w.find('[data-test="typing-indicator"]').exists()).toBe(false)
    w.unmount()
  })

  it('hides the typing indicator at PLAN_READY and on terminal states', async () => {
    const w = await mountPanel()
    FakeEventSource.last().emit('plan_ready', {
      designMarkdown: 'd',
      planMarkdown: 'p',
      planJson: JSON.stringify([]),
    })
    await flushPromises()
    expect(w.find('[data-test="typing-indicator"]').exists()).toBe(false)

    FakeEventSource.last().emit('status', 'EXPIRED')
    await flushPromises()
    expect(w.find('[data-test="typing-indicator"]').exists()).toBe(false)
    w.unmount()
  })
})

describe('InterviewPanel — cancel flow', () => {
  // q-dialog는 <body>로 teleport되므로 잔여 노드를 정리한다.
  afterEach(() => {
    document.querySelectorAll('.q-dialog').forEach((n) => n.remove())
  })

  it('opens a confirm dialog and only cancels after 취소하기', async () => {
    const w = await mountPanel(7)
    FakeEventSource.last().emit('status', 'RUNNING')
    await flushPromises()

    await w.find('[data-test="cancel-interview"]').trigger('click')
    await flushPromises()
    const confirm = document.querySelector('[data-test="cancel-confirm"]') as HTMLElement | null
    expect(confirm).toBeTruthy()

    confirm!.click()
    await flushPromises()
    expect(useApiMock).toHaveBeenCalledWith('/api/interviews/7/cancel', { method: 'POST' })
    expect(w.emitted('close')).toBeTruthy()
    w.unmount()
  })

  it('does not cancel when 계속하기 is chosen', async () => {
    const w = await mountPanel(7)
    FakeEventSource.last().emit('status', 'RUNNING')
    await flushPromises()

    await w.find('[data-test="cancel-interview"]').trigger('click')
    await flushPromises()
    const keep = document.querySelector('[data-test="cancel-keep"]') as HTMLElement | null
    expect(keep).toBeTruthy()

    keep!.click()
    await flushPromises()
    expect(useApiMock).not.toHaveBeenCalledWith('/api/interviews/7/cancel', { method: 'POST' })
    expect(w.emitted('close')).toBeFalsy()
    w.unmount()
  })
})

describe('InterviewPanel — terminal close', () => {
  it('shows a 닫기 button on FAILED that emits close', async () => {
    const w = await mountPanel()
    FakeEventSource.last().emit('status', 'FAILED')
    await flushPromises()
    const close = w.find('[data-test="close-interview"]')
    expect(close.exists()).toBe(true)
    await close.trigger('click')
    expect(w.emitted('close')).toBeTruthy()
    w.unmount()
  })
})

describe('InterviewPanel — refresh resume (snapshot hydration)', () => {
  it('fetches GET /{id} on mount and renders prior conversation incl. my answers', async () => {
    const w = await mountPanel(9, {
      statusName: 'AWAITING_INPUT',
      turns: [
        { seq: 1, role: 'assistant', kind: 'question', content: '인증 방식은?' },
        { seq: 2, role: 'user', kind: 'answer', content: 'OAuth2 입니다' },
        { seq: 3, role: 'assistant', kind: 'question', content: '토큰 TTL은?' },
      ],
      plan: null,
    })
    expect(useApiMock).toHaveBeenCalledWith('/api/interviews/9')
    expect(w.text()).toContain('인증 방식은?')
    expect(w.text()).toContain('OAuth2 입니다')
    expect(w.text()).toContain('토큰 TTL은?')
    expect(w.text()).toContain('입력 대기')
    w.unmount()
  })

  it('shows a non-cancelling 나중에 button on a non-terminal session that emits close', async () => {
    const w = await mountPanel(9, { statusName: 'AWAITING_INPUT', turns: [], plan: null })
    const later = w.find('[data-test="later-interview"]')
    expect(later.exists()).toBe(true)
    await later.trigger('click')
    expect(w.emitted('close')).toBeTruthy()
    expect(useApiMock).toHaveBeenCalledTimes(1)
    expect(useApiMock).toHaveBeenCalledWith('/api/interviews/9')
    w.unmount()
  })

  it('still opens the stream and renders live events when the snapshot fetch fails', async () => {
    authStub.accessToken = 'jwt'
    useApiMock.mockRejectedValueOnce(new Error('500')) // 마운트 스냅샷 GET 실패(비치명)
    const w = mount(InterviewPanel, { props: { sessionId: 9 } })
    await flushPromises()
    // 스냅샷 실패에도 stream.open은 호출되어 라이브 질문을 받는다
    FakeEventSource.last().emit('question', { seq: 1, content: '폴백 질문' })
    await flushPromises()
    expect(w.text()).toContain('폴백 질문')
    w.unmount()
  })

  // 스냅샷이 실패하면 hydrate가 seq를 먼저 채워 주지 않아 replay만으로 판단해야 한다. 서버는 system 턴을 note로
  // replay하고(InterviewApiIntegrationTest가 와이어 고정), 패널은 이를 AI 말풍선이 아닌 노트 칩으로 그리며 입력 대기로 넘기지 않는다.
  it('renders a replayed system note as a note chip without flipping to 입력 대기 when the snapshot fetch fails', async () => {
    authStub.accessToken = 'jwt'
    useApiMock.mockRejectedValueOnce(new Error('500'))
    const w = mount(InterviewPanel, { props: { sessionId: 9 } })
    await flushPromises()
    FakeEventSource.last().emit('note', { seq: 1, content: '사용자 취소' })
    await flushPromises()
    expect(w.findAll('.system-note').map((n) => n.text())).toEqual(['사용자 취소'])
    expect(w.findAll('.bubble.assistant')).toHaveLength(0)
    expect(w.find('.q-badge').text()).toBe('연결 중')
    expect(w.emitted('status')?.flat()).not.toContain('AWAITING_INPUT')
    w.unmount()
  })
})

describe('InterviewPanel — 확정 / 읽기 전용', () => {
  it('플랜 완료 후 확정하면 /confirm을 호출한다', async () => {
    const w = await mountPanel(9, {
      statusName: 'PLAN_READY',
      turns: [],
      plan: { designMarkdown: '# 설계', planMarkdown: '# 플랜', planJson: '[]' },
    })

    useApiMock.mockResolvedValueOnce({ taskId: 42 })
    await w.find('[data-test="confirm"]').trigger('click')
    await flushPromises()

    expect(useApiMock).toHaveBeenCalledWith('/api/interviews/9/confirm', {
      method: 'POST',
      body: { designRequested: false, implementationMode: 'REVIEW' },
    })
    expect(w.emitted('confirmed')).toBeTruthy()
    w.unmount()
  })

  it('readonly면 답변 입력·확정 버튼을 렌더하지 않는다', async () => {
    authStub.accessToken = 'jwt'
    useApiMock.mockResolvedValueOnce({
      statusName: 'AWAITING_INPUT',
      turns: [{ seq: 1, role: 'assistant', kind: 'question', content: '범위는?' }],
      plan: null,
    })
    const w = mount(InterviewPanel, { props: { sessionId: 9, readonly: true } })
    await flushPromises()

    expect(w.text()).toContain('범위는?')          // 대화는 보인다
    expect(w.find('textarea').exists()).toBe(false) // 입력창은 없다
    expect(w.find('[data-test="send-answer"]').exists()).toBe(false)
    expect(w.find('[data-test="confirm"]').exists()).toBe(false)
    w.unmount()
  })
})

// 확정 화면의 구현 참조 (작업 스펙 2026-10-24 §7.5) — 작업 상세가 폴링하는 세션 참조(sessionRefRepos)를 서버의 확정 복사 규칙(§4.6)으로 나눈다
describe('InterviewPanel — 확정 화면 참조', () => {
  const PLAN_READY = {
    statusName: 'PLAN_READY',
    turns: [],
    plan: { designMarkdown: '# 설계', planMarkdown: '# 플랜', planJson: '[]' },
  }
  const PINNED = { catalogId: 2, alias: '옛앱', branch: 'release/6.5', sha: 'a1b2c3d4e5f60718293a4b5c6d7e8f9012345678', fetchedAt: '2026-10-24T01:00:00Z', error: null }
  const PINNED2 = { catalogId: 4, alias: '옛앱2', branch: 'main', sha: 'f0e1d2c3b4a5968778695a4b3c2d1e0f12345678', fetchedAt: '2026-10-24T01:00:00Z', error: null }
  const NO_SHA = { catalogId: 5, alias: '인증 서버', branch: 'develop', sha: null, fetchedAt: null, error: 'fatal: Remote branch develop not found' }
  /** a가 b보다 문서에서 앞에 있는가 */
  const precedes = (a: Element, b: Element) => !!(a.compareDocumentPosition(b) & Node.DOCUMENT_POSITION_FOLLOWING)

  it.each([false, true])(
    '확정 화면: 구현에 쓸 참조 (이 커밋으로 고정) — 고정 칩 2개 · stale/dropped 경고 줄, readonly에도 보인다 (readonly=%s)',
    async (readonly) => {
      const w = await mountPanel(9, PLAN_READY, { readonly, sessionRefRepos: [PINNED, { ...PINNED2, error: 'x' }, NO_SHA] })
      const box = w.find('[data-test="confirm-refs"]')
      expect(box.exists()).toBe(true)
      expect(box.text()).toContain('구현에 쓸 참조 (이 커밋으로 고정)')
      const chips = box.findAll('[data-test="ref-chip"]')
      expect(chips.map((c) => c.attributes('data-state'))).toEqual(['pinned', 'pinned']) // 마지막 턴 실패도 고정 커밋으로 넘어간다
      expect(chips[0]!.text()).toContain('📚 옛앱 · release/6.5@a1b2c3d')
      expect(chips[1]!.text()).toContain('📚 옛앱2 · main@f0e1d2c')
      expect(box.findAll('.q-chip__icon--remove')).toHaveLength(0) // 읽기 전용
      expect(box.findAll('[data-test="confirm-ref-stale"]').map((n) => n.text())).toEqual([
        '⚠ 옛앱2: 마지막 턴에는 받지 못했습니다 — 고정 커밋으로 구현합니다',
      ])
      expect(box.findAll('[data-test="confirm-ref-dropped"]').map((n) => n.text())).toEqual([
        '⚠ 인증 서버(develop) — 인터뷰에서 받지 못해 구현에 넘기지 않습니다',
      ])
      if (readonly) {
        expect(w.find('[data-test="confirm"]').exists()).toBe(false)
      } else {
        expect(precedes(box.element, w.find('[data-test="confirm"]').element)).toBe(true) // "구현 진행" 위
        // 확정 바디는 그대로 — 참조는 서버가 세션에서 옮긴다
        useApiMock.mockResolvedValueOnce({ taskId: 42 })
        await w.find('[data-test="confirm"]').trigger('click')
        await flushPromises()
        expect(useApiMock).toHaveBeenCalledWith('/api/interviews/9/confirm', {
          method: 'POST',
          body: { designRequested: false, implementationMode: 'REVIEW' },
        })
      }
      w.unmount()
    },
  )

  it('고정된 참조가 하나도 없으면 칩 없이 경고 줄만', async () => {
    const w = await mountPanel(9, PLAN_READY, { sessionRefRepos: [NO_SHA] })
    const box = w.find('[data-test="confirm-refs"]')
    expect(box.exists()).toBe(true)
    expect(box.findAll('[data-test="ref-chip"]')).toHaveLength(0)
    expect(box.find('[data-test="ref-repo-chips"]').exists()).toBe(false)
    expect(box.findAll('[data-test="confirm-ref-dropped"]')).toHaveLength(1)
    expect(box.find('[data-test="confirm-ref-stale"]').exists()).toBe(false)
    w.unmount()
  })

  it('sessionRefRepos가 비면 confirm-refs가 없고 /confirm 바디는 그대로', async () => {
    for (const sessionRefRepos of [[], undefined]) {
      useApiMock.mockReset()
      const w = await mountPanel(9, PLAN_READY, { sessionRefRepos })
      expect(w.find('[data-test="confirm-refs"]').exists()).toBe(false)
      useApiMock.mockResolvedValueOnce({ taskId: 42 })
      await w.find('[data-test="confirm"]').trigger('click')
      await flushPromises()
      expect(useApiMock).toHaveBeenCalledWith('/api/interviews/9/confirm', {
        method: 'POST',
        body: { designRequested: false, implementationMode: 'REVIEW' },
      })
      w.unmount()
    }
  })

  it('플랜이 오기 전에는 참조가 있어도 확정 참조 줄을 그리지 않는다', async () => {
    const w = await mountPanel(
      9,
      { statusName: 'AWAITING_INPUT', turns: [{ seq: 1, role: 'assistant', kind: 'question', content: '범위는?' }], plan: null },
      { sessionRefRepos: [PINNED] },
    )
    expect(w.find('[data-test="confirm-refs"]').exists()).toBe(false)
    w.unmount()
  })
})

describe('InterviewPanel — 진행 활동(pending) 버블', () => {
  it('activity 수신 시 PendingBubble을 표시하고 TypingIndicator는 숨긴다', async () => {
    const w = await mountPanel()
    FakeEventSource.last().emit('status', 'RUNNING')
    await flushPromises()
    expect(w.find('[data-test="typing-indicator"]').exists()).toBe(true) // 활동 전엔 기존 점 표시
    FakeEventSource.last().emit('activity', {
      events: [
        { seq: 1, type: 'tool', label: 'Read', detail: 'src/pages/login.vue' },
        { seq: 2, type: 'text', content: '레포를 먼저 읽겠습니다' },
      ],
    })
    await flushPromises()
    expect(w.find('[data-test="pending-bubble"]').exists()).toBe(true)
    expect(w.find('[data-test="typing-indicator"]').exists()).toBe(false)
    expect(w.text()).toContain('src/pages/login.vue')
    expect(w.text()).toContain('레포를 먼저 읽겠습니다')
    w.unmount()
  })

  it('확정 question 도착 시 PendingBubble이 사라지고 확정 말풍선으로 대체된다', async () => {
    const w = await mountPanel()
    FakeEventSource.last().emit('status', 'RUNNING')
    FakeEventSource.last().emit('activity', {
      events: [{ seq: 1, type: 'text', content: '어떤 인증을' }],
    })
    await flushPromises()
    expect(w.find('[data-test="pending-bubble"]').exists()).toBe(true)
    FakeEventSource.last().emit('question', { seq: 1, content: '어떤 인증을 쓰나요?' })
    await flushPromises()
    expect(w.find('[data-test="pending-bubble"]').exists()).toBe(false)
    expect(w.text()).toContain('어떤 인증을 쓰나요?') // ChatBubble 확정 턴
    w.unmount()
  })
})

describe('InterviewPanel — kind=QUESTION (스펙 2026-08-30 §7)', () => {
  afterEach(() => {
    document.querySelectorAll('.q-dialog').forEach((n) => n.remove())
  })

  const answered = {
    statusName: 'AWAITING_INPUT',
    turns: [{ seq: 1, role: 'assistant', kind: 'question', content: 'AuthController에서 처리합니다' }],
    plan: null,
  }

  it('snapshot GET과 SSE를 /api/questions 아래로 연다', async () => {
    const w = await mountPanel(9, answered, { kind: 'QUESTION' })
    expect(useApiMock).toHaveBeenCalledWith('/api/questions/9')
    expect(FakeEventSource.last().url).toBe('/api/questions/9/stream?access_token=jwt')
    w.unmount()
  })

  it('설계·플랜 컬럼/탭/확정 버튼을 렌더하지 않고 대화 컬럼만 남긴다', async () => {
    const w = await mountPanel(9, answered, { kind: 'QUESTION' })
    expect(w.find('.design-col').exists()).toBe(false)
    expect(w.find('.interview-tabs').exists()).toBe(false)
    expect(w.find('[data-test="confirm"]').exists()).toBe(false)
    expect(w.find('.chat-col').exists()).toBe(true)
    expect(w.text()).toContain('AuthController에서 처리합니다')
    w.unmount()
  })

  it('질문 문맥 라벨/버튼: 답변 완료 · 추가 질문 · 세션 종료', async () => {
    const w = await mountPanel(9, answered, { kind: 'QUESTION' })
    expect(w.text()).toContain('답변 완료')
    expect(w.find('[data-test="send-answer"]').text()).toContain('추가 질문')
    expect(w.find('[data-test="cancel-interview"]').text()).toContain('세션 종료')
    expect(w.find('textarea').attributes('placeholder')).toBe('추가 질문을 입력하세요…')
    w.unmount()
  })

  it('추가 질문은 POST /api/questions/{id}/ask 로 (replyToSeq = 마지막 답변 seq)', async () => {
    const w = await mountPanel(9, answered, { kind: 'QUESTION' })
    await w.find('textarea').setValue('토큰 검증은요?')
    await w.find('[data-test="send-answer"]').trigger('click')
    await flushPromises()
    expect(useApiMock).toHaveBeenCalledWith('/api/questions/9/ask', {
      method: 'POST',
      body: { answer: '토큰 검증은요?', replyToSeq: 1 },
    })
    expect(w.text()).toContain('토큰 검증은요?')
    w.unmount()
  })

  it('composer 슬롯의 send({model, effort})는 QUESTION ask 바디에 모델·effort를 싣는다 (대화 중 변경)', async () => {
    authStub.accessToken = 'jwt'
    useApiMock.mockResolvedValueOnce(answered)
    const w = mount(InterviewPanel, {
      props: { sessionId: 9, kind: 'QUESTION' },
      slots: {
        composer: ({ setAnswer, send }: any) =>
          h('button', {
            'data-test': 'slot-send',
            onClick: () => {
              setAnswer('이번 건 싸게')
              send({ model: 'claude-haiku-4-5', effort: 'low' })
            },
          }),
      },
    })
    await flushPromises()
    await w.find('[data-test="slot-send"]').trigger('click')
    await flushPromises()
    expect(useApiMock).toHaveBeenCalledWith('/api/questions/9/ask', {
      method: 'POST',
      body: { answer: '이번 건 싸게', replyToSeq: 1, model: 'claude-haiku-4-5', effort: 'low' },
    })
    w.unmount()
  })

  it('composer 슬롯의 send({deployTaskIds})는 QUESTION ask 바디에 싣고, 생략하면 키가 없다', async () => {
    authStub.accessToken = 'jwt'
    for (const extra of [{ deployTaskIds: [12, 15] }, { deployTaskIds: [] }, {}]) {
      useApiMock.mockReset()
      useApiMock.mockResolvedValueOnce(answered)
      const w = mount(InterviewPanel, {
        props: { sessionId: 9, kind: 'QUESTION' },
        slots: {
          composer: ({ setAnswer, send }: any) =>
            h('button', { 'data-test': 'slot-send', onClick: () => { setAnswer('배포본 확인'); send(extra) } }),
        },
      })
      await flushPromises()
      await w.find('[data-test="slot-send"]').trigger('click')
      await flushPromises()
      const call = useApiMock.mock.calls.find((c: any[]) => c[0] === '/api/questions/9/ask')
      if ('deployTaskIds' in extra) expect(call![1].body.deployTaskIds).toEqual(extra.deployTaskIds)
      else expect(call![1].body).not.toHaveProperty('deployTaskIds')
      w.unmount()
    }
  })

  it('INTERVIEW 세션의 answer 바디는 send(extra)가 와도 model/effort를 싣지 않는다', async () => {
    authStub.accessToken = 'jwt'
    useApiMock.mockResolvedValueOnce({
      statusName: 'AWAITING_INPUT',
      turns: [{ seq: 1, role: 'assistant', kind: 'question', content: '어떤 DB인가요?' }],
      plan: null,
    })
    const w = mount(InterviewPanel, {
      props: { sessionId: 9 },
      slots: {
        composer: ({ setAnswer, send }: any) =>
          h('button', {
            'data-test': 'slot-send',
            onClick: () => {
              setAnswer('PostgreSQL')
              send({ model: 'claude-haiku-4-5', effort: 'low' })
            },
          }),
      },
    })
    await flushPromises()
    await w.find('[data-test="slot-send"]').trigger('click')
    await flushPromises()
    expect(useApiMock).toHaveBeenCalledWith('/api/interviews/9/answer', {
      method: 'POST',
      body: { answer: 'PostgreSQL', replyToSeq: 1 },
    })
    w.unmount()
  })

  // 참조 repo (스펙 2026-10-22 §7.3) — 배열이면 그대로 싣는다. []는 "전부 해제"라 빈 배열도 필드를 남긴다(생략은 "유지").
  it.each([
    ['참조를 바꾸면 그 목록', [{ repoCatalogId: 2, branch: 'release/6.5' }]],
    ['빈 배열은 빈 배열(전부 해제)', []],
  ])('composer 슬롯의 send({refRepos})는 QUESTION ask 바디에 싣는다 — %s', async (_label, refRepos) => {
    authStub.accessToken = 'jwt'
    useApiMock.mockResolvedValueOnce(answered)
    const w = mount(InterviewPanel, {
      props: { sessionId: 9, kind: 'QUESTION' },
      slots: {
        composer: ({ setAnswer, send }: any) =>
          h('button', {
            'data-test': 'slot-send',
            onClick: () => {
              setAnswer('옛앱 기준으로')
              send({ refRepos })
            },
          }),
      },
    })
    await flushPromises()
    await w.find('[data-test="slot-send"]').trigger('click')
    await flushPromises()
    expect(useApiMock).toHaveBeenCalledWith('/api/questions/9/ask', {
      method: 'POST',
      body: { answer: '옛앱 기준으로', replyToSeq: 1, refRepos },
    })
    w.unmount()
  })

  // 작업 인터뷰 중 참조 변경 (작업 스펙 2026-10-24 §4.3·§7.4) — INTERVIEW answer도 참조만은 싣는다. 모델·effort는 인터뷰에서 바꾸지 않는다.
  it('INTERVIEW answer 바디도 send({refRepos})를 싣는다 — model/effort는 여전히 안 싣는다', async () => {
    authStub.accessToken = 'jwt'
    useApiMock.mockResolvedValueOnce({
      statusName: 'AWAITING_INPUT',
      turns: [{ seq: 1, role: 'assistant', kind: 'question', content: '어떤 DB인가요?' }],
      plan: null,
    })
    const w = mount(InterviewPanel, {
      props: { sessionId: 9 },
      slots: {
        composer: ({ setAnswer, send }: any) =>
          h('button', {
            'data-test': 'slot-send',
            onClick: () => {
              setAnswer('PostgreSQL')
              send({ model: 'claude-haiku-4-5', effort: 'low', refRepos: [{ repoCatalogId: 2, branch: 'release/6.5' }] })
            },
          }),
      },
    })
    await flushPromises()
    await w.find('[data-test="slot-send"]').trigger('click')
    await flushPromises()
    expect(useApiMock).toHaveBeenCalledWith('/api/interviews/9/answer', {
      method: 'POST',
      body: { answer: 'PostgreSQL', replyToSeq: 1, refRepos: [{ repoCatalogId: 2, branch: 'release/6.5' }] },
    })
    w.unmount()
  })

  // 작업 상세는 슬롯 없이 기본 입력창을 쓴다 — 바뀐 참조는 prop(answerRefRepos)으로 받아 싣는다(null = 유지라 키 없음, [] = 전부 해제)
  it.each([
    ['배열이면 그 목록', [{ repoCatalogId: 2, branch: 'release/6.5' }]],
    ['빈 배열은 빈 배열(전부 해제)', []],
  ])('answerRefRepos가 배열이면 기본 입력창 전송에 싣는다 — %s', async (_label, refRepos) => {
    const w = await mountPanel(
      9,
      { statusName: 'AWAITING_INPUT', turns: [{ seq: 1, role: 'assistant', kind: 'question', content: '범위는?' }], plan: null },
      { answerRefRepos: refRepos },
    )
    await w.find('textarea').setValue('옛앱 기준으로')
    await w.find('[data-test="send-answer"]').trigger('click')
    await flushPromises()
    expect(useApiMock).toHaveBeenCalledWith('/api/interviews/9/answer', {
      method: 'POST',
      body: { answer: '옛앱 기준으로', replyToSeq: 1, refRepos },
    })
    w.unmount()
  })

  it.each([null, undefined])('answerRefRepos가 %s면 바디는 { answer, replyToSeq } 그대로 — refRepos 키가 없다', async (answerRefRepos) => {
    const w = await mountPanel(
      9,
      { statusName: 'AWAITING_INPUT', turns: [{ seq: 1, role: 'assistant', kind: 'question', content: '범위는?' }], plan: null },
      { answerRefRepos },
    )
    await w.find('textarea').setValue('그대로')
    await w.find('[data-test="send-answer"]').trigger('click')
    await flushPromises()
    const call = useApiMock.mock.calls.find((c) => c[0] === '/api/interviews/9/answer')
    expect(call![1]).toEqual({ method: 'POST', body: { answer: '그대로', replyToSeq: 1 } })
    expect(call![1].body).not.toHaveProperty('refRepos') // toEqual은 undefined 필드를 못 거른다
    w.unmount()
  })

  it('QUESTION ask는 answerRefRepos prop을 쓰지 않는다 — 슬롯 send가 넘긴 것만', async () => {
    const w = await mountPanel(9, answered, { kind: 'QUESTION', answerRefRepos: [{ repoCatalogId: 2, branch: 'release/6.5' }] })
    await w.find('textarea').setValue('토큰 검증은요?')
    await w.find('[data-test="send-answer"]').trigger('click')
    await flushPromises()
    const call = useApiMock.mock.calls.find((c) => c[0] === '/api/questions/9/ask')
    expect(call![1].body).toEqual({ answer: '토큰 검증은요?', replyToSeq: 1 })
    expect(call![1].body).not.toHaveProperty('refRepos')
    w.unmount()
  })

  it('턴 상한 400은 경고 토스트로 안내하고 입력을 지우지 않는다', async () => {
    const w = await mountPanel(9, answered, { kind: 'QUESTION' })
    await w.find('textarea').setValue('또?')
    useApiMock.mockRejectedValueOnce({ statusCode: 400, data: { message: '최대 문답 수(10)에 도달했습니다' } })
    await w.find('[data-test="send-answer"]').trigger('click')
    await flushPromises()
    expect((w.find('textarea').element as HTMLTextAreaElement).value).toBe('또?')
    expect(document.body.textContent).toContain('최대 문답 수')
    w.unmount()
  })

  it('세션 종료는 확인 다이얼로그 후 POST /api/questions/{id}/close', async () => {
    const w = await mountPanel(7, answered, { kind: 'QUESTION' })
    await w.find('[data-test="cancel-interview"]').trigger('click')
    await flushPromises()
    expect(document.body.textContent).toContain('질문 세션을 종료할까요?')
    ;(document.querySelector('[data-test="cancel-confirm"]') as HTMLElement).click()
    await flushPromises()
    expect(useApiMock).toHaveBeenCalledWith('/api/questions/7/close', { method: 'POST' })
    expect(w.emitted('close')).toBeTruthy()
    w.unmount()
  })

  it('kind 미지정 → 기존 인터뷰 경로/컬럼 유지', async () => {
    const w = await mountPanel(9, answered)
    expect(useApiMock).toHaveBeenCalledWith('/api/interviews/9')
    expect(w.find('.design-col').exists()).toBe(true)
    expect(w.find('[data-test="send-answer"]').text()).toContain('전송')
    w.unmount()
  })
})

describe('InterviewPanel — 질문 채팅 셸 연동 (스펙 2026-09-05 §2)', () => {
  it('hideStatusBar면 배지·버튼을 숨기되 터미널 배너는 보여준다', async () => {
    const w = await mountPanel(5, { statusName: null, turns: [], plan: null }, { kind: 'QUESTION', hideStatusBar: true })
    expect(w.find('.status-bar').exists()).toBe(false)
    expect(w.find('[data-test="cancel-interview"]').exists()).toBe(false)
    FakeEventSource.last().emit('status', 'EXPIRED')
    await flushPromises()
    expect(w.text()).toContain('세션이 만료되었습니다')
    w.unmount()
  })

  it('composer 슬롯에 답변 상태/전송 함수를 넘기고 기본 입력창은 렌더하지 않는다', async () => {
    authStub.accessToken = 'jwt'
    useApiMock.mockResolvedValueOnce({ statusName: null, turns: [], plan: null })
    const w = mount(InterviewPanel, {
      props: { sessionId: 7, kind: 'QUESTION' },
      slots: {
        composer: (p: any) => [
          h('div', { 'data-test': 'slot-awaiting' }, String(p.awaiting)),
          h('button', { 'data-test': 'slot-send', disabled: !p.canSend, onClick: () => p.send() }, 'go'),
          h('input', {
            'data-test': 'slot-input',
            value: p.answer,
            onInput: (e: Event) => p.setAnswer((e.target as HTMLInputElement).value),
          }),
        ],
      },
    })
    await flushPromises()
    expect(w.find('[data-test="send-answer"]').exists()).toBe(false)
    FakeEventSource.last().emit('question', { seq: 1, content: '답변입니다' })
    await flushPromises()
    expect(w.find('[data-test="slot-awaiting"]').text()).toBe('true')
    await w.find('[data-test="slot-input"]').setValue('추가 질문')
    await w.find('[data-test="slot-send"]').trigger('click')
    await flushPromises()
    expect(useApiMock).toHaveBeenCalledWith('/api/questions/7/ask', {
      method: 'POST',
      body: { answer: '추가 질문', replyToSeq: 1 },
    })
    w.unmount()
  })

  it('status를 emit하고 requestCancel()이 종료 확인 다이얼로그를 연다', async () => {
    const w = await mountPanel(5, { statusName: 'AWAITING_INPUT', turns: [], plan: null }, { kind: 'QUESTION', hideStatusBar: true })
    FakeEventSource.last().emit('status', 'RUNNING')
    await flushPromises()
    const emitted = w.emitted('status')!
    expect(emitted[emitted.length - 1]).toEqual(['RUNNING'])
    ;(w.vm as any).requestCancel()
    await flushPromises()
    expect(document.body.textContent).toContain('질문 세션을 종료할까요?')
    w.unmount()
  })
})

// 계획 고쳐 달라기 (스펙 2026-11-03 간단 인터뷰 §4.1·§6) — 간단 인터뷰(superpowers 끔)로 나온 계획에만 답변창이 열린다.
// 켬(칸 없음·null·true)·모름(스냅샷 실패)·질문 세션은 지금처럼 PLAN_READY에서 입력이 막힌다(반목표 §9).
describe('InterviewPanel 계획 고쳐 달라기 (스펙 2026-11-03 간단 인터뷰 §4.1·§6)', () => {
  const PLAN = { designMarkdown: '# 설계', planMarkdown: '# 플랜', planJson: '[]' }
  const FIX = '컬럼명을 바꿔 주세요'
  /** 간단 인터뷰(끔) PLAN_READY 스냅샷 — 이미 답한 질문이 하나 있다(RF2) */
  const SIMPLE_PLAN_READY = {
    statusName: 'PLAN_READY',
    superpowersEnabled: false,
    turns: [
      { seq: 1, role: 'assistant', kind: 'question', content: '범위는?' },
      { seq: 2, role: 'user', kind: 'answer', content: '대시보드만' },
    ],
    plan: PLAN,
  }
  const answerCalls = () => useApiMock.mock.calls.filter((c) => String(c[0]).endsWith('/answer'))

  afterEach(() => {
    document.querySelectorAll('.q-dialog').forEach((n) => n.remove())
  })

  it('간단 인터뷰 PLAN_READY: 입력창이 열리고 문구가 바뀌며 구현 진행도 켜져 있다', async () => {
    const w = await mountPanel(9, SIMPLE_PLAN_READY)
    const ta = w.find('textarea')
    expect(ta.attributes('disabled')).toBeUndefined()
    expect(ta.attributes('placeholder')).toBe('계획에서 고칠 점을 적어 주세요 — 질문 없이 고친 계획을 다시 냅니다')
    const send = w.find('[data-test="send-answer"]')
    expect(send.text()).toContain('계획 고쳐 달라기')
    expect(send.text()).not.toContain('전송')
    expect(send.attributes('disabled')).toBeDefined() // 입력이 비면 막힌다
    await ta.setValue(FIX)
    expect(w.find('[data-test="send-answer"]').attributes('disabled')).toBeUndefined()
    expect(w.find('[data-test="confirm"]').attributes('disabled')).toBeUndefined() // 구현 진행은 그대로
    w.unmount()
  })

  it('간단 인터뷰라도 입력대기(질문)에서는 예전 문구 그대로', async () => {
    const w = await mountPanel(9, { statusName: 'AWAITING_INPUT', superpowersEnabled: false, turns: SIMPLE_PLAN_READY.turns.slice(0, 1), plan: null })
    expect(w.find('textarea').attributes('placeholder')).toBe('답변을 입력하세요…')
    expect(w.find('[data-test="send-answer"]').text()).toContain('전송')
    expect(w.find('[data-test="send-answer"]').text()).not.toContain('계획 고쳐 달라기')
    w.unmount()
  })

  it('보내면 replyToSeq null — 이미 답한 질문이 있어도', async () => {
    // [RF2] 마지막 question seq(1)를 싣으면 이미 답한 질문과 겹쳐 서버가 중복 no-op으로 받고 화면만 QUEUED에 머문다
    const w = await mountPanel(9, SIMPLE_PLAN_READY)
    await w.find('textarea').setValue(FIX)
    useApiMock.mockResolvedValueOnce({})
    await w.find('[data-test="send-answer"]').trigger('click')
    await flushPromises()

    expect(useApiMock).toHaveBeenCalledWith('/api/interviews/9/answer', {
      method: 'POST',
      body: { answer: FIX, replyToSeq: null },
    })
    // 낙관적 턴·QUEUED 처리는 그대로 — 입력이 비고, 고칠 점이 말풍선으로 붙고, 구현 진행은 큐에 있는 동안 막힌다
    expect((w.find('textarea').element as HTMLTextAreaElement).value).toBe('')
    expect(w.text()).toContain(FIX)
    expect(w.text()).toContain('대기 중') // QUEUED 라벨
    expect(w.find('[data-test="confirm"]').attributes('disabled')).toBeDefined()
    expect(w.find('textarea').attributes('disabled')).toBeDefined()
    w.unmount()
  })

  it('보낸 고칠 점은 앞선 턴 뒤에 놓인다 — 설계 턴이 끼어 seq가 성긴 대화에서도', async () => {
    // 화면의 turns에는 design 턴이 없다(설계 섹션으로 간다) — 낙관적 seq를 turns.length로 잡으면 뒤의 답변 앞으로 밀린다
    const w = await mountPanel(9, {
      statusName: 'PLAN_READY',
      superpowersEnabled: false,
      turns: [
        { seq: 1, role: 'assistant', kind: 'question', content: '첫질문' },
        { seq: 2, role: 'user', kind: 'answer', content: '첫답' },
        { seq: 3, role: 'assistant', kind: 'design', content: '설계 섹션' },
        { seq: 4, role: 'assistant', kind: 'question', content: '둘째질문' },
        { seq: 5, role: 'user', kind: 'answer', content: '둘째답' },
        { seq: 6, role: 'assistant', kind: 'design', content: '설계 섹션2' },
      ],
      plan: PLAN,
    })
    await w.find('textarea').setValue(FIX)
    useApiMock.mockResolvedValueOnce({})
    await w.find('[data-test="send-answer"]').trigger('click')
    await flushPromises()
    FakeEventSource.last().emit('note', { seq: 20, content: '뒤에 오는 노트' }) // pushTurn이 seq로 정렬한다
    await flushPromises()

    const t = w.find('.transcript').text()
    expect(t.indexOf('둘째답')).toBeGreaterThan(-1)
    expect(t.indexOf(FIX)).toBeGreaterThan(t.indexOf('둘째답'))
    expect(t.indexOf('뒤에 오는 노트')).toBeGreaterThan(t.indexOf(FIX))
    w.unmount()
  })

  it('두 번 고쳐 달라고 해도 말풍선이 서로 겹치지 않고 서버 턴도 버려지지 않는다', async () => {
    const w = await mountPanel(9, SIMPLE_PLAN_READY)
    for (const fix of ['첫 수정 요청', '둘째 수정 요청']) {
      await w.find('textarea').setValue(fix)
      useApiMock.mockResolvedValueOnce({})
      await w.find('[data-test="send-answer"]').trigger('click')
      await flushPromises()
      FakeEventSource.last().emit('plan_ready', PLAN) // 고친 계획이 돌아와 다시 PLAN_READY
      await flushPromises()
    }
    FakeEventSource.last().emit('note', { seq: 3, content: '서버가 붙인 3번 턴' }) // 낙관적 seq가 정수와 겹치면 중복으로 버려진다
    await flushPromises()

    const t = w.find('.transcript').text()
    expect(t.indexOf('첫 수정 요청')).toBeGreaterThan(t.indexOf('대시보드만'))
    expect(t.indexOf('둘째 수정 요청')).toBeGreaterThan(t.indexOf('첫 수정 요청'))
    expect(t.indexOf('서버가 붙인 3번 턴')).toBeGreaterThan(t.indexOf('둘째 수정 요청'))
    expect(answerCalls()).toHaveLength(2)
    w.unmount()
  })

  it('Enter로 보내도 같은 바디', async () => {
    const w = await mountPanel(9, SIMPLE_PLAN_READY)
    await w.find('textarea').setValue(FIX)
    useApiMock.mockResolvedValueOnce({})
    await w.find('textarea').trigger('keydown', { key: 'Enter' })
    await flushPromises()

    expect(answerCalls()).toHaveLength(1)
    expect(useApiMock).toHaveBeenCalledWith('/api/interviews/9/answer', {
      method: 'POST',
      body: { answer: FIX, replyToSeq: null },
    })
    w.unmount()
  })

  // 켬 세션은 지금처럼 PLAN_READY에서 입력이 막힌다 — 반목표 §9 가드. 칸이 없는 구 API 응답·null·true가 모두 켬이다.
  // 입력창이 비활성이면 VTU의 trigger가 이벤트를 건너뛰므로, 가드가 실제로 막는지 보려고 입력대기에서 글을 쓴 뒤
  // plan_ready로 넘기고 네이티브 이벤트를 직접 보낸다.
  it.each([
    ['칸 없음', {}],
    ['null', { superpowersEnabled: null }],
    ['true', { superpowersEnabled: true }],
  ])('켬(%s) PLAN_READY: 입력창 비활성·보내기 막힘·Enter도 POST 없음', async (_name, extra) => {
    const w = await mountPanel(9, { statusName: 'AWAITING_INPUT', turns: SIMPLE_PLAN_READY.turns.slice(0, 1), plan: null, ...extra })
    await w.find('textarea').setValue(FIX) // 입력대기라 열려 있다
    FakeEventSource.last().emit('plan_ready', PLAN)
    await flushPromises()

    expect(w.find('textarea').attributes('disabled')).toBeDefined()
    expect(w.find('textarea').attributes('placeholder')).toBe('답변을 입력하세요…') // 문구도 그대로
    expect(w.find('[data-test="send-answer"]').attributes('disabled')).toBeDefined()
    expect(w.find('[data-test="send-answer"]').text()).toContain('전송')
    expect(w.find('[data-test="confirm"]').attributes('disabled')).toBeUndefined() // 구현 진행만 켜져 있다
    await w.find('[data-test="send-answer"]').trigger('click')
    w.find('textarea').element.dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter', bubbles: true, cancelable: true }))
    await flushPromises()

    expect(answerCalls()).toHaveLength(0)
    w.unmount()
  })

  it('스냅샷이 실패하면 켬으로 본다', async () => {
    authStub.accessToken = 'jwt'
    useApiMock.mockRejectedValueOnce(new Error('snapshot 실패'))
    const w = mount(InterviewPanel, { props: { sessionId: 9 } })
    await flushPromises()
    FakeEventSource.last().emit('plan_ready', PLAN)
    await flushPromises()

    expect(w.find('[data-test="send-answer"]').attributes('disabled')).toBeDefined()
    expect(w.find('textarea').attributes('disabled')).toBeDefined()
    expect(w.find('[data-test="send-answer"]').text()).toContain('전송')
    expect(w.find('[data-test="confirm"]').attributes('disabled')).toBeUndefined()
    w.unmount()
  })

  it('readonly면 간단 인터뷰 PLAN_READY에도 답변창이 없다', async () => {
    const w = await mountPanel(9, SIMPLE_PLAN_READY, { readonly: true })
    expect(w.find('textarea').exists()).toBe(false)
    expect(w.find('[data-test="send-answer"]').exists()).toBe(false)
    w.unmount()
  })

  it('질문 세션(QUESTION)은 간단 인터뷰 값과 무관하게 PLAN_READY에서 막힌다', async () => {
    const w = await mountPanel(9, { statusName: 'PLAN_READY', superpowersEnabled: false, turns: [], plan: null }, { kind: 'QUESTION' })
    expect(w.find('textarea').attributes('disabled')).toBeDefined()
    expect(w.find('[data-test="send-answer"]').text()).toContain('추가 질문')
    expect(w.find('[data-test="send-answer"]').text()).not.toContain('계획 고쳐 달라기')
    w.unmount()
  })
})

describe('InterviewPanel 인터뷰 목업 (스펙 2026-11-03 인터뷰 목업 §6)', () => {
  const mk = (id: number, over: Record<string, unknown> = {}) => ({
    id,
    n: id,
    name: `m${id}`,
    version: 1,
    title: `안${id}`,
    description: null,
    turnSeq: 1,
    turnKind: 'question',
    ...over,
  })
  const base = (mockups: unknown[]) => ({
    statusName: 'AWAITING_INPUT',
    turns: [{ seq: 1, role: 'assistant', kind: 'question', content: '어느 안이 좋나요?' }],
    plan: null,
    mockups,
  })

  // 카드의 단건 GET이 마운트 GET 수에 섞이지 않게, 콜백이 불리지 않는 관찰자로 덮는다.
  function stubObserver() {
    vi.stubGlobal(
      'IntersectionObserver',
      class {
        observe() {}
        disconnect() {}
      },
    )
  }
  afterEach(() => {
    vi.unstubAllGlobals()
  })

  it('묶인 질문 말풍선 안에 카드, 계획 목업은 목록에만 "계획"', async () => {
    stubObserver()
    const w = await mountPanel(9, base([mk(1), mk(2, { turnSeq: 7, turnKind: 'design' })]))
    expect(w.find('.bubble-stack-assistant [data-test="mockup-card-1"]').exists()).toBe(true)
    expect(w.find('[data-test="mockup-card-2"]').exists()).toBe(false)
    expect(w.find('[data-test="mockup-list"]').exists()).toBe(true)
    expect(w.find('[data-test="mockup-plan-2"]').exists()).toBe(true)
    expect(w.find('[data-test="mockup-plan-1"]').exists()).toBe(false)
    w.unmount()
  })

  it('말풍선이 먼저 그려진 뒤 mockup 이벤트로 묶이면 카드가 나타난다', async () => {
    stubObserver()
    const w = await mountPanel(9, base([]))
    expect(w.find('[data-test="mockup-card-1"]').exists()).toBe(false)
    FakeEventSource.last().emit('mockup', mk(1))
    await flushPromises()
    expect(w.find('.bubble-stack-assistant [data-test="mockup-card-1"]').exists()).toBe(true)
    w.unmount()
  })

  it('목록: 이름별 묶음, 이전 버전은 접혀 있다', async () => {
    stubObserver()
    const w = await mountPanel(
      9,
      base([mk(1, { name: 'a', version: 1 }), mk(3, { n: 2, name: 'a', version: 2 })]),
    )
    expect(w.find('[data-test="mockup-row-3"]').text()).toContain('2 · 안3 (v2)')
    expect(w.find('[data-test="mockup-row-1"]').exists()).toBe(false)
    await w.find('[data-test="mockup-older-a"]').trigger('click')
    expect(w.find('[data-test="mockup-row-1"]').exists()).toBe(true)
    w.unmount()
  })

  it('읽기 전용(요청자)도 카드와 목록이 보인다', async () => {
    stubObserver()
    const w = await mountPanel(9, base([mk(1)]), { readOnly: true })
    expect(w.find('[data-test="mockup-card-1"]').exists()).toBe(true)
    expect(w.find('[data-test="mockup-list"]').exists()).toBe(true)
    w.unmount()
  })

  it('질문 세션은 목록·탭 배지가 없다', async () => {
    stubObserver()
    const w = await mountPanel(9, base([mk(1)]), { kind: 'QUESTION' })
    expect(w.find('[data-test="mockup-list"]').exists()).toBe(false)
    expect(w.find('[data-test="mockup-tab-badge"]').exists()).toBe(false)
    w.unmount()
  })

  it('탭 배지는 목업 수, 없으면 없다', async () => {
    stubObserver()
    const w = await mountPanel(9, base([mk(1), mk(2)]))
    expect(w.find('[data-test="mockup-tab-badge"]').text()).toBe('2')
    w.unmount()
    const w2 = await mountPanel(9, base([]))
    expect(w2.find('[data-test="mockup-tab-badge"]').exists()).toBe(false)
    expect(w2.find('[data-test="mockup-list"]').exists()).toBe(false)
    w2.unmount()
  })

  it('목업이 없으면 GET은 스냅샷 1회 그대로', async () => {
    const w = await mountPanel(9, base([]))
    expect(useApiMock).toHaveBeenCalledTimes(1)
    w.unmount()
  })
})

describe('InterviewPanel 구현에 넘길 목업 (스펙 2026-11-03 인터뷰 목업 §6 ③)', () => {
  // 기본 id = n. 필요하면 id를 덮어쓴다.
  const m = (n: number, over: Record<string, unknown> = {}) => ({
    id: n,
    n,
    name: `m${n}`,
    version: 1,
    title: `안${n}`,
    description: null,
    turnSeq: 1,
    turnKind: 'design',
    ...over,
  })
  const snap = (plan: string | null, mockups: unknown[], statusName = 'PLAN_READY') => ({
    statusName,
    turns: [],
    plan: plan == null ? null : { designMarkdown: 'd', planMarkdown: plan, planJson: '[]' },
    mockups,
  })
  const planEvent = (planMarkdown: string) => ({ designMarkdown: 'd', planMarkdown, planJson: '[]' })

  async function confirmBody(w: Awaited<ReturnType<typeof mountPanel>>) {
    useApiMock.mockResolvedValueOnce({ taskId: 1 })
    await w.find('[data-test="confirm"]').trigger('click')
    await flushPromises()
    const call = useApiMock.mock.calls.find((c) => String(c[0]).endsWith('/confirm'))
    return call?.[1].body
  }

  afterEach(() => {
    vi.unstubAllGlobals()
  })
  function stubObserver() {
    vi.stubGlobal(
      'IntersectionObserver',
      class {
        observe() {}
        disconnect() {}
      },
    )
  }
  const eleven = () => Array.from({ length: 11 }, (_, i) => m(i + 1, { id: 100 + i + 1 }))
  const elevenPlan = () => eleven().map((x) => `목업 ${x.n}`).join(' ')

  it('목업이 없으면 영역이 없고 바디는 지금과 같다', async () => {
    const w = await mountPanel(9, snap('목업 3을 따른다', []))
    expect(w.find('[data-test="confirm-mockups"]').exists()).toBe(false)
    expect(await confirmBody(w)).toEqual({ designRequested: false, implementationMode: 'REVIEW' })
    w.unmount()
  })

  it('계획이 가리킨 목업이 미리 체크되고 바디에 mockupIds', async () => {
    stubObserver()
    const w = await mountPanel(9, snap('목업 3을 따른다', [m(3, { id: 10 }), m(1, { id: 11 })]))
    expect(w.find('[data-test="confirm-mockups"]').exists()).toBe(true)
    expect(w.find('[data-test="confirm-mockup-10"]').attributes('aria-checked')).toBe('true')
    expect(w.find('[data-test="confirm-mockup-11"]').attributes('aria-checked')).toBe('false')
    expect(w.find('[data-test="confirm-mockup-view-10"]').attributes('href')).toBe('/interviews/9/mockups/10')
    expect(w.find('[data-test="confirm-mockup-view-10"]').attributes('target')).toBe('_blank')
    expect(w.find('[data-test="confirm-mockup-warning"]').exists()).toBe(false)
    expect(await confirmBody(w)).toEqual({ designRequested: false, implementationMode: 'REVIEW', mockupIds: [10] })
    w.unmount()
  })

  it('새로고침: plan이 먼저, 목업이 replay로 나중에 와도 기본 체크', async () => {
    stubObserver()
    const w = await mountPanel(9, { statusName: null, turns: [], plan: null })
    const es = FakeEventSource.last()
    es.emit('plan_ready', planEvent('목업 3을 따른다'))
    await flushPromises()
    expect(w.find('[data-test="confirm-mockups"]').exists()).toBe(false)
    es.emit('mockup', m(3, { id: 10 }))
    await flushPromises()
    expect(w.find('[data-test="confirm-mockup-10"]').attributes('aria-checked')).toBe('true')
    w.unmount()
  })

  it('스트림 이벤트 없이 스냅샷 mockups만으로 체크 목록과 기본 체크', async () => {
    stubObserver()
    const w = await mountPanel(9, snap('목업 2', [m(2, { id: 22 })]))
    expect(w.find('[data-test="confirm-mockup-22"]').attributes('aria-checked')).toBe('true')
    w.unmount()
  })

  it('관리자가 바꾼 뒤에는 따라가지 않는다', async () => {
    stubObserver()
    const w = await mountPanel(9, snap('목업 3', [m(3, { id: 10 }), m(1, { id: 11 })]))
    await w.find('[data-test="confirm-mockup-11"]').trigger('click')
    await flushPromises()
    FakeEventSource.last().emit('plan_ready', planEvent('목업 1'))
    FakeEventSource.last().emit('mockup', m(4, { id: 14 }))
    await flushPromises()
    expect(w.find('[data-test="confirm-mockup-10"]').attributes('aria-checked')).toBe('true')
    expect(w.find('[data-test="confirm-mockup-11"]').attributes('aria-checked')).toBe('true')
    expect(w.find('[data-test="confirm-mockup-14"]').attributes('aria-checked')).toBe('false')
    w.unmount()
  })

  it('전부 해제하면 키 없음과 경고 줄', async () => {
    stubObserver()
    const w = await mountPanel(9, snap('목업 3을 따른다', [m(3, { id: 10 })]))
    await w.find('[data-test="confirm-mockup-10"]').trigger('click')
    await flushPromises()
    expect(w.find('[data-test="confirm-mockup-warning"]').text()).toBe('계획이 가리키는 목업 3을 넘기지 않습니다')
    expect(await confirmBody(w)).toEqual({ designRequested: false, implementationMode: 'REVIEW' })
    w.unmount()
  })

  it('계획이 11개를 가리키면 10개만 미리 체크하고 바디도 10개', async () => {
    stubObserver()
    const w = await mountPanel(9, snap(elevenPlan(), eleven()))
    expect(w.find('[data-test="confirm-mockup-warning"]').text()).toBe('계획이 가리키는 목업 11을 넘기지 않습니다')
    expect(w.find('[data-test="confirm-mockup-limit"]').text()).toBe('구현에 넘길 목업은 10개까지입니다')
    const body = await confirmBody(w)
    expect(body.mockupIds).toHaveLength(10)
    expect(body.mockupIds).not.toContain(111)
    w.unmount()
  })

  it('10개를 고르면 11번째 체크는 막힌다', async () => {
    stubObserver()
    const w = await mountPanel(9, snap(elevenPlan(), eleven()))
    const last = w.find('[data-test="confirm-mockup-111"]')
    expect(last.attributes('aria-disabled')).toBe('true')
    await last.trigger('click')
    await flushPromises()
    expect((await confirmBody(w)).mockupIds).toHaveLength(10)
    w.unmount()
  })

  it('디자인 단계 포함이면 안내 한 줄', async () => {
    stubObserver()
    const w = await mountPanel(9, snap('목업 3', [m(3, { id: 10 })]))
    expect(w.find('[data-test="confirm-mockup-design-note"]').exists()).toBe(false)
    await w.find('.q-toggle').trigger('click')
    await flushPromises()
    expect(w.find('[data-test="confirm-mockup-design-note"]').text()).toBe('디자인 단계의 출발점으로도 쓰입니다')
    w.unmount()
  })

  it('묶이지 않은 목업은 후보가 아니다', async () => {
    stubObserver()
    const w = await mountPanel(9, snap('목업 3', [m(3, { id: 10, turnSeq: null, turnKind: null })]))
    expect(w.find('[data-test="confirm-mockups"]').exists()).toBe(false)
    expect(await confirmBody(w)).toEqual({ designRequested: false, implementationMode: 'REVIEW' })
    w.unmount()
  })

  it('첫 .q-toggle은 여전히 디자인 토글', async () => {
    stubObserver()
    const w = await mountPanel(9, snap('목업 3', [m(3, { id: 10 })]))
    expect(w.find('.q-toggle').text()).toContain('디자인 단계 포함')
    w.unmount()
  })
})

describe('InterviewPanel 대화 중 제안 (스펙 2026-11-22 §5·§8)', () => {
  type SlotProps = {
    answer: string
    setAnswer: (v: string) => void
  }
  type SuggestSlotProps = {
    suggestions: Array<{ id: number }>
    send: (extra: Record<string, unknown>) => Promise<boolean>
    dismiss: (ids: number[]) => Promise<void>
    awaiting: boolean
    sending: boolean
  }
  const sg = (over: Record<string, unknown> = {}) => ({
    id: 1,
    turnSeq: 3,
    kind: 'DB',
    status: 'PENDING',
    reason: '실제 값을 봐야 합니다',
    targets: [],
    dbConnectionId: 4,
    repoCatalogId: null,
    repoAlias: null,
    defaultBranch: null,
    dbOptions: [{ id: 4, name: '개발 DB', dbType: 'POSTGRESQL' }],
    dbSlotsLeft: 3,
    refSlotsLeft: 3,
    ...over,
  })
  const turns = [
    { seq: 1, role: 'assistant', kind: 'question', content: '첫 답변' },
    { seq: 2, role: 'user', kind: 'answer', content: '추가 질문' },
    { seq: 3, role: 'assistant', kind: 'question', content: '둘째 답변' },
  ]
  const snap = (suggestions: unknown[], statusName = 'AWAITING_INPUT') => ({ statusName, turns, plan: null, suggestions })

  async function mountWithSlots(snapshot: unknown, props: Record<string, unknown> = { kind: 'QUESTION' }) {
    authStub.accessToken = 'jwt'
    useApiMock.mockResolvedValueOnce(snapshot)
    const w = mount(InterviewPanel, {
      props: { sessionId: 9, ...props },
      slots: {
        composer: (p: SlotProps) => [
          h('input', {
            'data-test': 'slot-input',
            value: p.answer,
            onInput: (e: Event) => p.setAnswer((e.target as HTMLInputElement).value),
          }),
          h('span', { 'data-test': 'slot-answer' }, p.answer),
        ],
        suggest: (p: SuggestSlotProps) =>
          h('div', { 'data-test': 'slot-suggest' }, [
            h('span', { 'data-test': 'slot-ids' }, p.suggestions.map((s: { id: number }) => s.id).join(',')),
            h('span', { 'data-test': 'slot-awaiting' }, String(p.awaiting)),
            h('span', { 'data-test': 'slot-sending' }, String(p.sending)),
            h('button', {
              'data-test': 'slot-accept',
              onClick: () => p.send({ text: '고정 문장', files: [new File(['x'], '메모.txt')], acceptSuggestionIds: [1] }),
            }),
            h('button', { 'data-test': 'slot-plain', onClick: () => p.send({}) }),
            h('button', {
              'data-test': 'slot-dismiss',
              onClick: () => p.dismiss(p.suggestions.map((s: { id: number }) => s.id)),
            }),
          ]),
      },
    })
    await flushPromises()
    return w
  }
  const askCall = () => useApiMock.mock.calls.find((c: unknown[]) => c[0] === '/api/questions/9/ask')

  it('text를 넘기면 입력창을 건드리지 않고 첨부도 보내지 않는다', async () => {
    const w = await mountWithSlots(snap([sg()]))
    await w.find('[data-test="slot-input"]').setValue('쓰던 글')
    await w.find('[data-test="slot-accept"]').trigger('click')
    await flushPromises()
    const call = askCall()!
    expect(call[1].body).not.toBeInstanceOf(FormData)
    expect(call[1]).toEqual({
      method: 'POST',
      body: { answer: '고정 문장', replyToSeq: 3, acceptSuggestionIds: [1] },
    })
    expect(w.find('[data-test="slot-answer"]').text()).toBe('쓰던 글')
    // 낙관적 내 말풍선은 보낸 고정 문장이고 첨부 칩이 없다
    const mine = w.findAll('.bubble-row.user')
    expect(mine[mine.length - 1]!.text()).toContain('고정 문장')
    expect(mine[mine.length - 1]!.find('.bubble-attachments').exists()).toBe(false)
    w.unmount()
  })

  it('text 없이 보내면 지금처럼 입력창의 글을 보내고 비운다', async () => {
    const w = await mountWithSlots(snap([sg()]))
    await w.find('[data-test="slot-input"]').setValue('쓰던 글')
    await w.find('[data-test="slot-plain"]').trigger('click')
    await flushPromises()
    expect(askCall()![1]).toEqual({ method: 'POST', body: { answer: '쓰던 글', replyToSeq: 3 } })
    expect(w.find('[data-test="slot-answer"]').text()).toBe('')
    w.unmount()
  })

  it('가장 최근 답변의 PENDING 제안만 suggest 슬롯으로 나간다', async () => {
    const w = await mountWithSlots(
      snap([
        sg({ id: 1, turnSeq: 1 }),
        sg({ id: 2, turnSeq: 3 }),
        sg({ id: 3, turnSeq: 3, kind: 'REF_REPO', status: 'DISMISSED', repoAlias: '공통 UI', repoCatalogId: 11 }),
        sg({ id: 4, turnSeq: 3, kind: 'REF_REPO', repoAlias: '배치 서버', repoCatalogId: 12 }),
      ]),
    )
    expect(w.findAll('[data-test="slot-suggest"]')).toHaveLength(1)
    expect(w.find('[data-test="slot-ids"]').text()).toBe('2,4')
    const bubbles = w.findAll('.bubble-row.assistant')
    expect(bubbles[1]!.find('[data-test="slot-suggest"]').exists()).toBe(true) // 가장 최근 답변 아래
    expect(bubbles[0]!.find('[data-test="slot-suggest"]').exists()).toBe(false)
    // 같은 턴의 결정된 제안은 한 줄로
    expect(bubbles[1]!.findAll('[data-test="suggest-decided"]').map((n) => n.text())).toEqual([
      '제안: 참조 레포 공통 UI — 닫음',
    ])
    w.unmount()
  })

  it('지난 답변의 제안은 한 줄로만 보이고 슬롯이 없다', async () => {
    const w = await mountWithSlots(
      snap([
        sg({ id: 1, turnSeq: 1 }),
        sg({ id: 2, turnSeq: 1, kind: 'REF_REPO', status: 'ACCEPTED', repoAlias: '공통 UI', repoCatalogId: 11 }),
      ]),
    )
    expect(w.find('[data-test="slot-suggest"]').exists()).toBe(false)
    const first = w.findAll('.bubble-row.assistant')[0]!
    expect(first.findAll('[data-test="suggest-decided"]').map((n) => n.text())).toEqual([
      '제안: DB 연결 — 연결하지 않음',
      '제안: 참조 레포 공통 UI — 연결함',
    ])
    expect(first.find('button').exists()).toBe(false)
    w.unmount()
  })

  it('입력 대기가 아니면 슬롯의 awaiting이 false다', async () => {
    const w = await mountWithSlots(snap([sg()]))
    expect(w.find('[data-test="slot-awaiting"]').text()).toBe('true')
    expect(w.find('[data-test="slot-sending"]').text()).toBe('false')
    FakeEventSource.last().emit('status', 'RUNNING')
    await flushPromises()
    expect(w.find('[data-test="slot-awaiting"]').text()).toBe('false')
    w.unmount()
  })

  it('dismiss는 제안마다 POST하고 응답으로 상태를 바꾼다', async () => {
    const w = await mountWithSlots(snap([sg({ id: 1 }), sg({ id: 2, kind: 'REF_REPO', repoAlias: '공통 UI', repoCatalogId: 11 })]))
    const vm = w.vm as unknown as { $q: { notify: (opts: unknown) => void } }
    const notifySpy = vi.spyOn(vm.$q, 'notify')
    useApiMock.mockImplementation((url: string) => {
      if (url === '/api/questions/9/suggestions/1/dismiss') return Promise.resolve(sg({ id: 1, status: 'DISMISSED' }))
      if (url === '/api/questions/9/suggestions/2/dismiss') return Promise.reject({ statusCode: 409 })
      return Promise.resolve(null)
    })
    await w.find('[data-test="slot-dismiss"]').trigger('click')
    await flushPromises()
    expect(useApiMock).toHaveBeenCalledWith('/api/questions/9/suggestions/1/dismiss', { method: 'POST' })
    expect(useApiMock).toHaveBeenCalledWith('/api/questions/9/suggestions/2/dismiss', { method: 'POST' })
    expect(w.find('[data-test="slot-ids"]').text()).toBe('2') // 409는 조용히 넘긴다 — 실제 상태는 SSE가 가져온다
    expect(w.findAll('[data-test="suggest-decided"]').map((n) => n.text())).toEqual(['제안: DB 연결 — 닫음'])
    expect(notifySpy).not.toHaveBeenCalled()

    useApiMock.mockImplementation(() => Promise.reject({ statusCode: 500, data: { message: '서버 오류' } }))
    await w.find('[data-test="slot-dismiss"]').trigger('click')
    await flushPromises()
    expect(notifySpy).toHaveBeenCalledTimes(1)
    expect(notifySpy).toHaveBeenCalledWith(expect.objectContaining({ type: 'negative' }))
    notifySpy.mockRestore()
    w.unmount()
  })

  // 스트림을 끊었다가 다시 연다. 재연결 타이머(1초)만 페이크로 돌리고 flushPromises 전에 되돌린다.
  async function reconnectWith(snapshot: unknown) {
    vi.useFakeTimers()
    FakeEventSource.last().triggerError()
    vi.advanceTimersByTime(1000)
    vi.useRealTimers()
    useApiMock.mockResolvedValueOnce(snapshot)
    FakeEventSource.last().triggerOpen()
    await flushPromises()
  }

  it('재연결되면 스냅샷을 다시 받아 놓친 제안을 채운다', async () => {
    const w = await mountWithSlots(snap([]))
    FakeEventSource.last().triggerOpen()
    expect(w.find('[data-test="slot-suggest"]').exists()).toBe(false)
    const before = FakeEventSource.instances.length
    await reconnectWith(snap([sg()]))
    expect(FakeEventSource.instances.length).toBe(before + 1)
    expect(useApiMock.mock.calls.filter((c: unknown[]) => c[0] === '/api/questions/9')).toHaveLength(2)
    expect(w.find('[data-test="slot-ids"]').text()).toBe('1')
    // 재연결 스냅샷의 턴으로 말풍선이 늘지 않는다(제안만 반영)
    expect(w.findAll('.bubble-row.assistant')).toHaveLength(2)
    w.unmount()
  })

  it('재연결 스냅샷이 놓친 상태 변경을 반영한다', async () => {
    const w = await mountWithSlots(snap([sg()]))
    expect(w.find('[data-test="slot-ids"]').text()).toBe('1')
    await reconnectWith(snap([sg({ status: 'ACCEPTED' })]))
    expect(w.find('[data-test="slot-suggest"]').exists()).toBe(false)
    expect(w.findAll('[data-test="suggest-decided"]').map((n) => n.text())).toEqual(['제안: DB 연결 — 연결함'])
    w.unmount()
  })

  it('재연결 스냅샷을 못 받아도 스트림은 그대로다', async () => {
    const w = await mountWithSlots(snap([sg()]))
    vi.useFakeTimers()
    FakeEventSource.last().triggerError()
    vi.advanceTimersByTime(1000)
    vi.useRealTimers()
    useApiMock.mockRejectedValueOnce(new Error('500'))
    FakeEventSource.last().triggerOpen()
    await flushPromises()
    expect(w.find('[data-test="slot-ids"]').text()).toBe('1')
    FakeEventSource.last().emit('suggestion', sg({ status: 'DISMISSED' }))
    await flushPromises()
    expect(w.find('[data-test="slot-suggest"]').exists()).toBe(false)
    w.unmount()
  })

  it('ask 응답의 제안 상태로 카드를 바로 정리한다', async () => {
    const w = await mountWithSlots(snap([sg()]))
    useApiMock.mockResolvedValueOnce(snap([sg({ status: 'ACCEPTED' })], 'QUEUED'))
    await w.find('[data-test="slot-accept"]').trigger('click')
    await flushPromises()
    expect(askCall()).toBeTruthy()
    expect(w.find('[data-test="slot-suggest"]').exists()).toBe(false)
    expect(w.findAll('[data-test="suggest-decided"]').map((n) => n.text())).toEqual(['제안: DB 연결 — 연결함'])
    w.unmount()
  })

  it('삭제된 레포의 참조 제안만 있으면 카드를 그리지 않고 한 줄만 보인다', async () => {
    const w = await mountWithSlots(snap([sg({ id: 7, kind: 'REF_REPO', repoCatalogId: null, repoAlias: null, dbOptions: [] })]))
    expect(w.find('[data-test="slot-suggest"]').exists()).toBe(false)
    const last = w.findAll('.bubble-row.assistant')[1]!
    expect(last.findAll('[data-test="suggest-decided"]').map((n) => n.text())).toEqual([
      '제안: 참조 레포 (삭제된 레포) — 연결하지 않음',
    ])
    w.unmount()
  })

  it('작업 인터뷰(INTERVIEW) 패널에는 제안 슬롯이 없다', async () => {
    const w = await mountWithSlots(snap([sg({ id: 1, turnSeq: 3 }), sg({ id: 2, turnSeq: 1, status: 'DISMISSED' })]), {})
    expect(w.find('[data-test="slot-suggest"]').exists()).toBe(false)
    expect(w.find('[data-test="suggest-decided"]').exists()).toBe(false)
    expect(w.find('.bubble-stack-assistant').exists()).toBe(false) // 말풍선 마크업도 예전 그대로
    w.unmount()
  })
})

// 간단 인터뷰 입력 폼(스펙 2026-12-03 §5.5·§5.6) — 가장 최근 질문 말풍선 아래에 폼을 그리고, 제출하면 합성한 글을 평소 답변 경로로 보낸다.
describe('InterviewPanel 입력 폼 (스펙 2026-12-03 §5.5·§5.6)', () => {
  type Raw = { createSurface: { components: Array<Record<string, unknown>> } }
  type Panel = Awaited<ReturnType<typeof mountPanel>>
  /** 골든을 복사해 바꾼 surface — 다른 질문 턴용 */
  function surfaceOf(mutate: (raw: Raw) => void = () => {}) {
    const raw = structuredClone(FORM_SURFACE_GOLDEN) as unknown as Raw
    mutate(raw)
    return raw
  }
  const part = (raw: Raw, id: string) => raw.createSurface.components.find((c) => c.id === id)!
  const FORM = '[data-test="a2ui-form"]'
  const answerCalls = () => useApiMock.mock.calls.filter((c: unknown[]) => String(c[0]).endsWith('/answer'))
  async function askQuestion(w: Panel, seq: number, surface?: unknown, content = '인증과 범위를 알려 주세요') {
    FakeEventSource.last().emit('question', { seq, content, ...(surface !== undefined ? { surface } : {}) })
    await flushPromises()
  }
  const radios = (w: Panel) => w.findAll('[data-test="form-choice-q1"] [role="radio"]')
  const checkedLabels = (w: Panel) => radios(w).filter((r) => r.attributes('aria-checked') === 'true').map((r) => r.text())
  const q2 = (w: Panel) => w.find('[data-test="form-field-q2"]')
  const submit = (w: Panel) => w.find('[data-test="form-submit"]')
  const draftEmits = (w: Panel) => (w.emitted('update:formDraft') ?? []).map((a) => a[0])

  describe('보이는 조건', () => {
    it('INTERVIEW의 가장 최근 질문이고 입력 대기면 그 말풍선 아래에 폼이 보인다', async () => {
      const w = await mountPanel(5)
      await askQuestion(w, 3, FORM_SURFACE_GOLDEN)
      expect(w.findAll(FORM)).toHaveLength(1)
      const bubble = w.findAll('.bubble-row.assistant')[0]!
      expect(bubble.text()).toContain('인증과 범위를 알려 주세요') // 글 질문은 그대로
      expect(bubble.find(FORM).exists()).toBe(true)
      expect(bubble.text()).toContain('1. 인증 방식은?')
      expect(w.find('.answer-bar textarea').exists()).toBe(true) // 입력창도 그대로 쓸 수 있다
      w.unmount()
    })

    it('surface가 없으면 폼도 말풍선 래퍼도 없다(예전 마크업 그대로)', async () => {
      const w = await mountPanel(5)
      await askQuestion(w, 3)
      expect(w.find(FORM).exists()).toBe(false)
      expect(w.find('.bubble-stack-assistant').exists()).toBe(false)
      w.unmount()
    })

    it('입력하고 다시 그려도 surface를 다시 검증하지 않는다', async () => {
      const w = await mountPanel(5)
      await askQuestion(w, 3, FORM_SURFACE_GOLDEN)
      expect(w.find(FORM).exists()).toBe(true)
      vi.mocked(parseSurface).mockClear()
      await radios(w)[0].trigger('click')
      await q2(w).setValue('가')
      await q2(w).setValue('가나')
      ;(w.vm as unknown as { $forceUpdate: () => void }).$forceUpdate()
      await flushPromises()
      expect(w.find(FORM).exists()).toBe(true)
      expect(parseSurface).not.toHaveBeenCalled()
      w.unmount()
    })

    it('스냅샷으로 복원한 질문 턴에도 폼이 보인다(새로고침)', async () => {
      const w = await mountPanel(5, {
        statusName: 'AWAITING_INPUT',
        turns: [{ seq: 3, role: 'assistant', kind: 'question', content: '복원된 질문', surface: FORM_SURFACE_GOLDEN }],
        plan: null,
      })
      expect(w.findAll(FORM)).toHaveLength(1)
      expect(w.text()).toContain('복원된 질문')
      w.unmount()
    })

    it('readonly이면 폼이 없고 질문 글은 보인다', async () => {
      const w = await mountPanel(5, undefined, { readonly: true })
      await askQuestion(w, 3, FORM_SURFACE_GOLDEN)
      expect(w.find(FORM).exists()).toBe(false)
      expect(w.text()).toContain('인증과 범위를 알려 주세요')
      w.unmount()
    })

    it('질문 세션(QUESTION)에는 surface가 와도 폼이 없다', async () => {
      const w = await mountPanel(5, undefined, { kind: 'QUESTION' })
      await askQuestion(w, 3, FORM_SURFACE_GOLDEN)
      expect(w.find(FORM).exists()).toBe(false)
      expect(w.text()).toContain('인증과 범위를 알려 주세요')
      w.unmount()
    })

    it('더 새로운 질문이 오면 옛 턴의 폼은 사라지고 새 턴에만 보인다', async () => {
      const w = await mountPanel(5)
      await askQuestion(w, 3, FORM_SURFACE_GOLDEN, '첫 질문')
      await askQuestion(w, 5, undefined, '글로만 묻는 둘째 질문')
      expect(w.find(FORM).exists()).toBe(false) // 옛 턴(3)에도, surface 없는 새 턴(5)에도 없다
      expect(w.text()).toContain('첫 질문')
      await askQuestion(w, 7, FORM_SURFACE_GOLDEN, '셋째 질문')
      const bubbles = w.findAll('.bubble-row.assistant')
      expect(w.findAll(FORM)).toHaveLength(1)
      expect(bubbles[2]!.find(FORM).exists()).toBe(true)
      expect(bubbles[0]!.find(FORM).exists()).toBe(false)
      w.unmount()
    })

    it('입력 대기가 아니면(대기열·실행 중) 폼이 없다', async () => {
      const w = await mountPanel(5)
      await askQuestion(w, 3, FORM_SURFACE_GOLDEN)
      expect(w.find(FORM).exists()).toBe(true)
      for (const status of ['QUEUED', 'RUNNING']) {
        FakeEventSource.last().emit('status', status)
        await flushPromises()
        expect(w.find(FORM).exists(), status).toBe(false)
      }
      FakeEventSource.last().emit('status', 'AWAITING_INPUT')
      await flushPromises()
      expect(w.find(FORM).exists()).toBe(true) // 다시 입력 대기가 되면 돌아온다
      w.unmount()
    })

    it('계획 고쳐 달라기(PLAN_READY)는 입력창이 열려도 폼이 없다 — 입력 대기만 연다', async () => {
      const w = await mountPanel(5, {
        statusName: 'PLAN_READY',
        superpowersEnabled: false,
        turns: [
          { seq: 1, role: 'assistant', kind: 'question', content: '범위는?', surface: FORM_SURFACE_GOLDEN },
          { seq: 2, role: 'user', kind: 'answer', content: '대시보드만' },
        ],
        plan: { designMarkdown: '# 설계', planMarkdown: '# 플랜', planJson: '[]' },
      })
      expect(w.find('.answer-bar textarea').attributes('disabled')).toBeUndefined() // 계획 고쳐 달라기로 열려 있다
      expect(w.find(FORM).exists()).toBe(false)
      w.unmount()
    })

    it('검증에 실패한 surface는 폼 없이 질문 글만 보인다', async () => {
      const w = await mountPanel(5)
      const bad = surfaceOf((raw) => {
        raw.createSurface.components.push({ id: 'pic', component: 'Image', url: 'https://example.com/x.png' })
        ;(part(raw, 'root').children as string[]).push('pic')
      })
      await askQuestion(w, 3, bad, '이미지가 섞인 질문')
      expect(w.find(FORM).exists()).toBe(false)
      expect(w.find('img').exists()).toBe(false)
      expect(w.text()).toContain('이미지가 섞인 질문')
      expect(w.find('.bubble-stack-assistant').exists()).toBe(false)
      w.unmount()
    })

    it('모양이 틀린 surface(문자열·배열)도 폼 없이 질문 글만 보인다', async () => {
      const w = await mountPanel(5)
      await askQuestion(w, 3, 'not-an-object', '문자열 surface')
      await askQuestion(w, 5, [FORM_SURFACE_GOLDEN], '배열 surface')
      expect(w.find(FORM).exists()).toBe(false)
      expect(w.text()).toContain('문자열 surface')
      expect(w.text()).toContain('배열 surface')
      w.unmount()
    })
  })

  describe('제출', () => {
    it('고르고 쓴 값을 합성한 글을 평소 답변 경로로 보내고 입력창 글은 그대로 둔다', async () => {
      const w = await mountPanel(5)
      await askQuestion(w, 3, FORM_SURFACE_GOLDEN)
      await w.find('.answer-bar textarea').setValue('쓰던 글')
      await radios(w)[1].trigger('click') // JWT
      await q2(w).setValue('로그인은 SSO로')

      useApiMock.mockResolvedValueOnce({})
      await submit(w).trigger('click')
      await flushPromises()

      expect(answerCalls()).toHaveLength(1)
      expect(useApiMock).toHaveBeenCalledWith('/api/interviews/5/answer', {
        method: 'POST',
        body: { answer: '1. 인증 방식은? → JWT\n2. 그 밖에 알아야 할 점 → 로그인은 SSO로', replyToSeq: 3 },
      })
      expect((w.find('.answer-bar textarea').element as HTMLTextAreaElement).value).toBe('쓰던 글')
      // 낙관적 내 말풍선은 합성한 글이고, 폼은 입력 대기가 끝나 사라진다
      expect(w.find('.bubble-row.user').text()).toContain('1. 인증 방식은? → JWT')
      expect(w.find(FORM).exists()).toBe(false)
      w.unmount()
    })

    it('모든 칸이 비었으면 보내지 않고 안내를 보인다', async () => {
      const w = await mountPanel(5)
      await askQuestion(w, 3, FORM_SURFACE_GOLDEN)
      await submit(w).trigger('click')
      await flushPromises()
      expect(answerCalls()).toHaveLength(0)
      expect(w.find('[data-test="form-empty-hint"]').exists()).toBe(true)
      w.unmount()
    })

    it('새 질문이 오면 그 폼은 비어 있고 이전 폼의 값이 섞이지 않는다', async () => {
      const w = await mountPanel(5)
      await askQuestion(w, 3, FORM_SURFACE_GOLDEN, '첫 질문')
      await radios(w)[1].trigger('click')
      await q2(w).setValue('첫 폼에서 쓴 글')
      expect(checkedLabels(w)).toEqual(['JWT'])

      // 같은 키(q1·q2·extra)를 쓰지만 라벨·선택지가 다른 새 폼
      const next = surfaceOf((raw) => {
        part(raw, 'q1').label = '1. 저장소는?'
        part(raw, 'q1').options = [
          { label: 'MySQL', value: '1' },
          { label: 'PostgreSQL', value: '2' },
        ]
        part(raw, 'q2').label = '2. 데이터 양은?'
      })
      await askQuestion(w, 5, next, '둘째 질문')

      expect(w.findAll(FORM)).toHaveLength(1)
      expect(w.text()).toContain('1. 저장소는?')
      expect(radios(w).map((r) => r.text())).toEqual(['MySQL', 'PostgreSQL'])
      expect(checkedLabels(w)).toEqual([])
      expect((q2(w).element as HTMLTextAreaElement).value).toBe('')

      // 새 폼의 제출에는 새 값만 실린다
      await radios(w)[0].trigger('click')
      useApiMock.mockResolvedValueOnce({})
      await submit(w).trigger('click')
      await flushPromises()
      expect(useApiMock).toHaveBeenCalledWith('/api/interviews/5/answer', {
        method: 'POST',
        body: { answer: '1. 저장소는? → MySQL\n2. 데이터 양은? → (답 없음)', replyToSeq: 5 },
      })
      w.unmount()
    })

    it('요청이 진행 중일 때 다시 눌러도 요청은 한 번이다(같은 틱의 연타 포함)', async () => {
      const w = await mountPanel(5)
      await askQuestion(w, 3, FORM_SURFACE_GOLDEN)
      await radios(w)[0].trigger('click')

      let resolveAnswer!: (v: unknown) => void
      useApiMock.mockReturnValueOnce(new Promise((resolve) => (resolveAnswer = resolve)))
      const btn = submit(w).element as HTMLElement
      btn.click()
      btn.click() // 화면이 다시 그려지기 전의 연타 — props로 내려가는 sending이 아직 false인 순간
      await flushPromises()
      expect(answerCalls()).toHaveLength(1)

      await submit(w).trigger('click') // 진행 중 — 버튼은 로딩이고 눌러도 막힌다
      await flushPromises()
      expect(answerCalls()).toHaveLength(1)
      expect(submit(w).find('.q-spinner').exists()).toBe(true) // sending이 렌더러까지 내려가 버튼이 로딩 중이다

      resolveAnswer({})
      await flushPromises()
      expect(answerCalls()).toHaveLength(1)
      expect(w.findAll('.bubble-row.user')).toHaveLength(1)
      w.unmount()
    })

    it('409 응답이면 알리고 폼 값은 그대로 남는다', async () => {
      const w = await mountPanel(5)
      await askQuestion(w, 3, FORM_SURFACE_GOLDEN)
      const vm = w.vm as unknown as { $q: { notify: (opts: unknown) => void } }
      const notifySpy = vi.spyOn(vm.$q, 'notify')
      await radios(w)[1].trigger('click')
      await q2(w).setValue('남아야 하는 글')

      useApiMock.mockRejectedValueOnce({ statusCode: 409 })
      await submit(w).trigger('click')
      await flushPromises()

      expect(answerCalls()).toHaveLength(1)
      expect(notifySpy).toHaveBeenCalledWith({ type: 'warning', message: '세션이 만료되었거나 이미 처리된 답변입니다' })
      expect(w.findAll(FORM)).toHaveLength(1) // 폼은 그대로 입력 대기
      expect(checkedLabels(w)).toEqual(['JWT'])
      expect((q2(w).element as HTMLTextAreaElement).value).toBe('남아야 하는 글')
      expect(w.find('.bubble-row.user').exists()).toBe(false) // 낙관적 말풍선도 없다
      expect(submit(w).find('.q-spinner').exists()).toBe(false) // 다시 보낼 수 있다

      // 다시 눌러 보낼 수 있다
      useApiMock.mockResolvedValueOnce({})
      await submit(w).trigger('click')
      await flushPromises()
      expect(answerCalls()).toHaveLength(2)
      notifySpy.mockRestore()
      w.unmount()
    })
  })

  describe('formDraft (처리함에서 건을 오가도 값을 유지)', () => {
    it('prop으로 준 값이 그 턴의 폼에 채워진다', async () => {
      const w = await mountPanel(5, undefined, { formDraft: { 3: { q1: ['2'], q2: '쓰던 글', extra: '' } } })
      await askQuestion(w, 3, FORM_SURFACE_GOLDEN)
      expect(checkedLabels(w)).toEqual(['JWT'])
      expect((q2(w).element as HTMLTextAreaElement).value).toBe('쓰던 글')
      expect(draftEmits(w)).toEqual([]) // 채우기만으로는 알리지 않는다
      w.unmount()
    })

    it('편집할 때마다 { seq: 값 } 전체를 update:formDraft로 알린다', async () => {
      const w = await mountPanel(5, undefined, { formDraft: { 3: { q1: ['2'], q2: '쓰던 글', extra: '' } } })
      await askQuestion(w, 3, FORM_SURFACE_GOLDEN)

      await q2(w).setValue('고친 글')
      expect(draftEmits(w).at(-1)).toEqual({ 3: { q1: ['2'], q2: '고친 글', extra: '' } })
      await radios(w)[0].trigger('click')
      expect(draftEmits(w).at(-1)).toEqual({ 3: { q1: ['1'], q2: '고친 글', extra: '' } })
      expect(draftEmits(w)).toHaveLength(2)
      w.unmount()
    })

    it('빈 객체로 시작해도(처리함의 기본) 첫 편집부터 알린다', async () => {
      const w = await mountPanel(5, undefined, { formDraft: {} })
      await askQuestion(w, 3, FORM_SURFACE_GOLDEN)
      await radios(w)[0].trigger('click')
      expect(draftEmits(w)).toEqual([{ 3: { q1: ['1'], q2: '', extra: '' } }])
      w.unmount()
    })

    it('prop을 안 주면 편집해도 알리지 않고 컴포넌트 안에서만 쓴다', async () => {
      const w = await mountPanel(5)
      await askQuestion(w, 3, FORM_SURFACE_GOLDEN)
      await radios(w)[1].trigger('click')
      await q2(w).setValue('내부 값')
      expect(w.emitted('update:formDraft')).toBeUndefined()
      expect(checkedLabels(w)).toEqual(['JWT']) // 값은 폼에 그대로 있다
      expect((q2(w).element as HTMLTextAreaElement).value).toBe('내부 값')
      w.unmount()
    })

    it('보내기에 성공하면 그 턴의 값을 비우고 알린다', async () => {
      const w = await mountPanel(5, undefined, { formDraft: { 3: { q1: ['2'], q2: '', extra: '' } } })
      await askQuestion(w, 3, FORM_SURFACE_GOLDEN)
      useApiMock.mockResolvedValueOnce({})
      await submit(w).trigger('click')
      await flushPromises()
      expect(answerCalls()).toHaveLength(1)
      expect(draftEmits(w).at(-1)).toEqual({})
      w.unmount()
    })

    it('보내기에 실패하면 값은 그대로이고 비움 알림도 없다', async () => {
      const w = await mountPanel(5, undefined, { formDraft: { 3: { q1: ['2'], q2: '', extra: '' } } })
      await askQuestion(w, 3, FORM_SURFACE_GOLDEN)
      useApiMock.mockRejectedValueOnce({ statusCode: 409 })
      await submit(w).trigger('click')
      await flushPromises()
      expect(draftEmits(w)).toEqual([])
      expect(checkedLabels(w)).toEqual(['JWT'])
      w.unmount()
    })

    it('다른 턴의 초안은 지금 폼에 섞이지 않는다', async () => {
      const w = await mountPanel(5, undefined, { formDraft: { 3: { q1: ['2'], q2: '옛 턴의 글', extra: '' } } })
      await askQuestion(w, 3, FORM_SURFACE_GOLDEN, '옛 질문')
      await askQuestion(w, 5, FORM_SURFACE_GOLDEN, '새 질문')
      expect(checkedLabels(w)).toEqual([])
      expect((q2(w).element as HTMLTextAreaElement).value).toBe('')
      await radios(w)[0].trigger('click')
      // 옛 턴의 초안은 그대로 두고 새 턴 값만 더한다
      expect(draftEmits(w).at(-1)).toEqual({
        3: { q1: ['2'], q2: '옛 턴의 글', extra: '' },
        5: { q1: ['1'], q2: '', extra: '' },
      })
      w.unmount()
    })
  })
})
