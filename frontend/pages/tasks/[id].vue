<script setup lang="ts">
import { failMsg } from '~/composables/failMessage'
import { useQuasar } from 'quasar'
import ApproveDialog from '~/components/ApproveDialog.vue'
import { fetchDbConnections } from '~/composables/dbConnections'
import { dbChipLabels, deployDbChipLabels, hasWritableSelection } from '~/composables/taskDbChips'
import { useTaskActions } from '~/composables/useTaskActions'
import { useInterviewRefDraft } from '~/composables/useInterviewRefDraft'
import type { AttachmentMeta, StageUsageView, TaskResponse } from '~/composables/taskDetailTypes'
import InterviewPanel from '~/components/InterviewPanel.vue'
import InterviewHistoryCard from '~/components/InterviewHistoryCard.vue'
import TaskProgressStepper from '~/components/tasks/TaskProgressStepper.vue'
import TaskNextAction from '~/components/tasks/TaskNextAction.vue'
import TaskDetailMobile from '~/components/tasks/TaskDetailMobile.vue'
import TaskHistoryTimeline from '~/components/tasks/TaskHistoryTimeline.vue'
import DeployEnvDialog from '~/components/tasks/DeployEnvDialog.vue'
import ImplementationRetryDialog from '~/components/tasks/ImplementationRetryDialog.vue'
import FixRequestDialog from '~/components/tasks/FixRequestDialog.vue'
import FixRequestHistory from '~/components/tasks/FixRequestHistory.vue'
import AppLogCard from '~/components/tasks/AppLogCard.vue'
import { appLogViewable } from '~/composables/appLog'
import TaskInterviewMockups from '~/components/tasks/TaskInterviewMockups.vue'
import TaskDbChanges from '~/components/tasks/TaskDbChanges.vue'
import WorkRecordCard from '~/components/tasks/WorkRecordCard.vue'
import { isRecordOnly } from '~/composables/workRecord'
import { stageSteps, nextAction, ageOf, isDbWorkPrCreated, type NextActionKind } from '~/composables/taskStages'
import { renderMarkdown } from '~/composables/useMarkdown'
import { mrNoun, mrRef } from '~/composables/mergeRequestLabel'
import { elapsedLabel, implementationModeLabel, implementationModeText } from '~/composables/implementationMode'
import {
  canFollowUp,
  canRequestFix,
  fixLimitReached,
  followUpPath,
  isBaseSyncRound,
  type FixView,
} from '~/composables/taskFix'
import { useNowTick } from '~/composables/useNowTick'
import { taskTypeLabel } from '~/composables/taskType'
import { SIMPLE_INTERVIEW_LABEL } from '~/composables/interviewMode'
import { downloadAttachment as downloadBlob } from '~/composables/attachmentDownload'
import {
  closeSteps,
  obsidianLink,
  isKeepBranchClose,
  KEEP_BRANCH_CHIP,
  patchButtonState,
  formatFileSize,
  startArtifactDownload,
  startPatchDownload,
  MAIL_STATUS_LABEL,
} from '~/composables/taskClose'
import { useOneTimeDownload, downloadErrorMessage } from '~/composables/useOneTimeDownload'
import RefRepoChips from '~/components/RefRepoChips.vue'
import TaskRefChangeMenu from '~/components/tasks/TaskRefChangeMenu.vue'
import type { InterviewStatus } from '~/composables/useInterviewStream'
// 참조 repo — 이 값을 받는 자식들(ApproveTaskSummary·ImplementationRetryDialog·TaskRefChangeMenu)이 defineProps 타입 규칙으로 쓰는 상대 경로와 맞춘다.
import { taskRefContext } from '../../composables/refRepos'

definePageMeta({ layout: 'default' })

const route = useRoute()
const $q = useQuasar()
const auth = useAuthStore()
const taskId = computed(() => route.params.id as string)

const { data: task, error, refresh } = useTaskPolling<TaskResponse>(() =>
  useApi(`/api/tasks/${taskId.value}`),
)
// 보던 작업도 없어질 수 있다(직접 작업 카드는 서버가 합치거나 지운다). 404만 그렇게 본다 — 네트워크·5xx는 앞 데이터를 두고 계속 다시 읽는다.
const notFound = computed(() => {
  const e = error.value as { statusCode?: number; response?: { status?: number }; status?: number } | null
  return (e?.statusCode ?? e?.response?.status ?? e?.status) === 404
})

// 확인창·알림·API 호출·버튼 조건은 처리함과 공용이다(composables/useTaskActions.ts) — 템플릿이 쓰는 이름으로 연결한다.
const actions = useTaskActions(task, refresh)
const {
  approveImpl: approve, retry, cancelTask, undeploy,
  requestClose, approveClose, retryClose, cancelClose, syncBase, rejectClose, skipPatch, skipArtifact, resendMail,
  approveFix, rejectFix, withdrawFix, abortFix, closeAction,
  canCancelClose, canSyncBaseNow, canSkipArtifactClose, canSkipPatchClose, canAbort, canAdminRequestCloseLost,
  baseSyncOpen, abortLabel,
} = actions

// 직접 작업 카드(설계 2026-12-26 §5.10)는 워커·배포·종료의 것을 보이지도 조회하지도 않는다. 세션이 붙은 보통 작업은 해당하지 않는다.
const recordOnly = computed(() => !!task.value && isRecordOnly(task.value))

const dbChips = ref<string[]>([])
// 배포 때 고른 DB 연결 칩 (스펙 2026-11-24) — 같은 연결 목록 조회를 같이 쓴다.
const deployDbChips = ref<string[]>([])
// 고른 연결 중 구현 단계 쓰기가 열릴 수 있는 것이 있는가(스펙 2026-11-03 §6.1) — 있을 때만 "읽기 전용" 문구를 바꾼다. 응답에 칸이 없으면 false(옛 API).
const dbWritable = ref(false)
const deployDbKey = () => (task.value?.deployDbSelection ?? []).map((s) => s.connectionId ?? '').join(',')
// 폴링이 5초마다 task 객체를 통째로 교체하므로, 값(repo·ids 키)이 바뀔 때만 다시 조회한다.
watch(
  [() => task.value?.repoCatalogId, () => task.value?.dbConnectionIds?.join(',') ?? '', deployDbKey],
  async ([repoId, key, dKey]) => {
    if (recordOnly.value) return
    const ids = task.value?.dbConnectionIds ?? []
    const selection = task.value?.deployDbSelection ?? []
    if (!ids.length && !selection.some((s) => s.connectionId != null)) {
      dbChips.value = []
      deployDbChips.value = []
      dbWritable.value = false
      return
    }
    const r = repoId ? await fetchDbConnections(repoId) : { enabled: false, items: [] }
    // 대기 중에 repo/ids가 바뀌었으면 이 응답은 버린다
    if (repoId !== task.value?.repoCatalogId || key !== (task.value?.dbConnectionIds?.join(',') ?? '') || dKey !== deployDbKey()) return
    dbChips.value = dbChipLabels(ids, r.items)
    deployDbChips.value = deployDbChipLabels(selection, r.items)
    dbWritable.value = hasWritableSelection(ids, r)
  },
  { immediate: true },
)

const subtasks = computed(() => {
  if (!task.value?.analysis?.subtasksJson) return []
  try {
    return JSON.parse(task.value.analysis.subtasksJson) as Array<
      Record<string, string>
    >
  } catch {
    return []
  }
})

const usageByStage = computed<Record<string, StageUsageView>>(() =>
  Object.fromEntries((task.value?.stageUsage ?? []).map((u) => [u.stage, u])),
)

function fmtTokens(n: number): string {
  if (n >= 1_000_000) return (n / 1_000_000).toFixed(1) + 'M'
  if (n >= 1_000) return (n / 1_000).toFixed(1) + 'k'
  return String(n)
}
function fmtCost(c: number): string {
  return '$' + (c > 0 && c < 0.01 ? c.toFixed(4) : c.toFixed(2))
}

const showApprove = ref(false)
const showImplRetry = ref(false)

function openApprove() {
  showApprove.value = true
}

// q-expansion-item은 접힌 상태에서도 콘텐츠를 always-mount(v-show)하므로, 진행 이력 카드는
// historyOpen을 별도로 두고 v-if로 TaskHistoryTimeline을 게이팅해 첫 펼침 때만 조회한다.
const historyOpen = ref(false)
// 모바일 아코디언 헤더에 건수를 보여주기 위한 값 — TaskHistoryTimeline의 loaded(count)를 받는다.
const historyCount = ref<number | null>(null)

// 승인 직후 작업을 다시 읽으면 대화형 분석 카드(#interview-card)가 생긴다 — 관리자가 바로 대화 위치를 보도록
// 스크롤까지 이어 준다(승인 팝업 UI/UX 개선 2026-09-06). useTaskPolling.refresh()는 진행 중 폴링이 있어도
// 그 뒤에 한 번 더 가져와 호출 시점 이후 데이터를 보장하므로, 스크롤 시점엔 카드가 있다.
async function onApproved() {
  await refresh()
  await nextTick()
  openInterview()
}

function onInterviewConfirmed() {
  interviewSheetOpen.value = false
  refresh()
}

