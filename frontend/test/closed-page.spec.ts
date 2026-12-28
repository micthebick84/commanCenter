import { mount, flushPromises } from '@vue/test-utils'
import { describe, it, expect, beforeEach, afterEach, vi } from 'vitest'
import { defineComponent, h, reactive } from 'vue'
import { QInput, QLayout, QPageContainer, QPagination, QSelect, QToggle } from 'quasar'
import ClosedPage from '../pages/closed.vue'
import { authStub, useApiMock } from './mocks/nuxt'
import { setViewportWidth } from './mocks/screen'

// 종료 작업 화면 — 조건은 주소가 원본이고, 바꾸면 첫 쪽부터 다시 읽는다. 작업 화면에 있던 작업종료 줄의 부분 패치·삭제도 여기서 한다.

// navigateTo 목이 쿼리를 바꾸면 화면이 따라온다(실제 앱의 replace와 같은 모양)
const route = reactive({ path: '/closed', params: {}, query: {} as Record<string, string> })
;(globalThis as any).useRoute = () => route
const navigateToMock = vi.fn((to: string | { path: string; query?: Record<string, string> }, _opts?: unknown) => {
  if (typeof to !== 'string' && to.path === '/closed') route.query = { ...(to.query ?? {}) }
  return Promise.resolve()
})
;(globalThis as any).navigateTo = navigateToMock

const PageWrapper = defineComponent({
  setup: () => () =>
    h(QLayout, { view: 'hHh lpR fFf' }, { default: () => h(QPageContainer, {}, { default: () => h(ClosedPage) }) }),
})

const patch = { name: 'patch-task-7.zip', sizeBytes: 1024, fileCount: 3, empty: false, uploadedAt: null }
const closeWith = (over: Record<string, unknown> = {}) => ({ progress: [], mergeCommitSha: null, notePath: null, ...over })
const row = (id: number, over: Record<string, unknown> = {}) => ({
  id, title: `작업 ${id}`, repo: 'Widgets', requesterId: 'alice', taskType: null,
  createdAt: '2026-12-20T01:00:00Z', closedAt: '2026-12-23T15:30:00Z', prUrl: null, prNumber: null, totalCostUsd: null,
  close: closeWith(), ...over,
})

let list: { content: unknown[]; totalElements: number; totalPages: number }
function stubApi(content: unknown[], totalPages = 1) {
  list = { content, totalElements: content.length, totalPages }
  useApiMock.mockImplementation((url: string) => {
    if (url === '/api/tasks/closed') return Promise.resolve(list)
    if (url === '/api/tasks/closed/repos') return Promise.resolve([{ name: 'Widgets', count: 5 }, { name: '대시보드 A', count: 4 }])
    if (url.endsWith('/patch/download-link')) return Promise.resolve({ url: '/api/patch-downloads/tok' })
    return Promise.resolve(null)
  })
}
const listCalls = () => useApiMock.mock.calls.filter((c) => c[0] === '/api/tasks/closed')
const lastParams = () => listCalls().at(-1)![1].params

async function mountPage() {
  const w = mount(PageWrapper, { attachTo: document.body })
  await flushPromises()
  return w
}
const byTest = (w: Awaited<ReturnType<typeof mountPage>>, comp: any, id: string) =>
  w.findAllComponents(comp).find((c: any) => c.vm.$attrs['data-test'] === id) as any

/** 날짜 칸은 입력이 멎고 0.5초 뒤에 조건이 된다 */
async function dateWait() {
  await new Promise((r) => setTimeout(r, 550))
  await flushPromises()
}

// confirmDialog($q)는 페이지와 별개의 Vue 앱이라 unmount로 같이 내려가지 않는다
function disposeGlobalDialogs() {
  document.body.querySelectorAll<HTMLElement>('[id^="q-portal--dialog"]').forEach((el) => {
    ;(el as unknown as { __vue_app__?: { unmount: () => void } }).__vue_app__?.unmount()
  })
}

