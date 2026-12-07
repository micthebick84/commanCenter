<script setup lang="ts">
import { failMsg } from '~/composables/failMessage'
import { useQuasar } from 'quasar'
import { confirmDialog } from '~/composables/confirmDialog'
import { chooseCloseMode, closeApproveBody } from '~/composables/closeApprove'
import TaskListMobile from '~/components/tasks/TaskListMobile.vue'
import type { CardTask } from '~/components/tasks/TaskCardCompact.vue'
import { buildStages, stageAccepts, cancelable, DB_WORK_CLOSE_REQUEST_CONFIRM, DEPLOY_ACTIVE_STATUSES, type MoveDef, type StageCard } from '~/composables/taskStages'
import { mrRef } from '~/composables/mergeRequestLabel'
import { elapsedLabel } from '~/composables/implementationMode'
import { useNowTick } from '~/composables/useNowTick'
import { MAX_FILES, MAX_FILE_MB, MAX_TOTAL_MB, validateFiles } from '~/composables/attachmentLimits'
import { useHydrationSafeAuth } from '~/composables/useHydrationSafeAuth'
import { useFullscreenDialog } from '~/composables/dialogLayout'
import DeployEnvDialog from '~/components/tasks/DeployEnvDialog.vue'
import UsageCostChip from '~/components/tasks/UsageCostChip.vue'
import type { EnvVar } from '~/composables/deployEnvForm'
import RefRepoChips from '~/components/RefRepoChips.vue'
import RefRepoAddForm from '~/components/RefRepoAddForm.vue'
import { toInputs, useRefDraft, type RefRepoView } from '~/composables/refRepos'
import { taskPrefillFromQuestion, type QuestionDetail } from '~/composables/questions'
import { taskPrefillFromRequest, type RequestDetail } from '~/composables/requestBoard'
import { taskPrefillFromTask, type FollowUpSource } from '~/composables/taskFix'
import { TASK_TYPES, TASK_TYPE_FILTERS, taskTypeLabel } from '~/composables/taskType'
import { fetchDeferredWarning } from '~/composables/taskDbChanges'
import { patchButtonState, startPatchDownload, isKeepBranchClose, KEEP_BRANCH_CHIP, type CloseView } from '~/composables/taskClose'
import { useOneTimeDownload, downloadErrorMessage } from '~/composables/useOneTimeDownload'

definePageMeta({ layout: 'default' })

interface ImplementationView {
  prUrl: string | null
  prNumber: number | null
  headBranch: string | null
  headSha: string | null
}

interface TaskResponse {
  id: number
  githubRepo: string
  repoAlias: string | null
  githubBranch: string
  title: string
  description: string
  status: string
  statusLabel: string
  requesterId: string
  retryCount: number
  maxRetry: number
  failureReason: string | null
  designRequested: boolean
  createdAt: string
  updatedAt: string
  implementation: ImplementationView | null
  totalCostUsd: number | null
  claimedAt?: string | null
  implementationTimeoutMinutes?: number | null
  envVars?: EnvVar[] | null
  /** 작업 타입(스펙 2026-11-03 §4) — null·없음은 타입 없음(기존 작업). 칩은 타입이 있을 때만 그린다. */
  taskType?: string | null
  /** 종료 부분 패치(스펙 2026-11-10) — 작업종료 카드의 버튼·글자용 */
  close?: CloseView | null
}

interface PageResponse<T> {
  content: T[]
  totalElements: number
  totalPages: number
}

const $q = useQuasar()
const route = useRoute()
// 관리자 분기는 SSR(비로그인)과 하이드레이션 결과가 같도록 게이트된 값으로 그린다
const { isAdmin, me } = useHydrationSafeAuth()
// 보는 사람의 requesterId — 서버 AuthContext.requireUserId와 같은 값(JWT username → user_id)이라 상세 화면 myRequesterId와 같은 규칙이다.
// 모바일 시트가 DB 작업 PR생성의 종료 요청 항목을 등록자에게 보일 때 쓴다(스펙 2026-11-03 §6.9). 하이드레이션 전에는 null이라 undefined로 둔다.
const viewerId = computed(() => me.value?.username ?? (me.value?.user_id != null ? String(me.value.user_id) : undefined))
const mine = ref(true)
const statusFilter = ref<string | null>(null)
// 타입 필터(스펙 2026-11-03 §4.3): null = 전체 타입, 'NONE' = 타입 없음, 그 밖에는 타입 enum 이름
const typeFilter = ref<string | null>(null)

// statusFilter·typeFilter는 데스크톱 보드 전용 셀렉트 — 모바일 리스트는 그룹 칩·상세 필터로 받은 목록 안에서 따로 좁히므로,
// 데스크톱에서 필터를 골라둔 채로 화면이 좁아져도 서버 조회까지 몰래 좁아지면 안 된다(리뷰 파인딩 11).
const { data: page, refresh } = useTaskPolling<PageResponse<TaskResponse>>(() =>
  useApi('/api/tasks', {
    params: {
      mine: String(mine.value),
      status: $q.screen.lt.md ? undefined : statusFilter.value || undefined,
      type: $q.screen.lt.md ? undefined : typeFilter.value || undefined,
      size: 50,
    },
  }),
)

const tasks = computed<TaskResponse[]>(() => page.value?.content ?? [])

// 구현중 경과 시간 (스펙 2026-10-15 §7) — 마운트 뒤 30초마다
const nowTick = useNowTick()
function elapsedOf(t: TaskResponse) {
  return elapsedLabel(t, nowTick.value)
}

// ── 총비용 배지 ──────────────────────────────────────────────────
// 진행 중 상태 — 배지 제외 대상 (스펙 §6: 종결 상태만 표시)
const RUNNING_STATUSES = [
  'IN_PROGRESS', 'IMPLEMENTING', 'DESIGNING', 'DEPLOYING', 'UNDEPLOYING', 'INTERVIEWING',
]

function costBadge(t: TaskResponse): string | null {
  if (t.totalCostUsd == null || t.totalCostUsd === 0) return null
  if (RUNNING_STATUSES.includes(t.status)) return null
  const c = t.totalCostUsd
  return '$' + (c < 0.01 ? c.toFixed(4) : c.toFixed(2))
}

// ── 카드뷰(1b 여유형) ────────────────────────────────────────────
// 단계/상태/전이 정의는 composables/taskStages.ts. 상태 필터가 걸리면 그 상태만 남으므로
// 빈 단계는 감춘다(필터 결과가 한 줄로 보이는 편이 낫다).
const stages = computed(() =>
  buildStages(tasks.value, {
    isAdmin: isAdmin.value,
    showEmptyStages: !statusFilter.value,
  }),
)

const dragId = ref<number | null>(null)
const overStage = ref<string | null>(null)
const moving = ref(false)

const draggingMove = computed<MoveDef | null>(() => {
  if (dragId.value == null) return null
  for (const s of stages.value) {
    for (const g of s.groups) {
      const hit = g.cards.find((c) => c.task.id === dragId.value)
      if (hit) return hit.move
    }
  }
  return null
})

function dropState(stageKey: string): 'none' | 'ready' | 'over' {
  if (!stageAccepts(stageKey, draggingMove.value)) return 'none'
  return overStage.value === stageKey ? 'over' : 'ready'
}

