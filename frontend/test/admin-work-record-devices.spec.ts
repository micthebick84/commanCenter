import { mount, flushPromises } from '@vue/test-utils'
import { describe, it, expect, afterEach, beforeEach, vi } from 'vitest'
import { defineComponent, h } from 'vue'
import { QLayout, QPageContainer } from 'quasar'
import Devices from '../pages/admin/work-record-devices.vue'
import AdminSectionTabs from '../components/tasks/AdminSectionTabs.vue'
import { useApiMock, cookieJar } from './mocks/nuxt'
import { setViewportWidth } from './mocks/screen'

// 관리 > 기록 연결: PC 토큰 발급·목록·폐기. 토큰은 발급 직후 창에 한 번만 보이고 닫으면 어디에도 남지 않아야 한다.
const API = '/api/admin/work-record-devices'
const TOKEN = 'swr_FAKE_token_for_test_0123456789'

const minutesAgo = (m: number) => new Date(Date.now() - m * 60_000).toISOString()

// 서버의 WorkRecordDeviceDto.View 그대로 — 토큰 칸이 없다.
const rows = () => [
  {
    id: 1, userId: 'admin', pcName: 'desk-pc', pluginVersion: '0.3.0', lastSignalAt: minutesAgo(3),
    lastRejectReason: 'TOO_LARGE', lastRejectAt: minutesAgo(120), revoked: false, createdAt: minutesAgo(9000),
  },
  {
    id: 2, userId: 'kim', pcName: 'note-pc', pluginVersion: null, lastSignalAt: null,
    lastRejectReason: 'NEW_REASON', lastRejectAt: minutesAgo(5), revoked: true, createdAt: minutesAgo(9000),
  },
  {
    id: 3, userId: 'lee', pcName: 'lab-pc', pluginVersion: null, lastSignalAt: null,
    lastRejectReason: null, lastRejectAt: null, revoked: false, createdAt: minutesAgo(10),
  },
]

/** GET은 목록, POST는 발급 응답, DELETE는 빈 응답 */
function serve(list: unknown[] = rows()) {
  useApiMock.mockImplementation((_url: string, opts?: { method?: string }) => {
    if (opts?.method === 'POST') return Promise.resolve({ id: 9, pcName: 'new-pc', token: TOKEN })
    if (opts?.method === 'DELETE') return Promise.resolve(undefined)
    return Promise.resolve(list)
  })
}

const Page = defineComponent({
  setup: () => () =>
    h(QLayout, { view: 'hHh lpR fFf' }, {
      default: () => h(QPageContainer, {}, { default: () => h(Devices) }),
    }),
})

async function mountPage() {
  const w = mount(Page, { attachTo: document.body })
  await flushPromises()
  return w
}

const settle = async () => {
  await flushPromises()
  await new Promise((r) => setTimeout(r, 400)) // 창 열림·닫힘 트랜지션
  await flushPromises()
}

const q = <T extends Element = HTMLElement>(sel: string) => document.body.querySelector<T>(sel)
const click = async (sel: string) => {
  q(sel)!.click()
  await flushPromises()
}

/** 글·속성만이 아니라 입력칸의 값까지 — 입력칸의 값은 innerHTML에 나오지 않는다. */
const domHas = (s: string) =>
  document.body.innerHTML.includes(s) ||
  Array.from(document.querySelectorAll<HTMLInputElement | HTMLTextAreaElement>('input, textarea')).some((e) => e.value.includes(s))

async function issue() {
  await click('[data-test="device-issue"]')
  await settle()
  const input = q<HTMLInputElement>('[data-test="device-pc-name"]')!
  input.value = '  new-pc  '
  input.dispatchEvent(new Event('input'))
  await flushPromises()
  await click('[data-test="form-submit"]')
  await settle()
}