// 인터뷰 중 참조 초안(세션별 시드·폴링 따라가기·답변 바디용 answerRefs·✎ 권한)은 공용 모듈이 맡는다 — 설명은 그 파일에 있다.
const { isInterviewPhase, pickedRefs, answerRefs, canChangeRefs, showRefRow } = useInterviewRefDraft(task)
// 패널의 실시간 상태(SSE, immediate emit) — "✎ 참조 변경"은 입력 대기일 때만 연다. 패널은 한 번에 하나만 마운트된다($q.screen.lt.md 분기 —
// 모바일은 대화 시트가 열려 있는 동안만이고, 그때 "✎"도 시트 안에 있다. 시트를 다시 열면 패널이 null부터 다시 알린다).
const interviewLive = ref<InterviewStatus | null>(null)
// 턴이 끝나 입력대기·계획 완료로 바뀌면 작업을 바로 다시 읽는다 — 그 턴이 고정한(또는 못 받은) 참조 상태는 같은 보고로 저장되지만
// task.refRepos는 5초 폴링 때에야 바뀌어, 계획이 SSE로 먼저 보이는 동안 확정 화면이 방금 고정된 참조를 "인터뷰에서 받지 못해 구현에
// 넘기지 않습니다"로 보였다. 처음 연결(null → 상태)은 방금 읽은 작업과 같은 시점이라 건너뛴다. refresh는 진행 중 폴링과 합쳐진다.
function onInterviewStatus(s: InterviewStatus | null) {
  const prev = interviewLive.value
  interviewLive.value = s
  if (prev !== null && s !== prev && (s === 'PLAN_READY' || s === 'AWAITING_INPUT')) refresh()
}

// 배포/재배포 환경변수 다이얼로그 (스펙 2026-10-07) — 추천 불러오기·전송은 DeployEnvDialog가 맡는다.
const envDialog = ref(false)
const envMode = ref<'deploy' | 'redeploy'>('deploy')

function openDeployDialog(mode: 'deploy' | 'redeploy') {
  envMode.value = mode
  envDialog.value = true
}

// DB 작업 PR생성에서 관리자의 주 행동은 종료 요청(스펙 2026-11-03 §6.9)이라 배포는 보조 버튼 — DB 작업도 앱을 다시 띄우고 싶을 수 있어 길은 그대로 둔다
const canAdminDeploySecondary = computed(() => auth.isAdmin && !!task.value && !recordOnly.value && isDbWorkPrCreated(task.value))

const liveLog = ref('')
let logSource: EventSource | null = null

function closeLog() {
  if (logSource) {
    logSource.close()
    logSource = null
  }
}

function openLog() {
  closeLog()
  liveLog.value = ''
  const token = auth.accessToken
  if (!token) return
  const url = `/api/tasks/${taskId.value}/logs/stream?access_token=${encodeURIComponent(token)}`
  logSource = new EventSource(url)
  logSource.addEventListener('log', (e) => {
    liveLog.value += (e as MessageEvent).data + '\n'
  })
  logSource.addEventListener('done', () => closeLog())
  logSource.onerror = () => closeLog()
}

// in-flight 진입 시 SSE 열고, 벗어나면 닫는다.
watch(
  () => task.value?.status,
  (s) => {
    if (s === 'DEPLOYING' || s === 'UNDEPLOYING') openLog()
    else closeLog()
  },
)

onUnmounted(() => closeLog())

// 배포된 앱 로그 (스펙 2026-11-03 §5) — 허용 상태이고 배포 기록이 있을 때만 카드(칸)를 보인다. 연결은 카드가 마운트될 때(= 펼칠 때)만 열린다.
// 폴링이 task 객체를 통째로 바꾸지만 이 computed는 불리언이라 값이 바뀔 때만 아래 watch가 돈다.
const appLogVisible = computed(() => !recordOnly.value && appLogViewable(task.value))
// 데스크톱 "앱 로그" 칸의 펼침. 모바일 칸의 펼침은 TaskDetailMobile이 들고 있다.
const appLogOpen = ref(false)
// 재배포·중지가 시작돼 허용 밖이 되면 접는다 — 카드가 언마운트되며 연결이 닫히고, 빌드 로그가 그 자리를 이어받는다. 다시 보여도 접힌 채다.
watch(appLogVisible, (v) => {
  if (!v) appLogOpen.value = false
})

function statusClass(status: string) {
  return (
    {
      AWAITING_APPROVAL: 'status-chip status-pending',
      INTERVIEWING: 'status-chip status-in-progress',
      INTERVIEW_INPUT: 'status-chip status-pending',
      INTERVIEW_REVIEW: 'status-chip status-completed',
      PENDING: 'status-chip status-pending',
      IN_PROGRESS: 'status-chip status-in-progress',
      COMPLETED: 'status-chip status-completed',
      FAILED: 'status-chip status-failed',
      APPROVED: 'status-chip status-approved',
      IMPLEMENTING: 'status-chip status-implementing',
      PR_CREATED: 'status-chip status-pr-created',
      IMPLEMENTATION_FAILED: 'status-chip status-impl-failed',
      DEPLOY_PENDING: 'status-chip status-deploy-pending',
      DEPLOYING: 'status-chip status-deploying',
      DEPLOYED: 'status-chip status-deployed',
      FIX_REVIEW: 'status-chip status-completed',
      DEPLOY_FAILED: 'status-chip status-deploy-failed',
      DEPLOY_LOST: 'status-chip status-deploy-lost',
      UNDEPLOY_PENDING: 'status-chip status-deploying',
      UNDEPLOYING: 'status-chip status-deploying',
      DESIGN_PENDING: 'status-chip status-approved',
      DESIGNING: 'status-chip status-implementing',
      DESIGN_REVIEW: 'status-chip status-completed',
      DESIGN_FAILED: 'status-chip status-failed',
      CANCELLED: 'status-chip status-cancelled',
    }[status] || 'status-chip'
  )
}

function formatSize(bytes: number): string {
  if (bytes >= 1024 * 1024) return `${(bytes / 1024 / 1024).toFixed(1)}MB`
  if (bytes >= 1024) return `${Math.round(bytes / 1024)}KB`
  return `${bytes}B`
}

// blob 다운로드(useApi 경유·objectURL·지연 해제·Blob 에러 본문 파싱)는 질문 세션과 공유하는
// composables/attachmentDownload.ts에 있다 (스펙 2026-09-13 §7). 여기서는 URL·파일명만 만들고 실패 알림만 띄운다.
// 파라미터 타입은 실제로 쓰는 필드(id/fileName)만 요구하는 부분집합 — 데스크톱 칩(a: AttachmentMeta)과
// 모바일 TaskDetailMobile의 download emit({id,fileName,sizeBytes}) 양쪽에서 그대로 바인딩할 수 있게 한다.
async function downloadAttachment(att: Pick<AttachmentMeta, 'id' | 'fileName'>) {
  try {
    await downloadBlob(`/api/tasks/${taskId.value}/attachments/${att.id}`, att.fileName)
  } catch (e: unknown) {
    $q.notify({ type: 'negative', message: e instanceof Error ? e.message : failMsg('다운로드') })
  }
}

// 진행 스테퍼 + 다음 할 일 배너 (스펙 2026-09-06 §4.2, 결정 6: 데스크톱도 노출) — 데스크톱/모바일 공용.
const steps = computed(() => (task.value ? stageSteps(task.value) : []))
// requesterId는 서버 AuthContext.requireUserId와 같은 값(JWT username → sub → user_id)이다.
// 숫자 user_id(auth.userId)와 비교하면 'admin' 같은 username 계정에서 항상 어긋난다.
const myRequesterId = computed(() => auth.me?.username ?? (auth.me?.user_id != null ? String(auth.me.user_id) : null))
const isOwner = computed(() => !!task.value && myRequesterId.value != null && task.value.requesterId === myRequesterId.value)
const action = computed(() => (task.value ? nextAction(task.value, auth.isAdmin, isOwner.value) : null))
// 배포 뒤 수정 요청 (스펙 2026-11-03 §6·§7) — 요청·승인·반려·철회·중단·이력. 액션은 종료 액션과 같은 POST → 알림 → 재조회 흐름이라 closeAction을 쓴다.
const showFixRequest = ref(false)
const canFixRequest = computed(() => !!task.value && !recordOnly.value && canRequestFix(task.value, auth.isAdmin, isOwner.value))
const showFollowUp = computed(() => !!task.value && !recordOnly.value && canFollowUp(task.value, auth.isAdmin, isOwner.value))
const followUpHref = computed(() => (task.value ? followUpPath(task.value) : '/tasks'))
const fixNextRound = computed(() => (task.value?.fix?.approvedRounds ?? 0) + 1)
// 상한 안내 — 한도를 다 쓴 배포 계열 작업에서만(종료된 작업은 링크만)
const fixLimitNote = computed(() => {
  const t = task.value
  if (!t?.fix || !showFollowUp.value || t.status === 'CLOSED' || !fixLimitReached(t)) return null
  return `수정 요청은 작업당 최대 ${t.fix.maxRounds}회예요 (${t.fix.approvedRounds}/${t.fix.maxRounds} 사용). 이어서 고칠 내용은 새 작업으로 등록해 주세요.`
})
// 수정 회차 진행 안내 — 열린 회차가 있을 때(승인 대기 중에는 "다음 할 일" 문구가 같은 말을 한다)
const fixBannerText = computed(() => {
  const f = task.value?.fix
  if (recordOnly.value || f?.activeRound == null) return null
  if (isBaseSyncRound(task.value as { fix?: FixView | null })) return `기준 브랜치 반영 ${f.activeRound}회차 진행 중 — 끝나면 자동으로 다시 배포됩니다`
  const mode = f.activeMode ? ` (${implementationModeLabel(f.activeMode)})` : ''
  return `수정 ${f.activeRound}회차 진행 중${mode} — 같은 브랜치에서 이어 고친 뒤 자동으로 다시 배포해요.`
})
// 기록 카드는 작업이 다시 읽혀 상태·갱신 시각·회차 수가 바뀔 때만 다시 조회한다 — 5초 폴링마다 갈아끼워지는 task 객체가 아니라 값으로 비교.
const fixHistoryKey = ref(0)
// DB 변경 카드(스펙 2026-11-03 §6.5)도 같은 때 다시 읽는다 — 마운트되며 스스로 조회하는 것도 같다.
const dbChangesKey = ref(0)
watch(
  () => {
    const t = task.value
    return t ? `${t.status}|${t.updatedAt}|${t.fix?.activeRound ?? ''}|${t.fix?.activeKind ?? ''}|${t.fix?.approvedRounds ?? ''}` : ''
  },
  (_now, before) => {
    if (before) {
      fixHistoryKey.value++ // 처음 읽힌 순간(before 없음)은 기록 카드가 마운트되며 스스로 조회한다
      dbChangesKey.value++
    }
  },
)