function onDragStart(card: StageCard<TaskResponse>) {
  if (!card.move) return
  dragId.value = card.task.id
}

function onDragEnd() {
  dragId.value = null
  overStage.value = null
}

function onDragOver(stageKey: string, e: DragEvent) {
  if (!stageAccepts(stageKey, draggingMove.value)) return
  e.preventDefault()
  if (overStage.value !== stageKey) overStage.value = stageKey
}

async function onDrop(stageKey: string, e: DragEvent) {
  e.preventDefault()
  const id = dragId.value
  const move = draggingMove.value
  onDragEnd()
  if (id == null || !stageAccepts(stageKey, move)) return
  await applyMove(id, move!)
}

// 보드 드래그·모바일 ⋮ 시트의 배포/재배포 환경변수 다이얼로그 (추천 불러오기·전송은 DeployEnvDialog)
const envDialog = ref(false)
const envMode = ref<'deploy' | 'redeploy'>('deploy')
const envTask = ref<TaskResponse | null>(null)

/**
 * 드래그 전이 실행. 배포 계열은 되돌리기가 비싸서(컨테이너 빌드/기동, 공개 URL 회수)
 * 목업과 달리 확인을 한 번 받는다 — 승인 계열은 목업대로 바로 실행.
 */
async function applyMove(id: number, move: MoveDef) {
  // 배포·재배포는 확인창 대신 환경변수 다이얼로그로 — 본문 없이 POST하면 서버가 저장된 env를 그대로 써서
  // 첫 배포는 구현 때 뽑은 템플릿·직전 배포 값 없이 변수 0개로 떴다. 상세 화면의 배포 버튼과 같은 창이다.
  if (move.path === 'deploy' || move.path === 'redeploy') {
    envTask.value = tasks.value.find((t) => t.id === id) ?? null
    envMode.value = move.path
    envDialog.value = envTask.value != null
    return
  }
  // 종료 전이(close/approve·close/retry)는 병합이 끼어 있어 되돌릴 수 없음을 확인창에 밝힌다
  const keep = isKeepBranchClose(tasks.value.find((t) => t.id === id)?.close)
  const warn = move.path.startsWith('close/')
    ? (keep ? ' 배포 중지는 되돌릴 수 없습니다. 병합하지 않습니다.' : ' PR 병합·배포 중지·브랜치 삭제는 되돌릴 수 없습니다.')
    : ''
  // 종료 승인은 승인 대기 SQL이 남아 있으면 건수 한 줄을 더 붙인다(스펙 2026-11-03 §6.5) — 조회가 실패하면 경고 없이 그대로 승인할 수 있다
  const deferred = move.confirm && move.path === 'close/approve' ? await fetchDeferredWarning(id) : ''
  // 종료 승인은 확인창 대신 선택창(병합하고 종료 / 병합하지 않고 종료, 스펙 2026-11-23) — 고른 방식이 바디로 간다
  let body: { keepBranch: true } | undefined
  if (move.path === 'close/approve') {
    const mode = await chooseCloseMode($q, { taskId: id, baseBranch: tasks.value.find((t) => t.id === id)?.githubBranch ?? null, extraWarning: deferred })
    if (mode === null) return
    body = closeApproveBody(mode)
  } else if (move.confirm && !(await confirmDialog($q, `작업 #${id} — ${move.label}을(를) 실행할까요?${warn}${deferred}`, { ok: move.label }))) return
  moving.value = true
  try {
    await useApi(`/api/tasks/${id}/${move.path}`, { method: 'POST', body })
    $q.notify({ type: 'positive', message: `작업 #${id} — ${move.label} 완료` })
    refresh()
  } catch (e: any) {
    $q.notify({ type: 'negative', message: e?.data?.message ?? `${move.label} 실패` })
  } finally {
    moving.value = false
  }
}

// 종료 부분 패치(스펙 2026-11-10) — 작업종료 카드·모바일 카드. 등록자·관리자에게만, 카드 이동 없이 내려받는다.
// 주소 토큰은 1회용이라 연타·쿨다운 잠금은 useOneTimeDownload가 맡는다(페이지 공용 한 칸).
function canDownloadPatch(t: { requesterId?: string | null }) {
  return isAdmin.value || (viewerId.value !== undefined && t.requesterId === viewerId.value)
}
function patchState(t: TaskResponse) {
  return t.status === 'CLOSED' && canDownloadPatch(t) ? patchButtonState(t.close) : 'none'
}
const patchDownload = useOneTimeDownload((id) => startPatchDownload(id, (u, o) => useApi<{ url: string }>(u, o)))
async function downloadPatch(t: { id: number }) {
  try {
    await patchDownload.run(t.id)
  } catch (e: unknown) {
    $q.notify({ type: 'negative', message: downloadErrorMessage(e) })
  }
}

// DB 작업 PR생성의 "확인 완료 — 종료 요청"(스펙 2026-11-03 §6.9) — 모바일 시트가 부른다. 배포가 없으니 개발 DB 반영 결과를 묻는다.
let closeRequestBusy = false
async function requestClose(t: CardTask) {
  if (closeRequestBusy) return // 확인창이 떠 있거나 요청이 끝나기 전의 중복 클릭은 무시한다
  closeRequestBusy = true
  try {
    if (!(await confirmDialog($q, DB_WORK_CLOSE_REQUEST_CONFIRM, { title: '종료 요청', ok: '종료 요청' }))) return
    await useApi(`/api/tasks/${t.id}/close-request`, { method: 'POST' })
    $q.notify({ type: 'positive', message: `작업 #${t.id} — 종료 요청 등록` })
    refresh()
  } catch (e: unknown) {
    $q.notify({ type: 'negative', message: (e as { data?: { message?: string } })?.data?.message ?? failMsg('종료 요청') })
  } finally {
    closeRequestBusy = false
  }
}

function repoLabel(t: TaskResponse) {
  return t.repoAlias ?? t.githubRepo
}

function initialOf(t: TaskResponse) {
  return String(t.requesterId ?? '?').trim().charAt(0).toUpperCase() || '?'
}

// CardTask(모바일 시트/카드 공용 타입)로 받는다 — TaskResponse는 구조적으로 CardTask를 만족하므로
// 데스크톱 보드(TaskResponse)·모바일 리스트(CardTask emit) 양쪽에서 그대로 호출할 수 있다.
async function cancel(t: CardTask) {
  if (!(await confirmDialog($q, `작업 #${t.id} '${t.title}'을 취소하시겠습니까?`, { title: '작업 취소', ok: '작업 취소', cancel: '돌아가기' }))) return
  try {
    await useApi(`/api/tasks/${t.id}/cancel`, { method: 'POST' })
    refresh()
  } catch (e: any) {
    $q.notify({ type: 'negative', message: e?.data?.message ?? failMsg('취소') })
  }
}

async function remove(t: CardTask) {
  if (DEPLOY_ACTIVE_STATUSES.includes(t.status)) {
    $q.notify({
      type: 'warning',
      message: '배포 이력이 활성인 작업은 먼저 중지 후 삭제할 수 있습니다',
    })
    return
  }
  if (!(await confirmDialog($q, `작업 #${t.id}을 삭제하시겠습니까? (복구 불가)`, { title: '작업 삭제', ok: '삭제' }))) return
  try {
    await useApi(`/api/tasks/${t.id}`, { method: 'DELETE' })
    refresh()
  } catch (e: any) {
    $q.notify({ type: 'negative', message: e?.data?.message ?? failMsg('삭제') })
  }
}

