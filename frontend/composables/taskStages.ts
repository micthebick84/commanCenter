// 작업 목록 카드뷰(1b 여유형)의 단계·상태·전이 정의.
// 디자인 문서: Claude Design 프로젝트 '작업 목록 카드뷰 변환' → `작업 목록 카드뷰.dc.html` 의 1b.
//
// ⚠️ 원본 목업의 STAGES에는 인터뷰 구간 3개(인터뷰중/입력대기/플랜승인대기)와 취소됨이 빠져 있었다.
//    그대로 옮기면 해당 상태의 작업이 화면에서 조용히 사라진다(목록에서 증발 = 데이터 손실급 버그).
//    → 인터뷰 3종은 '분석' 단계에 편입, 취소됨은 terminal 단계로 분리했다.
//    STATUS_STAGE_COVERAGE 테스트가 이 불변식을 지킨다.

import { mrNoun } from './mergeRequestLabel'
import { isRecordOnly, landedText, type HasWorkRecord } from './workRecord'

export interface StageDef {
  key: string
  name: string
  color: string
  statuses: string[]
  emptyHint: string
  /** 파이프라인이 아닌 종료 상태 — 카드가 있을 때만 렌더한다 */
  terminal?: boolean
}

/** 단계 정의. statuses 순서가 카드뷰 안의 세부 그룹 순서가 된다. */
export const STAGES: StageDef[] = [
  {
    key: 'analysis',
    name: '분석',
    color: '#1565c0',
    statuses: [
      'AWAITING_APPROVAL',
      'INTERVIEWING',
      'INTERVIEW_INPUT',
      'INTERVIEW_REVIEW',
      'PENDING',
      'IN_PROGRESS',
      'COMPLETED',
      'FAILED',
    ],
    emptyHint: '작업 등록 시 이 단계에서 시작합니다',
  },
  {
    key: 'design',
    name: '디자인',
    color: '#4527a0',
    statuses: ['DESIGN_PENDING', 'DESIGNING', 'DESIGN_REVIEW', 'DESIGN_FAILED'],
    emptyHint: '디자인 요청 작업만 이 단계를 거칩니다',
  },
  {
    key: 'impl',
    name: '구현',
    color: '#00695c',
    statuses: ['APPROVED', 'IMPLEMENTING', 'PR_CREATED', 'IMPLEMENTATION_FAILED'],
    emptyHint: '플랜 확정 또는 디자인 승인 후 진입합니다',
  },
  {
    key: 'deploy',
    name: '배포',
    color: '#d84315',
    statuses: [
      'DEPLOY_PENDING',
      'DEPLOYING',
      'DEPLOYED',
      'FIX_REVIEW',
      'DEPLOY_FAILED',
      'DEPLOY_LOST',
      'UNDEPLOY_PENDING',
      'UNDEPLOYING',
    ],
    emptyHint: 'PR생성 작업을 배포하면 진입합니다',
  },
  {
    key: 'close',
    name: '종료',
    color: '#37474f',
    statuses: ['CLOSE_REVIEW', 'CLOSE_PENDING', 'CLOSING', 'CLOSE_FAILED'],
    emptyHint: '배포 결과를 확인하고 종료를 요청하면 진입합니다',
  },
  {
    key: 'closed',
    name: '취소',
    color: '#757575',
    statuses: ['CANCELLED'],
    emptyHint: '',
    terminal: true,
  },
  {
    key: 'done',
    name: '작업종료',
    color: '#2e7d32',
    statuses: ['CLOSED'],
    emptyHint: '',
    terminal: true,
  },
]

