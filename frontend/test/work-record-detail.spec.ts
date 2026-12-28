import { mount, flushPromises, enableAutoUnmount } from '@vue/test-utils'
import { describe, it, expect, beforeEach, afterEach, vi } from 'vitest'
import { defineComponent, h } from 'vue'
import { QLayout, QPageContainer } from 'quasar'
import TaskDetail from '../pages/tasks/[id].vue'
import { mrText, type WorkRecordView } from '../composables/workRecord'
import { authStub, useApiMock } from './mocks/nuxt'
import { baseTask } from './fixtures/task'
import { setViewportWidth } from './mocks/screen'

// 직접 작업 카드의 상세 (설계 2026-12-26 §5.10) — 데스크톱·모바일.
;(globalThis as any).useRoute = () => ({ params: { id: '42' } })
const PageWrapper = defineComponent({
  setup: () => () =>
    h(QLayout, { view: 'hHh lpR fFf' }, { default: () => h(QPageContainer, {}, { default: () => h(TaskDetail) }) }),
})
const mountOpts = { attachTo: document.body, global: { stubs: { 'router-link': { template: '<a><slot /></a>' }, DesignReviewCard: true } } }

const MR_URL = 'https://git.example.com/group/app/-/merge_requests/12'
const EVIL = '<img src=x onerror="alert(1)">'
const record = (over: Partial<WorkRecordView> = {}): WorkRecordView => ({
  recordOnly: true, activity: 'WORKING', lastSignalAt: new Date(Date.now() - 3 * 60000).toISOString(),
  pcs: ['사무실 PC', '집 PC'], branch: 'fix/login-text', commitSha: '1a2b3c4d5e6f7a8b', commitTitle: EVIL,
  stepsDone: 4, stepsTotal: 7, planWritten: true, designed: false, landed: true, landedBranch: 'release/x',
  mr: { iid: 12, url: MR_URL, state: 'OPEN', target: 'main' }, continuedFromTaskId: 7, stagePinned: true,
  checkError: 'HTTP 502 upstream', sessions: [{ pcName: '노트북', activity: 'ASKING', lastSignalAt: new Date(Date.now() - 5 * 60000).toISOString() }],
  ...over,
})

// 없어진 카드들의 조건을 모두 채운다 — 직접 작업이 아니면 아래 조회가 전부 나가는 모양이다.
const loaded = {
  ...baseTask, requesterId: 'alice', totalCostUsd: null, implementation: null, analysis: null, repoCatalogId: 3, dbConnectionIds: [9],
  deployDbSelection: [{ slot: 'main', connectionId: 9 }],
  deployment: { deployUrl: 'http://app.example.com:8080', deployHostPort: 8080, deployImage: 'img', deployedAt: null, deployLog: null },
  fix: { activeRound: null, activeMode: null, approvedRounds: 3, maxRounds: 3 },
  close: {
    progress: [], mergeCommitSha: null, notePath: null,
    patch: { name: 'patch.zip', sizeBytes: 10, fileCount: 1, empty: false, uploadedAt: null },
    artifact: { name: 'app.war', sizeBytes: 10 },
  },
}
const direct = (over: Record<string, unknown> = {}, rec: Partial<WorkRecordView> = {}) =>
  ({ ...loaded, ...over, workRecord: record(rec) })

function setMe(username: string | null) {
  ;(authStub as any).me = username === null ? null : { user_id: 7, username, email: null, authorities: [] }
}

// 실패한 시험이 남긴 화면이 폭을 바꿀 때 다시 조회해 다음 시험을 흐리지 않게, 끝날 때 모두 내린다
enableAutoUnmount(afterEach)

let latest: Record<string, unknown>
let postError: unknown = null
const calls = () => useApiMock.mock.calls
const urls = () => calls().map((c) => c[0] as string)
const posts = () => calls().filter((c) => c[1]?.method === 'POST')
const gets = () => calls().filter((c) => c[0] === '/api/tasks/42')

beforeEach(() => {
  authStub.isAdmin = false
  setMe('alice')
  postError = null
  useApiMock.mockImplementation((url: string, opts?: { method?: string }) => {
    if (opts?.method === 'POST') return postError ? Promise.reject(postError) : Promise.resolve(latest)
    if (url === '/api/tasks/42') return Promise.resolve(latest)
    if (url.includes('db-connections')) return Promise.resolve({ enabled: true, items: [] })
    return Promise.resolve([])
  })
})
afterEach(async () => {
  // 대화상자는 별도 Vue 앱이라 같이 내려간다
  document.body.querySelectorAll<HTMLElement>('[id^="q-portal--dialog"]').forEach((el) => {
    ;(el as unknown as { __vue_app__?: { unmount: () => void } }).__vue_app__?.unmount()
  })
  document.body.innerHTML = ''
  setMe(null)
  await setViewportWidth(1024)
})

