import { mount, flushPromises } from '@vue/test-utils'
import { describe, it, expect, beforeEach, afterEach, vi } from 'vitest'
import { defineComponent, h } from 'vue'
import { QLayout, QPageContainer } from 'quasar'
import TasksIndex from '../pages/tasks/index.vue'
import { authStub, useApiMock } from './mocks/nuxt'
import { setViewportWidth } from './mocks/screen'

// 작업 탭의 직접 작업 카드 (설계 2026-12-26 §5.10). 관리자로 본다 — 일반 사용자는 끌기·시트 동작이 원래 없어
// "없다"는 검사가 저절로 통과한다.

Object.assign(globalThis, { navigateTo: vi.fn() })

const PageWrapper = defineComponent({
  setup: () => () =>
    h(QLayout, { view: 'hHh lpR fFf' }, { default: () => h(QPageContainer, {}, { default: () => h(TasksIndex) }) }),
})

const HOUR = 3600000
const ago = (ms: number) => new Date(Date.now() - ms).toISOString()

const record = (over: Record<string, unknown> = {}) => ({
  recordOnly: true, activity: 'WORKING', lastSignalAt: ago(3 * 60000), pcs: ['사무실 PC'], branch: 'fix/login-text',
  commitSha: '1a2b3c4d5e6f', commitTitle: '문구 고침', stepsDone: 4, stepsTotal: 7, planWritten: true, designed: false,
  landed: false, landedBranch: null, mr: null, continuedFromTaskId: null, stagePinned: false, checkError: null,
  sessions: [], ...over,
})
const t = (id: number, extra: Record<string, unknown> = {}) => ({
  id, githubRepo: 'group/app', repoAlias: '업무앱', githubBranch: 'main', title: `작업 ${id}`, description: '',
  status: 'PR_CREATED', statusLabel: 'PR생성', requesterId: 'admin', retryCount: 0, maxRetry: 3, failureReason: null,
  designRequested: false, createdAt: ago(48 * HOUR), updatedAt: ago(5 * HOUR), implementation: null, totalCostUsd: null,
  ...extra,
})

const TITLE = '<img src=x onerror="alert(1)">'
// 81: 직접 작업(DB_WORK — 직접 작업 기준이 없으면 시트에 종료 요청이 나올 모양) · 82: 세션이 붙은 보통 작업 · 83: 보통 작업
const tasks = [
  t(81, { title: TITLE, taskType: 'DB_WORK', workRecord: record() }),
  t(82, {
    implementation: { prUrl: 'https://git.example.com/group/app/-/merge_requests/3', prNumber: 3, headBranch: 'feature/b', headSha: 's' },
    workRecord: record({ recordOnly: false, activity: 'ASKING', branch: null, stepsDone: null, stepsTotal: null, planWritten: false }),
  }),
  t(83, { workRecord: null }),
]

beforeEach(() => {
  authStub.isAdmin = true
  useApiMock.mockImplementation((url: string) =>
    url.startsWith('/api/tasks')
      ? Promise.resolve({ content: tasks, totalElements: tasks.length, totalPages: 1 })
      : url === '/api/queue/stats' ? Promise.resolve({ avgDurationMs: null }) : Promise.resolve(null))
})
afterEach(async () => {
  await setViewportWidth(1024)
  document.body.innerHTML = ''
})

async function open(width: number) {
  await setViewportWidth(width)
  const w = mount(PageWrapper, {
    attachTo: document.body,
    global: { stubs: { QueueStatsBar: { template: '<div />' }, NuxtLink: { template: '<a><slot /></a>' } } },
  })
  await flushPromises()
  return w
}