/** 상태 → [배경, 글자색]. main.css 의 .status-* 토큰과 같은 계열. */
export const CHIP: Record<string, [string, string]> = {
  AWAITING_APPROVAL: ['#e3f2fd', '#1565c0'],
  // 인터뷰 구간: 초록 = 관리자 승인 대기, 앰버 = 사람 입력 대기
  INTERVIEWING: ['#e1f5fe', '#01579b'],
  INTERVIEW_INPUT: ['#fff8e1', '#bf360c'],
  INTERVIEW_REVIEW: ['#e8f5e9', '#2e7d32'],
  PENDING: ['#e3f2fd', '#1565c0'],
  IN_PROGRESS: ['#fff8e1', '#bf360c'],
  COMPLETED: ['#e8f5e9', '#2e7d32'],
  FAILED: ['#ffebee', '#c62828'],
  DESIGN_PENDING: ['#ede7f6', '#5e35b1'],
  DESIGNING: ['#fff8e1', '#bf360c'],
  DESIGN_REVIEW: ['#e8f5e9', '#2e7d32'],
  DESIGN_FAILED: ['#fce4ec', '#ad1457'],
  APPROVED: ['#ede7f6', '#4527a0'],
  IMPLEMENTING: ['#e1f5fe', '#01579b'],
  PR_CREATED: ['#e0f2f1', '#00695c'],
  IMPLEMENTATION_FAILED: ['#fce4ec', '#ad1457'],
  DEPLOY_PENDING: ['#ede7f6', '#5e35b1'],
  DEPLOYING: ['#fff3e0', '#bf360c'],
  DEPLOYED: ['#e0f2f1', '#00695c'],
  // 수정 요청 승인 대기(스펙 2026-11-03 §6) — 관리자 승인 대기는 초록(인터뷰·종료 구간과 같은 규칙)
  FIX_REVIEW: ['#e8f5e9', '#2e7d32'],
  DEPLOY_FAILED: ['#fce4ec', '#ad1457'],
  DEPLOY_LOST: ['#fbe9e7', '#bf360c'],
  UNDEPLOY_PENDING: ['#fbe9e7', '#bf360c'],
  UNDEPLOYING: ['#fff3e0', '#bf360c'],
  CLOSE_REVIEW: ['#e8f5e9', '#2e7d32'],
  CLOSE_PENDING: ['#eceff1', '#37474f'],
  CLOSING: ['#fff3e0', '#bf360c'],
  CLOSED: ['#e8f5e9', '#1b5e20'],
  CLOSE_FAILED: ['#fce4ec', '#ad1457'],
  CANCELLED: ['#f5f5f5', '#616161'],
}

/**
 * 드래그로 허용되는 전이. 전부 ROLE_ADMIN 엔드포인트이므로 관리자에게만 드래그를 연다.
 *
 * 여기 없는 전이는 다이얼로그가 필요해서 뺐다:
 *   승인대기 → 인터뷰 시작   (모델/effort/MCP 선택 필요 → 작업 상세의 ApproveDialog)
 *   플랜승인대기 → 구현대기  (디자인 구간 포함 여부 선택 필요 → 인터뷰 패널의 '구현 진행')
 */
export interface MoveDef {
  /** 낙관적 드롭 타깃 판정용 상태 */
  to: string
  /** POST 할 경로 접미사 */
  path: string
  label: string
  /** 되돌리기 비싼 동작(배포 계열)은 확인 후 실행 */
  confirm: boolean
}

export const MOVES: Record<string, MoveDef> = {
  COMPLETED: { to: 'APPROVED', path: 'approve', label: '승인 — 구현 큐 진입', confirm: false },
  DESIGN_REVIEW: { to: 'APPROVED', path: 'design/approve', label: '디자인 승인', confirm: false },
  PR_CREATED: { to: 'DEPLOY_PENDING', path: 'deploy', label: '배포', confirm: true },
  DEPLOYED: { to: 'UNDEPLOY_PENDING', path: 'undeploy', label: '배포 중지', confirm: true },
  DEPLOY_FAILED: { to: 'DEPLOY_PENDING', path: 'redeploy', label: '재배포', confirm: true },
  DEPLOY_LOST: { to: 'DEPLOY_PENDING', path: 'redeploy', label: '재배포', confirm: true },
  CLOSE_REVIEW: { to: 'CLOSE_PENDING', path: 'close/approve', label: '종료 승인 — 병합·배포 중지·정리', confirm: true },
  CLOSE_FAILED: { to: 'CLOSE_PENDING', path: 'close/retry', label: '종료 재시도', confirm: true },
}

