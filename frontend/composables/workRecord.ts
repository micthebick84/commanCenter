// 직접 작업 기록(설계 2026-12-26 §5.10)의 화면 규칙. 값은 서버 TaskResponse·ClosedTaskResponse의 workRecord다.
// ⚠️ taskStages.ts와 서로 가져다 쓴다 — 두 파일 모두 모듈 최상위에서 상대의 값을 쓰면 안 된다.
import { ageOf } from './taskStages'

export interface WorkRecordView {
  recordOnly: boolean
  activity: 'WORKING' | 'ASKING' | 'IDLE' | null
  lastSignalAt: string | null
  pcs: string[]
  branch: string | null
  commitSha: string | null
  commitTitle: string | null
  stepsDone: number | null
  stepsTotal: number | null
  planWritten: boolean
  designed: boolean
  landed: boolean
  landedBranch: string | null
  mr: { iid: number; url: string; state: 'OPEN' | 'MERGED' | 'CLOSED'; target: string } | null
  continuedFromTaskId: number | null
  stagePinned: boolean
  checkError: string | null
  sessions: { pcName: string; activity: WorkRecordView['activity']; lastSignalAt: string | null }[]
}

export interface HasWorkRecord {
  workRecord?: WorkRecordView | null
}

export const DIRECT_CHIP = '직접 작업'

export const ACTIVITY_LABEL = { WORKING: '작업 중', ASKING: '답 기다리는 중', IDLE: '쉬는 중' } as const

/** 직접 작업 카드인가. 보통 작업도 세션이 붙으면 workRecord가 있으므로, 숨기고 바꾸는 기준은 이 함수 하나다. */
export function isRecordOnly(task: HasWorkRecord): boolean {
  return task.workRecord?.recordOnly === true
}

/** 카드·시트의 브랜치 자리 — 직접 작업은 작업 브랜치를 보인다. */
export function cardBranch(task: HasWorkRecord & { githubBranch: string }): string {
  return (isRecordOnly(task) ? task.workRecord!.branch : null) ?? task.githubBranch
}

/** 카드 마지막 줄 — 누가 어디서 무엇을 하는지. 없는 조각은 뺀다. */
export function workRecordLine(v: WorkRecordView, now = Date.now()): string {
  const pc = v.pcs.length > 1 ? `${v.pcs[0]} 외 ${v.pcs.length - 1}대` : v.pcs[0]
  const age = v.lastSignalAt ? `${ageOf(v.lastSignalAt, now)} 전` : null
  const pieces = v.recordOnly
    ? [
        pc,
        v.activity && ACTIVITY_LABEL[v.activity],
        v.stepsDone != null && v.stepsTotal
          ? `${v.stepsTotal}개 중 ${v.stepsDone}개`
          : v.planWritten ? '계획 작성됨' : null,
        v.landed && v.landedBranch ? `${v.landedBranch} 반영됨` : null,
        age,
      ]
    : [v.activity === 'WORKING' || v.activity === 'ASKING' ? '직접 작업 중' : DIRECT_CHIP, pc, age]
  return pieces.filter(Boolean).join(' · ')
}

/** 'main 반영 · 1a2b3c4d' — 올라간 적이 없으면 null. */
export function landedText(v: WorkRecordView): string | null {
  if (!v.landed || !v.landedBranch) return null
  return [`${v.landedBranch} 반영`, v.commitSha?.slice(0, 8)].filter(Boolean).join(' · ')
}

/** 상세의 MR 조각 — 병합됐는데 카드가 안 끝났을 때 어느 브랜치로 들어갔는지 보이게 대상 브랜치를 붙인다. */
export function mrText(mr: NonNullable<WorkRecordView['mr']>): string {
  const state = { OPEN: '열림', MERGED: `병합됨 → ${mr.target}`, CLOSED: '닫힘' }[mr.state]
  return `!${mr.iid} ${state}`
}