// 알림 창은 앞 시험이 body를 비우면 다시 붙지 않고, 닫힘 타이머가 시험 환경보다 오래 남는다 — 띄우지 않고 부른 값만 본다.
const spyNotify = (w: Awaited<ReturnType<typeof mountPage>>) =>
  vi.spyOn(w.findComponent(Devices).vm.$q, 'notify').mockImplementation(() => () => {})
const calls = (method: string) => useApiMock.mock.calls.filter((c) => c[1]?.method === method)

const originalClipboard = Object.getOwnPropertyDescriptor(navigator, 'clipboard')
const setClipboard = (value: unknown) => Object.defineProperty(navigator, 'clipboard', { value, configurable: true })

afterEach(async () => {
  await setViewportWidth(1024)
  if (originalClipboard) Object.defineProperty(navigator, 'clipboard', originalClipboard)
  else delete (navigator as { clipboard?: unknown }).clipboard
  document.body.innerHTML = ''
  localStorage.clear()
  sessionStorage.clear()
  vi.restoreAllMocks()
})

describe('관리 기록 연결 — 목록', () => {
  it('PC 이름·사용자·마지막 신호·버전·마지막 오류·상태를 표로 보여 준다', async () => {
    serve()
    const w = await mountPage()
    expect(useApiMock).toHaveBeenCalledWith(API)
    const table = w.find('.q-table')
    const head = table.findAll('thead th').map((t) => t.text())
    expect(head.slice(0, 6)).toEqual(['PC 이름', '사용자', '마지막 신호', '플러그인 버전', '마지막 오류', '상태'])
    const [a, b, c] = table.findAll('tbody tr').map((t) => t.text())
    for (const s of ['desk-pc', 'admin', '3분 전', '0.3.0', '본문이 너무 큼', '2시간 전', '연결됨']) expect(a).toContain(s)
    expect(a).not.toContain('TOO_LARGE')
    for (const s of ['note-pc', '신호 없음', 'NEW_REASON', '5분 전', '폐기됨']) expect(b).toContain(s) // 표에 없는 이름은 받은 그대로
    expect(c).toContain('신호 없음')
    expect(c).not.toContain('null')
    w.unmount()
  })

  it('목록 응답에 섞인 토큰 칸은 그리지 않는다', async () => {
    serve([{ ...rows()[0], token: TOKEN }])
    const w = await mountPage()
    expect(domHas(TOKEN)).toBe(false)
    w.unmount()
  })

  it('lt.md에서는 표 대신 카드, 폐기된 PC에는 폐기 단추가 없다', async () => {
    await setViewportWidth(390)
    serve()
    const w = await mountPage()
    expect(w.find('.q-table').exists()).toBe(false)
    const cards = w.findAll('[data-test="catalog-card"]')
    expect(cards).toHaveLength(3)
    for (const s of ['desk-pc', 'admin', '3분 전', '0.3.0', '본문이 너무 큼', '연결됨']) expect(cards[0].text()).toContain(s)
    expect(cards[1].text()).toContain('폐기됨')
    expect(cards[0].find('[data-test="device-revoke"]').exists()).toBe(true)
    expect(cards[1].find('[data-test="device-revoke"]').exists()).toBe(false)
    expect(cards[0].find('[data-test="card-toggle"]').exists()).toBe(false)
    w.unmount()
  })

  it('관리 하위 탭(lt.md)에 기록 연결이 있다', async () => {
    await setViewportWidth(390)
    const w = mount(AdminSectionTabs, {
      global: {
        stubs: { QRouteTab: defineComponent({ props: ['label', 'to'], setup: (p) => () => h('a', { href: p.to }, p.label) }) },
      },
    })
    const tabs = w.findAll('a')
    expect(tabs.map((t) => t.text())).toEqual(['워커 헬스', 'MCP 카탈로그', '레포 카탈로그', '기록 연결'])
    expect(tabs[3].attributes('href')).toBe('/admin/work-record-devices')
    w.unmount()
  })
})