/** 디자인 구간을 요청한 작업의 분석완료 승인은 구현대기가 아니라 디자인대기로 간다. */
export function moveFor(task: { status: string; designRequested?: boolean } & HasWorkRecord): MoveDef | null {
  if (isRecordOnly(task)) return null // 직접 작업은 워커가 가져가지 않는다 — 승인·배포 동작이 없다
  const m = MOVES[task.status]
  if (!m) return null
  if (task.status === 'COMPLETED' && task.designRequested) {
    return { ...m, to: 'DESIGN_PENDING', label: '승인 — 디자인 큐 진입' }
  }
  return m
}

export function ageHours(iso: string, now = Date.now()): number {
  return (now - new Date(iso).getTime()) / 3600000
}

export function ageOf(iso: string, now = Date.now()): string {
  const h = ageHours(iso, now)
  if (h < 1) return `${Math.max(1, Math.round(h * 60))}분`
  if (h < 24) return `${Math.round(h)}시간`
  return `${Math.round(h / 24)}일`
}

/** 등록 후 경과를 60일 만점으로 환산한 막대 길이(%). */
export function agePct(iso: string, now = Date.now()): number {
  return Math.min(100, Math.round((ageHours(iso, now) / (60 * 24)) * 100))
}

export function ageColor(iso: string, now = Date.now()): string {
  const h = ageHours(iso, now)
  if (h > 24 * 30) return '#c62828'
  if (h > 24 * 7) return '#ef6c00' // 막대 채움 색(글자 아님) — 7일·30일 구분을 위해 주황 유지
  return '#43a047'
}

export interface StageCardTask extends HasWorkRecord {
  id: number
  status: string
  statusLabel: string
  createdAt: string
  designRequested?: boolean
}

export interface StageCard<T extends StageCardTask> {
  task: T
  bg: string
  fg: string
  age: string
  agePct: number
  ageColor: string
  /** 카드 안의 파이프라인 단계 미니 진행바 (취소 단계는 제외) */
  steps: { label: string; bg: string; fg: string; weight: string }[]
  move: MoveDef | null
}

export interface StageView<T extends StageCardTask> {
  key: string
  name: string
  color: string
  count: number
  oldest: string
  summary: string
  pipeline: { bg: string }[]
  bottleneck: boolean
  isEmpty: boolean
  emptyHint: string
  terminal: boolean
  groups: { status: string; label: string; count: number; bg: string; fg: string; cards: StageCard<T>[] }[]
}

export interface BuildOptions {
  /** 드래그 가능 여부 — 전이 엔드포인트가 전부 관리자 전용 */
  isAdmin?: boolean
  /** 비어 있는 파이프라인 단계도 표시 */
  showEmptyStages?: boolean
  now?: number
}

