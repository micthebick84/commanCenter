// 종료 작업 화면(/closed)의 순수 로직 — 주소 쿼리 ↔ 조건, API 파라미터, 날짜 표시. 화면·API 호출은 없다.
// 조건은 주소에 둔다: 상세를 보고 뒤로 돌아오면 그대로 남고, 링크로 넘길 수도 있다.
import type { CloseView } from './taskClose'
import type { WorkRecordView } from './workRecord'

/** `GET /api/tasks/closed` 한 줄 (서버 ClosedTaskResponse). */
export interface ClosedTask {
  id: number
  title: string
  /** 화면에 보이는 레포 이름 — 별칭, 없으면 레포 경로. 레포 조건이 비교하는 값이다. */
  repo: string
  requesterId: string
  taskType: string | null
  createdAt: string
  closedAt: string
  prUrl: string | null
  prNumber: number | null
  totalCostUsd: number | null
  close: CloseView | null
  /** 직접 작업 묶음 — 직접 작업도 세션이 붙은 보통 작업도 아니면 null */
  workRecord?: WorkRecordView | null
}

export interface ClosedPage {
  content: ClosedTask[]
  totalElements: number
  totalPages: number
}

/** `GET /api/tasks/closed/repos` 한 줄. */
export interface ClosedRepo {
  name: string
  count: number
}

export interface ClosedFilter {
  repo: string | null
  /** 종료일 시작·끝(YYYY-MM-DD, 서울 날짜, 양끝 포함) */
  from: string | null
  to: string | null
  /** 관리자 전용 — 내 작업만 */
  mine: boolean
  /** 0부터 */
  page: number
}

export const CLOSED_PAGE_SIZE = 20

type Query = Record<string, unknown>

function first(v: unknown): string | null {
  const s = Array.isArray(v) ? v[0] : v
  return typeof s === 'string' && s.trim() !== '' ? s.trim() : null
}

/** 달력에 있는 YYYY-MM-DD만 받는다 — 손으로 고친 주소가 서버 400으로 이어지지 않게. */
function dateOrNull(v: unknown): string | null {
  const s = first(v)
  if (!s || !/^\d{4}-\d{2}-\d{2}$/.test(s)) return null
  const d = new Date(`${s}T00:00:00Z`)
  return !Number.isNaN(d.getTime()) && d.toISOString().slice(0, 10) === s ? s : null
}

/** 주소 쿼리 → 조건. 주소의 쪽 번호는 1부터다. */
export function filterFromQuery(q: Query): ClosedFilter {
  const page = Number(first(q.page))
  return {
    repo: first(q.repo),
    from: dateOrNull(q.from),
    to: dateOrNull(q.to),
    mine: first(q.mine) === '1',
    page: Number.isInteger(page) && page > 1 ? page - 1 : 0,
  }
}

/** 조건 → 주소 쿼리. 기본값은 싣지 않는다. */
export function filterToQuery(f: ClosedFilter): Record<string, string> {
  return {
    ...(f.repo ? { repo: f.repo } : {}),
    ...(f.from ? { from: f.from } : {}),
    ...(f.to ? { to: f.to } : {}),
    ...(f.mine ? { mine: '1' } : {}),
    ...(f.page > 0 ? { page: String(f.page + 1) } : {}),
  }
}

export function closedListParams(f: ClosedFilter) {
  return {
    repo: f.repo ?? undefined,
    from: f.from ?? undefined,
    to: f.to ?? undefined,
    mine: String(f.mine),
    page: f.page,
    size: CLOSED_PAGE_SIZE,
  }
}

/** 시작 날짜가 끝 날짜보다 늦은가 — 서버도 400으로 막지만 부르기 전에 알려 준다. */
export function isReversedRange(f: Pick<ClosedFilter, 'from' | 'to'>): boolean {
  return !!f.from && !!f.to && f.from > f.to
}

/** 레포·날짜 조건이 하나라도 걸려 있는가 — 빈 목록 문구와 "조건 지우기" 버튼용. */
export function hasCondition(f: Pick<ClosedFilter, 'repo' | 'from' | 'to'>): boolean {
  return !!(f.repo || f.from || f.to)
}

const SEOUL_DATE = new Intl.DateTimeFormat('sv-SE', { timeZone: 'Asia/Seoul' })

/** ISO 시각 → 서울 날짜(YYYY-MM-DD). 날짜 조건과 같은 기준이라 보이는 날짜로 찾으면 그 작업이 나온다. */
export function seoulDate(iso: string | null | undefined): string {
  if (!iso) return ''
  const d = new Date(iso)
  return Number.isNaN(d.getTime()) ? '' : SEOUL_DATE.format(d)
}

/** 비용 표시 — 작업 목록 배지와 같은 자릿수. 기록이 없거나 0이면 null. */
export function costText(v: number | null | undefined): string | null {
  if (v == null || v === 0) return null
  return '$' + (v < 0.01 ? v.toFixed(4) : v.toFixed(2))
}