describe('관리 기록 연결 — 발급', () => {
  beforeEach(() => serve())

  it('PC 이름만 묻고, 토큰을 한 번 보인 뒤 닫으면 DOM·저장소·콘솔·알림·주소 어디에도 없다', async () => {
    const logs = (['log', 'info', 'warn', 'error', 'debug'] as const).map((m) => vi.spyOn(console, m))
    const stored = vi.spyOn(Storage.prototype, 'setItem')
    const w = await mountPage()
    const notify = spyNotify(w)
    await issue()

    expect(calls('POST')).toHaveLength(1)
    expect(calls('POST')[0]).toEqual([API, { method: 'POST', body: { pcName: 'new-pc' } }])
    const field = q<HTMLInputElement>('[data-test="device-token"]')!
    expect(field.value).toBe(TOKEN)
    expect(field.readOnly).toBe(true)
    expect(domHas(TOKEN)).toBe(true)
    expect(document.body.textContent).toContain('이 토큰은 다시 볼 수 없습니다')
    expect(document.body.querySelectorAll('[data-test="device-token"]')).toHaveLength(1)
    expect(useApiMock.mock.calls.filter((c) => !c[1])).toHaveLength(2) // 발급 뒤 목록을 다시 조회

    q('[data-test="device-token-close"]')!.click()
    await flushPromises()
    expect(domHas(TOKEN)).toBe(false) // 누른 직후에도
    await settle()
    expect(domHas(TOKEN)).toBe(false)
    expect(q('[data-test="device-token"]')).toBeNull()

    expect(JSON.stringify(useApiMock.mock.calls)).not.toContain(TOKEN)
    expect(JSON.stringify(notify.mock.calls)).not.toContain(TOKEN)
    expect(logs.flatMap((l) => l.mock.calls).map(String).join()).not.toContain(TOKEN)
    expect(stored.mock.calls.map(String).join()).not.toContain(TOKEN)
    expect(JSON.stringify([...cookieJar].map(([k, v]) => [k, v.value]))).not.toContain(TOKEN)
    expect(window.location.href).not.toContain(TOKEN)
    const state = (w.findComponent(Devices).vm.$ as unknown as { setupState: { issuedToken: unknown } }).setupState
    expect(state.issuedToken).toBeNull()
    w.unmount()
  })

  it('창을 연 채 화면을 떠나도 토큰이 남지 않는다', async () => {
    const w = await mountPage()
    await issue()
    expect(domHas(TOKEN)).toBe(true)
    w.unmount()
    await settle()
    expect(domHas(TOKEN)).toBe(false)
  })

  it('lt.md에서도 발급한 토큰을 보이고 닫으면 지운다', async () => {
    await setViewportWidth(390)
    const w = await mountPage()
    await issue()
    expect(q<HTMLInputElement>('[data-test="device-token"]')!.value).toBe(TOKEN)
    await click('[data-test="device-token-close"]')
    await settle()
    expect(domHas(TOKEN)).toBe(false)
    w.unmount()
  })

  it('복사 단추는 토큰을 클립보드에 쓴다', async () => {
    const writeText = vi.fn().mockResolvedValue(undefined)
    setClipboard({ writeText })
    const w = await mountPage()
    const notify = spyNotify(w)
    await issue()
    await click('[data-test="device-token-copy"]')
    expect(writeText).toHaveBeenCalledWith(TOKEN)
    expect(notify).toHaveBeenCalledExactlyOnceWith({ type: 'positive', message: '복사했습니다' })
    w.unmount()
  })

  it.each([
    ['클립보드가 없으면', undefined],
    ['복사가 거부되면', { writeText: () => Promise.reject(new Error('denied')) }],
  ])('%s 글을 선택해 준다', async (_name, clipboard) => {
    setClipboard(clipboard)
    const w = await mountPage()
    await issue()
    const field = q<HTMLInputElement>('[data-test="device-token"]')!
    const select = vi.spyOn(field, 'select')
    const notify = spyNotify(w)
    await click('[data-test="device-token-copy"]')
    expect(select).toHaveBeenCalled()
    expect(notify).toHaveBeenCalledExactlyOnceWith(
      expect.objectContaining({ type: 'warning', message: expect.stringContaining('직접 복사해 주세요') }),
    )
    w.unmount()
  })

  it('PC 이름이 비면 발급할 수 없다', async () => {
    const w = await mountPage()
    await click('[data-test="device-issue"]')
    await settle()
    expect(q<HTMLButtonElement>('[data-test="form-submit"]')!.disabled).toBe(true)
    expect(calls('POST')).toHaveLength(0)
    w.unmount()
  })

  it('거절되면 서버의 글을 알리고 토큰 창은 열지 않는다', async () => {
    useApiMock.mockImplementation((_url: string, opts?: { method?: string }) =>
      opts?.method === 'POST'
        ? Promise.reject({ data: { message: '이 계정은 기록을 연결할 수 없습니다(사용자 행 없음)' } })
        : Promise.resolve(rows()),
    )
    const w = await mountPage()
    const notify = spyNotify(w)
    await issue()
    expect(notify).toHaveBeenCalledExactlyOnceWith({ type: 'negative', message: '이 계정은 기록을 연결할 수 없습니다(사용자 행 없음)' })
    expect(q('[data-test="device-token"]')).toBeNull()
    w.unmount()
  })
})