/** 작업 목록을 단계 → 세부상태 그룹 → 카드로 접는다. */
export function buildStages<T extends StageCardTask>(
  tasks: T[],
  opts: BuildOptions = {},
): StageView<T>[] {
  const now = opts.now ?? Date.now()
  const showEmpty = opts.showEmptyStages ?? true
  const pipelineStages = STAGES.filter((s) => !s.terminal)

  const counts: Record<string, number> = {}
  tasks.forEach((t) => {
    counts[t.status] = (counts[t.status] ?? 0) + 1
  })
  const stageTotal = (s: StageDef) => s.statuses.reduce((n, st) => n + (counts[st] ?? 0), 0)
  const maxCount = Math.max(0, ...pipelineStages.map(stageTotal))

  return STAGES.filter((s) => {
    if (s.terminal) return stageTotal(s) > 0 // 종료 단계는 있을 때만
    return showEmpty || stageTotal(s) > 0
  }).map((s) => {
    const inStage = tasks
      .filter((t) => s.statuses.includes(t.status))
      .sort((a, b) => ageHours(b.createdAt, now) - ageHours(a.createdAt, now)) // 오래된 순

    const toCard = (t: T): StageCard<T> => {
      const chip = CHIP[t.status] ?? ['#f5f5f5', '#616161']
      // 작업종료는 파이프라인 밖이지만 전 단계를 완료로 채운다(stageSteps와 같은 규칙). 취소됨은 -1 그대로(전부 회색).
      const stageIdx = t.status === 'CLOSED'
        ? pipelineStages.length
        : pipelineStages.findIndex((x) => x.statuses.includes(t.status))
      // 직접 작업은 지나간 순서가 아니라 실제로 거친 단계만 완료로 칠한다(stageSteps와 같은 판정, 건너뜀은 회색)
      const direct = isRecordOnly(t) ? stageSteps(t) : null
      return {
        task: t,
        bg: chip[0],
        fg: chip[1],
        age: ageOf(t.createdAt, now),
        agePct: agePct(t.createdAt, now),
        ageColor: ageColor(t.createdAt, now),
        steps: pipelineStages.map((x, i) => {
          const state = direct ? direct[i].state : i < stageIdx ? 'done' : i === stageIdx ? 'current' : 'future'
          const current = state === 'current'
          return {
            label: x.name,
            bg: state === 'done' ? '#a5d6a7' : current ? x.color : '#eeeeee',
            fg: current ? x.color : '#757575',
            weight: current ? '700' : '400',
          }
        }),
        move: opts.isAdmin ? moveFor(t) : null,
      }
    }

    const groups = s.statuses
      .filter((st) => inStage.some((t) => t.status === st))
      .map((st) => {
        const chip = CHIP[st] ?? ['#f5f5f5', '#616161']
        const cards = inStage.filter((t) => t.status === st).map(toCard)
        return {
          status: st,
          label: cards[0]?.task.statusLabel ?? st,
          count: cards.length,
          bg: chip[0],
          fg: chip[1],
          cards,
        }
      })

    const count = inStage.length
    const oldest = count
      ? ageOf(
          inStage.reduce((a, b) => (ageHours(a.createdAt, now) > ageHours(b.createdAt, now) ? a : b))
            .createdAt,
          now,
        )
      : '—'

    return {
      key: s.key,
      name: s.name,
      color: s.color,
      count,
      oldest,
      summary: groups.length
        ? groups.map((g) => `${g.label} ${g.count}`).join(' · ')
        : '진행 중인 작업 없음',
      pipeline: pipelineStages.map((x) => ({ bg: x.key === s.key ? s.color : '#e0e0e0' })),
      bottleneck: !s.terminal && count >= 4 && count === maxCount,
      isEmpty: count === 0,
      emptyHint: s.emptyHint,
      terminal: !!s.terminal,
      groups,
    }
  })
}

/** 드롭 대상 단계가 이 전이를 받을 수 있는가. */
export function stageAccepts(stageKey: string, move: MoveDef | null): boolean {
  if (!move) return false
  const s = STAGES.find((x) => x.key === stageKey)
  return !!s && s.statuses.includes(move.to)
}

// ── 모바일 리스트 (스펙 2026-09-06 §4.1) ─────────────────────────────────

export type AttentionGroup = 'attention' | 'active' | 'done' | 'closed'

export const ATTENTION_GROUPS: { key: AttentionGroup; label: string; color: string }[] = [
  { key: 'attention', label: '확인 필요', color: '#bf360c' },
  { key: 'active', label: '진행 중', color: '#1565c0' },
  { key: 'done', label: '완료', color: '#00695c' },
  { key: 'closed', label: '취소됨', color: '#757575' },
]

/** 서버 softDelete 가드와 동일 집합 — 배포 이력이 활성이거나 종료가 진행 중이면 먼저 정리 후 삭제 */
export const DEPLOY_ACTIVE_STATUSES = [
  'DEPLOYED', 'DEPLOY_LOST', 'DEPLOY_PENDING', 'DEPLOYING', 'UNDEPLOY_PENDING', 'UNDEPLOYING',
  'CLOSE_REVIEW', 'CLOSE_PENDING', 'CLOSING', 'CLOSE_FAILED',
  // 수정 요청 승인 대기 — 이전에 배포된 컨테이너가 아직 떠 있다(열린 수정 회차 중 구현중·구현실패 등은 서버가 따로 막고 409 메시지를 준다)
  'FIX_REVIEW',
]

export function cancelable(task: { status: string }): boolean {
  return ['PENDING', 'AWAITING_APPROVAL'].includes(task.status)
}