describe('pages/closed — 종료 작업', () => {
  beforeEach(async () => {
    authStub.isAdmin = false
    route.query = {}
    navigateToMock.mockClear()
    await setViewportWidth(1280)
  })
  afterEach(async () => {
    disposeGlobalDialogs()
    await setViewportWidth(1024)
    document.body.innerHTML = ''
  })

  it('조건 없이 열면 첫 쪽을 읽고 레포·종료일(서울 날짜)·상세 링크를 보여 준다', async () => {
    stubApi([row(7)])
    const w = await mountPage()
    expect(lastParams()).toEqual({ repo: undefined, from: undefined, to: undefined, mine: 'false', page: 0, size: 20 })
    const text = w.find('[data-test="closed-table"]').text()
    expect(text).toContain('Widgets')
    expect(text).toContain('2026-12-24') // UTC로는 12-23 밤
    expect(w.find('[data-test="closed-row-7"] a').attributes('href')).toBe('/tasks/7')
    expect(w.find('[data-test="closed-total"]').text()).toBe('총 1건')
    expect(w.find('[data-test="closed-clear"]').exists()).toBe(false)
    w.unmount()
  })

  it('주소의 조건으로 바로 연다', async () => {
    route.query = { repo: '대시보드 A', from: '2026-12-01', to: '2026-12-24', page: '2' }
    stubApi([row(7)], 3)
    const w = await mountPage()
    expect(lastParams()).toEqual({ repo: '대시보드 A', from: '2026-12-01', to: '2026-12-24', mine: 'false', page: 1, size: 20 })
    expect(byTest(w, QPagination, 'closed-pagination').props('modelValue')).toBe(2)
    w.unmount()
  })

  it('레포·날짜를 바꾸면 첫 쪽부터 다시 읽고, 주소는 replace로 바꾼다', async () => {
    route.query = { page: '3' }
    stubApi([row(7)], 5)
    const w = await mountPage()
    byTest(w, QSelect, 'closed-repo').vm.$emit('update:modelValue', 'Widgets')
    await flushPromises()
    expect(navigateToMock).toHaveBeenLastCalledWith({ path: '/closed', query: { repo: 'Widgets' } }, { replace: true })
    expect(lastParams()).toMatchObject({ repo: 'Widgets', page: 0 })

    byTest(w, QInput, 'closed-from').vm.$emit('update:modelValue', '2026-12-01')
    byTest(w, QInput, 'closed-to').vm.$emit('update:modelValue', '2026-12-24')
    await dateWait()
    expect(lastParams()).toMatchObject({ repo: 'Widgets', from: '2026-12-01', to: '2026-12-24' })

    byTest(w, QPagination, 'closed-pagination').vm.$emit('update:modelValue', 4)
    await flushPromises()
    expect(lastParams()).toMatchObject({ repo: 'Widgets', from: '2026-12-01', to: '2026-12-24', page: 3 })

    await w.find('[data-test="closed-clear"]').trigger('click')
    await flushPromises()
    expect(route.query).toEqual({})
    w.unmount()
  })

  it('연도를 고쳐 치는 동안의 중간값은 조회하지 않고, 기다리는 동안 다른 조건을 바꿔도 날짜가 사라지지 않는다', async () => {
    route.query = { from: '2026-12-15' }
    stubApi([row(7)])
    const w = await mountPage()
    const input = byTest(w, QInput, 'closed-from')
    for (const v of ['0002-12-15', '0020-12-15', '0202-12-15', '2025-12-15']) {
      input.vm.$emit('update:modelValue', v)
      await flushPromises()
    }
    expect(listCalls()).toHaveLength(1)
    await dateWait()
    expect(listCalls()).toHaveLength(2)
    expect(lastParams()).toMatchObject({ from: '2025-12-15' })

    input.vm.$emit('update:modelValue', '2025-11-15')
    byTest(w, QSelect, 'closed-repo').vm.$emit('update:modelValue', 'Widgets')
    await flushPromises()
    expect(lastParams()).toMatchObject({ from: '2025-11-15', repo: 'Widgets' })

    // 기다리는 동안 조건을 지우면 치던 날짜가 뒤늦게 되살아나지 않는다
    input.vm.$emit('update:modelValue', '2025-10-15')
    await w.find('[data-test="closed-clear"]').trigger('click')
    await dateWait()
    expect(route.query).toEqual({})
    expect(input.props('modelValue')).toBe('')
    w.unmount()
  })

  it('날짜가 거꾸로면 부르지 않고 이유를 알린다', async () => {
    route.query = { from: '2026-12-24', to: '2026-12-01' }
    stubApi([row(7)])
    const w = await mountPage()
    expect(listCalls()).toHaveLength(0)
    expect(w.text()).toContain('시작 날짜가 끝 날짜보다 늦습니다')
    w.unmount()
  })

  it('빈 결과는 조건이 있을 때와 없을 때 문구가 다르다', async () => {
    stubApi([], 0)
    let w = await mountPage()
    expect(w.text()).toContain('종료된 작업이 없습니다')
    w.unmount()
    route.query = { repo: 'X' }
    w = await mountPage()
    expect(w.text()).toContain('조건에 맞는 종료 작업이 없습니다')
    w.unmount()
  })

  it('조회 실패는 빈 목록이 아니라 오류로 보이고 다시 시도할 수 있다', async () => {
    stubApi([row(7)])
    useApiMock.mockImplementationOnce(() => Promise.reject({ data: { message: '서버 오류' } }))
    const w = await mountPage()
    expect(w.find('[data-test="closed-error"]').text()).toContain('서버 오류')
    expect(w.text()).not.toContain('종료된 작업이 없습니다')
    await w.find('[data-test="closed-error"] button').trigger('click')
    await flushPromises()
    expect(w.find('[data-test="closed-error"]').exists()).toBe(false)
    expect(w.find('[data-test="closed-row-7"]').exists()).toBe(true)
    w.unmount()
  })

  it('먼저 보낸 조회가 늦게 와도 마지막 조건의 결과가 남는다', async () => {
    stubApi([row(1)])
    let releaseSlow!: (v: unknown) => void
    useApiMock.mockImplementationOnce(() => new Promise((r) => { releaseSlow = r }))
    const w = await mountPage()
    route.query = { repo: 'Widgets' }
    await flushPromises()
    expect(w.find('[data-test="closed-row-1"]').exists()).toBe(true)
    releaseSlow({ content: [row(99)], totalElements: 1, totalPages: 1 })
    await flushPromises()
    expect(w.find('[data-test="closed-row-99"]').exists()).toBe(false)
    expect(w.find('[data-test="closed-row-1"]').exists()).toBe(true)
    w.unmount()
  })

  it('있는 쪽보다 뒤를 열면 마지막 쪽으로 옮긴다', async () => {
    route.query = { page: '9' }
    stubApi([], 2)
    useApiMock.mockImplementationOnce(() => Promise.resolve({ content: [], totalElements: 25, totalPages: 2 }))
    const w = await mountPage()
    expect(route.query).toEqual({ page: '2' })
    w.unmount()
  })

  it('레포 이름 일부로 고를 목록을 좁힌다', async () => {
    stubApi([row(7)])
    const w = await mountPage()
    const select = byTest(w, QSelect, 'closed-repo')
    expect(select.props('options').map((o: any) => o.value)).toEqual(['Widgets', '대시보드 A'])
    select.vm.$emit('filter', 'widg', (fn: () => void) => fn())
    await flushPromises()
    expect(select.props('options')).toEqual([{ value: 'Widgets', label: 'Widgets', count: 5 }])
    w.unmount()
  })

  it('등록자 열과 "내 작업만"은 관리자에게만 있고, 켜면 레포 목록도 다시 읽는다', async () => {
    stubApi([row(7)])
    let w = await mountPage()
    expect(byTest(w, QToggle, 'closed-mine')).toBeUndefined()
    expect(w.find('thead').text()).not.toContain('등록자')
    w.unmount()

    authStub.isAdmin = true
    w = await mountPage()
    expect(w.find('thead').text()).toContain('등록자')
    byTest(w, QToggle, 'closed-mine').vm.$emit('update:modelValue', true)
    await flushPromises()
    expect(lastParams()).toMatchObject({ mine: 'true' })
    expect(useApiMock).toHaveBeenCalledWith('/api/tasks/closed/repos', { params: { mine: 'true' } })
    w.unmount()
  })

  describe.each([1280, 390])('한 줄의 표시와 동작 — %ipx', (width) => {
    beforeEach(() => setViewportWidth(width))

    it('부분 패치를 상세 이동 없이 내려받는다', async () => {
      const assign = vi.spyOn(window.location, 'assign').mockImplementation(() => {})
      stubApi([row(7, { close: closeWith({ patchMode: 'REQUIRED', patch }) }), row(8)])
      const w = await mountPage()
      const btns = w.findAll('[data-test="closed-patch-download"]')
      expect(btns).toHaveLength(1)
      await btns[0]!.trigger('click')
      await flushPromises()
      expect(useApiMock).toHaveBeenCalledWith('/api/tasks/7/patch/download-link', { method: 'POST' })
      expect(assign).toHaveBeenCalledWith('/api/patch-downloads/tok')
      expect(navigateToMock).not.toHaveBeenCalled()
      assign.mockRestore()
      w.unmount()
    })

    it('변경 없는 패치·미병합 종료·타입·비용·MR을 보여 준다', async () => {
      stubApi([row(7, {
        taskType: 'BUG_FIX', totalCostUsd: 1.234, prUrl: 'https://gitlab.example/g/a/-/merge_requests/3', prNumber: 3,
        close: closeWith({ keepBranch: true, patch: { ...patch, name: null, empty: true } }),
      })])
      const w = await mountPage()
      expect(w.find('[data-test="closed-patch-empty"]').text()).toBe('패치 변경 없음')
      expect(w.find('[data-test="closed-patch-download"]').exists()).toBe(false)
      expect(w.find('[data-test="closed-keep-chip"]').text()).toBe('미병합 종료 · 브랜치 유지')
      expect(w.find('[data-test="task-type-chip"]').text()).toBe('버그 픽스')
      expect(w.text()).toContain('$1.23')
      expect(w.text()).toContain('MR !3')
      w.unmount()
    })

    it('삭제는 확인을 받고, 지운 뒤 목록과 레포 목록을 다시 읽는다', async () => {
      stubApi([row(7)])
      const w = await mountPage()
      await w.find('[data-test="closed-delete"]').trigger('click')
      await flushPromises()
      expect(useApiMock).not.toHaveBeenCalledWith('/api/tasks/7', { method: 'DELETE' })
      const before = listCalls().length
      ;(document.body.querySelector('[data-test="confirm-dialog-ok"]') as HTMLElement).click()
      await flushPromises()
      expect(useApiMock).toHaveBeenCalledWith('/api/tasks/7', { method: 'DELETE' })
      expect(listCalls().length).toBe(before + 1)
      expect(navigateToMock).not.toHaveBeenCalled() // 버튼을 눌러도 상세로 가지 않는다
      w.unmount()
    })
  })
})