// 모바일 리스트 카드 탭 → 상세 이동. navigateTo는 템플릿에서 직접 부르면 Vue SFC 컴파일러가
// 스크립트 setup 바인딩으로 인식하지 못해 `_ctx.navigateTo`(런타임 미정의)로 컴파일된다 —
// 스크립트 함수를 거치면 다른 Nuxt auto-import(useApi 등)와 같은 방식으로 전역에서 해석된다.
function openTaskDetail(task: { id: number }) {
  navigateTo(`/tasks/${task.id}`)
}

// ── 등록 다이얼로그 ──────────────────────────────────────────────
const showCreate = ref(false)
const draft = reactive({
  // 작업 타입(스펙 2026-11-03 §4.2): 화면에서는 필수이고 미리 골라 두는 값이 없다 — 질문·원래 작업에서 넘어와도 요청자가 직접 고른다
  taskType: null as string | null,
  repoCatalogId: null as number | null,
  githubBranch: '',
  title: '',
  description: '',
  // 참조 repo(스펙 2026-10-24 §7.2): 대상과 별개로 인터뷰·구현이 읽기만 하는 다른 레포 — 상한 3은 칩 줄(RefRepoChips)이 건다
  refRepos: [] as RefRepoView[],
})
const submitting = ref(false)
// 출처 질문(스펙 2026-10-24 §7.2) — 질문 대화의 "이 대화로 작업 등록"으로 들어왔을 때만 있다. 있으면 등록 바디에 sourceQuestionId를 싣고
// 서버가 대화 전문을 작업 첨부로 붙인다. 창 맨 위 안내 띠의 ✕로 뺄 수 있다(채운 값은 그대로).
const source = ref<{ id: number; title: string } | null>(null)
// 질문 첨부 승계 안내(스펙 2026-10-27) — 서버가 질문의 첨부를 작업에 복사한다. 이름 목록은 접어 두고 버튼으로 펼친다.
const inheritedNames = ref<string[]>([])
const inheritedOpen = ref(false)
// 출처 요청(스펙 2026-11-19 §5.4) — `/tasks?fromRequest={id}`로 들어왔을 때만. 있으면 등록 바디에 sourceRequestId를 싣는다(관리자만 — 서버가 403·409로 가른다).
const sourceRequestId = ref<number | null>(null)
const requestAttachmentCount = ref(0)

// 참조 repo 줄: 브랜치 선택 바로 아래 편집 칩 줄 + "＋ 참조 추가"가 그 아래에 펼치는 추가 폼(새 질문 화면 B안과 같은 모양).
// 펼침·후보 제외(대상 + 이미 고른 참조)·추가(접힘)·빼기는 승인 다이얼로그·인터뷰 중 참조 변경과 같은 useRefDraft로.
const {
  addOpen: refAddOpen,
  excludeIds: refExcludeIds,
  toggleAdd: toggleRefAdd,
  add: addRef,
  remove: removeRef,
  reset: resetRefs,
} = useRefDraft(
  computed<RefRepoView[]>({
    get: () => draft.refRepos,
    set: (v) => {
      draft.refRepos = v
    },
  }),
  () => draft.repoCatalogId,
)

// 첨부 (스펙 2026-08-16 §8.1) — 한도 상수·검증은 질문 채팅과 공유하는 composables/attachmentLimits.ts (스펙 2026-09-13 §7)
const draftFiles = ref<File[]>([])
// 라벨은 상수에서 파생 — 한도를 문자열에 다시 하드코딩하면 서버/검증과 갈라진다
const attachmentLabel = `첨부파일 (선택 · 최대 ${MAX_FILES}개, 파일당 ${MAX_FILE_MB}MB, 합계 ${MAX_TOTAL_MB}MB)`

interface RepoCatalogEntry {
  id: number
  alias: string
  host: string
  ownerRepo: string | null
  defaultBranch: string | null
}
const repoCatalog = ref<RepoCatalogEntry[]>([])
const repoCatalogLoading = ref(false)
const repoOptions = computed(() =>
  repoCatalog.value.map((r) => ({ label: r.alias, value: r.id })),
)

async function loadRepoCatalog() {
  repoCatalogLoading.value = true
  try {
    repoCatalog.value = await useApi<RepoCatalogEntry[]>('/api/repo-catalog')
  } catch {
    repoCatalog.value = []
  } finally {
    repoCatalogLoading.value = false
  }
}

// 별칭 선택 → catalogId로 브랜치 로드 + 기본 브랜치 프리필.
// preferredBranch(질문·원래 작업에서 넘어온 브랜치)가 있으면 기본 브랜치 대신 그 브랜치를 목록이 온 뒤에 고른다 — 목록에 없거나 조회가 실패하면
// 기본 브랜치로 조용히 바꾸지 않고 비운 채 알린다 (스펙 2026-10-24 §7.2). origin은 그 알림이 가리킬 출처 이름.
function onRepoSelected(catalogId: number | null, preferredBranch?: string, origin = '질문') {
  removeRef(catalogId) // 새 대상과 같은 레포를 참조로 두지 않는다 — 그 참조만 빠지고 나머지는 유지 (스펙 2026-10-24 §7.2)
  draft.githubBranch = ''
  resetBranchState()
  const entry = repoCatalog.value.find((r) => r.id === catalogId)
  if (!entry) return
  if (entry.host === 'other') {
    repoStatus.value = 'error'
    repoStatusMsg.value = '이 레포는 지원하지 않는 호스트입니다 (GitHub/사내 GitLab만 가능)'
    return
  }
  loadBranches(entry.id).then(() => {
    if (inflightRepo !== entry.id) return
    if (preferredBranch === undefined) {
      if (entry.defaultBranch) draft.githubBranch = entry.defaultBranch
      return
    }
    if (repoStatus.value === 'ok' && branches.value.some((b) => b.name === preferredBranch)) {
      draft.githubBranch = preferredBranch
      return
    }
    draft.githubBranch = ''
    $q.notify({
      type: 'warning',
      message: `${origin}의 브랜치 ${preferredBranch}를 찾을 수 없습니다 — 브랜치를 골라 주세요`,
    })
  })
}

type RepoStatus = 'empty' | 'invalid' | 'loading' | 'ok' | 'notfound' | 'error'
const repoStatus = ref<RepoStatus>('empty')
const repoStatusMsg = ref('')
interface BranchEntry { name: string; sha: string }
const branches = ref<BranchEntry[]>([])
const defaultBranch = ref<string | null>(null)
const branchOptions = computed(() =>
  branches.value.map((b) => ({
    label: b.name === defaultBranch.value ? `${b.name} (기본)` : b.name,
    value: b.name,
  })),
)
const filteredBranchOptions = ref<{ label: string; value: string }[]>([])

let inflightRepo = 0  // 응답 도착 시 최신 입력과 일치하는지 가드

function resetBranchState() {
  repoStatus.value = 'empty'
  repoStatusMsg.value = ''
  branches.value = []
  defaultBranch.value = null
  filteredBranchOptions.value = []
  draft.githubBranch = ''
}