const FAILED_STATUSES = ['FAILED', 'IMPLEMENTATION_FAILED', 'DESIGN_FAILED', 'DEPLOY_FAILED', 'DEPLOY_LOST', 'CLOSE_FAILED']
/** 사람 입력을 기다리는 상태 — 요청자에게도 "확인 필요"로 보인다 */
const HUMAN_INPUT_STATUSES = ['INTERVIEW_INPUT', 'INTERVIEW_REVIEW']
/** 관리자 판단을 기다리는 상태 — 관리자에게만 "확인 필요" */
const ADMIN_GATE_STATUSES = ['AWAITING_APPROVAL', 'COMPLETED', 'DESIGN_REVIEW', 'CLOSE_REVIEW', 'FIX_REVIEW']
const DONE_STATUSES = ['PR_CREATED', 'DEPLOYED', 'CLOSED']

/**
 * DB 작업(스펙 2026-11-03 §6.9)은 PR생성에서 배포 없이 종료를 요청한다. 다음 할 일·상세 보조 배포 버튼·모바일 시트가 같은 판정을 쓴다.
 * attentionGroup은 이 판정을 쓰지 않는다 — 소유자 인자가 없고 전역 하단 배지 수에도 쓰여서, 'attention'으로 두면 관계없는 사용자의 배지까지 늘어난다.
 * 같은 "확인 완료 — 종료 요청"을 기다리는 배포완료가 이미 DONE_STATUSES라 PR생성의 DB 작업도 그와 같이 'done'으로 둔다.
 */
export function isDbWorkPrCreated(task: { status: string; taskType?: string | null }): boolean {
  return task.status === 'PR_CREATED' && task.taskType === 'DB_WORK'
}

/** DB 작업 PR생성의 종료 요청 확인 문구 — 띄운 앱이 없으니 배포 결과가 아니라 개발 DB 반영 결과를 묻는다. */
export const DB_WORK_CLOSE_REQUEST_CONFIRM =
  '개발 DB 반영 결과를 확인했나요? 승인되면 PR을 병합하고 노트 작성·브랜치 정리를 진행합니다.'

export function attentionGroup(task: { status: string } & HasWorkRecord, isAdmin: boolean): AttentionGroup {
  const s = task.status
  if (s === 'PR_CREATED' && isRecordOnly(task)) return 'active' // MR이 들어갈 때까지 하는 중인 일이다
  if (s === 'CANCELLED') return 'closed'
  if (FAILED_STATUSES.includes(s) || HUMAN_INPUT_STATUSES.includes(s)) return 'attention'
  if (isAdmin && ADMIN_GATE_STATUSES.includes(s)) return 'attention'
  if (DONE_STATUSES.includes(s)) return 'done'
  return 'active'
}

export interface MobileGroup<T> {
  key: AttentionGroup
  label: string
  color: string
  items: T[]
}

/** 확인 필요 → 진행 중 → 완료 → 취소됨. 그룹 안은 updatedAt 내림차순. 빈 그룹은 제외. */
export function sortForMobile<T extends { status: string; updatedAt: string } & HasWorkRecord>(
  tasks: T[],
  isAdmin: boolean,
): MobileGroup<T>[] {
  return ATTENTION_GROUPS.map((g) => ({
    ...g,
    items: tasks
      .filter((t) => attentionGroup(t, isAdmin) === g.key)
      .sort((a, b) => new Date(b.updatedAt).getTime() - new Date(a.updatedAt).getTime()),
  })).filter((g) => g.items.length > 0)
}

// ── 스테퍼 (스펙 §4.2) ──────────────────────────────────────────────────

export type StepState = 'done' | 'current' | 'future' | 'skipped' | 'failed'
/** 화면 읽기 프로그램용 단계 상태 글자 — 단계 색만으로 상태를 알리지 않게(2026-11-11 검토). 앞 공백은 라벨과 붙지 않게 한다. */
export const STEP_STATE_LABEL: Record<StepState, string> = {
  done: ' 완료',
  current: ' 진행 중',
  future: ' 대기',
  skipped: ' 건너뜀',
  failed: ' 실패',
}
export interface StageStep {
  key: string
  label: string
  color: string
  state: StepState
}

