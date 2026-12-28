import { mount, flushPromises, enableAutoUnmount } from '@vue/test-utils'
import { describe, it, expect, beforeEach, afterEach, vi } from 'vitest'
import { defineComponent, h } from 'vue'
import { QLayout, QPageContainer } from 'quasar'
import TaskDetail from '../pages/tasks/[id].vue'
import { useTaskPolling } from '../composables/useTaskPolling'
import { useApiMock } from './mocks/nuxt'
import { baseTask } from './fixtures/task'
import { setViewportWidth } from './mocks/screen'

// 없어진 작업의 상세 — 서버가 카드를 스스로 합치거나 지우고, 화면에는 지운 작업으로 가는 링크("작업 #N에서 이어짐")도 있다.
// setup.ts의 대역은 다시 조회하지 않아, 읽은 뒤에 없어지는 경우를 보려면 진짜 폴링이 필요하다.
const navigateTo = vi.fn()
Object.assign(globalThis, { useRoute: () => ({ params: { id: '42' } }), useTaskPolling })
const PageWrapper = defineComponent({
  setup: () => () =>
    h(QLayout, { view: 'hHh lpR fFf' }, { default: () => h(QPageContainer, {}, { default: () => h(TaskDetail) }) }),
})
const mountOpts = { attachTo: document.body, global: { stubs: { 'router-link': { template: '<a><slot /></a>' }, DesignReviewCard: true }, mocks: { navigateTo } } }
enableAutoUnmount(afterEach)

const TITLE = '로그인 문구 고치기'
const MISSING = '작업을 찾을 수 없습니다. 지웠거나 다른 작업에 합쳐졌을 수 있습니다'
const card = {
  ...baseTask, title: TITLE, status: 'INTERVIEWING', statusLabel: '인터뷰중', implementation: null, analysis: null,
  workRecord: {
    recordOnly: true, activity: null, lastSignalAt: null, pcs: ['사무실 PC'], branch: null, commitSha: null, commitTitle: null,
    stepsDone: null, stepsTotal: null, planWritten: false, designed: false, landed: false, landedBranch: null, mr: null,
    continuedFromTaskId: null, stagePinned: false, checkError: null, sessions: [],
  },
}

/** 다음 조회의 답: 없으면 카드, 있으면 그 오류. */
let failure: unknown = null
const reads = () => useApiMock.mock.calls.filter((c) => c[0] === '/api/tasks/42').length

beforeEach(() => {
  failure = null
  navigateTo.mockClear()
  useApiMock.mockImplementation((url: string) => {
    if (url !== '/api/tasks/42') return Promise.resolve([])
    return failure ? Promise.reject(failure) : Promise.resolve(card)
  })
})
afterEach(async () => {
  vi.useRealTimers()
  document.body.innerHTML = ''
  await setViewportWidth(1024)
})

async function open(width: number) {
  await setViewportWidth(width)
  vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] })
  const w = mount(PageWrapper, mountOpts)
  await flushPromises()
  return w
}
async function poll() {
  const before = reads()
  await vi.advanceTimersByTimeAsync(5000)
  await flushPromises()
  expect(reads()).toBe(before + 1)
}
type Page = Awaited<ReturnType<typeof open>>
const missing = (w: Page) => w.find('[data-test="task-not-found"]')
const spinner = (w: Page) => w.find('.q-spinner')

describe.each([1280, 390])('없어진 작업의 상세 (%ipx)', (width) => {
  it('처음부터 없으면 도는 표시 대신 까닭과 목록으로 가는 버튼이 보인다', async () => {
    failure = { statusCode: 404 }
    const w = await open(width)
    expect(missing(w).text()).toContain(MISSING)
    expect(spinner(w).exists()).toBe(false)
    await missing(w).find('.q-btn').trigger('click')
    expect(missing(w).find('.q-btn').text()).toBe('작업 목록으로')
    expect(navigateTo).toHaveBeenCalledExactlyOnceWith('/tasks')
  })

  it('보던 카드가 없어지면 카드와 버튼이 내려가고, 다시 읽히면 돌아온다', async () => {
    const w = await open(width)
    expect(w.text()).toContain(TITLE)
    expect(missing(w).exists()).toBe(false)

    failure = { response: { status: 404 } }
    await poll()
    expect(missing(w).text()).toContain(MISSING)
    expect(w.text()).not.toContain(TITLE)
    expect(w.find('[data-test="work-record-card"]').exists()).toBe(false)

    failure = null
    await poll()
    expect(missing(w).exists()).toBe(false)
    expect(w.text()).toContain(TITLE)
  })

  it.each([['5xx', { statusCode: 503 }], ['네트워크 오류', new TypeError('Failed to fetch')]])('%s는 보던 카드를 그대로 두고, 처음이면 도는 표시다', async (_, e) => {
    const w = await open(width)
    failure = e
    await poll()
    expect(w.text()).toContain(TITLE)
    expect(missing(w).exists()).toBe(false)
    w.unmount()
    vi.useRealTimers()

    const fresh = await open(width)
    expect(spinner(fresh).exists()).toBe(true)
    expect(missing(fresh).exists()).toBe(false)
  })
})
