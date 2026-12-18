// 질문 세션에 붙이는 배포 작업 (스펙 2026-12-18 배포 작업 도구). 목록은 보는 사람이 쓸 수 있는 배포 작업만(최대 20개, 최신 배포 먼저).
// 상태는 서버가 준 한글 라벨(statusLabel)을 그대로 보여 준다 — 영문 상태 이름은 보이지 않는다.
import { formatAgo } from '~/composables/claudeUsage'

export const MAX_DEPLOY_SELECTION = 2

export interface DeployTaskItem {
  id: number
  title: string
  status: string
  statusLabel: string
  deployedAt: string | null
  usable: boolean
}

export interface DeployTaskList {
  enabled: boolean
  items: DeployTaskItem[]
}

/** 목록 조회는 던지지 않는다 — 실패하면 꺼진 목록으로 보고 질문은 그대로 보낼 수 있다. */
export async function fetchDeployTasks(repoCatalogId: number): Promise<DeployTaskList> {
  try {
    const r = await useApi<DeployTaskList>(`/api/questions/deploy-tasks?repoCatalogId=${repoCatalogId}`)
    return r && typeof r === 'object' && Array.isArray(r.items) ? r : { enabled: false, items: [] }
  } catch {
    return { enabled: false, items: [] }
  }
}

/** 대화 중 목록 — 이 세션의 요청자 기준(관리자가 남의 질문을 봐도 주인이 붙일 수 있는 것). 던지지 않는다. */
export async function fetchSessionDeployTasks(questionId: number): Promise<DeployTaskList> {
  try {
    const r = await useApi<DeployTaskList>(`/api/questions/${questionId}/deploy-tasks`)
    return r && typeof r === 'object' && Array.isArray(r.items) ? r : { enabled: false, items: [] }
  } catch {
    return { enabled: false, items: [] }
  }
}

/** '#12 제목 · 배포완료 · 3시간 전' — 배포 시각을 모르면 시각 조각은 뺀다. */
export function deployTaskLabel(t: DeployTaskItem, now = Date.now()): string {
  const parts = [`#${t.id} ${t.title}`, t.statusLabel || t.status]
  const ago = formatAgo(t.deployedAt, now).replace(/ 갱신$/, '')
  if (ago) parts.push(ago)
  return parts.join(' · ')
}