async function open(task: Record<string, unknown>, width = 1280) {
  latest = task
  await setViewportWidth(width)
  const w = mount(PageWrapper, mountOpts)
  await flushPromises()
  return w
}
const body = () => document.body
// 앞 시험이 body를 비우면 Notify 컨테이너가 문서 밖에 있게 된다 — 알림은 $q.notify 호출로 본다
const spyNotify = (w: ReturnType<typeof mount>) => vi.spyOn((w.findComponent(TaskDetail).vm as any).$q, 'notify').mockImplementation(() => () => {})
const inBody = (id: string) => body().querySelector<HTMLElement>(`[data-test="${id}"]`)
async function click(id: string) {
  inBody(id)!.click()
  await flushPromises()
  await new Promise((r) => setTimeout(r, 50))
  await flushPromises()
}

it('mrText — 열림·병합됨(대상 브랜치)·닫힘', () => {
  const mr = { iid: 12, url: MR_URL, target: 'fix/a' }
  expect(mrText({ ...mr, state: 'OPEN' })).toBe('!12 열림')
  expect(mrText({ ...mr, state: 'MERGED' })).toBe('!12 병합됨 → fix/a')
  expect(mrText({ ...mr, state: 'CLOSED' })).toBe('!12 닫힘')
})

describe.each([1280, 390])('직접 작업 상세 (%ipx)', (width) => {
  const mobile = width < 1024

  it('PC·브랜치·커밋·MR·반영·진행·세션·이어짐·고정·판정 오류가 보인다', async () => {
    const w = await open(direct(), width)
    const card = w.find('[data-test="work-record-card"]')
    const text = card.text()
    for (const piece of ['사무실 PC, 집 PC', 'fix/login-text', '1a2b3c4d', EVIL, 'release/x', '7개 중 4개',
      '노트북 · 답 기다리는 중 · 5분 전', '작업 #7에서 이어짐', '단계 고정됨']) {
      expect(text).toContain(piece)
    }
    expect(text).not.toContain('1a2b3c4d5')
    expect(card.find('img').exists()).toBe(false)
    const mr = card.find('[data-test="work-mr"]')
    expect(mr.text()).toBe('!12 열림')
    expect(mr.attributes('href')).toBe(MR_URL)
    expect(card.find('[data-test="work-continued"]').attributes('href')).toBe('/tasks/7')
    expect(w.find('[data-test="progress-card"]').exists()).toBe(true)
    expect(w.find(mobile ? '[data-test="section-history"]' : '[data-test="history-desktop"]').exists()).toBe(true)
  })

  it('판정 오류는 까닭과 할 일을 말하고, 까닭은 글자로만 그린다', async () => {
    let w = await open(direct({}, { checkError: `GitLab 응답 403 ${EVIL}` }), width)
    const banner = w.find('[data-test="work-check-error"]')
    expect(banner.text()).toContain(`끝났는지 확인하지 못했습니다: GitLab 응답 403 ${EVIL}`)
    expect(banner.text()).toContain('계속되면 "끝났다고 표시"로 끝낼 수 있습니다')
    expect(banner.find('img').exists()).toBe(false)
    w.unmount()
    document.body.innerHTML = ''

    w = await open(direct({}, { checkError: null }), width)
    expect(w.find('[data-test="work-check-error"]').exists()).toBe(false)
  })

  it('끝난 카드에는 판정 오류와 단계 고정이 없다', async () => {
    const w = await open(direct({ status: 'CLOSED', statusLabel: '작업종료' }), width)
    const card = w.find('[data-test="work-record-card"]')
    expect(card.find('[data-test="work-check-error"]').exists()).toBe(false)
    expect(card.text()).not.toContain('확인하지 못했습니다')
    expect(card.text()).not.toContain('단계 고정됨')
    expect(card.text()).toContain('작업 #7에서 이어짐')
  })

  it('모바일 "요청 상세"의 브랜치는 작업 브랜치다 — 보통 작업은 기준 브랜치', async () => {
    if (!mobile) return
    const caption = () => body().querySelector('[data-test="section-request"] .q-item__label--caption')!.textContent!.trim()
    let w = await open(direct(), width)
    expect(caption()).toBe('Widgets · fix/login-text')
    w.unmount()
    document.body.innerHTML = ''
    w = await open({ ...loaded, workRecord: record({ recordOnly: false }) }, width)
    expect(caption()).toBe('Widgets · main')
  })

  // 보통 작업이면 있는 것을 상태별로 적는다 — 없다는 검사가 저절로 통과하지 않게 같은 픽스처로 양쪽을 본다
  it.each([
    ['PR_CREATED', mobile
      ? ['close-card', 'close-patch-download', 'section-deploy', 'section-impl', 'section-interviews', 'bar-more']
      : ['close-card', 'close-patch-download', 'deploy-secondary', 'impl-mode-chip']],
    ['DEPLOYED', mobile
      ? ['fix-limit-note', 'section-applog', 'section-deploy']
      : ['fix-limit-note', 'fix-request-new-task', 'app-log-desktop']],
  ])('%s: 보통 작업에 있는 배포·종료의 것이 직접 작업에는 없다', async (status, ids) => {
    authStub.isAdmin = true
    const over = { status, taskType: 'DB_WORK' }
    // 배포 카드(모바일은 배포 칸 머리)의 접속 URL
    const hasDeployUrl = () => body().textContent!.includes('app.example.com')
    let w = await open({ ...loaded, ...over, workRecord: record({ recordOnly: false }) }, width)
    for (const id of ids) expect(inBody(id), id).not.toBeNull()
    expect(hasDeployUrl()).toBe(true)
    w.unmount()
    document.body.innerHTML = ''

    w = await open(direct(over), width)
    for (const id of ids) expect(inBody(id), id).toBeNull()
    expect(hasDeployUrl()).toBe(false)
  })

  it('병합됐지만 끝나지 않은 카드도 대상 브랜치를 보인다', async () => {
    const w = await open(direct({}, { landed: false, landedBranch: null, mr: { iid: 12, url: MR_URL, state: 'MERGED', target: 'fix/a' } }), width)
    expect(w.find('[data-test="work-mr"]').text()).toBe('!12 병합됨 → fix/a')
  })

  it('워커·배포·종료의 것은 없고 그 조회도 하지 않는다', async () => {
    authStub.isAdmin = true
    const w = await open(direct({ taskType: 'DB_WORK' }), width)
    expect(urls()).toEqual(['/api/tasks/42'])
    for (const id of ['close-card', 'fix-limit-note', 'fix-request-new-task', 'fix-request-open', 'deploy-secondary',
      'impl-mode-chip', 'app-log-desktop', 'section-applog', 'section-deploy', 'section-impl', 'section-interviews',
      'bar-more', 'close-patch-download']) {
      expect(inBody(id), id).toBeNull()
    }
    const text = body().textContent!
    expect(text).not.toContain('claude-opus-5')
    expect(text).not.toContain('새 작업으로 등록')
    expect(text).not.toContain('재배포')
    expect(text).not.toContain('워커가 구현')
    if (mobile) {
      await w.find('[data-test="section-info"] [role="button"]').trigger('click')
      await flushPromises()
      expect(w.find('[data-test="section-info"]').text()).not.toContain('모델')
      // 아래 막대의 글은 남는다
      expect(w.find('[data-test="next-action-text"]').text()).toContain('PC에서 진행 중입니다')
    } else {
      expect(inBody('next-action')).toBeNull()
      expect(body().querySelectorAll('.conv-header-chips .q-chip').length).toBe(1) // 타입 칩만
    }
  })

  it('세션이 붙은 보통 작업은 그대로다', async () => {
    authStub.isAdmin = true
    const w = await open({ ...loaded, workRecord: record({ recordOnly: false }) }, width)
    expect(inBody('work-record-card')).toBeNull()
    expect(inBody('close-card')).not.toBeNull()
    expect(inBody('next-action')).not.toBeNull()
    expect(urls().some((u) => u.includes('db-connections'))).toBe(true)
    expect(urls()).toContain('/api/tasks/42/db-changes')
    expect(urls()).toContain('/api/tasks/42/fix-requests')
    if (mobile) {
      for (const id of ['section-impl', 'section-deploy', 'section-interviews', 'bar-more']) expect(inBody(id), id).not.toBeNull()
    } else {
      expect(urls()).toContain('/api/tasks/42/interviews')
      expect(body().textContent).toContain('claude-opus-5')
    }
  })

  it('제목 바꾸기 — prompt의 값을 보내고 다시 읽는다. 200자를 넘기면 확인할 수 없다', async () => {
    const w = await open(direct({ title: '예전 제목' }), width)
    await click('work-rename')
    const input = body().querySelector('.q-dialog input') as HTMLInputElement
    expect(input.value).toBe('예전 제목')
    expect(input.getAttribute('maxlength')).toBe('200')
    for (const bad of ['   ', 'a'.repeat(201)]) {
      input.value = bad
      input.dispatchEvent(new Event('input'))
      await flushPromises()
      expect((inBody('work-rename-ok') as HTMLButtonElement).classList.contains('disabled'), bad).toBe(true)
    }
    input.value = ' 새 제목 '
    input.dispatchEvent(new Event('input'))
    await flushPromises()
    const notify = spyNotify(w)
    const before = gets().length
    await click('work-rename-ok')
    expect(posts()).toEqual([['/api/tasks/42/work-record/title', { method: 'POST', body: { title: '새 제목' } }]])
    expect(gets().length).toBe(before + 1)
    expect(notify).not.toHaveBeenCalled()
    notify.mockRestore()
  })

  it('단계 바로잡기 — 라디오 셋과 안내, enum 이름을 보낸다', async () => {
    const w = await open(direct({ status: 'IMPLEMENTING', statusLabel: '구현중' }), width)
    await click('work-stage')
    const dialog = inBody('work-stage-dialog')!
    const radios = [...dialog.querySelectorAll<HTMLElement>('.q-radio')]
    expect(radios.map((r) => r.textContent!.trim())).toEqual(['인터뷰중', '디자인중', '구현중'])
    const note = '고정됩니다 — 새 커밋이나 MR 변화가 생기면 다시 저절로 움직입니다'
    expect(dialog.textContent).toContain(note)
    expect(dialog.textContent!.indexOf(note)).toBeGreaterThan(dialog.textContent!.indexOf('구현중'))
    radios[1]!.click()
    await flushPromises()
    await click('work-stage-ok')
    expect(posts()).toEqual([['/api/tasks/42/work-record/stage', { method: 'POST', body: { status: 'DESIGNING' } }]])
  })

  it('끝났다고 표시 — 확인창을 거쳐 바디 없이 보낸다. 취소하면 보내지 않는다', async () => {
    const w = await open(direct(), width)
    await click('work-finish')
    expect(body().textContent).toContain('GitLab을 확인하지 않고 끝난 것으로 옮깁니다. 계속할까요?')
    await click('confirm-dialog-cancel')
    expect(posts()).toEqual([])
    await click('work-finish')
    await click('confirm-dialog-ok')
    expect(posts()).toEqual([['/api/tasks/42/work-record/finish', { method: 'POST' }]])
  })

  it('다시 열기는 작업종료에서만 — 단계·끝냄은 그때 없다', async () => {
    let w = await open(direct(), width)
    expect(inBody('work-reopen')).toBeNull()
    w.unmount()
    document.body.innerHTML = ''

    w = await open(direct({ status: 'CLOSED', statusLabel: '작업종료' }), width)
    expect(inBody('work-stage')).toBeNull()
    expect(inBody('work-finish')).toBeNull()
    expect(inBody('work-rename')).not.toBeNull()
    await click('work-reopen')
    expect(body().textContent).toContain('구현중으로 되돌립니다. 이미 올라간 커밋은 지난 일로 봅니다.')
    await click('confirm-dialog-ok')
    expect(posts()).toEqual([['/api/tasks/42/work-record/reopen', { method: 'POST' }]])
  })

  it.each([
    ['같은 자리에 열린 작업 #12이 있습니다', 409],
    ['GitLab에 확인하지 못했습니다. 잠시 뒤 다시 시도해 주세요', 503],
  ])('거절되면 서버의 글(%s)을 알리고 다시 읽는다', async (message, status) => {
    const w = await open(direct({ status: 'CLOSED', statusLabel: '작업종료' }), width)
    postError = { status, data: { message } }
    const notify = spyNotify(w)
    const before = gets().length
    await click('work-reopen')
    await click('confirm-dialog-ok')
    expect(notify.mock.calls).toEqual([[{ type: 'negative', message }]])
    notify.mockRestore()
    expect(gets().length).toBe(before + 1)
  })

  it('등록자도 관리자도 아니면 동작이 없고, 관리자는 남의 카드도 된다', async () => {
    setMe('bob')
    let w = await open(direct(), width)
    expect(inBody('work-record-card')).not.toBeNull()
    for (const id of ['work-rename', 'work-stage', 'work-finish', 'work-reopen']) expect(inBody(id), id).toBeNull()
    w.unmount()
    document.body.innerHTML = ''

    authStub.isAdmin = true
    w = await open(direct(), width)
    expect(inBody('work-rename')).not.toBeNull()
  })
})
