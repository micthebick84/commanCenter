import { describe, it, expect } from 'vitest'
import { DIRECT_CHIP, cardBranch, isRecordOnly, landedText, workRecordLine, type WorkRecordView } from './workRecord'

const NOW = new Date('2026-12-28T12:00:00Z').getTime()
const AGO_3M = '2026-12-28T11:57:00.123456Z'
const SHA = '1a2b3c4d5e6f708192a3b4c5d6e7f8091a2b3c4d'

const view = (over: Partial<WorkRecordView> = {}): WorkRecordView => ({
  recordOnly: true, activity: 'WORKING', lastSignalAt: AGO_3M, pcs: ['사무실 PC'], branch: 'fix/login-text',
  commitSha: SHA, commitTitle: '문구 고침', stepsDone: 4, stepsTotal: 7, planWritten: true, designed: false,
  landed: false, landedBranch: null, mr: null, continuedFromTaskId: null, stagePinned: false, checkError: null,
  sessions: [], ...over,
})
const line = (over: Partial<WorkRecordView> = {}) => workRecordLine(view(over), NOW)

describe('workRecordLine — 직접 작업', () => {
  it('PC · 활동 · 진행 수 · 나이', () => {
    expect(line()).toBe('사무실 PC · 작업 중 · 7개 중 4개 · 3분 전')
  })
  it('활동 글은 셋이고, 모르면 뺀다', () => {
    expect(line({ activity: 'ASKING' })).toBe('사무실 PC · 답 기다리는 중 · 7개 중 4개 · 3분 전')
    expect(line({ activity: 'IDLE' })).toBe('사무실 PC · 쉬는 중 · 7개 중 4개 · 3분 전')
    expect(line({ activity: null })).toBe('사무실 PC · 7개 중 4개 · 3분 전')
  })
  it('진행 수가 없으면 계획 작성됨, 그것도 아니면 뺀다', () => {
    expect(line({ stepsDone: null, stepsTotal: null })).toBe('사무실 PC · 작업 중 · 계획 작성됨 · 3분 전')
    expect(line({ stepsDone: null, stepsTotal: null, planWritten: false })).toBe('사무실 PC · 작업 중 · 3분 전')
    expect(line({ stepsDone: 0, stepsTotal: 7 })).toContain('7개 중 0개')
  })
  it('올라갔지만 안 끝났으면 어느 브랜치에 반영됐는지 적는다', () => {
    expect(line({ landed: true, landedBranch: 'main' })).toBe('사무실 PC · 작업 중 · 7개 중 4개 · main 반영됨 · 3분 전')
  })
  it('PC가 둘 이상이면 첫 PC 외 N대, 없으면 뺀다', () => {
    expect(line({ pcs: ['사무실 PC', '집 PC'] })).toMatch(/^사무실 PC 외 1대 · /)
    expect(line({ pcs: ['사무실 PC', '집 PC', '노트북'] })).toMatch(/^사무실 PC 외 2대 · /)
    expect(line({ pcs: [] })).toBe('작업 중 · 7개 중 4개 · 3분 전')
  })
  it('마지막 신호가 없으면 나이를 뺀다', () => {
    expect(line({ lastSignalAt: null })).toBe('사무실 PC · 작업 중 · 7개 중 4개')
  })
})

describe('workRecordLine — 세션이 붙은 보통 작업', () => {
  const ordinary = { recordOnly: false, branch: null, commitSha: null, stepsDone: null, stepsTotal: null, planWritten: false }
  it('일하거나 답을 기다리는 중이면 직접 작업 중 · PC · 나이', () => {
    for (const activity of ['WORKING', 'ASKING'] as const) {
      expect(line({ ...ordinary, activity })).toBe('직접 작업 중 · 사무실 PC · 3분 전')
    }
  })
  it('쉬는 중이거나 활동이 null이면 직접 작업', () => {
    for (const activity of ['IDLE', null] as const) {
      expect(line({ ...ordinary, activity })).toBe('직접 작업 · 사무실 PC · 3분 전')
    }
  })
})

describe('landedText·isRecordOnly·cardBranch', () => {
  it('반영 브랜치와 커밋 앞 8자리', () => {
    expect(landedText(view({ landed: true, landedBranch: 'main' }))).toBe('main 반영 · 1a2b3c4d')
    expect(landedText(view({ landed: true, landedBranch: 'main', commitSha: null }))).toBe('main 반영')
    expect(landedText(view())).toBeNull()
  })
  it('recordOnly가 true일 때만 직접 작업이다', () => {
    expect(isRecordOnly({ workRecord: view() })).toBe(true)
    expect(isRecordOnly({ workRecord: view({ recordOnly: false }) })).toBe(false)
    expect(isRecordOnly({ workRecord: null })).toBe(false)
    expect(isRecordOnly({})).toBe(false)
  })
  it('브랜치 자리: 직접 작업만 작업 브랜치, 없으면 githubBranch', () => {
    expect(cardBranch({ githubBranch: 'main', workRecord: view() })).toBe('fix/login-text')
    expect(cardBranch({ githubBranch: 'main', workRecord: view({ branch: null }) })).toBe('main')
    expect(cardBranch({ githubBranch: 'main', workRecord: view({ recordOnly: false }) })).toBe('main')
    expect(cardBranch({ githubBranch: 'main' })).toBe('main')
  })
  it('칩 글', () => expect(DIRECT_CHIP).toBe('직접 작업'))
})