// 구현 방식·경과 시간 (스펙 2026-10-15 §7) — 경과는 마운트 뒤 30초마다 다시 계산(API 호출 없음)
const nowTick = useNowTick()
const elapsed = computed(() => (task.value ? elapsedLabel(task.value, nowTick.value) : null))
const modeChip = computed(() => {
  const text = task.value ? implementationModeText(task.value) : null
  return text ? `구현 방식: ${text}` : null
})
const closeStepList = computed(() => (task.value?.close ? closeSteps(task.value.close, task.value.status) : []))
const obsidianVault = useRuntimeConfig().public.obsidianVault as string
const noteHref = computed(() => obsidianLink(obsidianVault, task.value?.close?.notePath ?? null))

// 종료 산출물 (스펙 2026-10-14 §9) — 내려받기는 등록자 본인·관리자, 다시 보내기·산출물 없이 마무리는 관리자
const canDownloadArtifact = computed(() => !!task.value?.close?.artifact && (auth.isAdmin || isOwner.value))
// 메일 상태가 없을 때(close.mail null)도 다시 보낼 수 있다 — 작업종료 직후 비동기 발송이 기록 전에 끊기면(DB 오류, API 종료 중)
// 상태가 영영 안 남지만 API는 작업종료 + 산출물 보관이면 받는다. 이미 보낸 SENT만 막는다.
const canResendMail = computed(() => {
  const t = task.value
  if (!auth.isAdmin || t?.status !== 'CLOSED' || !t.close?.artifact) return false
  const mail = t.close.mail
  return mail ? ['FAILED', 'NO_ADDRESS', 'DISABLED'].includes(mail.status) : t.close.artifactMode === 'REQUIRED'
})
// 내려받기 주소 토큰은 1회용 — 연타·성공 직후 쿨다운 잠금은 useOneTimeDownload가 맡는다(산출물·부분 패치 공용 규칙).
const artifactDownload = useOneTimeDownload((id) => startArtifactDownload(id, (u, o) => useApi<{ url: string }>(u, o)))
const downloadingArtifact = artifactDownload.busy
async function downloadArtifact() {
  try {
    await artifactDownload.run(taskId.value)
  } catch (e: any) {
    // 410 = 보관 기간이 지나 서버가 파일을 정리했다(본문 메시지가 없어도 같은 안내)
    $q.notify({ type: 'negative', message: downloadErrorMessage(e) })
  }
}

// 종료 부분 패치(스펙 2026-11-10) — 내려받기는 등록자 본인·관리자, 패치 없이 마무리는 관리자
const patchState = computed(() => patchButtonState(task.value?.close))
const canDownloadPatch = computed(() => patchState.value === 'download' && (auth.isAdmin || isOwner.value))
const patchDownload = useOneTimeDownload((id) => startPatchDownload(id, (u, o) => useApi<{ url: string }>(u, o)))
async function downloadPatch() {
  try {
    await patchDownload.run(taskId.value)
  } catch (e: unknown) {
    $q.notify({ type: 'negative', message: downloadErrorMessage(e) })
  }
}
const stepCaption = computed(() => {
  const t = task.value
  if (!t) return ''
  const parts = [t.statusLabel]
  if (t.implementation?.prNumber) parts.push(mrRef(t.implementation.prUrl, t.implementation.prNumber))
  parts.push(`${ageOf(t.updatedAt)} 전 갱신`)
  return parts.join(' · ')
})
const analysisHtml = computed(() => renderMarkdown(task.value?.analysis?.markdownResult))

function scrollTo(id: string) {
  document.getElementById(id)?.scrollIntoView({ behavior: 'smooth', block: 'start' })
}
// 좁은 화면은 대화를 전체화면 시트로 연다(인라인 카드엔 열기 버튼만) — 넓은 화면은 인라인 패널로 스크롤
const interviewSheetOpen = ref(false)
function openInterview() {
  if ($q.screen.lt.md) interviewSheetOpen.value = true
  else scrollTo('interview-card')
}
function onAction(kind: NextActionKind) {
  const t = task.value
  if (!t) return
  switch (kind) {
    case 'approve-interview': return openApprove()
    case 'approve-impl': return approve()
    case 'deploy': return openDeployDialog('deploy')
    case 'redeploy': return openDeployDialog('redeploy')
    case 'retry': return retry()
    case 'open-pr': return void window.open(t.implementation?.prUrl ?? '', '_blank', 'noopener')
    case 'open-url': return void window.open(t.deployment?.deployUrl ?? '', '_blank', 'noopener')
    case 'open-interview': return openInterview()
    case 'review-design': return scrollTo('design-card')
    case 'request-close': return requestClose()
    case 'withdraw-close': return closeAction('close-request/withdraw', '종료 요청 철회')
    case 'approve-close': return approveClose()
    case 'retry-close': return retryClose()
    case 'retry-implementation': return void (showImplRetry.value = true)
    case 'approve-fix': return approveFix()
    case 'withdraw-fix': return withdrawFix()
  }
}
</script>