describe('pages/closed — 직접 작업의 결과물', () => {
  const MR = 'https://git.example.com/group/app/-/merge_requests/12'
  const record = (over: Record<string, unknown> = {}) => ({
    recordOnly: true, landed: true, landedBranch: 'main', commitSha: '1a2b3c4d5e6f', mr: null, pcs: [], sessions: [], ...over,
  })
  // 부분 패치를 채워 둔다 — 직접 작업이 아니면 단추가 나올 모양이다
  const rows = [
    row(1, { close: closeWith({ patch }), workRecord: record({ mr: { iid: 12, url: MR, state: 'MERGED', target: 'main' } }) }),
    row(2, { close: closeWith({ patch }), workRecord: record() }),
    row(3, { close: closeWith({ patch }), workRecord: record({ landed: false, landedBranch: null }) }),
    row(4, { close: closeWith({ patch }), prUrl: MR, prNumber: 12, workRecord: record({ recordOnly: false }) }),
  ]
  beforeEach(() => {
    authStub.isAdmin = false
    route.query = {}
  })
  afterEach(async () => {
    await setViewportWidth(1024)
    document.body.innerHTML = ''
  })

  it.each([1280, 390])('MR 링크 · 반영 · 사람이 끝냄, 패치 단추 없음 (%ipx)', async (width) => {
    await setViewportWidth(width)
    stubApi(rows)
    const w = await mountPage()
    const lineOf = (id: number) =>
      width < 1024
        ? w.find(`[data-test="closed-row-${id}"]`)
        : w.findAll('tbody tr').find((tr) => tr.find(`[data-test="closed-row-${id}"]`).exists())!
    expect(lineOf(1).find(`a[href="${MR}"]`).text()).toContain('MR !12')
    expect(lineOf(2).find('[data-test="closed-result"]').text()).toBe('main 반영 · 1a2b3c4d')
    expect(lineOf(3).find('[data-test="closed-result"]').text()).toBe('사람이 끝냄')
    for (const id of [1, 2, 3]) expect(lineOf(id).find('[data-test="closed-patch-download"]').exists(), `#${id}`).toBe(false)
    expect(lineOf(4).find('[data-test="closed-patch-download"]').exists()).toBe(true)
    expect(lineOf(4).find('[data-test="closed-result"]').exists()).toBe(false)
    w.unmount()
  })
})
