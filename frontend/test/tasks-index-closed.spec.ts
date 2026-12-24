import { mount, flushPromises } from '@vue/test-utils'
import { describe, it, expect, beforeEach, afterEach, vi } from 'vitest'
import { defineComponent, h } from 'vue'
import { QLayout, QPageContainer, QSelect } from 'quasar'
import TasksIndex from '../pages/tasks/index.vue'
import { authStub, useApiMock } from './mocks/nuxt'
import { setViewportWidth } from './mocks/screen'

// 작업 화면은 진행 중인 작업만 — 작업종료는 서버에서 빼고 받는다(끝난 작업이 50건을 채우면 새 작업이 밀려났다).
// 작업종료 줄의 부분 패치·삭제는 종료 작업 화면(closed-page.spec.ts)이 맡는다.

Object.assign(globalThis, { navigateTo: vi.fn() })

const PageWrapper = defineComponent({
  setup: () => () =>
    h(QLayout, { view: 'hHh lpR fFf' }, { default: () => h(QPageContainer, {}, { default: () => h(TasksIndex) }) }),
})

const closing = (id: number, close: unknown) => ({
  id, githubRepo: 'o/r', repoAlias: 'R', githubBranch: 'main', title: `작업 ${id}`, description: '',
  status: 'CLOSING', statusLabel: '종료중', requesterId: 'alice', retryCount: 0, maxRetry: 3, failureReason: null, designRequested: false,
  createdAt: '2026-08-01T00:00:00Z', updatedAt: '2026-08-24T00:00:00Z', implementation: null, totalCostUsd: null, close,
})

function stubApi(list: unknown[]) {
  useApiMock.mockImplementation((url: string) =>
    url === '/api/tasks' ? Promise.resolve({ content: list, totalElements: list.length, totalPages: 1 })
      : url === '/api/queue/stats' ? Promise.resolve({ avgDurationMs: null })
        : Promise.resolve(null),
  )
}
const listParams = () => useApiMock.mock.calls.filter((c) => c[0] === '/api/tasks').at(-1)![1].params

describe('pages/tasks — 작업종료는 종료 작업 메뉴로', () => {
  beforeEach(() => {
    authStub.isAdmin = false
    ;(authStub as any).me = { user_id: 7, username: 'alice', email: null, authorities: [] }
  })
  afterEach(async () => { await setViewportWidth(1024); document.body.innerHTML = ''; ;(authStub as any).me = null })

  it.each([1280, 390])('%ipx: 작업종료를 빼고 최근에 바뀐 순으로 받는다', async (width) => {
    await setViewportWidth(width)
    stubApi([])
    const w = mount(PageWrapper, { attachTo: document.body })
    await flushPromises()
    expect(listParams()).toMatchObject({ excludeClosed: 'true', size: 50, sort: 'updatedAt,desc' })
    w.unmount()
  })

  it('상태 필터에 작업종료가 없다 — 골라도 늘 빈 목록이 된다', async () => {
    await setViewportWidth(1280)
    stubApi([])
    const w = mount(PageWrapper, { attachTo: document.body })
    await flushPromises()
    const values = (w.findAllComponents(QSelect)[0]!.props('options') as { value: string | null }[]).map((o) => o.value)
    expect(values).toContain('CLOSE_FAILED')
    expect(values).not.toContain('CLOSED')
    w.unmount()
  })

  it('데스크톱 보드: 브랜치를 유지하고 종료하는 카드에만 미병합 칩이 있다', async () => {
    await setViewportWidth(1280)
    stubApi([
      closing(7, { progress: [], mergeCommitSha: null, notePath: null, keepBranch: true }),
      closing(8, { progress: [], mergeCommitSha: null, notePath: null }),
    ])
    const w = mount(PageWrapper, { attachTo: document.body })
    await flushPromises()
    const chips = w.findAll('[data-test="board-keep-chip"]')
    expect(chips).toHaveLength(1)
    expect(chips[0]!.text()).toBe('미병합 종료 · 브랜치 유지')
    w.unmount()
  })
})
