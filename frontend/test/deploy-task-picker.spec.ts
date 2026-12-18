import { mount, flushPromises } from '@vue/test-utils'
import { describe, it, expect, vi, afterEach } from 'vitest'
import DeployTaskPicker from '../components/DeployTaskPicker.vue'
import { MAX_DEPLOY_SELECTION, deployTaskLabel, fetchDeployTasks, type DeployTaskItem } from '../composables/deployTasks'
import { useApiMock } from './mocks/nuxt'

const NOW = Date.parse('2026-12-18T12:00:00Z')
const item = (id: number, over: Partial<DeployTaskItem> = {}): DeployTaskItem => ({
  id,
  title: `작업${id}`,
  status: 'DEPLOYED',
  statusLabel: '배포완료',
  deployedAt: '2026-12-18T09:00:00Z',
  usable: true,
  ...over,
})

afterEach(() => vi.restoreAllMocks())

describe('deployTasks composable', () => {
  it('상한은 2', () => {
    expect(MAX_DEPLOY_SELECTION).toBe(2)
  })

  it('라벨은 번호·제목·상태 라벨·경과 시간(갱신 꼬리 없이)', () => {
    expect(deployTaskLabel(item(12, { title: '제목' }), NOW)).toBe('#12 제목 · 배포완료 · 3시간 전')
  })

  it('deployedAt이 없으면 시각을 붙이지 않는다', () => {
    expect(deployTaskLabel(item(12, { title: '제목', deployedAt: null }), NOW)).toBe('#12 제목 · 배포완료')
  })

  it('statusLabel이 없으면(옛 응답) 상태 이름을 쓴다', () => {
    expect(deployTaskLabel({ ...item(1), statusLabel: undefined as any, status: 'DEPLOYED' }, NOW)).toContain('DEPLOYED')
  })

  it('조회는 던지지 않는다 — 실패나 이상한 응답이면 꺼진 목록', async () => {
    useApiMock.mockImplementationOnce(() => Promise.reject(new Error('x')))
    expect(await fetchDeployTasks(3)).toEqual({ enabled: false, items: [] })
    useApiMock.mockImplementationOnce(() => Promise.resolve(null))
    expect(await fetchDeployTasks(3)).toEqual({ enabled: false, items: [] })
    useApiMock.mockImplementationOnce(() => Promise.resolve({ enabled: true, items: [item(1)] }))
    expect((await fetchDeployTasks(3)).items).toHaveLength(1)
    expect(useApiMock).toHaveBeenLastCalledWith('/api/questions/deploy-tasks?repoCatalogId=3')
  })
})

describe('DeployTaskPicker', () => {
  it('세 번째를 고르면 막고 안내한다', async () => {
    const w = mount(DeployTaskPicker, { props: { modelValue: [1, 2], items: [item(1), item(2), item(3)] } })
    await flushPromises()
    const create = vi.spyOn((w.vm as any).$q, 'notify')
    ;(w.vm as any).toggle(3)
    expect(w.emitted('update:modelValue')).toBeFalsy()
    expect(JSON.stringify(create.mock.calls)).toContain('배포 작업은 최대 2개까지 고를 수 있습니다')
    ;(w.vm as any).toggle(1)
    expect(w.emitted('update:modelValue')!.at(-1)![0]).toEqual([2])
    w.unmount()
  })

  it('고르면 모델에 담긴다', async () => {
    const w = mount(DeployTaskPicker, { props: { modelValue: [], items: [item(1), item(2)] } })
    ;(w.vm as any).toggle(2)
    expect(w.emitted('update:modelValue')!.at(-1)![0]).toEqual([2])
    expect(w.text()).toContain('#1 작업1 · 배포완료')
    w.unmount()
  })

  it('목록에 없는 이미 붙은 작업은 흐린 줄로 남아 뺄 수 있다', async () => {
    const w = mount(DeployTaskPicker, {
      props: { modelValue: [9], items: [item(1)], known: [item(9, { usable: false })] },
    })
    await flushPromises()
    const row = w.find('[data-test="deploy-unavailable-9"]')
    expect(row.exists()).toBe(true)
    expect(w.text()).toContain('지금은 볼 수 없음')
    ;(w.vm as any).toggle(9)
    expect(w.emitted('update:modelValue')!.at(-1)![0]).toEqual([])
    // 해제 뒤 다시 고를 수는 없다
    await w.setProps({ modelValue: [] })
    ;(w.vm as any).toggle(9)
    expect(w.emitted('update:modelValue')!.length).toBe(1)
    w.unmount()
  })

  it('사용할 수 없는 항목은 새로 고를 수 없다', async () => {
    const w = mount(DeployTaskPicker, { props: { modelValue: [], items: [item(5, { usable: false })] } })
    ;(w.vm as any).toggle(5)
    expect(w.emitted('update:modelValue')).toBeFalsy()
    w.unmount()
  })
})