const DESIGN_STATUSES = STAGES.find((s) => s.key === 'design')!.statuses

/**
 * 파이프라인 단계의 표시 상태. 디자인 미요청 작업은 디자인 단계를 skipped로 표시한다.
 *
 * ⚠️ 두 skipped 오버라이드는 `idx >= 0`(작업이 파이프라인 안에 있을 때)에만 적용한다.
 *    취소됨처럼 파이프라인 밖(terminal) 상태는 idx=-1이 되는데, 여기서도 오버라이드가 돌면
 *    승인/디자인 요청 여부와 무관하게 디자인 세그먼트가 무조건 skipped로 보인다(스펙 위반 —
 *    취소됨은 전 단계 future). idx>=0 가드로 파이프라인 밖 상태는 그대로 future 유지.
 *    작업종료(CLOSED)는 예외 — 전 단계를 done으로 채운다(디자인 skipped 규칙도 적용하지 않는다).
 */
export function stageSteps(task: {
  status: string
  designRequested?: boolean
  taskType?: string | null
  /** 배포한 적 없으면 null(서버 TaskResponse — deployUrl·deployLog가 없고 배포 진행 상태도 아님). 키가 없어도 "없음"이다. */
  deployment?: unknown
} & HasWorkRecord): StageStep[] {
  const pipeline = STAGES.filter((s) => !s.terminal)
  const closed = task.status === 'CLOSED'
  const idx = closed ? pipeline.length : pipeline.findIndex((s) => s.statuses.includes(task.status))
  const failed = FAILED_STATUSES.includes(task.status)
  const inDesign = DESIGN_STATUSES.includes(task.status)
  return pipeline.map((s, i) => {
    let state: StepState = 'future'
    // 직접 작업(설계 2026-12-26 §5.10): 배포는 늘 건너뜀, 디자인은 거친 적이 있을 때만 완료
    if (isRecordOnly(task) && (closed || idx >= 0)) {
      if (s.key === 'deploy') state = 'skipped'
      else if (s.key === 'design') state = inDesign ? 'current' : task.workRecord!.designed ? 'done' : 'skipped'
      else if (i < idx) state = 'done'
      else if (i === idx) state = 'current'
      return { key: s.key, label: s.name, color: s.color, state }
    }
    if (closed) state = 'done'
    else if (idx >= 0) {
      if (i < idx) state = 'done'
      else if (i === idx) state = failed ? 'failed' : 'current'
      if (s.key === 'design' && !task.designRequested && !inDesign && state !== 'done') state = 'skipped'
      if (s.key === 'design' && !task.designRequested && state === 'done') state = 'skipped'
    }
    // DB 작업은 PR생성에서 바로 종료를 요청할 수 있다(스펙 2026-11-03 §6.9) — 배포를 거치지 않고 지나간 배포 단계는 건너뜀으로 그린다.
    // "배포 안 함"은 deployment == null로 근사한다(서버의 deployUrl·deployedAt 둘 다 없음과 거의 같다, TaskResponse.hasDeploy).
    // 작업종료(CLOSED)에도 적용한다 — 디자인 skipped 규칙과 달리 배포 없이 끝난 DB 작업의 끝 모습이다.
    if (s.key === 'deploy' && state === 'done' && task.taskType === 'DB_WORK' && !task.deployment) state = 'skipped'
    return { key: s.key, label: s.name, color: s.color, state }
  })
}

// ── 다음 할 일 (스펙 §4.2 표) ───────────────────────────────────────────

export type NextActionKind =
  | 'approve-interview' | 'open-interview' | 'approve-impl' | 'review-design'
  | 'deploy' | 'redeploy' | 'open-pr' | 'open-url' | 'retry'
  | 'request-close' | 'withdraw-close' | 'approve-close' | 'retry-close' | 'retry-implementation'
  | 'approve-fix' | 'withdraw-fix'

export interface NextAction {
  text: string
  primary?: { label: string; icon: string; kind: NextActionKind }
}

const RUNNING_TEXT = '진행 중 — 완료되면 상태가 바뀝니다'