describe('pages/tasks — 직접 작업 카드 (데스크톱)', () => {
  const cardOf = (w: ReturnType<typeof mount>, id: number) =>
    w.findAll('.task-card').find((c) => c.find('.card-id').text() === `#${id}`)!

  it('칩·작업 브랜치·마지막 줄이 보이고, 끌 수 없고, 삭제만 남는다', async () => {
    const w = await open(1280)
    const card = cardOf(w, 81)
    expect(card.find('[data-test="direct-chip"]').text()).toBe('직접 작업')
    expect(card.find('.card-repo').text()).toContain('fix/login-text')
    expect(card.find('.card-repo').text()).not.toContain('main')
    expect(card.find('[data-test="work-record-line"]').text()).toBe('사무실 PC · 작업 중 · 7개 중 4개 · 3분 전')
    expect(card.attributes('draggable')).toBe('false')
    expect(card.attributes('title')).toBeUndefined()
    expect(card.find('.card-foot').text()).not.toContain('재시도')
    expect(card.find('[data-test="board-cancel"]').exists()).toBe(false)
    expect(card.find('[data-test="board-delete"]').exists()).toBe(true)
    w.unmount()
  })

  it('세션이 붙은 보통 작업은 마지막 줄만 늘고 나머지는 그대로다', async () => {
    const w = await open(1280)
    const card = cardOf(w, 82)
    expect(card.find('[data-test="work-record-line"]').text()).toBe('직접 작업 중 · 사무실 PC · 3분 전')
    expect(card.find('[data-test="direct-chip"]').exists()).toBe(false)
    expect(card.find('.card-repo').text()).toContain('main')
    expect(card.attributes('draggable')).toBe('true')
    expect(card.attributes('title')).toBe('드래그: 배포')
    expect(card.find('.card-foot').text()).toContain('재시도 0/3')
    const plain = cardOf(w, 83)
    expect(plain.find('[data-test="work-record-line"]').exists()).toBe(false)
    expect(plain.attributes('draggable')).toBe('true')
    w.unmount()
  })

  it('제목은 글자로만 그린다', async () => {
    const w = await open(1280)
    expect(cardOf(w, 81).find('.card-title').text()).toBe(TITLE)
    expect(w.find('img[src="x"]').exists()).toBe(false)
    w.unmount()
  })
})

describe('pages/tasks — 직접 작업 카드 (모바일)', () => {
  const cardOf = (w: ReturnType<typeof mount>, id: number) =>
    w.findAll('[data-test="task-card-compact"]').find((c) => c.find('.card-id').text() === `#${id}`)!
  const sheet = (sel: string) => document.body.querySelector(`[data-test="${sel}"]`)

  it('칩·작업 브랜치·마지막 신호의 나이·마지막 줄, PR생성이어도 진행 중 묶음', async () => {
    const w = await open(390)
    expect(w.find('[data-test="group-active"]').text()).toContain('#81')
    const card = cardOf(w, 81)
    expect(card.find('[data-test="direct-chip"]').text()).toBe('직접 작업')
    expect(card.find('.card-meta').text()).toContain('fix/login-text')
    expect(card.find('.card-meta').text()).toContain('3분 전')
    expect(card.find('[data-test="work-record-line"]').text()).toBe('사무실 PC · 작업 중 · 7개 중 4개 · 3분 전')
    expect(card.findAll('[data-test="card-step"]').map((s) => s.attributes('data-state')))
      .toEqual(['done', 'skipped', 'current', 'skipped', 'future'])
    expect(card.find('.card-title').text()).toBe(TITLE)
    expect(w.find('img[src="x"]').exists()).toBe(false)

    const ordinary = cardOf(w, 82)
    expect(ordinary.find('[data-test="direct-chip"]').exists()).toBe(false)
    expect(ordinary.find('.card-meta').text()).toContain('main')
    expect(ordinary.find('.card-meta').text()).toContain('5시간 전')
    expect(ordinary.find('[data-test="work-record-line"]').text()).toBe('직접 작업 중 · 사무실 PC · 3분 전')
    w.unmount()
  })

  it('시트: 머리글은 작업 브랜치, 배포 항목은 없고 삭제는 있다', async () => {
    const w = await open(390)
    await cardOf(w, 81).find('[data-test="card-menu"]').trigger('click')
    await flushPromises()
    expect(sheet('task-action-sheet')!.textContent).toContain('fix/login-text')
    expect(sheet('sheet-move')).toBeNull()
    expect(sheet('sheet-request-close')).toBeNull()
    expect(sheet('sheet-remove')).not.toBeNull()
    w.unmount()
  })

  it('시트: 세션이 붙은 보통 작업은 배포 항목이 그대로다', async () => {
    const w = await open(390)
    await cardOf(w, 82).find('[data-test="card-menu"]').trigger('click')
    await flushPromises()
    expect(sheet('task-action-sheet')!.textContent).toContain('main')
    expect(sheet('sheet-move')).not.toBeNull()
    expect(sheet('sheet-remove')).not.toBeNull()
    w.unmount()
  })
})