describe('관리 기록 연결 — 폐기', () => {
  beforeEach(() => serve())

  async function openRevoke() {
    const w = await mountPage()
    await click('[data-test="device-revoke"]')
    await settle()
    expect(document.body.textContent).toContain('desk-pc')
    expect(q('[data-test="confirm-dialog-ok"]')!.textContent).toContain('폐기')
    expect(calls('DELETE')).toHaveLength(0)
    return w
  }

  it('확인창에서 폐기하면 DELETE 뒤 목록을 다시 읽는다', async () => {
    const w = await openRevoke()
    const notify = spyNotify(w)
    const before = useApiMock.mock.calls.filter((c) => !c[1]).length
    await click('[data-test="confirm-dialog-ok"]')
    await settle()
    expect(calls('DELETE')).toEqual([[`${API}/1`, { method: 'DELETE' }]])
    expect(useApiMock.mock.calls.filter((c) => !c[1])).toHaveLength(before + 1)
    expect(notify).toHaveBeenCalledExactlyOnceWith({ type: 'positive', message: '폐기했습니다' })
    w.unmount()
  })

  it('확인창에서 취소하면 DELETE를 부르지 않는다', async () => {
    const w = await openRevoke()
    await click('[data-test="confirm-dialog-cancel"]')
    await settle()
    expect(calls('DELETE')).toHaveLength(0)
    w.unmount()
  })
})

// 화면 차단은 기존 관리 화면과 같이 전역 미들웨어(/admin 접두어)가 한다 — 페이지에 따로 가드를 두지 않는다.
describe('관리 기록 연결 — 일반 사용자', () => {
  it('/admin/work-record-devices는 /tasks로 보낸다', async () => {
    const navigateTo = vi.fn()
    Object.assign(globalThis, {
      defineNuxtRouteMiddleware: (fn: unknown) => fn,
      useNuxtApp: () => ({ isHydrating: false, payload: { serverRendered: true } }),
      useAuthStore: () => ({ isAuthenticated: true, isAdmin: false, restore: () => {} }),
      navigateTo,
    })
    const { default: middleware } = (await import('../middleware/auth.global')) as unknown as {
      default: (to: { path: string }) => unknown
    }
    middleware({ path: '/admin/work-record-devices' })
    expect(navigateTo).toHaveBeenCalledExactlyOnceWith('/tasks')
  })
})