export function nextAction(
  task: {
    status: string
    implementation?: { prUrl: string | null } | null
    deployment?: { deployUrl: string | null } | null
    taskType?: string | null
    fix?: { activeRound: number | null; activeKind?: string | null } | null
    close?: { keepBranch?: boolean } | null
  } & HasWorkRecord,
  isAdmin: boolean,
  isOwner = false,
): NextAction | null {
  const s = task.status
  // 직접 작업은 할 단추가 없다. null을 주면 모바일 아래 막대와 ⋮까지 사라지므로 글은 늘 준다.
  if (isRecordOnly(task)) {
    if (s !== 'CLOSED') return { text: 'PC에서 진행 중입니다 — 기준 브랜치에 들어가면 저절로 끝납니다' }
    const v = task.workRecord!
    const how = v.mr?.state === 'MERGED' ? `!${v.mr.iid} 병합` : (landedText(v) ?? '사람이 끝냄')
    return { text: `작업 종료 — ${how}` }
  }
  // 기준 브랜치 반영 회차 — 구현대기·구현중이어도 사용자에게는 "반영 중"이다 (상태 칩 문구는 그대로)
  if ((s === 'APPROVED' || s === 'IMPLEMENTING') && task.fix?.activeRound != null && task.fix.activeKind === 'BASE_SYNC') {
    return { text: '기준 브랜치 반영 중 — 끝나면 자동으로 다시 배포됩니다' }
  }
  switch (s) {
    case 'CANCELLED':
      return null
    case 'AWAITING_APPROVAL':
      return isAdmin
        ? { text: '승인 대기 — 승인하면 인터뷰가 시작됩니다', primary: { label: '승인 — 인터뷰 시작', icon: 'forum', kind: 'approve-interview' } }
        : { text: '관리자 승인을 기다리는 중입니다' }
    case 'INTERVIEWING':
      return { text: '인터뷰 진행 중', primary: { label: '대화 열기', icon: 'forum', kind: 'open-interview' } }
    case 'INTERVIEW_INPUT':
      return isAdmin
        ? { text: '답변 대기 — 인터뷰 질문에 답해 주세요', primary: { label: '답변하기', icon: 'reply', kind: 'open-interview' } }
        : { text: '관리자 답변을 기다리는 중입니다' }
    case 'INTERVIEW_REVIEW':
      return isAdmin
        ? { text: '플랜 검토 — 확인 후 구현을 진행하세요', primary: { label: '플랜 확인', icon: 'fact_check', kind: 'open-interview' } }
        : { text: '플랜 검토 중입니다' }
    case 'COMPLETED':
      return isAdmin
        ? { text: '분석 완료 — 구현 승인 대기', primary: { label: '구현 승인', icon: 'rocket_launch', kind: 'approve-impl' } }
        : { text: '분석 완료 — 관리자 승인을 기다리는 중입니다' }
    case 'DESIGN_REVIEW':
      return isAdmin
        ? { text: '디자인 검토 — 승인 또는 피드백', primary: { label: '디자인 검토', icon: 'palette', kind: 'review-design' } }
        : { text: '디자인 검토 중입니다' }
    case 'PR_CREATED': {
      const noun = mrNoun(task.implementation?.prUrl)
      // DB 작업(스펙 2026-11-03 §6.9): 배포 없이 종료할 수 있다 — 관리자·등록자의 주 행동은 종료 요청이고, 관리자의 배포는 상세의 보조 버튼·시트 항목으로 남는다
      if (isDbWorkPrCreated(task) && (isAdmin || isOwner)) {
        return { text: 'DB 작업 — 개발 DB 반영을 확인했으면 종료를 요청하세요', primary: { label: '확인 완료 — 종료 요청', icon: 'task_alt', kind: 'request-close' } }
      }
      if (isAdmin) return { text: `${noun} 생성됨 — 배포할 수 있습니다`, primary: { label: '배포', icon: 'rocket_launch', kind: 'deploy' } }
      return task.implementation?.prUrl
        ? { text: `${noun} 생성됨`, primary: { label: `${noun} 열기`, icon: 'open_in_new', kind: 'open-pr' } }
        : { text: `${noun} 생성됨` }
    }
    case 'DEPLOYED':
      if (isAdmin || isOwner) {
        return { text: '배포 완료 — 결과를 확인했으면 종료를 요청하세요', primary: { label: '확인 완료 — 종료 요청', icon: 'task_alt', kind: 'request-close' } }
      }
      return task.deployment?.deployUrl
        ? { text: '배포 완료', primary: { label: '접속 URL 열기', icon: 'open_in_new', kind: 'open-url' } }
        : { text: '배포 완료' }
    case 'CLOSE_REVIEW':
      if (isAdmin) return { text: '종료 요청됨 — 승인하면 PR 병합·배포 중지·노트 작성·브랜치 삭제를 진행합니다', primary: { label: '종료 승인', icon: 'task_alt', kind: 'approve-close' } }
      if (isOwner) return { text: '종료 요청됨 — 관리자 승인을 기다리는 중입니다', primary: { label: '요청 철회', icon: 'undo', kind: 'withdraw-close' } }
      return { text: '종료 승인을 기다리는 중입니다' }
    case 'FIX_REVIEW':
      // 관리자는 구현 방식을 골라 승인(반려는 보조 버튼), 등록자는 승인 전에 철회할 수 있다 (스펙 2026-11-03 §6.2)
      if (isAdmin) return { text: '수정 요청됨 — 승인하면 같은 브랜치에서 이어 고친 뒤 자동으로 다시 배포합니다', primary: { label: '수정 승인', icon: 'build', kind: 'approve-fix' } }
      if (isOwner) return { text: '수정 요청됨 — 관리자 승인을 기다리는 중입니다', primary: { label: '수정 요청 철회', icon: 'undo', kind: 'withdraw-fix' } }
      return { text: '수정 요청 승인을 기다리는 중입니다' }
    case 'CLOSE_FAILED':
      return isAdmin
        ? { text: `종료 실패 — 사유를 확인하고 재시도하세요(끝난 단계는 건너뜁니다).${task.close?.keepBranch === true ? '' : ' 충돌이면 \'기준 브랜치 반영\'을 쓰세요'}`, primary: { label: '종료 재시도', icon: 'refresh', kind: 'retry-close' } }
        : { text: '종료 실패 — 관리자 확인이 필요합니다' }
    case 'CLOSED':
      return { text: task.close?.keepBranch === true ? '작업 종료 — 병합하지 않고 종료했습니다(작업 브랜치·PR 유지)' : '작업 종료 — PR이 병합되고 정리가 끝났습니다' }
    case 'FAILED':
    case 'DESIGN_FAILED':
      return { text: '실패 — 사유 확인 후 재시도', primary: { label: '재시도', icon: 'refresh', kind: 'retry' } }
    case 'IMPLEMENTATION_FAILED':
      // 관리자는 방식을 다시 골라 처음부터 재시도 (스펙 2026-10-15 §5.5)
      return isAdmin
        ? { text: '구현 실패 — 사유와 보존된 브랜치를 확인하고 재시도하세요', primary: { label: '구현 재시도', icon: 'refresh', kind: 'retry-implementation' } }
        : { text: '구현 실패 — 관리자 확인이 필요합니다' }
    case 'DEPLOY_LOST':
      if (!isAdmin && isOwner) {
        return { text: '배포 컨테이너 중단 — 결과 확인이 끝났다면 종료를 요청할 수 있습니다', primary: { label: '확인 완료 — 종료 요청', icon: 'task_alt', kind: 'request-close' } }
      }
      return isAdmin
        ? { text: '배포 컨테이너 중단 — 재배포 필요', primary: { label: '재배포', icon: 'refresh', kind: 'redeploy' } }
        : { text: '배포 실패 — 관리자 확인이 필요합니다' }
    case 'DEPLOY_FAILED':
      return isAdmin
        ? { text: '배포 실패 — 사유 확인 후 재배포', primary: { label: '재배포', icon: 'refresh', kind: 'redeploy' } }
        : { text: '배포 실패 — 관리자 확인이 필요합니다' }
    default:
      return { text: RUNNING_TEXT }
  }
}