async function loadBranches(repo: number) {
  inflightRepo = repo
  repoStatus.value = 'loading'
  repoStatusMsg.value = '브랜치 불러오는 중...'
  try {
    const res = await useApi<{
      repo: string
      defaultBranch: string | null
      branches: BranchEntry[]
      fetchedAt: string
    }>('/api/repos/branches', { params: { catalogId: repo } })
    if (inflightRepo !== repo) return  // 다른 입력이 그 사이 발생, 응답 무시
    branches.value = res.branches ?? []
    defaultBranch.value = res.defaultBranch
    filteredBranchOptions.value = branchOptions.value
    draft.githubBranch = res.defaultBranch ?? (res.branches?.[0]?.name ?? '')
    repoStatus.value = 'ok'
    repoStatusMsg.value = `${branches.value.length}개 브랜치 · 방금 동기화`
  } catch (e: any) {
    if (inflightRepo !== repo) return
    const status = e?.statusCode ?? e?.response?.status ?? e?.status
    branches.value = []
    defaultBranch.value = null
    draft.githubBranch = ''
    if (status === 404) {
      repoStatus.value = 'notfound'
      repoStatusMsg.value = e?.data?.message ?? '레포를 찾을 수 없거나 접근 권한이 없습니다'
    } else {
      repoStatus.value = 'error'
      repoStatusMsg.value = e?.data?.message ?? failMsg('브랜치 동기화')
    }
  }
}

function onBranchFilter(val: string, update: (cb: () => void) => void) {
  update(() => {
    if (!val) {
      filteredBranchOptions.value = branchOptions.value
      return
    }
    const lc = val.toLowerCase()
    filteredBranchOptions.value = branchOptions.value.filter((o) =>
      o.value.toLowerCase().includes(lc),
    )
  })
}

// 창을 비우고 연다 — 카탈로그까지 받아야 끝난다(질문 프리필이 그 카탈로그로 대상·참조를 고른다).
async function openCreate() {
  draft.taskType = null
  draft.repoCatalogId = null
  draft.githubBranch = ''
  draft.title = ''
  draft.description = ''
  source.value = null
  sourceRequestId.value = null
  requestAttachmentCount.value = 0
  inheritedNames.value = []
  inheritedOpen.value = false
  resetRefs() // 참조를 비우고 추가 폼을 접는다
  draftFiles.value = []
  resetBranchState()
  showCreate.value = true
  await loadRepoCatalog()
}

// 질문 대화에서 넘어온 경우(`/tasks?fromQuestion={id}`, 스펙 2026-10-24 §7.2). 마운트 뒤에만 한다 — 토큰이 브라우저에만 있어
// 서버 렌더는 질문을 읽을 수 없고, 창은 하이드레이션 뒤에 열려야 SSR 마크업과 어긋나지 않는다.
// 질문을 읽어 창을 열고 대상·브랜치·참조·제목을 채운다. "작업 상세"는 질문 첫 글과 사용자의 추가 질문으로 미리 채운 초안이다(2026-12-07,
// `taskDescriptionFromQuestion` — 질문은 묻는 글이라 작업 의도와 다를 수 있어 요청자가 고쳐 쓴다. 대화 전문은 첨부로 간다).
// 무엇보다 먼저(질문을 읽기 전에) 성공·실패와 무관하게 주소에서 쿼리를 빼서 새로고침해도 다시 열리지 않게 한다 — 읽고 난 뒤에 빼면
// 그 사이 다른 화면으로 떠난 사용자를 /tasks로 끌고 온다(이 페이지의 useRoute는 떠난 뒤에도 /tasks를 가리켜 확인할 수 없다).
async function prefillFromQuestion() {
  const raw = route.query?.fromQuestion // 쿼리 없는 라우트(일부 테스트 더블)도 있다
  if (raw == null) return
  await navigateTo({ path: '/tasks', query: {} }, { replace: true })
  const id = Number(Array.isArray(raw) ? raw[0] : raw)
  if (!Number.isInteger(id) || id <= 0) return
  let q: QuestionDetail
  try {
    q = await useApi<QuestionDetail>(`/api/questions/${id}`)
  } catch (e) {
    $q.notify({
      type: 'negative',
      message: (e as { data?: { message?: string } })?.data?.message ?? '질문을 불러오지 못했습니다',
    })
    return
  }
  await openCreate()
  const p = taskPrefillFromQuestion(q, repoCatalog.value)
  draft.title = p.title
  draft.description = p.description
  resetRefs(p.refRepos)
  source.value = { id, title: q.title }
  inheritedNames.value = p.attachmentNames
  if (p.repoCatalogId != null) {
    draft.repoCatalogId = p.repoCatalogId
    onRepoSelected(p.repoCatalogId, p.branch) // 브랜치는 목록이 온 뒤 — 카탈로그 기본 브랜치보다 나중에 적용된다
  }
  if (p.targetMissing) {
    $q.notify({ type: 'warning', message: '질문의 대상 레포를 카탈로그에서 찾을 수 없습니다 — 레포를 골라 주세요' })
  }
  if (p.droppedRefs.length > 0) {
    const names = p.droppedRefs.map((r) => `${r.alias}(${r.branch})`).join(', ')
    $q.notify({ type: 'warning', message: `카탈로그에 없는 참조는 뺐습니다: ${names}` })
  }
}

