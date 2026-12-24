import { describe, it, expect } from 'vitest'
import {
  closedListParams,
  costText,
  filterFromQuery,
  filterToQuery,
  hasCondition,
  isReversedRange,
  seoulDate,
  type ClosedFilter,
} from './closedTasks'

const empty: ClosedFilter = { repo: null, from: null, to: null, mine: false, page: 0 }

describe('closedTasks — 종료 작업 화면의 조건', () => {
  it('빈 주소는 조건 없음이고, 기본값은 주소에 싣지 않는다', () => {
    expect(filterFromQuery({})).toEqual(empty)
    expect(filterToQuery(empty)).toEqual({})
  })

  it('조건 ↔ 주소가 왕복한다 — 주소의 쪽은 1부터', () => {
    const f: ClosedFilter = { repo: '대시보드 A', from: '2026-12-01', to: '2026-12-24', mine: true, page: 2 }
    const q = filterToQuery(f)
    expect(q).toEqual({ repo: '대시보드 A', from: '2026-12-01', to: '2026-12-24', mine: '1', page: '3' })
    expect(filterFromQuery(q)).toEqual(f)
  })

  it('손으로 고친 이상한 값은 조건 없음으로 본다', () => {
    expect(filterFromQuery({ repo: '  ', from: '2026-02-30', to: 'abc', mine: 'yes', page: '-4' })).toEqual(empty)
    expect(filterFromQuery({ page: '1.5' }).page).toBe(0)
    expect(filterFromQuery({ repo: ['A', 'B'], from: ['2026-12-01'] })).toEqual({ ...empty, repo: 'A', from: '2026-12-01' })
  })

  it('API 파라미터 — 없는 조건은 undefined라 빠진다', () => {
    expect(closedListParams(empty)).toEqual({ repo: undefined, from: undefined, to: undefined, mine: 'false', page: 0, size: 20 })
    expect(closedListParams({ ...empty, repo: 'A', from: '2026-12-01', mine: true, page: 1 }))
      .toEqual({ repo: 'A', from: '2026-12-01', to: undefined, mine: 'true', page: 1, size: 20 })
  })

  it('거꾸로 된 날짜 구간만 잡는다 — 같은 날은 하루 조회', () => {
    expect(isReversedRange({ from: '2026-12-02', to: '2026-12-01' })).toBe(true)
    expect(isReversedRange({ from: '2026-12-01', to: '2026-12-01' })).toBe(false)
    expect(isReversedRange({ from: '2026-12-01', to: null })).toBe(false)
  })

  it('내 작업만은 조건 지우기 대상이 아니다', () => {
    expect(hasCondition(empty)).toBe(false)
    expect(hasCondition({ ...empty, to: '2026-12-01' })).toBe(true)
  })

  it('날짜는 서울 기준 — UTC로는 전날인 새벽 종료도 그날로 보인다', () => {
    expect(seoulDate('2026-12-23T15:30:00Z')).toBe('2026-12-24')
    expect(seoulDate('2026-12-23T14:59:59Z')).toBe('2026-12-23')
    expect(seoulDate(null)).toBe('')
    expect(seoulDate('x')).toBe('')
  })

  it('비용 자릿수', () => {
    expect(costText(null)).toBeNull()
    expect(costText(0)).toBeNull()
    expect(costText(0.0042)).toBe('$0.0042')
    expect(costText(12.345)).toBe('$12.35')
  })
})
