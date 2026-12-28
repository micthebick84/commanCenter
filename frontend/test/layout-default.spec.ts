import { mount, flushPromises } from '@vue/test-utils'
import { describe, it, expect, beforeEach } from 'vitest'
import { defineComponent, h } from 'vue'
import DefaultLayout from '../layouts/default.vue'
import { authStub, useApiMock } from './mocks/nuxt'
import { setViewportWidth } from './mocks/screen'

// useRoute는 Nuxt 자동 임포트 — setup.ts 기본값(경로 '/')을 이 경로로 덮는다(관리 탭 활성 판정용).
Object.assign(globalThis, { useRoute: () => ({ path: '/tasks' }) })

// Nuxt 전용 컴포넌트/라우터 의존 탭은 렌더 함수 스텁으로 대체 (문자열 템플릿은 런타임 컴파일러가 없어 못 쓴다).
const NuxtLinkStub = defineComponent({
  setup:
    (_, { slots }) =>
    () =>
      h('a', { 'data-test': 'brand-link' }, slots.default?.()),
})
const QRouteTabStub = defineComponent({
  props: { label: String, to: String, icon: String },
  setup: (props, { slots }) => () => h('div', { class: 'q-tab-stub' }, [props.label, slots.default?.()]),
})

function mountLayout() {
  return mount(DefaultLayout, {
    global: { stubs: { NuxtLink: NuxtLinkStub, QRouteTab: QRouteTabStub } },
    slots: { default: () => h('div', { 'data-test': 'page' }, 'page') },
  })
}

describe('layouts/default — 상단 툴바 반응형 (2026-09-06 모바일 QA)', () => {
  beforeEach(() => {
    // 레이아웃이 읽는 스토어 게터/필드 — authStub은 accessToken/isAdmin만 있어 여기서 보강.
    Object.assign(authStub, {
      isAuthenticated: true,
      isAdmin: true,
      me: { username: 'admin', email: null },
    })
  })

  it('넓은 화면에서는 사용자명과 ADMIN 칩을 함께 보여준다', async () => {
    const w = mountLayout()
    await flushPromises()
    const user = w.find('[data-test="toolbar-user"]')
    expect(user.text()).toContain('admin')
    expect(user.text()).toContain('ADMIN')
    expect(w.find('.q-toolbar__title').classes()).not.toContain('toolbar-brand--fixed') // 데스크톱 배치 불변
    expect(w.find('[data-test="page"]').exists()).toBe(true)
    w.unmount()
  })

  it('좁은 화면(lt.md)에서는 브랜드가 줄어들지 않고(toolbar-brand--fixed) 사용자명은 숨기되 ADMIN 칩은 남긴다', async () => {
    // 390px에서 브랜드가 "n"으로 잘리고 사용자 블록이 두 줄로 꺾이던 결함.
    await setViewportWidth(390)
    try {
      const w = mountLayout()
      await flushPromises()
      // Quasar `col-shrink`는 flex: 0 1 auto라 여전히 줄어든다 — flex-shrink: 0을 주는 자체 클래스가 있어야 브랜드가 "net…"으로 잘리지 않는다.
      expect(w.find('.q-toolbar__title').classes()).toContain('toolbar-brand--fixed')
      const user = w.find('[data-test="toolbar-user"]')
      expect(user.exists()).toBe(true)
      expect(user.text()).not.toContain('admin')
      expect(user.text()).toContain('ADMIN')
      w.unmount()
    } finally {
      await setViewportWidth(1024)
    }
  })
})

describe('layouts/default — 브랜드 (2026-10-11 디자인 승인: 마크 A4 · "Symphony")', () => {
  beforeEach(() => {
    Object.assign(authStub, { isAuthenticated: true, isAdmin: true, me: { username: 'admin', email: null } })
  })

  it('툴바 브랜드는 24px 마크 + "Symphony" 워드마크 순서이고 /tasks로 간다', async () => {
    const w = mountLayout()
    await flushPromises()
    const link = w.find('[data-test="brand-link"]')
    expect(link.attributes('to')).toBe('/tasks')
    expect(link.text()).toBe('Symphony')
    const mark = link.find('[data-test="brand-mark"]')
    expect(mark.exists()).toBe(true)
    expect(mark.attributes('width')).toBe('24')
    expect(link.element.firstElementChild).toBe(mark.element) // 마크가 글자 앞
    w.unmount()
  })

  it('넓은 화면에서도 브랜드 영역은 내용 폭보다 줄지 않는다(toolbar-brand) — 관리자 위 탭 7개인 1024px에서 "Symphon"으로 잘리던 결함', async () => {
    // Quasar .q-toolbar__title은 flex: 1 1 0%라 남는 폭을 q-space와 반씩 나눈다 — 탭이 늘면 그 몫이 워드마크 폭보다 작아진다.
    // toolbar-brand(min-width: max-content)가 내용 폭 아래로 줄지 않게 막고, 넓은 화면에서는 몫이 더 커서 배치가 그대로다.
    const w = mountLayout()
    await flushPromises()
    const title = w.find('.q-toolbar__title')
    expect(title.classes()).toContain('toolbar-brand')
    expect(title.classes()).not.toContain('toolbar-brand--fixed') // 넓은 화면 배치(남는 폭 나누기)는 그대로
    w.unmount()
  })

  it('좁은 화면에서도 브랜드 영역은 고정폭(toolbar-brand--fixed)이라 마크·워드마크가 잘리지 않는다', async () => {
    await setViewportWidth(390)
    try {
      const w = mountLayout()
      await flushPromises()
      expect(w.find('.q-toolbar__title').classes()).toContain('toolbar-brand--fixed')
      expect(w.find('[data-test="brand-link"]').text()).toBe('Symphony')
      w.unmount()
    } finally {
      await setViewportWidth(1024)
    }
  })
})