// 원래 작업에서 넘어온 경우(`/tasks?fromTask={id}`, 스펙 2026-11-03 §6.5) — 상한을 다 쓴 작업이나 종료된 작업의 후속 등록.
// 질문에서 넘어온 경우와 같은 원리: 마운트 뒤에만, 무엇보다 먼저 주소에서 쿼리를 뺀다. 작업을 읽어 창을 열고 같은 레포·브랜치,
// 제목 `[작업 {id} 후속] …`, 설명 첫 줄 `원래 작업: #{id}`로 채운다(참조·첨부·출처 질문은 옮기지 않는다 — 원래 작업 화면에서 본다).
// fromQuestion이 같이 있으면 질문이 먼저다(둘 다 창을 열면 서로 덮어쓴다).
async function prefillFromTask() {
  const raw = route.query?.fromTask
  if (raw == null || route.query?.fromQuestion != null) return
  await navigateTo({ path: '/tasks', query: {} }, { replace: true })
  const id = Number(Array.isArray(raw) ? raw[0] : raw)
  if (!Number.isInteger(id) || id <= 0) return
  let t: FollowUpSource
  try {
    t = await useApi<FollowUpSource>(`/api/tasks/${id}`)
  } catch (e) {
    $q.notify({
      type: 'negative',
      message: (e as { data?: { message?: string } })?.data?.message ?? '원래 작업을 불러오지 못했습니다',
    })
    return
  }
  await openCreate()
  const p = taskPrefillFromTask(t, repoCatalog.value)
  draft.title = p.title
  draft.description = p.description
  if (p.repoCatalogId != null) {
    draft.repoCatalogId = p.repoCatalogId
    onRepoSelected(p.repoCatalogId, p.branch, '원래 작업') // 브랜치는 목록이 온 뒤 — 카탈로그 기본 브랜치보다 나중에 적용된다
  } else {
    $q.notify({ type: 'warning', message: '원래 작업의 대상 레포를 카탈로그에서 찾을 수 없습니다 — 레포를 골라 주세요' })
  }
}
// 요청 게시판에서 넘어온 경우(`/tasks?fromRequest={id}`, 스펙 2026-11-19 §5.4) — 개발 요청의 "작업으로 등록".
// 앞의 둘과 같은 원리(마운트 뒤에만, 무엇보다 먼저 쿼리를 뺀다). fromQuestion·fromTask가 같이 있으면 그쪽이 먼저다.
// 요청을 읽어 `convertible`이 아니면 알림만 띄우고 창을 열지 않는다. 작업 타입은 버그일 때만 미리 고른다.
async function prefillFromRequest() {
  const raw = route.query?.fromRequest
  if (raw == null || route.query?.fromQuestion != null || route.query?.fromTask != null) return
  await navigateTo({ path: '/tasks', query: {} }, { replace: true })
  const id = Number(Array.isArray(raw) ? raw[0] : raw)
  if (!Number.isInteger(id) || id <= 0) return
  let r: RequestDetail
  try {
    r = await useApi<RequestDetail>(`/api/requests/${id}`)
  } catch (e) {
    $q.notify({
      type: 'negative',
      message: (e as { data?: { message?: string } })?.data?.message ?? '요청을 불러오지 못했습니다',
    })
    return
  }
  if (!r.convertible) {
    $q.notify({ type: 'warning', message: '작업으로 등록할 수 없는 요청입니다' })
    return
  }
  await openCreate()
  const p = taskPrefillFromRequest(r, repoCatalog.value)
  draft.title = p.title
  draft.description = p.description
  draft.taskType = p.taskType
  sourceRequestId.value = id
  requestAttachmentCount.value = p.attachmentCount
  if (p.repoCatalogId != null) {
    draft.repoCatalogId = p.repoCatalogId
    onRepoSelected(p.repoCatalogId, undefined, '요청')
  }
}
onMounted(() => {
  prefillFromQuestion()
  prefillFromTask()
  prefillFromRequest()
})

const canSubmit = computed(
  () =>
    !submitting.value &&
    !!draft.taskType &&
    draft.repoCatalogId !== null &&
    !!draft.githubBranch &&
    !!draft.title.trim() &&
    !!draft.description.trim(),
)

async function submit() {
  const meta = {
    repoCatalogId: draft.repoCatalogId,
    githubBranch: draft.githubBranch,
    title: draft.title,
    description: draft.description,
    // 타입은 골랐을 때만 싣는다 — 화면은 필수라 늘 실리지만, 비어 있으면 키를 생략해 서버가 타입 없음으로 저장한다 (스펙 2026-11-03 §4.2)
    ...(draft.taskType ? { taskType: draft.taskType } : {}),
    // 참조는 하나라도 골랐을 때만 싣는다 — 없으면 필드를 생략해 등록 바디가 예전과 같다 (스펙 2026-10-24 §7.2)
    ...(draft.refRepos.length > 0 ? { refRepos: toInputs(draft.refRepos) } : {}),
    // 출처 질문도 있을 때만 — 서버가 그 질문의 대화 전문을 작업 첨부로 붙인다 (스펙 2026-10-24 §7.2)
    ...(source.value ? { sourceQuestionId: source.value.id } : {}),
    // 출처 요청도 있을 때만 — 서버가 요청의 첨부를 작업에 복사하고 요청을 작업에 연결한다 (스펙 2026-11-19 §5.4)
    ...(sourceRequestId.value != null ? { sourceRequestId: sourceRequestId.value } : {}),
  }
  if (draftFiles.value.length > 0) {
    const err = validateFiles(draftFiles.value)
    if (err) {
      $q.notify({ type: 'warning', message: err })
      return
    }
  }
  submitting.value = true
  try {
    let created: { id?: number } | null = null
    if (draftFiles.value.length > 0) {
      // Content-Type을 명시하지 않는다 — $fetch가 FormData boundary를 스스로 설정 (스펙 §8.1)
      const form = new FormData()
      form.append('meta', new Blob([JSON.stringify(meta)], { type: 'application/json' }))
      for (const f of draftFiles.value) form.append('files', f, f.name)
      created = await useApi<{ id?: number }>('/api/tasks', { method: 'POST', body: form })
    } else {
      created = await useApi<{ id?: number }>('/api/tasks', { method: 'POST', body: meta })
    }
    $q.notify({ type: 'positive', message: '작업 등록 완료' })
    showCreate.value = false
    // 요청에서 등록했으면 새 작업 상세로 — 등록자는 요청자라 관리자는 상세를 그대로 열 수 있다
    if (sourceRequestId.value != null && created?.id) {
      navigateTo(`/tasks/${created.id}`)
      return
    }
    refresh()
  } catch (e: any) {
    const msg = e?.data?.message ?? failMsg('등록')
    $q.notify({ type: 'negative', message: msg })
  } finally {
    submitting.value = false
  }
}

function closeDialog() {
  showCreate.value = false
}
// 폰에서만 전체화면 — 태블릿은 일반 너비 (composables/dialogLayout.ts)
const fullscreen = useFullscreenDialog()
</script>