<template>
  <q-page padding :style="$q.screen.lt.md ? 'padding-bottom: 88px' : ''">
    <div v-if="notFound" class="text-center text-grey-7 q-pa-xl" data-test="task-not-found">
      <q-icon name="search_off" size="40px" class="q-mb-sm" />
      <div>작업을 찾을 수 없습니다. 지웠거나 다른 작업에 합쳐졌을 수 있습니다</div>
      <q-btn flat no-caps color="primary" label="작업 목록으로" class="q-mt-sm" @click="navigateTo('/tasks')" />
    </div>
    <div v-else-if="!task" class="flex flex-center q-pa-xl">
      <q-spinner-dots color="primary" size="3em" />
    </div>
    <template v-else>
      <q-breadcrumbs class="q-mb-md">
        <!-- 작업종료는 작업 목록에 없다 — 종료 작업 메뉴로 돌아간다 -->
        <q-breadcrumbs-el v-if="task.status === 'CLOSED'" to="/closed" label="종료 작업" />
        <q-breadcrumbs-el v-else to="/tasks" label="작업 목록" />
        <q-breadcrumbs-el :label="`#${task.id}`" />
      </q-breadcrumbs>

      <div class="row items-center q-mb-md">
        <div class="text-h5">{{ task.title }}</div>
        <q-space />
        <span :class="statusClass(task.status)">{{ task.statusLabel }}</span>
        <!-- 구현중 경과/상한 — 데스크톱·모바일 공용. 마운트 뒤에만 그려진다(useNowTick) -->
        <span
          v-if="elapsed"
          class="q-ml-sm text-caption impl-elapsed"
          :class="{ 'impl-elapsed--warn': elapsed.warn }"
          data-test="impl-elapsed"
        >{{ elapsed.text }}</span>
        <!-- 모델/effort/비용 칩은 데스크톱 전용 — 모바일에서는 정보 섹션(section-info)이 대신 보여준다 -->
        <div v-if="!$q.screen.lt.md" class="row items-center conv-header-chips">
          <q-chip v-if="!recordOnly" dense size="sm" outline icon="smart_toy" :label="task.model" class="q-ml-sm" />
          <q-chip v-if="!recordOnly" dense size="sm" outline icon="tune" :label="task.effort" />
          <q-chip v-if="task.taskType" dense size="sm" outline :label="taskTypeLabel(task.taskType)" data-test="task-type-chip" />
          <q-chip v-if="modeChip && !recordOnly" dense size="sm" outline icon="account_tree" :label="modeChip" data-test="impl-mode-chip" />
          <q-chip v-if="task.interviewSuperpowersEnabled === false" dense size="sm" outline :label="SIMPLE_INTERVIEW_LABEL" data-test="simple-interview-chip" />
          <q-chip v-if="task.totalCostUsd != null" dense size="sm" outline
                  icon="paid" color="primary"
                  :label="`${fmtTokens(task.totalTokens ?? 0)} 토큰 · ${fmtCost(task.totalCostUsd)}`" />
        </div>
      </div>

      <q-card flat bordered class="q-mb-md" data-test="progress-card">
        <div :class="$q.screen.lt.md ? 'column' : 'row items-stretch no-wrap'">
          <div class="col q-pa-md">
            <TaskProgressStepper :steps="steps" :caption="stepCaption" />
            <!-- 모바일 전용: 하단 액션 바 옆에 실패 사유가 없으면 안 보이므로 여기 1줄로 노출한다
                 (리뷰 파인딩 5). 데스크톱은 기존 실패 사유 카드/배포실패 배너가 이미 있으므로
                 $q.screen.lt.md로 게이트해 중복 표시를 막는다(리뷰 파인딩 5 후속). -->
            <div
              v-if="$q.screen.lt.md && task.failureReason && steps.some((s) => s.state === 'failed')"
              class="text-negative text-caption ellipsis q-mt-xs"
              data-test="failure-line"
            >
              {{ task.failureReason }}
            </div>
          </div>
          <q-separator v-if="!recordOnly" :vertical="!$q.screen.lt.md" />
          <div v-if="!recordOnly" :class="$q.screen.lt.md ? '' : 'col-4'">
            <!-- 모바일은 하단 액션 바(variant="bar")가 이미 같은 주 행동을 노출하므로 배너 쪽은
                 문구만 남긴다 — 중복 노출 정리 (리뷰 파인딩 1) -->
            <TaskNextAction :action="action" variant="banner" :hide-primary="$q.screen.lt.md" @act="onAction">
              <template #extra>
                <q-btn v-if="auth.isAdmin && task.implementation?.prUrl" outline color="primary" icon="open_in_new" :label="`${mrRef(task.implementation.prUrl, task.implementation.prNumber!)} 열기`" :href="task.implementation.prUrl" target="_blank" />
                <q-btn v-if="!$q.screen.lt.md && canAdminRequestCloseLost" outline color="primary" icon="task_alt" label="종료 요청" data-test="close-request-secondary" @click="requestClose" />
                <q-btn v-if="!$q.screen.lt.md && canAdminDeploySecondary" outline color="primary" icon="rocket_launch" label="배포" data-test="deploy-secondary" @click="openDeployDialog('deploy')" />
                <q-btn v-if="!$q.screen.lt.md && showFollowUp" outline color="primary" icon="add_circle_outline" label="새 작업으로 등록" :href="followUpHref" data-test="fix-request-new-task" />
              </template>
            </TaskNextAction>
          </div>
        </div>
      </q-card>

      <!-- 수정 요청 안내 — 데스크톱·모바일 공용. 열린 회차 안내와 상한 안내(버튼은 데스크톱 배포 카드·모바일 더 보기 메뉴) -->
      <q-banner v-if="fixBannerText" dense rounded class="q-mb-md bg-blue-1 text-blue-10" data-test="fix-round-banner">
        <template #avatar><q-icon name="build" color="primary" /></template>
        {{ fixBannerText }}
      </q-banner>
      <div v-if="fixLimitNote" class="q-mb-md text-caption text-grey-8" data-test="fix-limit-note">{{ fixLimitNote }}</div>

      <!-- 작업 종료 카드 — 데스크톱·모바일 공용(진행 카드 바로 아래). 반려·종료 취소 버튼은 모바일에서는 하단 더 보기 메뉴로 간다. -->
      <q-card v-if="task.close && !recordOnly" flat bordered class="q-mb-md" data-test="close-card">
        <q-card-section class="row items-center" style="gap: 8px">
          <q-icon name="task_alt" color="primary" size="sm" />
          <div class="text-h6">작업 종료</div>
          <q-chip v-if="isKeepBranchClose(task.close)" dense color="orange-2" text-color="orange-10" data-test="close-keep-chip">{{ KEEP_BRANCH_CHIP }}</q-chip>
          <q-space />
          <q-btn
            v-if="!$q.screen.lt.md && auth.isAdmin && task.status === 'CLOSE_REVIEW'"
            outline
            color="negative"
            icon="block"
            label="반려"
            data-test="close-reject"
            @click="rejectClose"
          />
          <q-btn
            v-if="!$q.screen.lt.md && canSyncBaseNow"
            outline
            color="primary"
            icon="merge"
            label="기준 브랜치 반영"
            data-test="close-sync-base"
            @click="syncBase"
          />
          <q-btn
            v-if="!$q.screen.lt.md && canCancelClose"
            outline
            color="grey-8"
            icon="undo"
            label="종료 취소"
            data-test="close-cancel"
            @click="cancelClose"
          />
          <q-btn
            v-if="!$q.screen.lt.md && canSkipArtifactClose"
            outline
            color="grey-8"
            icon="skip_next"
            label="산출물 없이 마무리"
            data-test="close-skip-artifact"
            @click="skipArtifact"
          />
          <q-btn
            v-if="!$q.screen.lt.md && canSkipPatchClose"
            outline
            color="grey-8"
            icon="skip_next"
            label="패치 없이 마무리"
            data-test="close-skip-patch"
            @click="skipPatch"
          />
        </q-card-section>
        <q-separator />
        <q-card-section>
          <div class="row" style="gap: 12px">
            <div v-for="s in closeStepList" :key="s.key" class="row items-center" style="gap: 4px" :data-test="`close-step-${s.key}`">
              <q-icon
                :name="s.state === 'done' ? 'check_circle' : s.state === 'failed' ? 'error' : s.state === 'current' ? 'autorenew' : s.state === 'skipped' ? 'remove_circle_outline' : 'radio_button_unchecked'"
                :color="s.state === 'done' ? 'positive' : s.state === 'failed' ? 'negative' : s.state === 'current' ? 'orange' : s.state === 'skipped' ? 'grey-7' : 'grey-5'"
              />
              <span>{{ s.label }}<template v-if="s.state === 'skipped'"> (건너뜀)</template></span>
            </div>
          </div>
          <div v-if="task.close.mergeCommitSha" class="q-mt-sm text-caption text-grey-8">
            병합 커밋 <code>{{ task.close.mergeCommitSha.slice(0, 7) }}</code>
          </div>
          <div v-if="task.close.notePath" class="q-mt-xs text-caption text-grey-8" data-test="close-note">
            옵시디언 노트
            <a v-if="noteHref" :href="noteHref">{{ task.close.notePath }}</a>
            <span v-else>{{ task.close.notePath }}</span>
          </div>
          <div v-if="patchState !== 'none'" class="q-mt-sm row items-center" style="gap: 8px" data-test="close-patch">
            <q-icon name="difference" color="grey-7" />
            <template v-if="patchState === 'download'">
              <span class="text-caption">
                부분 패치 <code>{{ task.close.patch!.name }}</code>
                <template v-if="task.close.patch!.sizeBytes != null"> · {{ formatFileSize(task.close.patch!.sizeBytes) }}</template>
                <template v-if="task.close.patch!.fileCount != null"> · 파일 {{ task.close.patch!.fileCount }}개</template>
              </span>
              <q-btn
                v-if="canDownloadPatch"
                dense
                flat
                color="primary"
                icon="download"
                label="부분 패치"
                :loading="patchDownload.busy.value"
                data-test="close-patch-download"
                @click="downloadPatch"
              />
            </template>
            <span v-else class="text-caption text-grey-7">부분 패치 — 변경 없음</span>
          </div>
          <div v-if="task.close.artifact" class="q-mt-sm row items-center" style="gap: 8px" data-test="close-artifact">
            <q-icon name="inventory_2" color="grey-7" />
            <span class="text-caption">산출물 <code>{{ task.close.artifact.name }}</code> · {{ formatFileSize(task.close.artifact.sizeBytes) }}</span>
            <q-btn
              v-if="canDownloadArtifact"
              dense
              flat
              color="primary"
              icon="download"
              label="내려받기"
              :loading="downloadingArtifact"
              data-test="close-artifact-download"
              @click="downloadArtifact"
            />
          </div>
          <div v-if="task.close.mail || canResendMail" class="q-mt-xs row items-center" style="gap: 8px" data-test="close-mail">
            <template v-if="task.close.mail">
              <q-chip dense square :color="task.close.mail.status === 'SENT' ? 'positive' : 'warning'" :text-color="task.close.mail.status === 'SENT' ? 'white' : 'dark'">
                {{ MAIL_STATUS_LABEL[task.close.mail.status] ?? task.close.mail.status }}
              </q-chip>
              <span v-if="task.close.mail.at" class="text-caption text-grey-7">{{ new Date(task.close.mail.at).toLocaleString() }}</span>
            </template>
            <span v-else class="text-caption text-grey-7" data-test="close-mail-unrecorded">메일 발송 기록 없음</span>
            <q-btn
              v-if="canResendMail"
              dense
              flat
              color="primary"
              icon="forward_to_inbox"
              label="메일 다시 보내기"
              data-test="close-mail-resend"
              @click="resendMail"
            />
          </div>
          <div v-if="usageByStage['CLOSE']" class="q-mt-xs text-caption text-grey-7">
            노트 생성 비용 {{ fmtCost(usageByStage['CLOSE'].costUsd) }}
          </div>
        </q-card-section>
      </q-card>

      <WorkRecordCard
        v-if="recordOnly"
        :task="{ id: task.id, title: task.title, status: task.status, workRecord: task.workRecord! }"
        :can-act="auth.isAdmin || isOwner"
        @changed="refresh"
      />

      <template v-if="$q.screen.lt.md">
        <TaskDetailMobile
          :task="task"
          :is-admin="auth.isAdmin"
          :steps="steps"
          :history-count="historyCount"
          :live-log="liveLog"
          :app-log-viewable="appLogVisible"
          :db-writable="dbWritable"
          :deploy-db-chips="deployDbChips"
          @retry="retry"
          @download="downloadAttachment"
        >
          <template #history>
            <TaskHistoryTimeline :task-id="task.id" @loaded="historyCount = $event" />
          </template>
          <template v-if="appLogVisible" #applog>
            <AppLogCard :key="task.id" :task-id="task.id" :viewable="appLogVisible" />
          </template>
          <template #interviews>
            <InterviewHistoryCard :task-id="task.id" :task-status="task.status" />
          </template>
          <template v-if="task.design" #design>
            <div id="design-card">
              <DesignReviewCard
                :task-id="task.id"
                :status="task.status"
                :design="task.design"
                :is-admin="auth.isAdmin"
                @refresh="refresh"
              />
            </div>
          </template>
        </TaskDetailMobile>
        <FixRequestHistory v-if="task.fix && !recordOnly" class="q-mt-md" :task-id="String(task.id)" :refresh-key="fixHistoryKey" />
        <TaskInterviewMockups
          v-if="task.implementationMockupIds?.length && task.interviewSessionId"
          class="q-mt-md"
          :session-id="task.interviewSessionId"
          :ids="task.implementationMockupIds"
        />
        <!-- DB 변경 (스펙 2026-11-03 §6.5) — 수정 요청 기록 옆. 기록이 없으면 카드 자체가 없다 -->
        <TaskDbChanges v-if="!recordOnly" class="q-mt-md" :task-id="String(task.id)" :is-admin="auth.isAdmin" :refresh-key="dbChangesKey" @changed="refresh" />
        <!-- 좁은 화면: 인라인 패널은 하단 액션 바와 겹쳐 입력이 답답하다 → 카드에는 열기 버튼만, 대화는 전체화면 시트(스펙 §4.2) -->
        <q-card v-if="isInterviewPhase && task.interviewSessionId" id="interview-card" flat bordered class="q-mt-md">
          <q-card-section class="row items-center no-wrap q-gutter-sm">
            <div class="col">
              <div class="text-subtitle1 text-weight-medium">대화형 분석</div>
              <div class="text-caption text-grey-7">{{ task.statusLabel }}</div>
            </div>
            <q-btn unelevated color="primary" icon="forum" label="대화 열기" data-test="interview-open" @click="interviewSheetOpen = true" />
          </q-card-section>
        </q-card>
        <q-dialog v-if="isInterviewPhase && task.interviewSessionId" v-model="interviewSheetOpen" maximized transition-show="slide-up" transition-hide="slide-down">
          <div class="interview-sheet column no-wrap bg-white" data-test="interview-sheet">
            <q-toolbar class="interview-sheet__bar">
              <q-btn flat round dense icon="close" aria-label="닫기" data-test="interview-sheet-close" @click="interviewSheetOpen = false" />
              <q-toolbar-title class="text-subtitle1">#{{ task.id }} 대화형 분석</q-toolbar-title>
            </q-toolbar>
            <q-separator />
            <!-- 관리자의 인터뷰 중 참조 변경 — 모바일은 정보 영역 칩 줄이 읽기 전용이라 답하는 자리(이 시트)에 같은 줄을 둔다 -->
            <template v-if="canChangeRefs">
              <div class="row items-end no-wrap task-refs interview-sheet__refs" data-test="mobile-interview-refs">
                <RefRepoChips :items="task.refRepos ?? []" :context="taskRefContext(task.status)" class="task-refs-chips" />
                <TaskRefChangeMenu
                  v-model="pickedRefs"
                  :server-refs="task.refRepos ?? []"
                  :target-catalog-id="task.repoCatalogId ?? null"
                  :disable="interviewLive !== 'AWAITING_INPUT'"
                />
              </div>
              <q-separator />
            </template>
            <InterviewPanel
              :session-id="task.interviewSessionId"
              :readonly="!auth.isAdmin"
              fill
              :answer-ref-repos="answerRefs"
              :session-ref-repos="task.refRepos ?? []"
              @status="onInterviewStatus"
              @confirmed="onInterviewConfirmed"
              @close="refresh"
            />
          </div>
        </q-dialog>
        <TaskNextAction :action="action" variant="bar" @act="onAction">
          <template #extra>
            <q-btn v-if="!recordOnly" outline color="grey-7" icon="more_vert" aria-label="더 보기" class="bar-more" data-test="bar-more">
              <q-menu anchor="top right" self="bottom right">
                <q-list style="min-width: 200px">
                  <q-item v-if="task.implementation?.prUrl" v-close-popup clickable tag="a" :href="task.implementation.prUrl" target="_blank" rel="noopener" data-test="bar-more-pr">
                    <q-item-section avatar><q-icon name="open_in_new" /></q-item-section>
                    <q-item-section>{{ mrRef(task.implementation.prUrl, task.implementation.prNumber!) }} 열기</q-item-section>
                  </q-item>
                  <q-item v-if="task.deployment?.deployUrl" v-close-popup clickable tag="a" :href="task.deployment.deployUrl" target="_blank" rel="noopener" data-test="bar-more-url">
                    <q-item-section avatar><q-icon name="open_in_new" /></q-item-section>
                    <q-item-section>접속 URL 열기</q-item-section>
                  </q-item>
                  <!-- 관리자 재배포/중지 — 모바일 상세에는 데스크톱 배포 카드의 버튼이 없어 여기로만 접근 가능했다 (리뷰 파인딩 4) -->
                  <q-item v-if="auth.isAdmin && ['DEPLOYED','DEPLOY_FAILED','DEPLOY_LOST'].includes(task.status)" v-close-popup clickable data-test="bar-more-redeploy" @click="openDeployDialog('redeploy')">
                    <q-item-section avatar><q-icon name="refresh" /></q-item-section>
                    <q-item-section>재배포</q-item-section>
                  </q-item>
                  <q-item v-if="auth.isAdmin && ['DEPLOYED','DEPLOY_LOST'].includes(task.status)" v-close-popup clickable class="text-negative" data-test="bar-more-undeploy" @click="undeploy">
                    <q-item-section avatar><q-icon name="stop" color="negative" /></q-item-section>
                    <q-item-section>중지</q-item-section>
                  </q-item>
                  <q-item v-if="canFixRequest" v-close-popup clickable data-test="bar-more-fix-request" @click="showFixRequest = true">
                    <q-item-section avatar><q-icon name="build" /></q-item-section>
                    <q-item-section>수정 요청</q-item-section>
                  </q-item>
                  <q-item v-if="showFollowUp" v-close-popup clickable tag="a" :href="followUpHref" data-test="bar-more-fix-new-task">
                    <q-item-section avatar><q-icon name="add_circle_outline" /></q-item-section>
                    <q-item-section>새 작업으로 등록</q-item-section>
                  </q-item>
                  <q-item v-if="auth.isAdmin && task.status === 'FIX_REVIEW'" v-close-popup clickable class="text-negative" data-test="bar-more-fix-reject" @click="rejectFix">
                    <q-item-section avatar><q-icon name="block" color="negative" /></q-item-section>
                    <q-item-section>수정 반려</q-item-section>
                  </q-item>
                  <q-item v-if="canAbort" v-close-popup clickable class="text-grey-8" data-test="bar-more-fix-abort" @click="abortFix">
                    <q-item-section avatar><q-icon name="stop_circle" color="grey-8" /></q-item-section>
                    <q-item-section>{{ abortLabel }}</q-item-section>
                  </q-item>
                  <q-item v-if="canAdminDeploySecondary" v-close-popup clickable data-test="bar-more-deploy" @click="openDeployDialog('deploy')">
                    <q-item-section avatar><q-icon name="rocket_launch" /></q-item-section>
                    <q-item-section>배포</q-item-section>
                  </q-item>
                  <q-item v-if="canAdminRequestCloseLost" v-close-popup clickable data-test="bar-more-close-request" @click="requestClose">
                    <q-item-section avatar><q-icon name="task_alt" /></q-item-section>
                    <q-item-section>종료 요청</q-item-section>
                  </q-item>
                  <q-item v-if="auth.isAdmin && task.status === 'CLOSE_REVIEW'" v-close-popup clickable class="text-negative" data-test="bar-more-close-reject" @click="rejectClose">
                    <q-item-section avatar><q-icon name="block" color="negative" /></q-item-section>
                    <q-item-section>종료 반려</q-item-section>
                  </q-item>
                  <q-item v-if="canSyncBaseNow" v-close-popup clickable data-test="bar-more-close-sync-base" @click="syncBase">
                    <q-item-section avatar><q-icon name="merge" /></q-item-section>
                    <q-item-section>기준 브랜치 반영</q-item-section>
                  </q-item>
                  <q-item v-if="canCancelClose" v-close-popup clickable class="text-grey-8" data-test="bar-more-close-cancel" @click="cancelClose">
                    <q-item-section avatar><q-icon name="undo" color="grey-8" /></q-item-section>
                    <q-item-section>종료 취소</q-item-section>
                  </q-item>
                  <q-item v-if="canSkipArtifactClose" v-close-popup clickable class="text-grey-8" data-test="bar-more-close-skip-artifact" @click="skipArtifact">
                    <q-item-section avatar><q-icon name="skip_next" color="grey-8" /></q-item-section>
                    <q-item-section>산출물 없이 마무리</q-item-section>
                  </q-item>
                  <q-item v-if="canSkipPatchClose" v-close-popup clickable class="text-grey-8" data-test="bar-more-close-skip-patch" @click="skipPatch">
                    <q-item-section avatar><q-icon name="skip_next" color="grey-8" /></q-item-section>
                    <q-item-section>패치 없이 마무리</q-item-section>
                  </q-item>
                  <q-item v-if="isInterviewPhase && task.interviewSessionId" v-close-popup clickable data-test="bar-more-interview" @click="onAction('open-interview')">
                    <q-item-section avatar><q-icon name="forum" /></q-item-section>
                    <q-item-section>대화 열기</q-item-section>
                  </q-item>
                  <q-item v-if="task.status === 'FAILED' || task.status === 'DESIGN_FAILED'" v-close-popup clickable data-test="bar-more-retry" @click="retry">
                    <q-item-section avatar><q-icon name="refresh" /></q-item-section>
                    <q-item-section>재시도</q-item-section>
                  </q-item>
                  <q-item v-if="task.status === 'AWAITING_APPROVAL' || task.status === 'PENDING'" v-close-popup clickable class="text-grey-8" data-test="bar-more-cancel" @click="cancelTask">
                    <q-item-section avatar><q-icon name="block" color="grey-8" /></q-item-section>
                    <q-item-section>취소</q-item-section>
                  </q-item>
                </q-list>
              </q-menu>
            </q-btn>
          </template>
        </TaskNextAction>
      </template>
      <template v-else>
      <q-card flat bordered class="q-mb-md">
        <q-card-section>
          <div class="text-caption">레포</div>
          <div>
            {{ task.repoAlias ?? task.githubRepo }}
            <q-chip dense size="sm" :label="task.githubBranch" />
            <!-- 질문 대화에서 이어 등록한 작업 (스펙 2026-10-24 §7.4) — 볼 권한이 없으면 질문 화면이 안내한다 -->
            <NuxtLink
              v-if="task.sourceQuestionId"
              :to="`/questions/${task.sourceQuestionId}`"
              class="text-caption q-ml-xs"
              data-test="source-question-link"
            >↩ 질문 #{{ task.sourceQuestionId }}에서 이어짐</NuxtLink>
            <!-- 요청 게시판의 개발 요청에서 등록한 작업 (스펙 2026-11-19 §5.4) -->
            <NuxtLink
              v-if="task.sourceRequestId"
              :to="`/requests/${task.sourceRequestId}`"
              class="text-caption q-ml-xs"
              data-test="source-request-link"
            >↩ 요청 #{{ task.sourceRequestId }}에서 이어짐</NuxtLink>
          </div>
        </q-card-section>
        <q-separator />
        <q-card-section>
          <div class="text-caption">요청 상세</div>
          <div class="md-scroll">
            <pre style="white-space: pre-wrap; margin: 0">{{ task.description }}</pre>
          </div>
        </q-card-section>
        <q-separator v-if="task.mcpsExtra && task.mcpsExtra.length" />
        <q-card-section v-if="task.mcpsExtra && task.mcpsExtra.length">
          <div class="text-caption q-mb-xs">
            분석에 주입된 추가 MCP (등록 시점 스냅샷)
          </div>
          <q-chip
            v-for="m in task.mcpsExtra"
            :key="m.name"
            color="indigo-1"
            text-color="indigo-9"
            icon="extension"
            size="sm"
            dense
            :label="`${m.name} (${m.transport})`"
            class="q-mr-xs q-mb-xs"
          >
            <q-tooltip>{{ m.url }}</q-tooltip>
          </q-chip>
        </q-card-section>
        <q-separator v-if="dbChips.length" />
        <q-card-section v-if="dbChips.length" data-test="task-db-chips">
          <!-- 쓰기 허용 연결이 있을 때만 문구를 바꾼다 — 인터뷰·디자인은 늘 읽기 전용이고 구현 단계에서만 쓰기가 열린다(스펙 §6.1) -->
          <div class="text-caption q-mb-xs" data-test="task-db-caption">
            {{ dbWritable ? 'DB 연결 (인터뷰·디자인은 읽기 전용 조회 · 구현 단계에서는 쓰기 가능)' : 'DB 연결 (읽기 전용 조회)' }}
          </div>
          <q-chip
            v-for="(label, idx) in dbChips"
            :key="idx"
            color="teal-1"
            text-color="teal-9"
            icon="storage"
            size="sm"
            dense
            :label="label"
            class="q-mr-xs q-mb-xs"
          />
        </q-card-section>
        <!-- 참조 repo (스펙 2026-10-24 §7.4) — DB 칩 줄 다음. 칩 줄은 서버 값(맥락 문구는 상태로), "✎ 참조 변경"은 인터뷰 단계의 관리자에게만 -->
        <q-separator v-if="showRefRow" />
        <q-card-section v-if="showRefRow" class="row items-end no-wrap task-refs" data-test="task-ref-chips">
          <RefRepoChips :items="task.refRepos ?? []" :context="taskRefContext(task.status)" class="task-refs-chips" />
          <TaskRefChangeMenu
            v-if="canChangeRefs"
            v-model="pickedRefs"
            :server-refs="task.refRepos ?? []"
            :target-catalog-id="task.repoCatalogId ?? null"
            :disable="interviewLive !== 'AWAITING_INPUT'"
          />
        </q-card-section>
        <q-separator v-if="task.attachments && task.attachments.length" />
        <q-card-section v-if="task.attachments && task.attachments.length">
          <div class="text-caption q-mb-xs">첨부파일</div>
          <q-chip
            v-for="a in task.attachments"
            :key="a.id"
            clickable
            color="blue-grey-1"
            text-color="blue-grey-9"
            icon="attach_file"
            size="sm"
            dense
            :label="`${a.fileName} (${formatSize(a.sizeBytes)})`"
            class="q-mr-xs q-mb-xs"
            @click="downloadAttachment(a)"
          >
            <q-tooltip>클릭하여 다운로드</q-tooltip>
          </q-chip>
        </q-card-section>
        <q-separator />
        <q-card-section v-if="task.failureReason || task.status === 'DESIGN_FAILED'">
          <div class="text-caption text-negative">실패 사유</div>
          <div class="md-scroll">
            <pre style="white-space: pre-wrap; color: #c62828; margin: 0">{{
              task.failureReason
            }}</pre>
          </div>
          <!-- 재시도는 백엔드가 분석실패(FAILED)/디자인실패(DESIGN_FAILED)만 허용 — 그 외 실패 상태는 버튼 비노출.
               디자인 재시도는 retryCount를 소비하지 않으므로(admin 수동 조작) 한도 비활성/카운트 표시 제외 -->
          <q-btn
            v-if="task.status === 'FAILED' || task.status === 'DESIGN_FAILED'"
            unelevated
            color="primary"
            icon="refresh"
            :label="
              task.status === 'DESIGN_FAILED'
                ? '재시도'
                : `재시도 (${task.retryCount}/${task.maxRetry})`
            "
            :disable="
              task.status !== 'DESIGN_FAILED' && task.retryCount >= task.maxRetry
            "
            @click="retry"
          />
        </q-card-section>
      </q-card>

      <q-card v-if="task.status === 'AWAITING_APPROVAL'" flat bordered class="q-mb-md">
        <q-card-section class="row items-center">
          <div class="text-h6">승인 대기</div>
          <q-space />
          <q-btn
            data-test="cancel-task"
            flat
            dense
            color="grey-8"
            icon="block"
            label="취소"
            class="q-mr-sm"
            @click="cancelTask"
          />
          <q-btn
            v-if="auth.isAdmin"
            data-test="approve"
            unelevated
            color="primary"
            icon="forum"
            label="승인 — 인터뷰 시작"
            @click="openApprove"
          />
        </q-card-section>
        <q-separator />
        <q-card-section class="text-grey-8">
          관리자가 승인하면 대화형 분석(인터뷰)이 시작됩니다. 승인 전에는 워커 자원을 쓰지 않습니다.
        </q-card-section>
      </q-card>

      <q-card v-if="isInterviewPhase && task.interviewSessionId" id="interview-card" flat bordered class="q-mb-md">
        <q-card-section class="text-h6">대화형 분석</q-card-section>
        <q-separator />
        <q-card-section class="q-pa-none">
          <InterviewPanel
            :session-id="task.interviewSessionId"
            :readonly="!auth.isAdmin"
            :answer-ref-repos="answerRefs"
            :session-ref-repos="task.refRepos ?? []"
            @status="onInterviewStatus"
            @confirmed="onInterviewConfirmed"
            @close="refresh"
          />
        </q-card-section>
      </q-card>

      <!-- INTERVIEW 단계 usage chip — isInterviewPhase 카드는 인터뷰 중에만 존재하므로
           (완료 후 영구 소멸) 여기, 상태와 무관하게 항상 렌더되는 영속 anchor에 배치한다. -->
      <div v-if="usageByStage['INTERVIEW']" class="row items-center q-mb-xs">
        <q-chip dense size="sm" outline icon="bolt"
                :label="`인터뷰 ${fmtTokens(usageByStage['INTERVIEW'].inputTokens)} 입력 · ${fmtTokens(usageByStage['INTERVIEW'].outputTokens)} 출력 · ${fmtCost(usageByStage['INTERVIEW'].costUsd)}`">
          <q-tooltip>
            캐시 생성 {{ fmtTokens(usageByStage['INTERVIEW'].cacheCreationTokens) }} ·
            캐시 읽기 {{ fmtTokens(usageByStage['INTERVIEW'].cacheReadTokens) }}
          </q-tooltip>
        </q-chip>
      </div>

      <!-- 지난 인터뷰 이력 — 인터뷰 phase 여부와 무관하게 항상 마운트 (카드 스스로 숨김 판단) -->
      <InterviewHistoryCard v-if="!recordOnly" :task-id="task.id" :task-status="task.status" />

      <!-- 구현에 넘긴 인터뷰 목업 — 링크만(스펙 2026-11-03 인터뷰 목업 §6) -->
      <TaskInterviewMockups
        v-if="task.implementationMockupIds?.length && task.interviewSessionId"
        :session-id="task.interviewSessionId"
        :ids="task.implementationMockupIds"
      />

      <!-- 구현 결과 카드 (PR 생성 또는 구현 실패 시 노출) -->
      <q-card
        v-if="task.implementation"
        flat
        bordered
        class="q-mb-md"
        :class="task.status === 'PR_CREATED' ? 'bg-green-1' : 'bg-red-1'"
      >
        <q-card-section class="row items-center">
          <div class="text-h6">
            <q-icon
              :name="task.status === 'PR_CREATED' ? 'merge_type' : 'error'"
              :color="task.status === 'PR_CREATED' ? 'positive' : 'negative'"
              class="q-mr-sm"
            />
            구현 결과
          </div>
          <q-space />
          <q-chip v-if="usageByStage['IMPLEMENTATION']" dense size="sm" outline icon="bolt"
                  class="q-mr-sm"
                  :label="`${fmtTokens(usageByStage['IMPLEMENTATION'].inputTokens)} 입력 · ${fmtTokens(usageByStage['IMPLEMENTATION'].outputTokens)} 출력 · ${fmtCost(usageByStage['IMPLEMENTATION'].costUsd)}`">
            <q-tooltip>
              캐시 생성 {{ fmtTokens(usageByStage['IMPLEMENTATION'].cacheCreationTokens) }} ·
              캐시 읽기 {{ fmtTokens(usageByStage['IMPLEMENTATION'].cacheReadTokens) }}
            </q-tooltip>
          </q-chip>
          <q-btn
            v-if="task.implementation.prUrl"
            unelevated
            color="primary"
            icon="open_in_new"
            :label="mrRef(task.implementation.prUrl, task.implementation.prNumber!)"
            :href="task.implementation.prUrl"
            target="_blank"
          />
        </q-card-section>
        <q-separator />
        <q-card-section v-if="task.implementation.prUrl">
          <div class="text-caption">{{ mrNoun(task.implementation.prUrl) }} URL</div>
          <a :href="task.implementation.prUrl" target="_blank">{{
            task.implementation.prUrl
          }}</a>
          <div class="text-caption q-mt-sm">브랜치</div>
          <code>{{ task.implementation.headBranch }}</code>
          <span v-if="task.implementation.headSha" class="text-caption q-ml-sm">
            @ {{ task.implementation.headSha.slice(0, 7) }}
          </span>
        </q-card-section>
        <q-card-section v-else-if="task.implementation.headBranch">
          <div class="text-caption text-negative">
            구현 실패 — 일부 진행됨 (브랜치까지)
          </div>
          <div>
            브랜치: <code>{{ task.implementation.headBranch }}</code>
            <span
              v-if="task.implementation.headSha"
              class="text-caption q-ml-sm"
            >
              @ {{ task.implementation.headSha.slice(0, 7) }}
            </span>
          </div>
        </q-card-section>
        <q-expansion-item
          v-if="task.implementation.implementationLog"
          icon="terminal"
          label="구현 로그 (디버그)"
          header-class="text-grey-9"
          dense
        >
          <q-card-section>
            <div class="md-scroll">
              <pre
                style="
                  white-space: pre-wrap;
                  max-height: 400px;
                  overflow: auto;
                  font-size: 11px;
                  font-family: 'Menlo', monospace;
                  margin: 0;
                "
                >{{ task.implementation.implementationLog }}</pre
              >
            </div>
          </q-card-section>
        </q-expansion-item>
      </q-card>

      <!-- DB 변경 카드 (스펙 2026-11-03 §6.5) — 구현 결과 카드 뒤. 구현이 PR 없이 실패했어도 쓴 SQL이 있으면 보이도록 구현 결과 카드 조건과 따로 둔다 -->
      <TaskDbChanges v-if="!recordOnly" :task-id="String(task.id)" :is-admin="auth.isAdmin" :refresh-key="dbChangesKey" @changed="refresh" />

      <!-- 배포 카드 -->
      <q-card
        v-if="!recordOnly && (task.status === 'PR_CREATED' || task.deployment || task.status === 'FIX_REVIEW' || task.fix?.activeRound != null)"
        flat
        bordered
        class="q-mb-md"
      >
        <q-card-section class="row items-center q-gutter-sm">
          <q-icon name="rocket_launch" color="primary" size="sm" />
          <div class="text-h6">배포</div>
          <q-space />
          <q-btn
            v-if="auth.isAdmin && task.status === 'PR_CREATED'"
            unelevated
            color="primary"
            icon="rocket_launch"
            label="배포"
            @click="openDeployDialog('deploy')"
          />
          <q-chip
            v-if="
              task.status === 'DEPLOYING' ||
              task.status === 'DEPLOY_PENDING' ||
              task.status === 'UNDEPLOY_PENDING' ||
              task.status === 'UNDEPLOYING'
            "
            color="warning"
            text-color="dark"
            >{{ task.statusLabel }}</q-chip
          >
          <template
            v-if="
              auth.isAdmin &&
              (task.status === 'DEPLOYED' ||
                task.status === 'DEPLOY_FAILED' ||
                task.status === 'DEPLOY_LOST')
            "
          >
            <q-btn
              unelevated
              color="primary"
              icon="refresh"
              label="재배포"
              @click="openDeployDialog('redeploy')"
            />
            <q-btn
              v-if="task.status === 'DEPLOYED' || task.status === 'DEPLOY_LOST'"
              color="negative"
              icon="stop"
              label="중지"
              outline
              @click="undeploy"
            />
          </template>
          <!-- 수정 요청 (스펙 2026-11-03 §6) — 등록자·관리자의 보조 버튼. 반려는 관리자, 수정 중단은 회차의 구현실패에서 관리자만 -->
          <q-btn
            v-if="canFixRequest"
            outline
            color="primary"
            icon="build"
            label="수정 요청"
            data-test="fix-request-open"
            @click="showFixRequest = true"
          />
          <q-btn
            v-if="auth.isAdmin && task.status === 'FIX_REVIEW'"
            outline
            color="negative"
            icon="block"
            label="반려"
            data-test="fix-reject"
            @click="rejectFix"
          />
          <q-btn
            v-if="canAbort"
            outline
            color="grey-8"
            icon="stop_circle"
            :label="abortLabel"
            data-test="fix-abort"
            @click="abortFix"
          />
        </q-card-section>

        <q-banner
          v-if="task.status === 'DEPLOY_LOST'"
          dense
          class="bg-orange-1 text-deep-orange-10"
        >
          <template #avatar>
            <q-icon name="warning" color="deep-orange-10" />
          </template>
          배포 컨테이너가 실행 중이 아닙니다 (도커 데몬 재시작 등). 접속 URL이
          응답하지 않으면 재배포하세요. 컨테이너가 다시 살아나면 자동으로
          배포완료로 복귀합니다.
        </q-banner>

        <q-separator v-if="task.deployment && task.deployment.deployUrl" />
        <q-card-section v-if="task.deployment && task.deployment.deployUrl">
          <div class="text-caption text-grey-7">접속 URL</div>
          <a :href="task.deployment.deployUrl" target="_blank" rel="noopener">{{
            task.deployment.deployUrl
          }}</a>
          <div class="text-caption q-mt-xs">
            포트 <code>{{ task.deployment.deployHostPort }}</code> · 이미지
            <code>{{ task.deployment.deployImage }}</code>
            <span v-if="task.deployment.deployedAt">
              ·
              {{ new Date(task.deployment.deployedAt).toLocaleString() }}</span
            >
          </div>
        </q-card-section>

        <q-separator v-if="deployDbChips.length" />
        <q-card-section v-if="deployDbChips.length">
          <q-chip
            v-for="(label, idx) in deployDbChips"
            :key="`${idx}-${label}`"
            dense
            color="teal-1"
            text-color="teal-9"
            icon="storage"
            data-test="task-deploy-db-chip"
          >
            배포 DB: {{ label }}
          </q-chip>
        </q-card-section>

        <q-separator v-if="task.envVars && task.envVars.length" />
        <q-card-section v-if="task.envVars && task.envVars.length">
          <div class="text-caption text-grey-7 q-mb-xs">환경변수</div>
          <div v-for="(e, i) in task.envVars" :key="i" class="text-body2">
            <code>{{ e.key }}</code> =
            <span v-if="e.secret" class="text-grey-7">••••••</span>
            <code v-else>{{ e.value }}</code>
          </div>
        </q-card-section>

        <!-- 앱 로그 (스펙 2026-11-03 §5) — q-expansion-item은 접힌 상태에도 슬롯을 마운트하므로 v-if로 펼칠 때만 카드(= 연결)를 만든다 -->
        <q-separator v-if="appLogVisible" />
        <q-card-section v-if="appLogVisible">
          <q-expansion-item v-model="appLogOpen" dense icon="terminal" label="앱 로그" data-test="app-log-desktop">
            <AppLogCard v-if="appLogOpen" :key="task.id" :task-id="task.id" :viewable="appLogVisible" />
          </q-expansion-item>
        </q-card-section>

        <q-separator v-if="task.status === 'DEPLOYING' || task.status === 'UNDEPLOYING'" />
        <q-card-section v-if="task.status === 'DEPLOYING' || task.status === 'UNDEPLOYING'">
          <div class="text-caption text-grey-7 q-mb-xs">실시간 로그</div>
          <pre class="deploy-log">{{ liveLog || '로그 대기 중…' }}</pre>
        </q-card-section>

        <q-separator v-if="task.status === 'DEPLOY_FAILED'" />
        <q-card-section v-if="task.status === 'DEPLOY_FAILED'">
          <q-banner class="bg-red-1 text-red-9">배포 실패: {{ task.failureReason }}</q-banner>
          <pre v-if="task.deployment && task.deployment.deployLog" class="deploy-log">{{ task.deployment.deployLog }}</pre>
        </q-card-section>

        <q-separator v-if="task.status === 'DEPLOYED' && task.deployment && task.deployment.deployLog" />
        <q-card-section v-if="task.status === 'DEPLOYED' && task.deployment && task.deployment.deployLog">
          <q-expansion-item dense label="배포 로그" icon="article">
            <pre class="deploy-log">{{ task.deployment.deployLog }}</pre>
          </q-expansion-item>
        </q-card-section>
      </q-card>

      <FixRequestHistory v-if="task.fix && !recordOnly" :task-id="String(task.id)" :refresh-key="fixHistoryKey" />

      <div v-if="usageByStage['DESIGN']" class="row items-center q-mb-xs">
        <q-chip dense size="sm" outline icon="bolt"
                :label="`${fmtTokens(usageByStage['DESIGN'].inputTokens)} 입력 · ${fmtTokens(usageByStage['DESIGN'].outputTokens)} 출력 · ${fmtCost(usageByStage['DESIGN'].costUsd)}`">
          <q-tooltip>
            캐시 생성 {{ fmtTokens(usageByStage['DESIGN'].cacheCreationTokens) }} ·
            캐시 읽기 {{ fmtTokens(usageByStage['DESIGN'].cacheReadTokens) }}
          </q-tooltip>
        </q-chip>
      </div>
      <div id="design-card">
        <DesignReviewCard
          v-if="task.design"
          :task-id="task.id"
          :status="task.status"
          :design="task.design"
          :is-admin="auth.isAdmin"
          @refresh="refresh"
        />
      </div>

      <q-card v-if="task.analysis" flat bordered>
        <q-card-section class="row items-center q-gutter-sm">
          <div class="text-h6">분석 결과</div>
          <q-chip v-if="usageByStage['ANALYSIS']" dense size="sm" outline icon="bolt"
                  :label="`${fmtTokens(usageByStage['ANALYSIS'].inputTokens)} 입력 · ${fmtTokens(usageByStage['ANALYSIS'].outputTokens)} 출력 · ${fmtCost(usageByStage['ANALYSIS'].costUsd)}`">
            <q-tooltip>
              캐시 생성 {{ fmtTokens(usageByStage['ANALYSIS'].cacheCreationTokens) }} ·
              캐시 읽기 {{ fmtTokens(usageByStage['ANALYSIS'].cacheReadTokens) }}
            </q-tooltip>
          </q-chip>
          <q-space />
          <!-- 승인 상태 chip -->
          <q-chip
            v-if="task.analysis.approved"
            color="positive"
            text-color="white"
            icon="check"
            :label="
              task.status === 'APPROVED' ? '승인됨 (구현 대기)' : '승인됨'
            "
            dense
          />
          <!-- 구현 승인/시작 버튼: admin이고 status=COMPLETED일 때 (승인 여부 무관) -->
          <!-- - 미승인: 1차 승인 + 큐잉 → '구현 승인' -->
          <!-- - 이미 승인됨(구 데이터): status만 APPROVED로 전이 → '구현 시작' -->
          <q-btn
            v-if="auth.isAdmin && task.status === 'COMPLETED'"
            unelevated
            color="positive"
            icon="rocket_launch"
            :label="task.analysis.approved ? '구현 시작' : '구현 승인'"
            @click="approve"
          >
            <q-tooltip>
              {{
                task.analysis.approved
                  ? '이미 승인된 작업입니다. 클릭하면 즉시 구현 큐에 진입합니다.'
                  : '승인 시 즉시 워커가 worktree에서 구현 + Draft PR/MR 생성'
              }}
            </q-tooltip>
          </q-btn>
        </q-card-section>
        <q-separator />
        <q-card-section>
          <div class="text-caption">
            소요 시간: {{ task.analysis.durationMs }} ms
          </div>
          <div class="md-scroll markdown" data-test="analysis-markdown" v-html="analysisHtml" />
        </q-card-section>
        <q-separator />
        <q-card-section v-if="subtasks.length">
          <div class="text-subtitle1 q-mb-sm">Subtask 분해</div>
          <q-list dense bordered>
            <q-item v-for="(s, idx) in subtasks" :key="idx">
              <q-item-section>
                <q-item-label>{{ idx + 1 }}. {{ s.title }}</q-item-label>
                <q-item-label caption>{{ s.summary }}</q-item-label>
                <q-item-label caption>
                  파일: <code>{{ s.files }}</code> · LoC: {{ s.estimatedLoc }}
                  · 위험도:
                  <q-chip dense size="sm" :label="s.risk" />
                </q-item-label>
              </q-item-section>
            </q-item>
          </q-list>
        </q-card-section>
      </q-card>

      <q-card flat bordered class="q-mt-md">
        <q-expansion-item v-model="historyOpen" icon="history" label="진행 이력" header-class="text-subtitle1" data-test="history-desktop">
          <TaskHistoryTimeline v-if="historyOpen" :task-id="task.id" />
        </q-expansion-item>
      </q-card>
      </template>

      <template v-if="!recordOnly">
        <ApproveDialog v-model="showApprove" :task="task" @approved="onApproved" />

        <ImplementationRetryDialog
          v-model="showImplRetry"
          :task-id="String(task.id)"
          :current-mode="task.fix?.activeRound != null ? (task.fix.activeMode ?? 'REVIEW') : (task.implementationMode ?? 'DIRECT')"
          :ref-repos="task.refRepos ?? []"
          :failure-reason="task.failureReason"
          :fix-round="task.fix?.activeRound ?? null"
          :fix-kind="task.fix?.activeKind ?? null"
          @submitted="refresh"
        />

        <FixRequestDialog
          v-model="showFixRequest"
          :task-id="String(task.id)"
          :is-admin="auth.isAdmin"
          :next-round="fixNextRound"
          :max-rounds="task.fix?.maxRounds ?? 0"
          @submitted="refresh"
        />

        <DeployEnvDialog
          v-model="envDialog"
          :task-id="taskId"
          :mode="envMode"
          :saved-env-vars="task.envVars ?? []"
          @submitted="refresh"
        />
      </template>

    </template>
  </q-page>
</template>

<style scoped>
.bar-more {
  min-width: 44px;
  min-height: 44px;
}
.interview-sheet {
  height: 100%;
  padding-bottom: env(safe-area-inset-bottom);
}
.interview-sheet__bar {
  min-height: 52px;
  padding-top: env(safe-area-inset-top);
}
/* 시트의 참조 줄은 내용 높이만 — 남는 높이는 아래 대화 패널(fill)이 쓴다 */
.interview-sheet__refs {
  flex: none;
  padding: 8px 16px;
}
.impl-elapsed {
  color: #757575;
}
.impl-elapsed--warn {
  color: #bf360c;
  font-weight: 600;
}
/* 참조 repo 줄: 칩 줄은 내용 폭만큼만 차지하고("✎ 참조 변경"이 칩 바로 옆에 붙는다), 좁으면 남는 폭까지 줄어 칩이 줄바꿈한다 */
.task-refs {
  gap: 8px;
}
.task-refs-chips {
  flex: 0 1 auto;
  min-width: 0;
}
</style>