describe('layouts/default — 하단 내비 (스펙 2026-09-06 §4.4, 결정 4)', () => {
  beforeEach(() => {
    Object.assign(authStub, { isAuthenticated: true, isAdmin: true, me: { username: 'admin', email: null } })
  })

  it('lt.md: 헤더 탭은 사라지고 하단 내비에 관리자는 작업·처리함·종료 작업·질문·요청·관리 6탭', async () => {
    await setViewportWidth(390)
    try {
      const w = mountLayout()
      await flushPromises()
      expect(w.find('.q-header .q-tab-stub').exists()).toBe(false)
      const nav = w.find('[data-test="bottom-nav"]')
      expect(nav.exists()).toBe(true)
      expect(nav.findAll('.q-tab-stub').map((t) => t.text())).toEqual(['작업', '처리함', '종료 작업', '질문', '요청', '관리'])
      w.unmount()
    } finally {
      await setViewportWidth(1024)
    }
  })

  it('lt.md + 일반 사용자: 관리 탭 없음', async () => {
    authStub.isAdmin = false
    await setViewportWidth(390)
    try {
      const w = mountLayout()
      await flushPromises()
      expect(w.find('[data-test="bottom-nav"]').findAll('.q-tab-stub').map((t) => t.text())).toEqual(['작업', '종료 작업', '질문', '요청'])
      w.unmount()
    } finally {
      await setViewportWidth(1024)
    }
  })

  it('데스크톱: 관리자 헤더 탭 9개(작업 다음에 처리함·종료 작업, 마지막은 기록 연결), 하단 내비 없음', async () => {
    const w = mountLayout()
    await flushPromises()
    expect(w.findAll('.q-header .q-tab-stub')).toHaveLength(9)
    expect(w.findAll('.q-header .q-tab-stub')[1].text()).toBe('처리함')
    expect(w.findAll('.q-header .q-tab-stub')[8].text()).toBe('기록 연결')
    expect(w.find('[data-test="bottom-nav"]').exists()).toBe(false)
    w.unmount()
  })
})

