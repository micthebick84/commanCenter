import { mount, flushPromises } from '@vue/test-utils'
import { describe, it, expect, afterEach, vi } from 'vitest'
import { defineComponent, h } from 'vue'
import { QLayout, QPageContainer } from 'quasar'
import RepoCatalog from '../pages/admin/repo-catalog.vue'
import { useApiMock } from './mocks/nuxt'

// QPage requires QLayout > QPageContainer ancestry; wrap for testing.
// Quasar renders q-input's data-test directly on the <input> element,
// so selectors use [data-test="..."] directly (not [data-test="..."] input).
const PageWrapper = defineComponent({
  setup() {
    return () =>
      h(QLayout, { view: 'hHh lpR fFf' }, {
        default: () => h(QPageContainer, {}, { default: () => h(RepoCatalog) }),
      })
  },
})

afterEach(() => {
  document.querySelectorAll('.q-dialog').forEach((n) => n.remove())
})

async function mountPage(rows: any[] = []) {
  useApiMock.mockResolvedValueOnce(rows) // onMounted load()
  const w = mount(PageWrapper, { attachTo: document.body })
  await flushPromises()
  return w
}

describe('admin/repo-catalog', () => {
  it('lists entries from /api/admin/repo-catalog on mount', async () => {
    const w = await mountPage([
      {
        id: 1, alias: 'Netis7.0', gitUrl: 'https://github.com/o/r.git', host: 'github',
        ownerRepo: 'o/r', defaultBranch: null, description: null, enabled: true,
        createdBy: 'admin', createdAt: '', updatedAt: '',
      },
      {
        id: 2, alias: 'GL', gitUrl: 'https://gitlab.hamon.vip/g/sub/p.git', host: 'gitlab',
        ownerRepo: 'g/sub/p', defaultBranch: null, description: null, enabled: true,
        createdBy: 'admin', createdAt: '2026-09-21T00:00:00Z', updatedAt: '2026-09-21T00:00:00Z',
      },
    ])
    expect(useApiMock).toHaveBeenCalledWith('/api/admin/repo-catalog')
    expect(w.text()).toContain('Netis7.0')
    // host:'gitlab' 행은 경고색(orange) 칩이 아니고, 'other' 행만 "등록 불가" 표시
    expect(w.text()).toContain('gitlab')
    w.unmount()
  })

  it('POSTs a new entry with alias + gitUrl', async () => {
    const w = await mountPage([])
    await w.find('[data-test="open-create"]').trigger('click')
    await flushPromises()

    // Quasar renders data-test on the <input> element itself, not a wrapper
    const aliasInput = document.querySelector('[data-test="form-alias"]') as HTMLInputElement
    const urlInput = document.querySelector('[data-test="form-giturl"]') as HTMLInputElement
    aliasInput.value = 'Netis7.0'
    aliasInput.dispatchEvent(new Event('input'))
    urlInput.value = 'https://github.com/micthebick84/netis7.0.git'
    urlInput.dispatchEvent(new Event('input'))
    await flushPromises()

    useApiMock.mockResolvedValueOnce({}) // POST
    useApiMock.mockResolvedValueOnce([]) // reload
    const submit = document.querySelector('[data-test="form-submit"]') as HTMLElement
    submit.click()
    await flushPromises()

    expect(useApiMock).toHaveBeenCalledWith('/api/admin/repo-catalog', {
      method: 'POST',
      body: {
        alias: 'Netis7.0',
        gitUrl: 'https://github.com/micthebick84/netis7.0.git',
        defaultBranch: null,
        description: null,
        routeHint: '',
        enabled: true,
        artifactEnabled: false,
        artifactPath: null,
        prebuildEnabled: false,
        patchEnabled: false,
        prebuildCommand: null,
        prebuildArtifact: null,
        prebuildToolchain: null,
        noteFolder: null,
      },
    })
    w.unmount()
  })

  it('산출물 보관을 켜면 경로 입력이 보이고 함께 보낸다', async () => {
    const w = await mountPage([])
    await w.find('[data-test="open-create"]').trigger('click')
    await flushPromises()
    const aliasInput = document.querySelector('[data-test="form-alias"]') as HTMLInputElement
    const urlInput = document.querySelector('[data-test="form-giturl"]') as HTMLInputElement
    aliasInput.value = '동부병원'
    aliasInput.dispatchEvent(new Event('input'))
    urlInput.value = 'owner/netisdash'
    urlInput.dispatchEvent(new Event('input'))
    expect(document.querySelector('[data-test="form-artifact-path"]')).toBeNull()
    ;(document.querySelector('[data-test="form-artifact-enabled"]') as HTMLElement).click()
    await flushPromises()
    const pathInput = document.querySelector('[data-test="form-artifact-path"]') as HTMLInputElement
    expect(document.querySelector('[data-test="form-artifact-enabled"]')!.textContent)
      .toContain('종료 때 산출물 보관 (WAR·JAR·zip, 등록자 메일)')
    expect(pathInput.getAttribute('placeholder'))
      .toBe('비우면 자동: /opt/netis-artifact/의 파일 하나 → 없으면 webapps·/app의 WAR·JAR 하나')
    pathInput.value = '/usr/local/tomcat/webapps/ROOT.war'
    pathInput.dispatchEvent(new Event('input'))
    await flushPromises()

    useApiMock.mockResolvedValueOnce({})
    useApiMock.mockResolvedValueOnce([])
    ;(document.querySelector('[data-test="form-submit"]') as HTMLElement).click()
    await flushPromises()
    expect(useApiMock).toHaveBeenCalledWith('/api/admin/repo-catalog', expect.objectContaining({
      method: 'POST',
      body: expect.objectContaining({ artifactEnabled: true, artifactPath: '/usr/local/tomcat/webapps/ROOT.war' }),
    }))
    w.unmount()
  })

  function setInput(sel: string, value: string) {
    const el = document.querySelector(sel) as HTMLInputElement
    el.value = value
    el.dispatchEvent(new Event('input'))
  }

  async function fillRequired() {
    setInput('[data-test="form-alias"]', '동부병원')
    setInput('[data-test="form-giturl"]', 'owner/netisdash')
    await flushPromises()
  }

  it('미리 빌드를 켜면 세 입력이 보이고 함께 보낸다', async () => {
    const w = await mountPage([])
    await w.find('[data-test="open-create"]').trigger('click')
    await flushPromises()
    await fillRequired()
    expect(document.body.textContent).toContain('명령에 비밀번호·토큰을 넣지 마세요 — 배포 로그에 그대로 보입니다.')
    expect(document.querySelector('[data-test="form-prebuild-command"]')).toBeNull()
    expect(document.querySelector('[data-test="form-prebuild-artifact"]')).toBeNull()
    expect(document.querySelector('[data-test="form-prebuild-toolchain"]')).toBeNull()
    ;(document.querySelector('[data-test="form-prebuild-enabled"]') as HTMLElement).click()
    await flushPromises()
    setInput('[data-test="form-prebuild-command"]', ' mvn -B -o package ')
    setInput('[data-test="form-prebuild-artifact"]', 'hm-dash/target/*.war')
    setInput('[data-test="form-prebuild-toolchain"]', 'jdk8-maven')
    await flushPromises()

    useApiMock.mockResolvedValueOnce({})
    useApiMock.mockResolvedValueOnce([])
    ;(document.querySelector('[data-test="form-submit"]') as HTMLElement).click()
    await flushPromises()
    expect(useApiMock).toHaveBeenCalledWith('/api/admin/repo-catalog', expect.objectContaining({
      method: 'POST',
      body: expect.objectContaining({
        prebuildEnabled: true,
        prebuildCommand: 'mvn -B -o package',
        prebuildArtifact: 'hm-dash/target/*.war',
        prebuildToolchain: 'jdk8-maven',
      }),
    }))
    w.unmount()
  })

  it('도구 이름을 비우면 prebuildToolchain은 null로 보낸다', async () => {
    const w = await mountPage([])
    await w.find('[data-test="open-create"]').trigger('click')
    await flushPromises()
    await fillRequired()
    ;(document.querySelector('[data-test="form-prebuild-enabled"]') as HTMLElement).click()
    await flushPromises()
    setInput('[data-test="form-prebuild-command"]', 'mvn -B -o package')
    setInput('[data-test="form-prebuild-artifact"]', 'hm-dash/target/*.war')
    await flushPromises()

    useApiMock.mockResolvedValueOnce({})
    useApiMock.mockResolvedValueOnce([])
    ;(document.querySelector('[data-test="form-submit"]') as HTMLElement).click()
    await flushPromises()
    expect(useApiMock).toHaveBeenCalledWith('/api/admin/repo-catalog', expect.objectContaining({
      body: expect.objectContaining({ prebuildEnabled: true, prebuildToolchain: null }),
    }))
    w.unmount()
  })

  const prebuildRow = {
    id: 9, alias: '동부병원', gitUrl: 'https://gitlab.hamon.vip/g/p.git', host: 'gitlab',
    ownerRepo: 'g/p', defaultBranch: null, description: null, enabled: true,
    createdBy: 'admin', createdAt: '', updatedAt: '',
    artifactEnabled: false, artifactPath: null,
    prebuildEnabled: true, prebuildCommand: 'mvn -B -o package',
    prebuildArtifact: 'hm-dash/target/*.war', prebuildToolchain: 'jdk8-maven',
  }

  it('켜진 항목에만 목록에 미리 빌드 칩이 보인다', async () => {
    const w = await mountPage([
      prebuildRow,
      { ...prebuildRow, id: 10, alias: '꺼진 레포', prebuildEnabled: false, prebuildCommand: null, prebuildArtifact: null, prebuildToolchain: null },
    ])
    const chips = w.findAll('[data-test="catalog-prebuild-chip"]')
    expect(chips).toHaveLength(1)
    expect(chips[0].text()).toBe('미리 빌드')
    w.unmount()
  })

  it('수정 다이얼로그가 기존 미리 빌드 값을 채운다', async () => {
    const w = await mountPage([prebuildRow])
    const editBtn = w.findAll('button').find((b) => b.find('.q-icon').text() === 'edit')
    await editBtn!.trigger('click')
    await flushPromises()
    expect((document.querySelector('[data-test="form-prebuild-command"]') as HTMLInputElement).value).toBe('mvn -B -o package')
    expect((document.querySelector('[data-test="form-prebuild-artifact"]') as HTMLInputElement).value).toBe('hm-dash/target/*.war')
    expect((document.querySelector('[data-test="form-prebuild-toolchain"]') as HTMLInputElement).value).toBe('jdk8-maven')
    w.unmount()
  })

  const patchEl = () => document.querySelector('[data-test="form-patch-enabled"]') as HTMLElement

  it('미리 빌드 명령이 비면 부분 패치 체크가 비활성이고 안내가 보인다', async () => {
    const w = await mountPage([])
    await w.find('[data-test="open-create"]').trigger('click')
    await flushPromises()
    expect(patchEl().getAttribute('aria-disabled')).toBe('true')
    expect(document.body.textContent).toContain('미리 빌드 명령이 있어야 켤 수 있습니다')
    ;(document.querySelector('[data-test="form-prebuild-enabled"]') as HTMLElement).click()
    await flushPromises()
    setInput('[data-test="form-prebuild-command"]', 'mvn -B -o package')
    await flushPromises()
    expect(patchEl().getAttribute('aria-disabled')).not.toBe('true')
    expect(document.body.textContent).not.toContain('미리 빌드 명령이 있어야 켤 수 있습니다')
    w.unmount()
  })

  it('저장 바디에 patchEnabled를 싣는다', async () => {
    const w = await mountPage([])
    await w.find('[data-test="open-create"]').trigger('click')
    await flushPromises()
    await fillRequired()
    ;(document.querySelector('[data-test="form-prebuild-enabled"]') as HTMLElement).click()
    await flushPromises()
    setInput('[data-test="form-prebuild-command"]', 'mvn -B -o package')
    await flushPromises()
    patchEl().click()
    await flushPromises()
    useApiMock.mockResolvedValueOnce({})
    useApiMock.mockResolvedValueOnce([])
    ;(document.querySelector('[data-test="form-submit"]') as HTMLElement).click()
    await flushPromises()
    expect(useApiMock).toHaveBeenCalledWith('/api/admin/repo-catalog', expect.objectContaining({
      method: 'POST',
      body: expect.objectContaining({ patchEnabled: true }),
    }))
    w.unmount()
  })

  it('켜진 항목에만 목록에 부분 패치 칩이 보이고, 수정 창은 체크 상태를 채운다', async () => {
    const w = await mountPage([{ ...prebuildRow, patchEnabled: true }, { ...prebuildRow, id: 12, alias: '패치 꺼짐', patchEnabled: false }])
    const chips = w.findAll('[data-test="catalog-patch-chip"]')
    expect(chips).toHaveLength(1)
    expect(chips[0].text()).toBe('부분 패치')
    const editBtn = w.findAll('button').find((b) => b.find('.q-icon').text() === 'edit')
    await editBtn!.trigger('click')
    await flushPromises()
    expect(patchEl().getAttribute('aria-checked')).toBe('true')
    w.unmount()
  })

  describe('부분 패치 전역 스위치 꺼짐 안내', () => {
    const NOTICE = '전역 스위치(CLOSE_PATCH_ENABLED)가 꺼져 있어 지금은 효과가 없습니다'
    const listNotice = (w: any) => w.findAll('[data-test="catalog-patch-switch-off"]')
    const formNotice = () => document.querySelector('[data-test="form-patch-switch-off"]')

    async function mountWithSwitch(rows: any[], sw: unknown) {
      useApiMock.mockResolvedValueOnce(rows) // load()
      if (sw instanceof Error) useApiMock.mockRejectedValueOnce(sw)
      else useApiMock.mockResolvedValueOnce(sw) // 스위치 조회
      const w = mount(PageWrapper, { attachTo: document.body })
      await flushPromises()
      return w
    }

    it('마운트 때 스위치를 한 번만 조회한다', async () => {
      const w = await mountWithSwitch([prebuildRow], { enabled: false })
      const calls = useApiMock.mock.calls.filter((c) => c[0] === '/api/admin/repo-catalog/close-patch-switch')
      expect(calls).toHaveLength(1)
      w.unmount()
    })

    it('꺼져 있으면 patchEnabled 행의 칩 옆에만 안내가 보인다', async () => {
      const w = await mountWithSwitch(
        [{ ...prebuildRow, patchEnabled: true }, { ...prebuildRow, id: 12, alias: '패치 꺼짐', patchEnabled: false }],
        { enabled: false })
      const notes = listNotice(w)
      expect(notes).toHaveLength(1)
      expect(notes[0].text()).toBe(NOTICE)
      w.unmount()
    })

    it('꺼져 있고 수정 창의 체크가 켜져 있으면 체크 옆에 안내가 보이고, 내리면 사라진다', async () => {
      const w = await mountWithSwitch([{ ...prebuildRow, patchEnabled: true }], { enabled: false })
      await openEditOf(w)
      expect(formNotice()?.textContent?.trim()).toBe(NOTICE)
      patchEl().click()
      await flushPromises()
      expect(formNotice()).toBeNull()
      w.unmount()
    })

    it('켜져 있으면 어디에도 안내가 없다', async () => {
      const w = await mountWithSwitch([{ ...prebuildRow, patchEnabled: true }], { enabled: true })
      expect(listNotice(w)).toHaveLength(0)
      await openEditOf(w)
      expect(formNotice()).toBeNull()
      w.unmount()
    })

    it('조회가 실패하면 안내를 그리지 않는다', async () => {
      const w = await mountWithSwitch([{ ...prebuildRow, patchEnabled: true }], new Error('boom'))
      expect(listNotice(w)).toHaveLength(0)
      await openEditOf(w)
      expect(formNotice()).toBeNull()
      w.unmount()
    })

    it('꺼져 있어도 체크가 꺼진 행에는 안내가 없다', async () => {
      const w = await mountWithSwitch([{ ...prebuildRow, patchEnabled: false }], { enabled: false })
      expect(listNotice(w)).toHaveLength(0)
      await openEditOf(w)
      expect(formNotice()).toBeNull()
      w.unmount()
    })
  })

  const noteRow = {
    id: 11, alias: '동부병원 대시보드', gitUrl: 'https://gitlab.hamon.vip/a/b.git', host: 'gitlab',
    ownerRepo: 'a/b', defaultBranch: null, description: null, enabled: true,
    createdBy: 'admin', createdAt: '', updatedAt: '',
    artifactEnabled: false, artifactPath: null,
    prebuildEnabled: false, prebuildCommand: null, prebuildArtifact: null, prebuildToolchain: null,
    noteFolder: 'HamonSoft/동부병원',
  }

  async function openEditOf(w: any) {
    const editBtn = w.findAll('button').find((b: any) => b.find('.q-icon').text() === 'edit')
    await editBtn!.trigger('click')
    await flushPromises()
  }

  async function submitAndBody() {
    useApiMock.mockClear()
    useApiMock.mockResolvedValueOnce({})
    useApiMock.mockResolvedValueOnce([])
    ;(document.querySelector('[data-test="form-submit"]') as HTMLElement).click()
    await flushPromises()
    return useApiMock.mock.calls.find((c: any[]) => c[1]?.method === 'PUT' || c[1]?.method === 'POST')![1].body
  }

  it('목록에 노트 폴더가 보이고 비었으면 자동', async () => {
    const w = await mountPage([noteRow, { ...noteRow, id: 12, alias: '빈 레포', noteFolder: null }])
    const cells = w.findAll('[data-test="catalog-note-folder"]').map((c) => c.text())
    expect(cells).toEqual(['노트 폴더: HamonSoft/동부병원', '노트 폴더: 자동'])
    w.unmount()
  })

  it('노트 폴더를 안 바꾸고 저장하면 PUT 바디에 noteFolder가 없다', async () => {
    const w = await mountPage([noteRow])
    await openEditOf(w)
    expect((document.querySelector('[data-test="form-note-folder"]') as HTMLInputElement).value).toBe('HamonSoft/동부병원')
    const body = await submitAndBody()
    expect(body).not.toHaveProperty('noteFolder')
    w.unmount()
  })

  it('노트 폴더를 바꾸면 그 값을 보낸다', async () => {
    const w = await mountPage([noteRow])
    await openEditOf(w)
    setInput('[data-test="form-note-folder"]', ' HamonSoft/Netis-플랫폼공통/netisweb_v6.8 ')
    await flushPromises()
    expect(await submitAndBody()).toMatchObject({ noteFolder: 'HamonSoft/Netis-플랫폼공통/netisweb_v6.8' })
    w.unmount()
  })

  it('노트 폴더를 지우면 빈 문자열을 보낸다', async () => {
    const w = await mountPage([noteRow])
    await openEditOf(w)
    setInput('[data-test="form-note-folder"]', '')
    await flushPromises()
    expect(await submitAndBody()).toMatchObject({ noteFolder: '' })
    w.unmount()
  })

  it('등록 때 노트 폴더를 함께 보낸다', async () => {
    const w = await mountPage([])
    await w.find('[data-test="open-create"]').trigger('click')
    await flushPromises()
    await fillRequired()
    setInput('[data-test="form-note-folder"]', 'HamonSoft/동부병원')
    await flushPromises()
    expect(await submitAndBody()).toMatchObject({ noteFolder: 'HamonSoft/동부병원' })
    w.unmount()
  })

  it('활성 토글 바디에는 noteFolder가 없다', async () => {
    const w = await mountPage([noteRow])
    useApiMock.mockClear()
    useApiMock.mockResolvedValueOnce({})
    useApiMock.mockResolvedValueOnce([])
    await w.find('.q-toggle').trigger('click')
    await flushPromises()
    const put = useApiMock.mock.calls.find((c: any[]) => c[1]?.method === 'PUT')!
    expect(put[1].body).not.toHaveProperty('noteFolder')
    w.unmount()
  })

  // 노트 폴더: 작업마다 정함 (스펙 2026-12-09 close-note-folder-per-task)
  const perTaskEl = () => document.querySelector('[data-test="form-note-folder-per-task"]') as HTMLElement

  it('목록의 노트 폴더 줄은 작업마다 정함이면 대체 폴더를 함께 보인다', async () => {
    const w = await mountPage([
      { ...noteRow, noteFolderPerTask: true },
      { ...noteRow, id: 12, alias: '대체 없음', noteFolder: null, noteFolderPerTask: true },
      { ...noteRow, id: 13, alias: '옛 응답', noteFolder: null },
    ])
    const cells = w.findAll('[data-test="catalog-note-folder"]').map((c) => c.text())
    expect(cells).toEqual([
      '노트 폴더: 작업마다 정함 (대체: HamonSoft/동부병원)',
      '노트 폴더: 작업마다 정함 (대체: 레포 별칭 폴더)',
      '노트 폴더: 자동',
    ])
    w.unmount()
  })

  it('수정 창은 저장된 작업마다 정함을 반영하고 안 바꾸면 PUT 바디에 noteFolderPerTask가 없다', async () => {
    const w = await mountPage([{ ...noteRow, noteFolderPerTask: true }])
    await openEditOf(w)
    expect(perTaskEl().getAttribute('aria-checked')).toBe('true')
    expect(document.querySelector('[data-test="form-note-folder-per-task-hint"]')?.textContent).toContain('Claude가 작업의 제목·설명·계획을 보고')
    expect(await submitAndBody()).not.toHaveProperty('noteFolderPerTask')
    w.unmount()
  })

  it('작업마다 정함을 켜면 true를, 끄면 false를 보낸다', async () => {
    const off = await mountPage([noteRow])
    await openEditOf(off)
    expect(perTaskEl().getAttribute('aria-checked')).toBe('false')
    perTaskEl().click()
    await flushPromises()
    expect(await submitAndBody()).toMatchObject({ noteFolderPerTask: true })
    off.unmount()

    const on = await mountPage([{ ...noteRow, noteFolderPerTask: true }])
    await openEditOf(on)
    perTaskEl().click()
    await flushPromises()
    expect(await submitAndBody()).toMatchObject({ noteFolderPerTask: false })
    on.unmount()
  })

  it('등록은 켰을 때만 noteFolderPerTask를 보낸다', async () => {
    const plain = await mountPage([])
    await plain.find('[data-test="open-create"]').trigger('click')
    await flushPromises()
    await fillRequired()
    expect(await submitAndBody()).not.toHaveProperty('noteFolderPerTask')
    plain.unmount()

    const w = await mountPage([])
    await w.find('[data-test="open-create"]').trigger('click')
    await flushPromises()
    await fillRequired()
    perTaskEl().click()
    await flushPromises()
    expect(await submitAndBody()).toMatchObject({ noteFolderPerTask: true })
    w.unmount()
  })

  it('활성 토글 바디에는 noteFolderPerTask가 없다', async () => {
    const w = await mountPage([{ ...noteRow, noteFolderPerTask: true }])
    useApiMock.mockClear()
    useApiMock.mockResolvedValueOnce({})
    useApiMock.mockResolvedValueOnce([])
    await w.find('.q-toggle').trigger('click')
    await flushPromises()
    const put = useApiMock.mock.calls.find((c: any[]) => c[1]?.method === 'PUT')!
    expect(put[1].body).not.toHaveProperty('noteFolderPerTask')
    w.unmount()
  })

  // 구현 단계 DB 쓰기 칸 (스펙 2026-11-03 task-type-db-write §6.6·§6.8)
  const dbRow = {
    ...noteRow, id: 21, alias: '라이나 생명',
    dbMigrationManaged: true, dbScriptDir: 'db/sql',
  }

  it('목록에는 자동 마이그레이션으로 켠 항목에만 칩이 보인다', async () => {
    const w = await mountPage([dbRow, { ...dbRow, id: 22, alias: '일반 레포', dbMigrationManaged: false, dbScriptDir: null }])
    const chips = w.findAll('[data-test="catalog-db-migration-chip"]')
    expect(chips).toHaveLength(1)
    expect(chips[0].text()).toBe('자동 마이그레이션')
    w.unmount()
  })

  it('수정 창이 자동 마이그레이션 표시·스크립트 폴더를 채우고, 빈 폴더 칸은 db/symphony를 안내한다', async () => {
    const w = await mountPage([dbRow])
    await openEditOf(w)
    expect((document.querySelector('[data-test="form-db-migration-managed"]') as HTMLElement).getAttribute('aria-checked')).toBe('true')
    expect((document.querySelector('[data-test="form-db-script-dir"]') as HTMLInputElement).value).toBe('db/sql')
    expect((document.querySelector('[data-test="form-db-script-dir"]') as HTMLInputElement).placeholder).toBe('db/symphony')
    w.unmount()
  })

  it('DB 칸을 안 바꾸고 저장하면 PUT 바디에 두 키가 없다', async () => {
    const w = await mountPage([dbRow])
    await openEditOf(w)
    const body = await submitAndBody()
    expect(body).not.toHaveProperty('dbMigrationManaged')
    expect(body).not.toHaveProperty('dbScriptDir')
    w.unmount()
  })

  it('카탈로그 저장은 바꾼 칸만 — 자동 마이그레이션만 바꾸면 dbScriptDir 키가 없다', async () => {
    const w = await mountPage([dbRow])
    await openEditOf(w)
    ;(document.querySelector('[data-test="form-db-migration-managed"]') as HTMLElement).click()
    await flushPromises()
    const body = await submitAndBody()
    expect(body).toMatchObject({ dbMigrationManaged: false })
    expect(body).not.toHaveProperty('dbScriptDir')
    w.unmount()
  })

  it('스크립트 폴더만 바꾸면 다듬은 값만 보내고 dbMigrationManaged 키가 없다', async () => {
    const w = await mountPage([dbRow])
    await openEditOf(w)
    setInput('[data-test="form-db-script-dir"]', ' db/changes ')
    await flushPromises()
    const body = await submitAndBody()
    expect(body).toMatchObject({ dbScriptDir: 'db/changes' })
    expect(body).not.toHaveProperty('dbMigrationManaged')
    w.unmount()
  })

  it('스크립트 폴더를 지우면 빈 문자열을 보낸다 — 기본 폴더로 되돌림', async () => {
    const w = await mountPage([dbRow])
    await openEditOf(w)
    setInput('[data-test="form-db-script-dir"]', '')
    await flushPromises()
    expect(await submitAndBody()).toMatchObject({ dbScriptDir: '' })
    w.unmount()
  })

  it('옛 응답(두 칸 없음)으로 연 수정 창은 저장해도 두 키를 보내지 않는다', async () => {
    const w = await mountPage([noteRow])
    await openEditOf(w)
    expect((document.querySelector('[data-test="form-db-script-dir"]') as HTMLInputElement).value).toBe('')
    const body = await submitAndBody()
    expect(body).not.toHaveProperty('dbMigrationManaged')
    expect(body).not.toHaveProperty('dbScriptDir')
    w.unmount()
  })

  it('등록 때 두 칸을 건드렸을 때만 싣는다', async () => {
    const w = await mountPage([])
    await w.find('[data-test="open-create"]').trigger('click')
    await flushPromises()
    await fillRequired()
    ;(document.querySelector('[data-test="form-db-migration-managed"]') as HTMLElement).click()
    setInput('[data-test="form-db-script-dir"]', 'db/changes')
    await flushPromises()
    expect(await submitAndBody()).toMatchObject({ dbMigrationManaged: true, dbScriptDir: 'db/changes' })
    w.unmount()
  })

  // 질문 레포 추천 키워드 (스펙 2026-11-20 question-repo-route §7)
  const hintRow = { ...noteRow, id: 31, alias: '추천 레포', routeHint: '동부병원 6.8 로그인' }
  const HINT_TEXT = '질문에서 이 레포를 찾을 때 쓰는 말(고객사·사이트 별칭, 버전, 주요 화면). 외부 추천 서비스로 전송되니 사람 이름·접속정보는 적지 마세요.'

  it('폼에 추천 키워드 칸과 외부 전송 안내 문구가 있다', async () => {
    const w = await mountPage([])
    await w.find('[data-test="open-create"]').trigger('click')
    await flushPromises()
    const el = document.querySelector('[data-test="route-hint-input"]') as HTMLTextAreaElement
    expect(el).not.toBeNull()
    expect(el.tagName).toBe('TEXTAREA')
    expect(document.body.textContent).toContain('추천 키워드 (선택)')
    expect(document.body.textContent).toContain(HINT_TEXT)
    w.unmount()
  })

  it('수정 창을 열면 기존 추천 키워드가 채워진다', async () => {
    const w = await mountPage([hintRow])
    await openEditOf(w)
    expect((document.querySelector('[data-test="route-hint-input"]') as HTMLTextAreaElement).value).toBe('동부병원 6.8 로그인')
    w.unmount()
  })

  it('저장 바디에 routeHint를 싣는다 — 비우면 빈 문자열', async () => {
    const w = await mountPage([hintRow])
    await openEditOf(w)
    setInput('[data-test="route-hint-input"]', '새 키워드')
    await flushPromises()
    expect(await submitAndBody()).toMatchObject({ routeHint: '새 키워드' })
    w.unmount()

    const w2 = await mountPage([hintRow])
    await openEditOf(w2)
    setInput('[data-test="route-hint-input"]', '')
    await flushPromises()
    expect(await submitAndBody()).toMatchObject({ routeHint: '' })
    w2.unmount()

    const w3 = await mountPage([])
    await w3.find('[data-test="open-create"]').trigger('click')
    await flushPromises()
    await fillRequired()
    expect(await submitAndBody()).toMatchObject({ routeHint: '' })
    w3.unmount()
  })

  it('켜기/끄기 토글 바디에는 routeHint가 없다', async () => {
    const w = await mountPage([hintRow])
    useApiMock.mockClear()
    useApiMock.mockResolvedValueOnce({})
    useApiMock.mockResolvedValueOnce([])
    await w.find('.q-toggle').trigger('click')
    await flushPromises()
    const put = useApiMock.mock.calls.find((c: any[]) => c[1]?.method === 'PUT')!
    expect(put[1].body).not.toHaveProperty('routeHint')
    w.unmount()
  })

  it('추천 키워드는 500자를 넘길 수 없다', async () => {
    const w = await mountPage([])
    await w.find('[data-test="open-create"]').trigger('click')
    await flushPromises()
    const el = document.querySelector('[data-test="route-hint-input"]') as HTMLTextAreaElement
    expect(el.getAttribute('maxlength')).toBe('500')
    w.unmount()
  })

  it('추천 키워드도 목록 검색 대상이다', async () => {
    const w = await mountPage([hintRow, { ...noteRow, id: 32, alias: '다른 레포', routeHint: null }])
    await w.find('[data-test="catalog-search"]').setValue('로그인')
    await flushPromises()
    expect(w.text()).toContain('추천 레포')
    expect(w.text()).not.toContain('다른 레포')
    w.unmount()
  })

  describe('목록 검색', () => {
    const rows = [
      {
        id: 1, alias: '동부병원', gitUrl: 'https://github.com/o/dongbu.git', host: 'github',
        ownerRepo: 'o/dongbu', defaultBranch: 'main', description: '병원 대시보드', enabled: true,
        createdBy: 'admin', createdAt: '', updatedAt: '', noteFolder: null,
      },
      {
        id: 2, alias: 'Netis7.0', gitUrl: 'https://gitlab.hamon.vip/g/sub/netis.git', host: 'gitlab',
        ownerRepo: 'g/sub/netis', defaultBranch: null, description: null, enabled: true,
        createdBy: 'admin', createdAt: '', updatedAt: '', noteFolder: 'HamonSoft/Netis',
      },
    ]
    async function typeSearch(w: any, value: string) {
      await w.find('[data-test="catalog-search"]').setValue(value)
      await flushPromises()
    }

    it('별칭·URL·설명을 대소문자 없이 찾고, 여러 낱말은 모두 들어 있어야 한다', async () => {
      const w = await mountPage(rows)
      await typeSearch(w, 'NETIS')
      expect(w.text()).toContain('Netis7.0')
      expect(w.text()).not.toContain('동부병원')
      expect(w.find('[data-test="catalog-search-count"]').text()).toBe('2개 중 1개')

      await typeSearch(w, '병원 대시')
      expect(w.text()).toContain('동부병원')
      expect(w.text()).not.toContain('Netis7.0')

      await typeSearch(w, '병원 gitlab')
      expect(w.text()).not.toContain('동부병원')

      await typeSearch(w, 'gitlab.hamon')
      expect(w.text()).toContain('Netis7.0')
      expect(w.text()).not.toContain('동부병원')
      w.unmount()
    })

    it('맞는 항목이 없으면 검색 결과가 없다고 알리고, 지우면 전부 보인다', async () => {
      const w = await mountPage(rows)
      await typeSearch(w, '없는레포')
      expect(w.text()).toContain('검색 결과가 없습니다')
      await typeSearch(w, '')
      expect(w.text()).toContain('동부병원')
      expect(w.text()).toContain('Netis7.0')
      expect(w.find('[data-test="catalog-search-count"]').exists()).toBe(false)
      w.unmount()
    })

    it('표는 셀을 줄바꿈하고 동작 열(수정 아이콘 포함)을 오른쪽 고정 칸에 둔다', async () => {
      const w = await mountPage(rows)
      // wrap-cells가 없으면 Quasar가 q-table--no-wrap(white-space: nowrap)을 붙인다
      expect(w.find('.q-table__container').classes()).not.toContain('q-table--no-wrap')
      const actions = w.findAll('[data-test="catalog-actions"]')
      expect(actions).toHaveLength(2)
      expect(actions[0].classes()).toContain('catalog-actions')
      expect(actions[0].findAll('.q-icon').map((i) => i.text())).toContain('edit')
      expect(w.find('th.catalog-actions').exists()).toBe(true)
      w.unmount()
    })
  })

  describe('배포 설정', () => {
    const deployRow = { ...noteRow, deployConfig: null as any }
    const withSlot = {
      databases: [{
        slot: 'main', label: '주 DB', dbTypes: ['MARIADB'],
        target: { kind: 'FILE', path: 'WEB-INF/classes/config/jdbc_maria.properties', entries: { 'jdbc.url': '' } },
      }],
      variables: [],
    }

    it('배포설정을_안바꾸면_PUT에_키가_없다', async () => {
      const w = await mountPage([{ ...deployRow, deployConfig: withSlot }])
      await openEditOf(w)
      const body = await submitAndBody()
      expect(body).not.toHaveProperty('deployConfig')
      w.unmount()
    })

    it('자리를_추가하면_PUT에_deployConfig', async () => {
      const w = await mountPage([deployRow])
      await openEditOf(w)
      ;(document.querySelector('[data-test="deploy-add-db"]') as HTMLElement).click()
      await flushPromises()
      const body = await submitAndBody()
      expect(body.deployConfig.databases).toHaveLength(1)
      expect(body.deployConfig.databases[0].slot).toBe('main')
      w.unmount()
    })

    it('비우면_빈_설정을_보낸다', async () => {
      const w = await mountPage([{ ...deployRow, deployConfig: withSlot }])
      await openEditOf(w)
      ;(document.querySelector('[data-test="deploy-remove-db"]') as HTMLElement).click()
      await flushPromises()
      const body = await submitAndBody()
      expect(body.deployConfig).toEqual({ databases: [], variables: [] })
      w.unmount()
    })

    it('등록은_비어있으면_키가_없다', async () => {
      const w = await mountPage([])
      await w.find('[data-test="open-create"]').trigger('click')
      await flushPromises()
      await fillRequired()
      expect(await submitAndBody()).not.toHaveProperty('deployConfig')
      w.unmount()
    })

    it('활성_토글_바디에는_deployConfig가_없다', async () => {
      const w = await mountPage([{ ...deployRow, deployConfig: withSlot }])
      useApiMock.mockClear()
      useApiMock.mockResolvedValueOnce({})
      useApiMock.mockResolvedValueOnce([])
      await w.find('.q-toggle').trigger('click')
      await flushPromises()
      const put = useApiMock.mock.calls.find((c: any[]) => c[1]?.method === 'PUT')!
      expect(put[1].body).not.toHaveProperty('deployConfig')
      w.unmount()
    })

    it('같은 항목 키가 두 행이면 저장하지 않고 알린다', async () => {
      const twoKeys = {
        ...withSlot,
        databases: [{ ...withSlot.databases[0], target: { ...withSlot.databases[0].target, entries: { 'jdbc.url': 'u', 'jdbc.user': 'x' } } }],
      }
      const w = await mountPage([{ ...deployRow, deployConfig: twoKeys }])
      await openEditOf(w)
      const second = document.querySelectorAll('[data-test="deploy-entry-key"]')[1] as HTMLInputElement
      second.value = 'jdbc.url'
      second.dispatchEvent(new Event('input'))
      await flushPromises()
      const notify = vi.spyOn((w.findComponent(RepoCatalog).vm as any).$q, 'notify')
      useApiMock.mockClear()
      ;(document.querySelector('[data-test="form-submit"]') as HTMLElement).click()
      await flushPromises()
      expect(useApiMock.mock.calls.find((c: any[]) => c[1]?.method === 'PUT')).toBeUndefined()
      expect(notify).toHaveBeenCalledWith({ type: 'negative', message: "DB 자리 'main'에 같은 항목 키가 두 번 있습니다: jdbc.url" })
      w.unmount()
    })

    it('다른레포에서_복사', async () => {
      const other = { ...noteRow, id: 12, alias: '다른 레포', deployConfig: withSlot }
      const w = await mountPage([deployRow, other])
      await openEditOf(w)
      const sel = w.findAllComponents({ name: 'QSelect' }).find((c) => c.props('label') === '다른 레포에서 복사')
      expect(sel).toBeTruthy()
      await sel!.vm.$emit('update:modelValue', 12)
      await flushPromises()
      const body = await submitAndBody()
      expect(body.deployConfig).toEqual(withSlot)
      expect(body.deployConfig).not.toBe(other.deployConfig)
      w.unmount()
    })
  })
})