<template>
  <q-page padding>
    <UsageCostChip v-if="isAdmin && $q.screen.lt.md" class="q-mb-sm" />
    <TaskListMobile
      v-if="$q.screen.lt.md"
      v-model:mine="mine"
      :tasks="tasks"
      :is-admin="isAdmin"
      :viewer-id="viewerId"
      @update:mine="refresh"
      @create="openCreate"
      @open="openTaskDetail"
      @move="(t, m) => applyMove(t.id, m)"
      @cancel="cancel"
      @remove="remove"
      @request-close="requestClose"
      @patch="downloadPatch"
    />
    <template v-else>
    <QueueStatsBar />

    <div class="row items-center q-mb-md">
      <div class="text-h5">작업 목록</div>
      <q-space />
      <UsageCostChip v-if="isAdmin" class="q-mr-md" />
      <q-toggle v-model="mine" label="내 작업만" @update:model-value="refresh" />
      <q-select
        v-model="statusFilter"
        :options="[
          { label: '전체', value: null },
          { label: '승인대기', value: 'AWAITING_APPROVAL' },
          { label: '인터뷰중', value: 'INTERVIEWING' },
          { label: '입력대기', value: 'INTERVIEW_INPUT' },
          { label: '플랜승인대기', value: 'INTERVIEW_REVIEW' },
          { label: '작업대기', value: 'PENDING' },
          { label: '분석중', value: 'IN_PROGRESS' },
          { label: '분석완료', value: 'COMPLETED' },
          { label: '분석실패', value: 'FAILED' },
          { label: '구현대기', value: 'APPROVED' },
          { label: '구현중', value: 'IMPLEMENTING' },
          { label: 'PR생성', value: 'PR_CREATED' },
          { label: '구현실패', value: 'IMPLEMENTATION_FAILED' },
          { label: '수정승인대기', value: 'FIX_REVIEW' },
          { label: '종료승인대기', value: 'CLOSE_REVIEW' },
          { label: '종료대기', value: 'CLOSE_PENDING' },
          { label: '종료중', value: 'CLOSING' },
          { label: '종료실패', value: 'CLOSE_FAILED' },
          { label: '작업종료', value: 'CLOSED' },
          { label: '취소됨', value: 'CANCELLED' },
        ]"
        emit-value
        map-options
        dense
        outlined
        style="min-width: 140px"
        class="q-ml-md"
        @update:model-value="refresh"
      />
      <!-- 타입 필터(스펙 2026-11-03 §4.3) — 상태 select 바로 뒤. 첫 QSelect가 상태 select라는 전제의 시험이 있다 -->
      <q-select
        v-model="typeFilter"
        :options="TASK_TYPE_FILTERS"
        emit-value
        map-options
        dense
        outlined
        style="min-width: 130px"
        class="q-ml-md"
        data-test="task-filter-type"
        @update:model-value="refresh"
      />
      <q-btn class="q-ml-md" color="primary" icon="add" label="작업 등록" @click="openCreate" />
    </div>

    <div class="stage-rows">
      <div
        v-for="s in stages"
        :key="s.key"
        class="stage-row"
        :data-test="`stage-${s.key}`"
        @dragover="onDragOver(s.key, $event)"
        @drop="onDrop(s.key, $event)"
      >
        <!-- 단계 요약 -->
        <div class="stage-side">
          <div class="row items-baseline q-gutter-x-sm">
            <span class="stage-name">{{ s.name }}</span>
            <q-space />
            <span class="stage-count" :style="{ color: s.color }">{{ s.count }}</span>
          </div>
          <div v-if="!s.terminal" class="row q-gutter-x-xs">
            <div
              v-for="(p, i) in s.pipeline"
              :key="i"
              class="pipeline-seg"
              :style="{ background: p.bg }"
            />
          </div>
          <div class="stage-summary">{{ s.summary }}</div>
          <div class="stage-oldest">
            <q-icon name="schedule" size="14px" color="grey-6" />
            최장 {{ s.oldest }}
          </div>
          <div v-if="s.bottleneck" class="stage-bottleneck">
            <q-icon name="priority_high" size="14px" />
            병목 단계
          </div>
        </div>

        <!-- 카드 트랙 -->
        <div class="stage-track-wrap">
          <div class="stage-track">
            <div v-for="g in s.groups" :key="g.status" class="stage-group">
              <div class="row items-center q-gutter-x-sm">
                <span class="group-chip" :style="{ background: g.bg, color: g.fg }">
                  {{ g.label }}
                </span>
                <span class="group-count">{{ g.count }}</span>
              </div>
              <div class="row no-wrap q-gutter-x-md">
                <div
                  v-for="c in g.cards"
                  :key="c.task.id"
                  class="task-card"
                  :class="{ draggable: !!c.move }"
                  :draggable="!!c.move"
                  :title="c.move ? `드래그: ${c.move.label}` : undefined"
                  @dragstart="onDragStart(c)"
                  @dragend="onDragEnd"
                >
                  <div class="row items-center q-gutter-x-sm">
                    <span class="card-id">#{{ c.task.id }}</span>
                    <span class="card-status" :style="{ background: c.bg, color: c.fg }">
                      {{ c.task.statusLabel }}
                    </span>
                    <!-- 타입 없음(기존 작업 전부)이면 칩을 그리지 않는다 — 같은 '타입 없음' 칩이 카드를 덮지 않게 -->
                    <span v-if="c.task.taskType" class="card-type" data-test="task-type-chip">{{ taskTypeLabel(c.task.taskType) }}</span>
                    <span v-if="isKeepBranchClose(c.task.close)" class="card-type" data-test="board-keep-chip">{{ KEEP_BRANCH_CHIP }}</span>
                    <span v-if="costBadge(c.task)" class="card-cost">{{ costBadge(c.task) }}</span>
                    <span
                      v-if="elapsedOf(c.task)"
                      class="card-cost"
                      :class="{ 'board-elapsed--warn': elapsedOf(c.task)!.warn }"
                      data-test="board-elapsed"
                    >{{ elapsedOf(c.task)!.text }}</span>
                    <q-space />
                    <!-- 아이콘(q-icon)이 아니라 버튼 — 키보드로 닿고 화면 읽기 프로그램이 이름을 읽는다(2026-11-11 검토).
                         배포 이력이 활성인 작업의 삭제는 눌렀을 때 이유를 알려 주므로 막지 않고 회색으로만 둔다. -->
                    <q-btn
                      v-if="cancelable(c.task)"
                      flat
                      round
                      dense
                      size="sm"
                      icon="block"
                      color="grey-8"
                      :aria-label="`작업 #${c.task.id} 취소`"
                      data-test="board-cancel"
                      @click.stop="cancel(c.task)"
                    >
                      <q-tooltip>취소</q-tooltip>
                    </q-btn>
                    <q-btn
                      flat
                      round
                      dense
                      size="sm"
                      icon="delete"
                      :color="DEPLOY_ACTIVE_STATUSES.includes(c.task.status) ? 'grey-7' : 'negative'"
                      :aria-label="`작업 #${c.task.id} 삭제`"
                      data-test="board-delete"
                      @click.stop="remove(c.task)"
                    >
                      <q-tooltip>
                        {{
                          DEPLOY_ACTIVE_STATUSES.includes(c.task.status)
                            ? '배포 이력이 활성인 작업은 먼저 중지 후 삭제'
                            : '삭제'
                        }}
                      </q-tooltip>
                    </q-btn>
                  </div>

                  <NuxtLink :to="`/tasks/${c.task.id}`" class="card-title">
                    {{ c.task.title }}
                  </NuxtLink>

                  <div class="card-repo">
                    <q-icon name="folder" size="13px" color="grey-6" />
                    <span class="ellipsis">{{ repoLabel(c.task) }}</span>
                    <span class="text-grey-7">·</span>
                    <q-icon name="call_split" size="13px" color="grey-6" />
                    <span class="ellipsis">{{ c.task.githubBranch }}</span>
                  </div>

                  <div class="row no-wrap q-gutter-x-xs">
                    <div v-for="(st, i) in c.steps" :key="i" class="card-step">
                      <div class="card-step-bar" :style="{ background: st.bg }" />
                      <span
                        class="card-step-label"
                        :style="{ color: st.fg, fontWeight: st.weight }"
                      >{{ st.label }}</span>
                    </div>
                  </div>

                  <div class="card-age">
                    <span class="text-grey-7">등록 후 {{ c.age }}</span>
                    <div class="card-age-track">
                      <div
                        class="card-age-fill"
                        :style="{ background: c.ageColor, width: `${c.agePct}%` }"
                      />
                    </div>
                  </div>

                  <div class="card-foot">
                    <span class="card-avatar">{{ initialOf(c.task) }}</span>
                    <span>{{ c.task.requesterId }}</span>
                    <span class="text-grey-7">·</span>
                    <span>재시도 {{ c.task.retryCount }}/{{ c.task.maxRetry }}</span>
                    <a
                      v-if="c.task.implementation?.prUrl"
                      :href="c.task.implementation.prUrl"
                      target="_blank"
                      class="card-pr"
                      @click.stop
                    >
                      {{ mrRef(c.task.implementation.prUrl, c.task.implementation.prNumber!) }}
                      <q-icon name="open_in_new" size="13px" />
                    </a>
                    <q-btn
                      v-if="patchState(c.task) === 'download'"
                      dense
                      flat
                      no-caps
                      size="sm"
                      color="primary"
                      icon="download"
                      label="부분 패치"
                      :disable="patchDownload.busy.value"
                      data-test="card-patch-download"
                      @click.stop="downloadPatch(c.task)"
                    />
                    <span v-else-if="patchState(c.task) === 'empty'" class="text-grey-7" data-test="card-patch-empty">변경 없음</span>
                  </div>
                </div>
              </div>
            </div>

            <div v-if="s.isEmpty" class="stage-empty">
              <q-icon name="inbox" size="22px" />
              이 단계에 작업이 없습니다
              <span v-if="s.emptyHint" class="stage-empty-hint">{{ s.emptyHint }}</span>
            </div>
          </div>

          <div
            v-if="dropState(s.key) !== 'none'"
            class="drop-overlay"
            :class="{ over: dropState(s.key) === 'over' }"
            :style="{ borderColor: s.color, color: s.color }"
          >
            {{ draggingMove?.label }}
          </div>
        </div>
      </div>
    </div>

    <div class="board-foot">
      <span v-if="isAdmin">
        드래그로 이동 가능한 전이만 허용: 분석완료 → 구현대기 · 디자인승인대기 → 구현대기 ·
        PR생성 → 배포대기 · 배포완료 → 배포중지대기
      </span>
      <span v-else>상태 전이는 관리자만 수행할 수 있습니다</span>
      <q-space />
      <span>총 {{ tasks.length }}건</span>
    </div>
    </template>

    <q-inner-loading :showing="moving" />

    <!-- 등록 다이얼로그 -->
    <q-dialog v-model="showCreate" persistent :maximized="fullscreen">
      <q-card style="width: min(520px, 100vw)">
        <div class="dialog-body">
          <q-card-section>
            <div class="text-h6">작업 등록</div>
          </q-card-section>
          <!-- 출처 질문 안내 (스펙 2026-10-24 §7.2) — ✕는 출처 연결(과 대화 전문 첨부)만 뺀다. 채운 값은 그대로. -->
          <q-card-section v-if="source" class="q-py-none">
            <q-banner dense rounded class="bg-deep-purple-1 text-deep-purple-10" data-test="source-question-banner">
              <template #avatar>
                <q-icon name="forum" color="deep-purple-7" />
              </template>
              질문 #{{ source.id }} "{{ source.title }}"에서 이어짐 — 대화 전문이 첨부됩니다
              <template #action>
                <q-btn
                  flat
                  dense
                  round
                  icon="close"
                  aria-label="출처 연결 빼기"
                  data-test="source-question-clear"
                  @click="source = null"
                />
              </template>
            </q-banner>
            <div v-if="inheritedNames.length > 0" class="q-mt-xs text-caption" data-test="inherited-attachments">
              질문 첨부 {{ inheritedNames.length }}개가 함께 등록됩니다
              <q-btn
                flat
                dense
                no-caps
                size="sm"
                :label="inheritedOpen ? '접기' : '목록 보기'"
                data-test="inherited-attachments-toggle"
                @click="inheritedOpen = !inheritedOpen"
              />
              <ul v-if="inheritedOpen" class="q-my-none q-pl-md">
                <li v-for="(n, i) in inheritedNames" :key="i" data-test="inherited-attachment-name">{{ n }}</li>
              </ul>
            </div>
          </q-card-section>
          <!-- 출처 요청 안내 (스펙 2026-11-19 §5.4) — 첨부가 있을 때만 -->
          <q-card-section v-if="sourceRequestId != null && requestAttachmentCount > 0" class="q-py-none">
            <div class="text-caption" data-test="request-attachments-notice">
              요청 첨부 {{ requestAttachmentCount }}개가 함께 등록됩니다
            </div>
          </q-card-section>
          <q-card-section class="q-gutter-md">
            <!-- 작업 타입(스펙 2026-11-03 §4.2) — 창 맨 앞. 필수이고 미리 고른 값이 없다(질문·원래 작업에서 넘어와도 비어 있음) -->
            <q-select
              v-model="draft.taskType"
              :options="TASK_TYPES"
              label="작업 타입"
              outlined
              dense
              emit-value
              map-options
              autofocus
              data-test="form-task-type"
              hint="필수 — 타입에 맞게 인터뷰와 구현 방식이 달라집니다"
            />

            <q-select
              v-model="draft.repoCatalogId"
              :options="repoOptions"
              :loading="repoCatalogLoading"
              label="레포 (별칭 선택)"
              outlined
              dense
              emit-value
              map-options
              data-test="repo-select"
              :hint="repoCatalog.length === 0 ? '등록된 레포 없음 — 관리자에게 문의' : '관리자가 등록한 레포 중 선택'"
              @update:model-value="onRepoSelected"
            >
              <template #no-option>
                <q-item>
                  <q-item-section class="text-grey-7">등록된 레포가 없습니다</q-item-section>
                </q-item>
              </template>
            </q-select>

            <q-select
              v-model="draft.githubBranch"
              :options="filteredBranchOptions"
              :disable="repoStatus !== 'ok'"
              label="브랜치"
              outlined
              dense
              use-input
              input-debounce="0"
              emit-value
              map-options
              data-test="branch-select"
              :hint="
                repoStatus === 'ok'
                  ? '입력해서 검색할 수 있습니다'
                  : repoStatus === 'notfound' || repoStatus === 'error'
                    ? repoStatusMsg
                    : '레포 선택 후 브랜치 선택 가능'
              "
              @filter="onBranchFilter"
            >
              <template #no-option>
                <q-item>
                  <q-item-section class="text-grey-7">결과 없음</q-item-section>
                </q-item>
              </template>
            </q-select>

            <!-- 참조 repo 줄 (스펙 2026-10-24 §7.2) — 레포·브랜치 선택 바로 아래. 등록 때는 아직 아무것도 받지 않으므로
                 칩은 "인터뷰 때 받음"(task-setup 맥락). "＋ 참조 추가"를 누르면 추가 폼이 칩 줄 아래에 펼쳐진다. -->
            <div data-test="task-form-refs">
              <RefRepoChips
                :items="draft.refRepos"
                editable
                context="task-setup"
                @remove="removeRef"
                @add="toggleRefAdd"
              />
              <div v-if="refAddOpen" class="ref-add-panel">
                <RefRepoAddForm :catalog="repoCatalog" :exclude-ids="refExcludeIds" @add="addRef" />
              </div>
            </div>

            <q-input v-model="draft.title" label="작업 제목" outlined dense maxlength="500" />
            <q-input
              v-model="draft.description"
              label="작업 상세"
              type="textarea"
              outlined
              autogrow
              rows="4"
            />
            <q-file
              v-model="draftFiles"
              :label="attachmentLabel"
              outlined
              dense
              multiple
              use-chips
              counter
              append
              data-test="attachment-input"
            >
              <template #prepend>
                <q-icon name="attach_file" />
              </template>
            </q-file>
          </q-card-section>
        </div>
        <q-card-actions align="right">
          <q-btn flat label="취소" @click="closeDialog" />
          <q-btn
            unelevated
            color="primary"
            icon="add_task"
            label="작업 등록"
            :loading="submitting"
            :disable="!canSubmit"
            @click="submit"
          />
        </q-card-actions>
      </q-card>
    </q-dialog>

    <DeployEnvDialog
      v-if="envTask"
      v-model="envDialog"
      :task-id="String(envTask.id)"
      :mode="envMode"
      :saved-env-vars="envTask.envVars ?? []"
      @submitted="refresh"
    />
  </q-page>