describe('layouts/default — 요청 탭·관리자 배지', () => {
  beforeEach(() => {
    Object.assign(authStub, { isAuthenticated: true, isAdmin: false, me: { username: 'user', email: null } })
  })

  it('shows_requests_tab_for_users: 비관리자 넓은 화면에도 "요청" 탭이 질문 뒤에 있다', async () => {
    const w = mountLayout()
    await flushPromises()
    const labels = w.findAll('.q-header .q-tab-stub').map((t) => t.text())
    expect(labels).toEqual(['작업', '종료 작업', '질문', '요청'])
    expect(w.find('[data-test="requests-badge"]').exists()).toBe(false)
    expect(useApiMock).not.toHaveBeenCalledWith('/api/admin/requests/summary')
    w.unmount()
  })

  it('lt.md: 하단 내비에도 "요청"이 질문 뒤에 있다', async () => {
    await setViewportWidth(390)
    try {
      const w = mountLayout()
      await flushPromises()
      expect(w.find('[data-test="bottom-nav"]').findAll('.q-tab-stub').map((t) => t.text())).toEqual(['작업', '종료 작업', '질문', '요청'])
      w.unmount()
    } finally {
      await setViewportWidth(1024)
    }
  })

  it('admin_badge_shows_attention: 관리자는 attention 건수를 배지로 본다', async () => {
    authStub.isAdmin = true
    useApiMock.mockResolvedValue({ received: 0, attention: 2 })
    const w = mountLayout()
    await flushPromises()
    expect(useApiMock).toHaveBeenCalledWith('/api/admin/requests/summary')
    expect(w.find('[data-test="requests-badge"]').text()).toBe('2')
    w.unmount()
  })

  it('badge_hidden_when_zero: attention 0이면 배지가 없다', async () => {
    authStub.isAdmin = true
    useApiMock.mockResolvedValue({ received: 3, attention: 0 })
    const w = mountLayout()
    await flushPromises()
    expect(w.find('[data-test="requests-badge"]').exists()).toBe(false)
    w.unmount()
  })

  describe('lt.md 하단 "작업" 배지 (확인 필요 건수)', () => {
    const tasksPage = {
      content: [
        { status: 'INTERVIEW_INPUT' }, // 누구에게나 확인 필요
        { status: 'AWAITING_APPROVAL' }, // 관리자에게만 확인 필요
        { status: 'IMPLEMENTING' },
        { status: 'DEPLOYED' },
      ],
    }
    function routeApi(url: string) {
      return Promise.resolve(url === '/api/tasks' ? tasksPage : { received: 0, attention: 0 })
    }

    it('관리자에게는 tasks-badge가 없다', async () => {
      authStub.isAdmin = true
      useApiMock.mockImplementation(routeApi)
      await setViewportWidth(390)
      try {
        const w = mountLayout()
        await flushPromises()
        expect(w.find('[data-test="tasks-badge"]').exists()).toBe(false)
        w.unmount()
      } finally {
        await setViewportWidth(1024)
      }
    })

    it('일반 사용자는 내 작업에서 사람 입력·실패만 센다', async () => {
      authStub.isAdmin = false
      useApiMock.mockImplementation(routeApi)
      await setViewportWidth(390)
      try {
        const w = mountLayout()
        await flushPromises()
        expect(useApiMock).toHaveBeenCalledWith('/api/tasks', {
          params: { mine: 'true', excludeClosed: 'true', size: 50, sort: 'updatedAt,desc' },
        })
        expect(w.find('[data-test="tasks-badge"]').text()).toBe('1')
        w.unmount()
      } finally {
        await setViewportWidth(1024)
      }
    })

    it('일반 사용자는 넓은 화면에서 작업 목록을 조회하지 않는다', async () => {
      authStub.isAdmin = false
      useApiMock.mockImplementation(routeApi)
      const w = mountLayout()
      await flushPromises()
      expect(useApiMock).not.toHaveBeenCalledWith('/api/tasks', expect.anything())
      expect(w.find('[data-test="tasks-badge"]').exists()).toBe(false)
      w.unmount()
    })
  })

  describe('관리자 "처리함" 배지', () => {
    const row = (status: string, extra: Record<string, unknown> = {}) => ({ status, retryCount: 0, maxRetry: 3, ...extra })
    const inboxPage = {
      content: [row('INTERVIEW_INPUT'), row('AWAITING_APPROVAL'), row('IMPLEMENTING'), row('DEPLOYED')],
    }
    function routeApi(page: unknown) {
      return (url: string) => Promise.resolve(url === '/api/tasks' ? page : { received: 0, attention: 0 })
    }

    it('관리자_넓은_화면_위_탭에_처리함과_배지', async () => {
      authStub.isAdmin = true
      useApiMock.mockImplementation(routeApi(inboxPage))
      const w = mountLayout()
      await flushPromises()
      const labels = w.findAll('.q-header .q-tab-stub').map((t) => t.text())
      expect(labels.slice(0, 2)).toEqual(['작업', '처리함2'])
      expect(w.find('.q-header [data-test="inbox-badge"]').text()).toBe('2')
      w.unmount()
    })

    it('lt.md: 하단 내비 처리함 탭에 배지가 붙는다', async () => {
      authStub.isAdmin = true
      useApiMock.mockImplementation(routeApi(inboxPage))
      await setViewportWidth(390)
      try {
        const w = mountLayout()
        await flushPromises()
        expect(w.find('[data-test="bottom-nav"] [data-test="inbox-badge"]').text()).toBe('2')
        w.unmount()
      } finally {
        await setViewportWidth(1024)
      }
    })

    it('0이면 배지가 없다', async () => {
      authStub.isAdmin = true
      useApiMock.mockImplementation(routeApi({ content: [row('IMPLEMENTING')] }))
      const w = mountLayout()
      await flushPromises()
      expect(w.find('[data-test="inbox-badge"]').exists()).toBe(false)
      w.unmount()
    })

    it('관리자_배지는_sort=updatedAt,desc&size=200으로_센다', async () => {
      authStub.isAdmin = true
      useApiMock.mockImplementation(routeApi(inboxPage))
      const w = mountLayout()
      await flushPromises()
      expect(useApiMock).toHaveBeenCalledWith('/api/tasks', {
        params: { mine: 'false', excludeClosed: 'true', size: 200, sort: 'updatedAt,desc' },
      })
      w.unmount()
    })

    it('재시도_한도를_다_쓴_FAILED는_세지_않는다', async () => {
      authStub.isAdmin = true
      useApiMock.mockImplementation(
        routeApi({
          content: [
            row('FAILED', { retryCount: 3, maxRetry: 3 }), // 뺀다
            row('FAILED', { retryCount: 1, maxRetry: 3 }),
            row('DEPLOY_FAILED'),
          ],
        }),
      )
      const w = mountLayout()
      await flushPromises()
      expect(w.find('[data-test="inbox-badge"]').text()).toBe('2')
      w.unmount()
    })
  })

  it('조회 실패는 무시하고 배지 없이 그린다', async () => {
    authStub.isAdmin = true
    useApiMock.mockRejectedValue(new Error('boom'))
    const w = mountLayout()
    await flushPromises()
    expect(w.find('[data-test="requests-badge"]').exists()).toBe(false)
    expect(w.findAll('.q-header .q-tab-stub').map((t) => t.text())).toContain('요청')
    w.unmount()
  })
})