</template>

<style scoped>
/* 값은 디자인 문서 `작업 목록 카드뷰.dc.html` 1b(여유형) 그대로 */
.stage-rows { display: flex; flex-direction: column; gap: 14px; }

.stage-row {
  display: flex;
  border: 1px solid rgba(0, 0, 0, 0.12);
  border-radius: 4px;
  background: #fff;
  overflow: hidden;
}

.stage-side {
  flex: 0 0 208px;
  padding: 14px 16px;
  background: #fafafa;
  border-right: 1px solid rgba(0, 0, 0, 0.12);
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.stage-name { font-size: 17px; font-weight: 700; color: #212121; }
.stage-count { font-size: 26px; font-weight: 600; line-height: 1; }
.pipeline-seg { flex: 1; height: 5px; border-radius: 3px; }
.stage-summary { font-size: 11.5px; color: #616161; line-height: 1.5; }
.stage-oldest {
  margin-top: auto;
  display: flex;
  align-items: center;
  gap: 5px;
  font-size: 11.5px;
  color: #616161;
}
.stage-bottleneck {
  display: flex;
  align-items: center;
  gap: 4px;
  align-self: flex-start;
  font-size: 11.5px;
  font-weight: 600;
  color: #bf360c;
  background: #fff8e1;
  border: 1px solid #ffe082;
  border-radius: 3px;
  padding: 3px 7px;
}

.stage-track-wrap { flex: 1; min-width: 0; position: relative; }
.stage-track { display: flex; overflow-x: auto; padding: 14px 0; }
.stage-track::-webkit-scrollbar { height: 8px; }
.stage-track::-webkit-scrollbar-thumb { background: rgba(0, 0, 0, 0.18); border-radius: 4px; }
.stage-track::-webkit-scrollbar-track { background: transparent; }

.stage-group {
  flex: 0 0 auto;
  padding: 0 14px;
  border-right: 1px dashed rgba(0, 0, 0, 0.12);
  display: flex;
  flex-direction: column;
  gap: 9px;
}
.group-chip { font-size: 11.5px; font-weight: 600; padding: 2px 7px; border-radius: 4px; }
.group-count { font-size: 12px; font-weight: 600; color: #616161; }

.task-card {
  flex: 0 0 auto;
  width: 272px;
  border: 1px solid rgba(0, 0, 0, 0.14);
  border-radius: 6px;
  background: #fff;
  padding: 12px;
  display: flex;
  flex-direction: column;
  gap: 8px;
  box-shadow: 0 1px 3px rgba(0, 0, 0, 0.07);
  transition: box-shadow 0.15s, border-color 0.15s;
}
.task-card:hover {
  box-shadow: 0 4px 12px rgba(0, 0, 0, 0.15);
  border-color: rgba(25, 118, 210, 0.45);
}
.task-card.draggable { cursor: grab; }
.task-card.draggable:active { cursor: grabbing; }

.card-id { font-size: 12px; font-weight: 700; color: #757575; }
.card-status { font-size: 11px; font-weight: 500; padding: 2px 7px; border-radius: 4px; }
.card-cost { font-size: 11px; font-weight: 600; color: #2e7d32; padding: 2px 6px; border-radius: 4px; background: rgba(46, 125, 50, 0.08); }
.card-type { font-size: 11px; font-weight: 600; color: #455a64; padding: 2px 6px; border-radius: 4px; background: rgba(69, 90, 100, 0.1); white-space: nowrap; }
.board-elapsed--warn { color: #bf360c; font-weight: 600; }
.card-title {
  font-size: 14.5px;
  font-weight: 600;
  line-height: 1.4;
  text-decoration: none;
  color: #1976d2;
  display: -webkit-box;
  -webkit-line-clamp: 2;
  -webkit-box-orient: vertical;
  overflow: hidden;
  min-height: 41px;
}
.card-title:hover { color: #0d47a1; text-decoration: underline; }
.card-repo {
  display: flex;
  align-items: center;
  gap: 5px;
  font-size: 11.5px;
  color: #757575;
  white-space: nowrap;
  overflow: hidden;
}
.card-repo .ellipsis { overflow: hidden; text-overflow: ellipsis; }

.card-step { flex: 1; display: flex; flex-direction: column; gap: 3px; }
.card-step-bar { height: 4px; border-radius: 2px; }
.card-step-label { font-size: 11px; }

.card-age { display: flex; align-items: center; gap: 6px; font-size: 11px; color: #616161; }
.card-age-track {
  flex: 1;
  height: 3px;
  background: #eeeeee;
  border-radius: 2px;
  overflow: hidden;
}
.card-age-fill { height: 3px; border-radius: 2px; }

.card-foot {
  display: flex;
  align-items: center;
  gap: 7px;
  border-top: 1px solid rgba(0, 0, 0, 0.07);
  padding-top: 8px;
  font-size: 11.5px;
  color: #616161;
}
.card-avatar {
  width: 18px;
  height: 18px;
  border-radius: 50%;
  background: #e3f2fd;
  color: #1565c0;
  font-size: 10px;
  font-weight: 700;
  display: flex;
  align-items: center;
  justify-content: center;
}
.card-pr {
  margin-left: auto;
  display: flex;
  align-items: center;
  gap: 2px;
  font-size: 11.5px;
  text-decoration: none;
  color: #1976d2;
}

.stage-empty {
  flex: 1;
  margin: 0 14px;
  min-height: 150px;
  border: 1px dashed rgba(0, 0, 0, 0.18);
  border-radius: 6px;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 6px;
  color: #757575;
  font-size: 13px;
}
.stage-empty-hint { font-size: 11.5px; color: #757575; }

.drop-overlay {
  position: absolute;
  inset: 0;
  border: 2px dashed;
  border-radius: 4px;
  background: rgba(25, 118, 210, 0.04);
  display: flex;
  align-items: center;
  justify-content: center;
  font-size: 13px;
  font-weight: 600;
  pointer-events: none;
}
.drop-overlay.over { background: rgba(25, 118, 210, 0.1); }

.board-foot {
  display: flex;
  align-items: center;
  padding: 14px 4px 0;
  font-size: 12px;
  color: #757575;
}

/* 등록 창 참조 추가 폼 — 새 질문 화면(pages/questions/index.vue)과 같은 모양. 폼 루트는 q-menu에 넣는 용도라
   폭이 340px·여백 16px로 고정돼 있어, 칩 줄 아래 인라인에서는 줄 폭에 맞추고 윤곽선으로 다른 입력과 구분한다. */
.ref-add-panel {
  box-sizing: border-box;
  max-width: 360px;
  margin-top: 8px;
  border: 1px solid rgba(0, 0, 0, 0.12);
  border-radius: 8px;
}
.ref-add-panel :deep(.ref-add-form) {
  width: auto;
  padding: 12px;
}
</style>
