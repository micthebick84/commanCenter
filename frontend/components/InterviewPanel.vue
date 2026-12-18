<script setup lang="ts">
import { toRaw, useSlots } from 'vue'
import { failMsg } from '~/composables/failMessage'
import { useQuasar } from 'quasar'
import { useInterviewStream } from '~/composables/useInterviewStream'
import type { InterviewStatus, InterviewSnapshot } from '~/composables/useInterviewStream'
import { useAutoScroll } from '~/composables/useAutoScroll'
import { interviewStatusLabel, type SessionKind } from '~/composables/interviewLabels'
import { downloadAttachment as downloadBlob } from '~/composables/attachmentDownload'
import ChatBubble from '~/components/chat/ChatBubble.vue'
import A2uiSurface from '~/components/chat/A2uiSurface.vue'
import TypingIndicator from '~/components/chat/TypingIndicator.vue'
import PendingBubble from '~/components/chat/PendingBubble.vue'
import ImplementationModePicker from '~/components/ImplementationModePicker.vue'
import { DEFAULT_IMPLEMENTATION_MODE, type ImplementationMode } from '~/composables/implementationMode'
import RefRepoChips from '~/components/RefRepoChips.vue'
import MockupCard from '~/components/interview/MockupCard.vue'
import MockupList from '~/components/interview/MockupList.vue'
import {
  defaultMockupSelection,
  excludedPlanMockups,
  mockupLabel,
  MAX_CONFIRM_MOCKUPS,
  type MockupSummary,
} from '~/composables/interviewMockups'
import { canRequestPlanFix, PLAN_FIX_PLACEHOLDER, PLAN_FIX_SEND } from '~/composables/interviewMode'
import {
  decidedForTurn,
  decidedLine,
  pendingForTurn,
  upsertSuggestion,
  type SessionSuggestion,
} from '~/composables/sessionSuggest'
// defineProps 타입이므로 상대 경로 — vitest는 .nuxt 없이 돌아 SFC 매크로 타입의 `~/` import를 못 푼다.
import { splitConfirmRefs, type RefRepoInput, type RefRepoView } from '../composables/refRepos'
import { composeAnswer, newValues, parseSurface, type FormValues, type ParsedSurface } from '../composables/a2uiForm'

const props = defineProps<{
  sessionId: number
  model?: string
  effort?: string
  readonly?: boolean
  /** 'QUESTION'이면 Q&A 모드 — /api/questions 경로, 설계·플랜 컬럼 미렌더, 질문 문맥 문구 (스펙 2026-08-30 §7). */
  kind?: SessionKind
  /** 질문 채팅 셸이 헤더(상태/비용/종료)를 직접 그릴 때 — 상태 바의 배지·칩·버튼을 숨긴다(터미널 배너는 유지). 스펙 2026-09-05 §2. */
  hideStatusBar?: boolean
  /** 부모 column을 채운다(70vh 고정 높이 대신). 질문 채팅 셸 전용. */
  fill?: boolean
  /**
   * INTERVIEW 전용 — 기본 입력창(슬롯 없음) 전송에 실을 참조 repo (작업 스펙 2026-10-24 §7.4). 작업 상세가 "✎ 참조 변경"으로 초안을
   * 바꿨을 때만 배열을 넘긴다: 배열이면 그대로(`[]` = 전부 해제), null·생략이면 키 없음(= 유지). 슬롯 send(extra)의 refRepos가 우선한다.
   */
  answerRefRepos?: RefRepoInput[] | null
  /** 확정 화면 분류용 세션 참조(커밋·사유 포함) — 패널은 폴링이 없어 작업 상세가 폴링하는 값을 받는다 (작업 스펙 2026-10-24 §7.5). */
  sessionRefRepos?: RefRepoView[]
  /** 입력창 글을 바깥에서 묶는다(처리함) — 주면 마운트 때 입력창을 이 값으로 채우고 바뀔 때마다 update:draft를 보낸다. 안 주면 내보내지 않는다. */
  draft?: string
  /**
   * 입력 폼에 쓰던 값을 바깥에서 묶는다(처리함) — 턴 seq → 값. draft와 같은 규칙: 주면 마운트 때 이 값으로 채우고 바뀔 때마다
   * update:formDraft로 전체를 보낸다. 안 주면(작업 상세·질문 화면) 내보내지 않고 컴포넌트 안에서만 쓴다.
   */
  formDraft?: Record<number, FormValues>
}>()
const emit = defineEmits<{
  (e: 'confirmed', taskId: number): void
  (e: 'close'): void
  /** SSE 상태 변화 — 셸 헤더 배지가 폴링(5초)보다 먼저 반영하도록. immediate. */
  (e: 'status', status: InterviewStatus | null): void
  /** 작업 인터뷰(질문 세션 아님)의 답변·계획 고쳐 달라기 전송이 성공한 직후 한 번 — 처리함이 다음 건으로 넘어가는 신호. */
  (e: 'answered'): void
  (e: 'update:draft', value: string): void
  (e: 'update:formDraft', value: Record<number, FormValues>): void
}>()

const isQuestion = computed(() => props.kind === 'QUESTION')
const apiBase = computed(() => (isQuestion.value ? '/api/questions' : '/api/interviews'))
// 문맥 문구 — 인터뷰/질문 분기를 한 곳에 모은다.
const ui = computed(() =>
  isQuestion.value
    ? {
        send: '추가 질문',
        placeholder: '추가 질문을 입력하세요…',
        cancel: '세션 종료',
        cancelTitle: '질문 세션을 종료할까요?',
        cancelBody: '종료 후에는 추가 질문을 할 수 없습니다. 지금까지의 문답은 읽기 전용으로 남습니다.',
        cancelConfirm: '종료하기',
        preparing: '답변을 준비 중입니다…',
        starting: '질문 세션을 시작합니다…',
        expired: '세션이 만료되었습니다. 새 질문 세션을 열어 주세요.',
        cancelled: '질문 세션이 종료되었습니다.',
        failed: '답변 실패',
      }
    : {
        send: '전송',
        placeholder: '답변을 입력하세요…',
        cancel: '대화 취소',
        cancelTitle: '진행 중인 분석을 취소할까요?',
        cancelBody: '지금까지의 대화와 분석 진행 상황이 사라집니다. 작업은 등록되지 않습니다.',
        cancelConfirm: '취소하기',
        preparing: '첫 질문을 준비 중입니다…',
        starting: '인터뷰를 시작합니다…',
        expired: '세션이 만료되었습니다. 다시 인터뷰를 시작해 주세요.',
        cancelled: '인터뷰가 취소되었습니다.',
        failed: '인터뷰 실패',
      },
)

// 질문 세션: 끊긴 사이에 온 제안·상태 변경은 서버 replay에 없다 → 다시 열리면 스냅샷을 받아 제안만 채운다(실패는 무시, 스트림은 계속).
const stream = useInterviewStream({
  onReconnected: () => {
    if (!isQuestion.value) return
    useApi<InterviewSnapshot>(`${apiBase.value}/${props.sessionId}`)
      .then((snapshot) => stream.hydrateSuggestions(snapshot))
      .catch(() => {})
  },
})
const { connState, status, turns, designSections, plan, error, pending, mockups, suggestions } = stream

// 질문 턴에 묶인 목업 — turnSeq별로 n 순. 말풍선 아래 카드로 그린다(계획 턴 목업은 목록에만).
const cardsBySeq = computed(() => {
  const map = new Map<number, MockupSummary[]>()
  for (const m of mockups.value) {
    if (m.turnKind !== 'question' || m.turnSeq == null) continue
    const bucket = map.get(m.turnSeq)
    if (bucket) bucket.push(m)
    else map.set(m.turnSeq, [m])
  }
  for (const b of map.values()) b.sort((a, c) => a.n - c.n)
  return map
})

// Narrow-screen tab fallback ('chat' | 'design').
const activeTab = ref<'chat' | 'design'>('chat')

const $q = useQuasar()
const answer = ref(props.draft ?? '')
// draft를 준 경우에만 입력창 변화를 알린다(전송 뒤 비워진 것 포함). 안 주면 예전과 같다.
watch(answer, (v) => {
  if (props.draft !== undefined) emit('update:draft', v)
})
const sending = ref(false)

// 마지막 미답변 assistant 질문의 seq (idempotency용 replyToSeq).
const lastQuestionSeq = computed(() => {
  for (let i = turns.value.length - 1; i >= 0; i--) {
    if (turns.value[i].role === 'assistant' && turns.value[i].kind === 'question') {
      return turns.value[i].seq
    }
  }
  return null
})

// 대화 중 제안(스펙 2026-11-22 §5·§8) — 질문 세션만. 누를 수 있는 것은 가장 최근 답변의 PENDING뿐이고,
// 지난 답변의 제안은 상태와 무관하게(남은 PENDING도 '연결하지 않음'으로) 한 줄로만 남는다.
const slots = useSlots()
function suggestPending(seq: number): SessionSuggestion[] {
  if (!isQuestion.value || seq !== lastQuestionSeq.value || !slots.suggest) return []
  return pendingForTurn(suggestions.value, seq)
}
function suggestLines(seq: number): string[] {
  if (!isQuestion.value) return []
  const list =
    seq === lastQuestionSeq.value
      ? decidedForTurn(suggestions.value, seq)
      : suggestions.value.filter((s) => s.turnSeq === seq)
  return list.map(decidedLine)
}
// 간단 인터뷰 입력 폼(스펙 2026-12-03 §5.5·§5.6) — 가장 최근 질문 턴에, 입력 대기일 때만. 질문 세션·열람 전용에는 그리지 않는다.
// 입력창이 열리는 다른 경우(canInput의 계획 고쳐 달라기)는 질문에 답하는 자리가 아니므로 status를 직접 본다.
// surface는 모델이 쓴 글에서 나온 값이라 parseSurface가 통과시킨 것만 그린다 — 검증에 실패하면 폼 없이 질문 글만 보인다.
// 그릴 폼은 한 번에 하나뿐이라 그것만 계산해 둔다(입력·재렌더마다 다시 검증하지 않는다).
const activeForm = computed(() => {
  if (isQuestion.value || props.readonly || status.value !== 'AWAITING_INPUT') return null
  const seq = lastQuestionSeq.value
  if (seq == null) return null
  const surface = parseSurface(toRaw(turns.value.find((t) => t.seq === seq)?.surface))
  return surface ? { seq, surface, empty: newValues(surface) } : null
})
function formFor(seq: number): ParsedSurface | null {
  return activeForm.value?.seq === seq ? activeForm.value.surface : null
}

// 폼 값 — 턴 seq별. 처리함은 건을 오갈 때 패널을 다시 마운트하므로 formDraft로 시드한다(바깥 맵의 객체를 직접 바꾸지 않게 얕게 복사).
// 값이 없는 턴은 빈 값(activeForm.empty)을 보여 주고, 사용자가 편집해야 저장한다.
const formValues = reactive<Record<number, FormValues>>({ ...props.formDraft })
function formValuesOf(seq: number): FormValues {
  return formValues[seq] ?? activeForm.value?.empty ?? {}
}
// formDraft를 준 경우에만 값 변화를 알린다(보낸 뒤 비워진 것 포함). 안 주면 내보내지 않는다.
function notifyFormDraft() {
  if (props.formDraft !== undefined) emit('update:formDraft', { ...toRaw(formValues) })
}
function onFormInput(seq: number, values: FormValues) {
  formValues[seq] = values
  notifyFormDraft()
}
async function onFormSubmit(seq: number) {
  const form = activeForm.value
  // 이미 보내는 중이면 무시 — 렌더러는 props로 내려간 sending만 보는데 그 값은 다시 그려져야 바뀐다. sendAnswer는 sending을 동기로 켜므로
  // (첫 await 전) 같은 틱의 두 번째 호출은 여기서 막힌다. 그래서 sendAnswer 호출 앞에 await를 두지 않는다.
  if (!form || form.seq !== seq || sending.value) return
  // 합성한 글은 입력창 글과 따로 간다(sendAnswer의 text 규칙) — 쓰던 입력창 글은 그대로다. 실패(409 등)면 값을 남긴다.
  const ok = await sendAnswer({ text: composeAnswer(form.surface, formValuesOf(seq)) })
  if (!ok) return
  delete formValues[seq]
  notifyFormDraft()
}

// footer 슬롯은 쓸 것이 있을 때만 — 있으면 ChatBubble이 말풍선 마크업을 감싸므로 폼도 목업도 없는 INTERVIEW는 예전 그대로다.
function hasFooter(seq: number, role: string): boolean {
  if (cardsBySeq.value.get(seq)?.length) return true
  if (role !== 'assistant') return false
  if (formFor(seq)) return true
  return suggestPending(seq).length > 0 || suggestLines(seq).length > 0
}

// 제안 닫기 — 제안마다 POST하고 응답으로 바꾼다. 409(이미 처리됨)는 조용히 넘긴다(실제 상태는 SSE가 가져온다),
// 그 밖의 실패는 한 번만 알린다.
async function dismissSuggestions(ids: number[]): Promise<void> {
  let failed: unknown = null
  for (const id of ids) {
    try {
      const res = await useApi<SessionSuggestion>(`${apiBase.value}/${props.sessionId}/suggestions/${id}/dismiss`, {
        method: 'POST',
      })
      if (res && typeof res === 'object' && typeof res.id === 'number') {
        suggestions.value = upsertSuggestion(suggestions.value, res)
      }
    } catch (e: unknown) {
      const err = e as { statusCode?: number; status?: number; response?: { status?: number } } | null
      const st = err?.statusCode ?? err?.response?.status ?? err?.status
      if (st !== 409 && failed == null) failed = e
    }
  }
  if (failed != null) {
    const e = failed as { data?: { message?: string } }
    $q.notify({ type: 'negative', message: e?.data?.message ?? failMsg('제안 닫기') })
  }
}

// 계획 고쳐 달라기의 낙관적 턴 seq — 지금까지의 모든 턴 뒤에 놓는다. turns에는 design 턴이 없어 길이로 잡으면 뒤의 답변 앞으로 밀리고,
// 정수 seq(서버 턴)와 겹치면 pushTurn이 그 턴을 중복으로 버리므로, 마지막 턴과 다음 정수의 중간(여러 번 고쳐도 서로 다른 소수)으로 잡는다.
function seqAfterAllTurns(): number {
  const last = Math.max(0, ...turns.value.map((t) => t.seq))
  return (last + Math.floor(last) + 1) / 2
}

// 세션의 인터뷰 방식 — 마운트 스냅샷에서만 채운다. 스냅샷이 실패하면 null이고 켬으로 본다(계획 고쳐 달라기가 닫힌 채 — 지금 동작).
const sessionSuperpowers = ref<boolean | null>(null)
// 계획 고쳐 달라기(스펙 2026-11-03 간단 인터뷰 §4.1·§6) — 간단 인터뷰(끔)로 나온 계획(PLAN_READY)에만 답변창이 열린다.
const planFix = computed(() => canRequestPlanFix(status.value, sessionSuperpowers.value, isQuestion.value))
// 입력창·보내기·sendAnswer 가드가 같은 조건을 쓴다 — 하나라도 어긋나면 버튼은 켜지는데 눌러도 아무 일이 없다.
const canInput = computed(() => status.value === 'AWAITING_INPUT' || planFix.value)
// 계획 고쳐 달라기일 때 바뀌는 건 입력 안내와 보내기 이름뿐이다. "구현 진행"은 그대로다.
const composerText = computed(() =>
  planFix.value
    ? { send: PLAN_FIX_SEND, placeholder: PLAN_FIX_PLACEHOLDER }
    : { send: ui.value.send, placeholder: ui.value.placeholder },
)

const canAnswer = computed(() => canInput.value && !sending.value && !!answer.value.trim())

// 화면 표시 전용 한글 라벨 (공유 상수 — interviewLabels.ts).
// 상태 비교/터미널 판정은 영문 enum 이름으로만 한다.
const statusLabel = computed(() =>
  status.value ? interviewStatusLabel(status.value, props.kind ?? 'INTERVIEW') : '연결 중',
)

const confirming = ref(false)
const designRequested = ref(false)
// 확정 화면의 "구현에 쓸 참조" (작업 스펙 2026-10-24 §7.5) — 세션 참조가 없으면 null(줄을 그리지 않는다, 확정 바디는 어느 쪽이든 그대로)
const confirmRefs = computed(() => (props.sessionRefRepos?.length ? splitConfirmRefs(props.sessionRefRepos) : null))
// 구현 방식 — 화면 기본은 리뷰, API는 값이 없으면 직접 (스펙 2026-10-15 §3)
const implementationMode = ref<ImplementationMode>(DEFAULT_IMPLEMENTATION_MODE)

// 확정 영역 "구현에 넘길 목업"(스펙 2026-11-03 인터뷰 목업 §6 ③) — 후보는 턴에 묶인 목업만, n 순.
// 관리자가 체크를 바꾸기 전까지는 [plan, 후보] 변화를 따라 계획이 가리키는 목업으로 다시 채운다(스냅샷·replay로 늦게 와도).
const mockupCandidates = computed(() =>
  mockups.value.filter((m) => m.turnSeq != null).sort((a, b) => a.n - b.n),
)
const selectedMockupIds = ref<number[]>([])
const mockupsTouched = ref(false)
watch(
  [() => plan.value?.planMarkdown, mockupCandidates],
  ([planText, list]) => {
    if (!mockupsTouched.value) selectedMockupIds.value = defaultMockupSelection(planText, list)
  },
  { immediate: true },
)
const mockupLimitReached = computed(() => selectedMockupIds.value.length >= MAX_CONFIRM_MOCKUPS)
const excludedMockupNumbers = computed(() =>
  excludedPlanMockups(plan.value?.planMarkdown, mockupCandidates.value, selectedMockupIds.value),
)
function setMockupChecked(id: number, on: boolean) {
  mockupsTouched.value = true
  const cur = selectedMockupIds.value.filter((x) => x !== id)
  selectedMockupIds.value = on ? [...cur, id] : cur
}
const mockupHref = (m: MockupSummary) => `/interviews/${props.sessionId}/mockups/${m.id}`

const isTerminal = computed(() =>
  ['REGISTERED', 'CANCELLED', 'EXPIRED', 'FAILED'].includes(status.value as string),
)

// 셸 헤더용 실시간 상태 emit (스펙 2026-09-05 §6 [id].vue)
watch(status, (s) => emit('status', s), { immediate: true })

// 실패 사유 — 서버 doFail이 붙이는 system 노트("인터뷰 실패: …"/"답변 실패: …").
// doFail은 터미널 전이라 그 뒤로 턴이 붙지 않으므로, FAILED 세션의 마지막 턴은 항상 이 노트다.
// 라이브에서는 서버가 status보다 먼저 note 이벤트를 밀고, 새로고침 시엔 hydrate가 같은 턴을 싣는다.
const failureNote = computed(() => {
  const last = turns.value[turns.value.length - 1]
  return last?.role === 'system' ? last.content : null
})

// 노트에 라벨이 이미 들어 있으므로 접두사를 덧붙이지 않는다. 노트가 없을 때만 기존 문구로 폴백.
const failedBanner = computed(() => {
  if (error.value) return `${ui.value.failed}: ${error.value}`
  return failureNote.value ?? `${ui.value.failed}: 알 수 없는 오류가 발생했습니다`
})

// 배너가 실패 노트를 보여주는 동안엔 대화 칩으로 같은 문장을 반복하지 않는다.
// 그 외 system 노트(MCP 변경 등)와 실패 전 대화는 그대로 — 빈 대화 판정(`turns.length`)도 원본을 쓴다.
const visibleTurns = computed(() =>
  status.value === 'FAILED' && failureNote.value !== null && !error.value
    ? turns.value.slice(0, -1)
    : turns.value,
)

// hideStatusBar여도 만료/종료/실패/오류 배너는 사용자가 봐야 한다.
const showBanner = computed(
  () => ['EXPIRED', 'CANCELLED', 'FAILED'].includes(status.value as string) || !!error.value,
)

// AI 응답을 기다리는 중이면 타이핑 표시. 입력 차례/플랜 완료/종료에는 숨긴다.
// (스펙 §5.2 정밀화: AWAITING_INPUT·PLAN_READY를 먼저 제외해 PLAN_READY+턴0 경계 버그 방지.)
const waitingForAi = computed(() => {
  if (isTerminal.value) return false
  // 스트림이 종료됐는데 터미널 status가 안 온 경우(done-without-status 레이스): 스피너를 무한정 돌리지 않는다.
  if (connState.value === 'closed') return false
  if (status.value === 'AWAITING_INPUT' || status.value === 'PLAN_READY') return false
  if (status.value === 'QUEUED' || status.value === 'RUNNING') return true
  // status가 아직 없음(연결 직후, 첫 질문 전): 스트림이 살아있고 턴이 없으면 준비 중 표시.
  return turns.value.length === 0 && connState.value !== 'idle'
})

// 스마트 자동 스크롤.
const transcriptEl = ref<HTMLElement | null>(null)
const { nearBottom, unread, onScroll, scrollToBottom, notifyNewContent } = useAutoScroll(transcriptEl)

// 새 턴이 도착하면 스크롤 정책 적용: 하단 근처면 따라가고, 위로 읽는 중이면 unread++.
watch(
  () => turns.value.length,
  async () => {
    await nextTick()
    notifyNewContent()
  },
)
// 타이핑 표시 등장은 '새 메시지'가 아니다 — 하단 근처일 때만 따라 내려가고 unread는 올리지 않는다.
watch(waitingForAi, async (v) => {
  if (!v) return
  await nextTick()
  if (nearBottom.value) scrollToBottom()
})

// 진행(활동/델타) 갱신도 '새 메시지'가 아니다 — 하단 근처일 때만 따라 내려가고 unread는 올리지 않는다.
watch(
  () =>
    pending.value
      ? pending.value.narration.length +
        pending.value.thinking.length +
        pending.value.activities.length
      : 0,
  async (len) => {
    if (len === 0) return
    await nextTick()
    if (nearBottom.value) scrollToBottom()
  },
)

/**
 * composer 슬롯의 send(extra) — 질문 세션은 다음 턴에 쓸 모델·effort·MCP 집합을 ask 바디에 싣고(스펙 2026-09-05 §2 개정,
 * 2026-09-13 §7), 파일이 있으면 multipart(meta JSON + files)로 보낸다. 성공 여부를 돌려줘 페이지가 대기 파일을 비운다.
 * 참조 repo(`refRepos`)는 페이지가 바꿨을 때만 넘긴다 — 있으면 그대로 싣고(JSON·multipart meta 같다), 없으면 필드 자체를 생략한다.
 * 작업 인터뷰(INTERVIEW)의 answer 바디는 참조만 같은 규칙으로 싣는다(작업 스펙 2026-10-24 §4.3) — 슬롯이 넘긴 값, 없으면 answerRefRepos prop.
 */
/**
 * `text`가 문자열이면(제안 받아들이기, 스펙 2026-11-22 §8) 입력창 대신 그 글을 보낸다 — 입력창(answer)은 비우지 않고
 * 대기 첨부(files)도 보내지 않는다(JSON 바디). `acceptSuggestionIds`는 비지 않은 배열일 때만 질문 ask 바디에 싣는다.
 */
type AskExtra = {
  model?: string
  effort?: string
  mcpCatalogIds?: number[]
  dbConnectionIds?: number[]
  deployTaskIds?: number[]
  refRepos?: RefRepoInput[]
  files?: File[]
  text?: string
  acceptSuggestionIds?: number[]
}

async function sendAnswer(extra?: AskExtra): Promise<boolean> {
  const fixedText = typeof extra?.text === 'string'
  const text = fixedText ? extra!.text!.trim() : answer.value.trim()
  if (!text || !canInput.value) return false
  // 계획 고쳐 달라기는 어느 질문에 대한 답이 아니다 — replyToSeq를 null로 보낸다. 마지막 question seq를 싣으면 이미 답한 질문과
  // 겹쳐 서버가 중복 답변 no-op으로 받고(InterviewService), 세션은 PLAN_READY 그대로인데 화면만 QUEUED에 머문다.
  const fixingPlan = planFix.value
  const replyToSeq = fixingPlan ? null : lastQuestionSeq.value
  const body: Record<string, unknown> = { answer: text, replyToSeq }
  const files = isQuestion.value && !fixedText ? (extra?.files ?? []) : []
  // 질문 세션만: 서버가 검증 후 세션 값을 갱신해 다음 claim부터 적용한다. 인터뷰 answer 바디는 참조만(아래 else).
  if (isQuestion.value) {
    if (typeof extra?.model === 'string') body.model = extra.model
    if (typeof extra?.effort === 'string') body.effort = extra.effort
    // 배열이면 그대로 — []는 "전부 해제", 생략(null)은 "유지" (서버 QuestionAskRequest 비대칭 규칙)
    if (Array.isArray(extra?.mcpCatalogIds)) body.mcpCatalogIds = extra.mcpCatalogIds
    // DB 연결도 같은 규칙 — 페이지가 기능이 켜져 있을 때만 넘긴다(스펙 2026-10-02 §7)
    if (Array.isArray(extra?.dbConnectionIds)) body.dbConnectionIds = extra.dbConnectionIds
    // 배포 작업도 같은 규칙 — 페이지가 바꿨을 때만 넘긴다(생략 = 유지, [] = 전부 해제)
    if (Array.isArray(extra?.deployTaskIds)) body.deployTaskIds = extra.deployTaskIds
    // 참조 repo는 같은 규칙에 "바뀌었을 때만"을 더한다 — []는 "전부 해제", 생략은 "유지" (스펙 2026-10-22 §7.3, 서버 QuestionAskRequest)
    if (Array.isArray(extra?.refRepos)) body.refRepos = extra.refRepos
    // 받아들인 제안 — 서버가 ACCEPTED로 바꾸고 같은 답변의 나머지 PENDING은 SUPERSEDED로 SSE가 알린다
    if (Array.isArray(extra?.acceptSuggestionIds) && extra.acceptSuggestionIds.length > 0) {
      body.acceptSuggestionIds = extra.acceptSuggestionIds
    }
  } else {
    // 작업 인터뷰: 모델·effort·MCP·DB는 승인 때 정한 값 그대로이고 참조만 답변 때 바꿀 수 있다(서버 AnswerRequest, 관리자) —
    // 작업 상세는 기본 입력창을 쓰므로 바뀐 참조를 prop으로 받는다. 참조를 안 건드린 답변 바디는 예전과 같다.
    const refRepos = extra?.refRepos ?? props.answerRefRepos
    if (Array.isArray(refRepos)) body.refRepos = refRepos
  }
  sending.value = true
  try {
    const url = `${apiBase.value}/${props.sessionId}/${isQuestion.value ? 'ask' : 'answer'}`
    let res: InterviewSnapshot | null | undefined
    if (files.length > 0) {
      // Content-Type을 명시하지 않는다 — $fetch가 FormData boundary를 스스로 설정 (pages/tasks/index.vue와 동일)
      const form = new FormData()
      form.append('meta', new Blob([JSON.stringify(body)], { type: 'application/json' }))
      for (const f of files) form.append('files', f, f.name)
      res = await useApi<InterviewSnapshot>(url, { method: 'POST', body: form })
    } else {
      res = await useApi<InterviewSnapshot>(url, { method: 'POST', body })
    }
    // 질문 ask 응답은 스냅샷이다 — 받아들인 제안·밀려난 제안의 새 상태로 카드를 SSE를 기다리지 않고 정리한다(칸이 없으면 무시: 구 API)
    if (isQuestion.value) stream.hydrateSuggestions(res)
    // 낙관적 추가: 서버 재큐 후 다음 질문이 새 seq로 도착한다. 첨부는 id 없이(서버 확정 전 — 클릭 불가) 이름·크기만.
    turns.value = [
      ...turns.value,
      {
        seq: fixingPlan ? seqAfterAllTurns() : (replyToSeq ?? turns.value.length) + 0.5,
        role: 'user',
        kind: 'answer',
        content: text,
        ...(files.length > 0
          ? { attachments: files.map((f) => ({ fileName: f.name, sizeBytes: f.size })) }
          : {}),
      },
    ]
    if (!fixedText) answer.value = '' // 받아들이기로 보낸 글은 입력창 글이 아니다 — 쓰던 글은 남긴다
    status.value = 'QUEUED'
    if (!isQuestion.value) emit('answered')
    await nextTick()
    scrollToBottom() // 내가 보낸 답변은 항상 하단으로
    return true
  } catch (e: any) {
    const st = e?.statusCode ?? e?.response?.status ?? e?.status
    if (st === 409) {
      $q.notify({ type: 'warning', message: '세션이 만료되었거나 이미 처리된 답변입니다' })
    } else if (st === 400) {
      // 질문 세션 문답 상한 등 — 서버 메시지 그대로, 입력은 유지
      $q.notify({ type: 'warning', message: e?.data?.message ?? '요청이 거부되었습니다' })
    } else {
      $q.notify({ type: 'negative', message: e?.data?.message ?? failMsg('답변 전송') })
    }
    return false
  } finally {
    sending.value = false
  }
}

// 말풍선 첨부 칩 클릭 — 파일명은 턴 메타에서 (스펙 2026-09-13 §7). 질문 세션 전용 경로지만 apiBase로 일반화해 둔다.
async function downloadAttachment(id: number) {
  const meta = turns.value.flatMap((t) => t.attachments ?? []).find((a) => a.id === id)
  try {
    await downloadBlob(`${apiBase.value}/${props.sessionId}/attachments/${id}`, meta?.fileName ?? `attachment-${id}`)
  } catch (e: any) {
    $q.notify({ type: 'negative', message: e?.message ?? failMsg('다운로드') })
  }
}

async function confirm() {
  if (status.value !== 'PLAN_READY' || confirming.value) return
  confirming.value = true
  const mockupIds = mockupCandidates.value.filter((m) => selectedMockupIds.value.includes(m.id)).map((m) => m.id)
  const withDesign = designRequested.value // 전송 시점 값 — 응답 대기 중 토글을 바꿔도 알림은 실제로 보낸 값을 따른다
  try {
    const res = await useApi<{ taskId: number }>(`/api/interviews/${props.sessionId}/confirm`, {
      method: 'POST',
      body: {
        designRequested: withDesign,
        implementationMode: implementationMode.value,
        ...(mockupIds.length ? { mockupIds } : {}),
      },
    })
    $q.notify({ type: 'positive', message: `확정 완료 — ${withDesign ? '디자인' : '구현'} 큐에 진입했습니다` })
    emit('confirmed', res.taskId)
  } catch (e: any) {
    $q.notify({ type: 'negative', message: e?.data?.message ?? failMsg('확정') })
  } finally {
    confirming.value = false
  }
}

// 대화 취소: 확인 다이얼로그를 거친 뒤에만 실제 취소.
const showCancelConfirm = ref(false)

async function cancelInterview() {
  try {
    await useApi(`${apiBase.value}/${props.sessionId}/${isQuestion.value ? 'close' : 'cancel'}`, { method: 'POST' })
  } catch {
    /* 취소 실패는 무시 — 세션은 어차피 닫는다 */
  }
  status.value = 'CANCELLED' // 닫히기 전 UI 상태 정합 (배너/터미널 판정)
  stream.close()
  emit('close')
}

function confirmCancel() {
  showCancelConfirm.value = false
  cancelInterview()
}

function closePanel() {
  emit('close')
}

onMounted(async () => {
  // 새로고침 복원: SSE replay는 어시스턴트 질문/설계만 주므로, 내 답변·status·plan은
  // REST 스냅샷으로 먼저 시드한 뒤 스트림을 연다(seq dedup으로 중복 없음). 스냅샷 실패는 비치명적.
  try {
    const snapshot = await useApi<InterviewSnapshot>(`${apiBase.value}/${props.sessionId}`)
    // 인터뷰 방식은 스냅샷에서만 안다(SSE는 보내지 않는다) — boolean이 아니면(칸 없음·null) 켬으로 둔다
    sessionSuperpowers.value = typeof snapshot?.superpowersEnabled === 'boolean' ? snapshot.superpowersEnabled : null
    stream.hydrate(snapshot)
  } catch {
    /* 스냅샷 실패 — 스트림만으로 진행 */
  }
  stream.open(props.sessionId, apiBase.value)
  await nextTick()
  scrollToBottom('auto')
})
onUnmounted(() => stream.close())

// 셸의 "세션 종료" 버튼이 같은 확인 다이얼로그를 열 수 있게 노출 (스펙 2026-09-05 §3).
defineExpose({
  requestCancel() {
    showCancelConfirm.value = true
  },
})
</script>

<template>
  <div class="interview-panel column no-wrap" :class="{ 'interview-panel--fill': props.fill }">
    <div v-if="!props.hideStatusBar || showBanner" class="status-bar row items-center q-pa-sm q-gutter-sm">
      <template v-if="!props.hideStatusBar">
        <q-spinner
          v-if="connState === 'connecting' || connState === 'reconnecting'"
          size="18px"
          color="primary"
        />
        <!-- 색상/터미널 판정은 영문 enum(status), 표시는 한글(statusLabel). -->
        <q-badge :color="status === 'PLAN_READY' ? 'positive' : 'primary'" :label="statusLabel" />
        <q-chip v-if="props.model" dense size="sm" outline icon="smart_toy" :label="props.model" />
        <q-chip v-if="props.effort" dense size="sm" outline icon="tune" :label="props.effort" />
      </template>
      <q-banner v-if="status === 'EXPIRED'" dense class="bg-orange-1 text-deep-orange-10 col"
        >{{ ui.expired }}</q-banner
      >
      <q-banner v-else-if="status === 'CANCELLED'" dense class="bg-grey-2 text-grey-9 col"
        >{{ ui.cancelled }}</q-banner
      >
      <q-banner v-else-if="status === 'FAILED'" dense class="bg-red-1 text-red-9 col"
        >{{ failedBanner }}</q-banner
      >
      <q-banner v-else-if="error" dense class="bg-red-1 text-red-9 col">{{ error }}</q-banner>
      <q-space />
      <template v-if="!props.hideStatusBar">
        <q-btn
          v-if="!isTerminal"
          data-test="later-interview"
          flat
          dense
          no-caps
          color="grey-7"
          icon="schedule"
          label="나중에"
          @click="closePanel"
        />
        <q-btn
          v-if="!isTerminal && !readonly"
          data-test="cancel-interview"
          outline
          dense
          no-caps
          color="grey-7"
          icon="stop_circle"
          :label="ui.cancel"
          class="cancel-btn"
          @click="showCancelConfirm = true"
        />
        <q-btn
          v-if="isTerminal && status !== 'REGISTERED'"
          data-test="close-interview"
          flat
          dense
          no-caps
          color="grey-7"
          icon="close"
          label="닫기"
          @click="closePanel"
        />
      </template>
    </div>

    <!-- 좁은 화면 탭 전환 -->
    <q-tabs
      v-if="!isQuestion"
      v-model="activeTab"
      class="lt-md text-primary interview-tabs"
      dense
      align="justify"
    >
      <q-tab name="chat" icon="forum" label="대화" />
      <q-tab name="design" icon="design_services" label="설계·플랜">
        <span v-if="mockups.length > 0" class="mockup-tab-badge" data-test="mockup-tab-badge">{{
          mockups.length
        }}</span>
      </q-tab>
    </q-tabs>

    <div class="interview-body row no-wrap">
      <!-- 좌: 대화 트랜스크립트 -->
      <section class="chat-col column no-wrap" :class="{ 'mobile-hidden': activeTab !== 'chat' }">
        <div
          ref="transcriptEl"
          class="transcript col scroll q-pa-sm"
          aria-live="polite"
          @scroll="onScroll"
        >
          <ChatBubble
            v-for="t in visibleTurns"
            :key="t.seq"
            :role="t.role"
            :content="t.content"
            :attachments="t.attachments"
            @download="downloadAttachment"
          >
            <template v-if="hasFooter(t.seq, t.role)" #footer>
              <div v-if="cardsBySeq.get(t.seq)?.length" class="mockup-card-grid">
                <MockupCard
                  v-for="m in cardsBySeq.get(t.seq)"
                  :key="m.id"
                  :session-id="sessionId"
                  :mockup="m"
                />
              </div>
              <!-- 간단 인터뷰 입력 폼(가장 최근 질문의 입력 대기일 때만 — formFor). 턴마다 key를 줘 인스턴스를 턴과 묶는다:
                   q-option-group은 모델 모양을 만들 때 한 번만 보므로 다른 턴의 인스턴스를 재사용하면 이전 상태가 남을 수 있다. -->
              <A2uiSurface
                v-if="formFor(t.seq)"
                :key="`form-${t.seq}`"
                :surface="formFor(t.seq)!"
                :model-value="formValuesOf(t.seq)"
                :disabled="false"
                :sending="sending"
                @update:model-value="onFormInput(t.seq, $event)"
                @submit="onFormSubmit(t.seq)"
              />
              <!-- 대화 중 제안 카드(질문 세션의 가장 최근 답변, PENDING이 있을 때만) — 페이지가 카드를 그린다 -->
              <slot
                v-if="suggestPending(t.seq).length"
                name="suggest"
                :suggestions="suggestPending(t.seq)"
                :send="sendAnswer"
                :dismiss="dismissSuggestions"
                :awaiting="status === 'AWAITING_INPUT'"
                :sending="sending"
              />
              <div
                v-for="(line, i) in suggestLines(t.seq)"
                :key="`suggest-line-${i}`"
                class="suggest-decided"
                data-test="suggest-decided"
              >{{ line }}</div>
            </template>
          </ChatBubble>
          <PendingBubble
            v-if="waitingForAi && pending"
            data-test="pending-bubble"
            :pending="pending"
          />
          <TypingIndicator v-else-if="waitingForAi" data-test="typing-indicator" />
          <div
            v-if="turns.length === 0 && waitingForAi"
            class="text-grey-7 q-mt-xs text-center"
            style="font-size: 12px"
          >
            {{ ui.preparing }}
          </div>
          <div
            v-if="turns.length === 0 && !waitingForAi"
            class="text-grey-7 q-pa-md text-center"
          >
            {{ ui.starting }}
          </div>
          <button
            v-if="unread > 0"
            type="button"
            data-test="new-msg-pill"
            class="new-msg-pill"
            @click="scrollToBottom()"
          >
            ↓ 새 메시지 {{ unread }}
          </button>
        </div>
        <div v-if="!readonly" class="answer-bar q-pa-sm">
          <slot
            name="composer"
            :answer="answer"
            :setAnswer="(v: string) => (answer = v)"
            :canSend="canAnswer"
            :sending="sending"
            :send="sendAnswer"
            :awaiting="status === 'AWAITING_INPUT'"
          >
            <q-input
              v-model="answer"
              type="textarea"
              outlined
              dense
              autogrow
              :disable="!canInput || sending"
              :placeholder="composerText.placeholder"
              @keydown.enter.exact.prevent="sendAnswer()"
            />
            <div class="row justify-end q-mt-xs">
              <q-btn
                data-test="send-answer"
                unelevated
                color="primary"
                icon="send"
                :label="composerText.send"
                :loading="sending"
                :disable="!canAnswer"
                @click="sendAnswer()"
              />
            </div>
          </slot>
        </div>
      </section>

      <q-separator v-if="!isQuestion" vertical class="gt-sm" />

      <!-- 우: 설계 섹션 + 플랜 (기능 동일) -->
      <section
        v-if="!isQuestion"
        class="design-col column no-wrap"
        :class="{ 'mobile-hidden': activeTab !== 'design' }"
      >
        <div class="col scroll q-pa-sm">
          <MockupList v-if="!isQuestion && mockups.length" :session-id="sessionId" :mockups="mockups" />
          <div class="text-subtitle2 q-mb-sm">설계 섹션</div>
          <q-list bordered separator>
            <q-item v-for="d in designSections" :key="d.key">
              <q-item-section avatar>
                <q-icon
                  :name="d.approved ? 'check_circle' : 'radio_button_unchecked'"
                  :color="d.approved ? 'positive' : 'grey-5'"
                />
              </q-item-section>
              <q-item-section>
                <q-item-label>{{ d.title }}</q-item-label>
                <q-item-label caption style="white-space: pre-wrap">{{ d.body }}</q-item-label>
              </q-item-section>
            </q-item>
            <q-item v-if="designSections.length === 0">
              <q-item-section class="text-grey-7">아직 설계 섹션이 없습니다.</q-item-section>
            </q-item>
          </q-list>

          <div v-if="plan && plan.designMarkdown" class="q-mt-md">
            <div class="text-subtitle2 q-mb-sm">설계 문서</div>
            <pre class="plan-md">{{ plan.designMarkdown }}</pre>
          </div>

          <div v-if="plan" class="q-mt-md">
            <div class="text-subtitle2 q-mb-sm">구현 플랜</div>
            <pre class="plan-md">{{ plan.planMarkdown }}</pre>
          </div>

          <!-- 구현에 쓸 참조 (작업 스펙 2026-10-24 §7.5) — 확정 때 서버가 세션 참조 중 커밋이 있는 것만 작업으로 옮긴다(§4.6).
               "구현 진행" 위에 미리 보여 주고, 요청자(readonly)에게도 보인다. -->
          <div v-if="plan && confirmRefs" class="q-mt-md" data-test="confirm-refs">
            <div class="text-subtitle2 q-mb-sm">구현에 쓸 참조 (이 커밋으로 고정)</div>
            <RefRepoChips v-if="confirmRefs.pinned.length" :items="confirmRefs.pinned" context="task-fixed" />
            <div
              v-for="r in confirmRefs.stale"
              :key="`stale-${r.catalogId}`"
              class="text-caption text-deep-orange-10 q-mt-xs"
              data-test="confirm-ref-stale"
            >⚠ {{ r.alias }}: 마지막 턴에는 받지 못했습니다 — 고정 커밋으로 구현합니다</div>
            <div
              v-for="r in confirmRefs.dropped"
              :key="`dropped-${r.catalogId}`"
              class="text-caption text-deep-orange-10 q-mt-xs"
              data-test="confirm-ref-dropped"
            >⚠ {{ r.alias }}({{ r.branch }}) — 인터뷰에서 받지 못해 구현에 넘기지 않습니다</div>
          </div>

          <div v-if="!readonly" class="q-mt-md">
            <div v-if="mockupCandidates.length" class="q-mb-sm" data-test="confirm-mockups">
              <div class="text-subtitle2">구현에 넘길 목업</div>
              <div class="text-caption text-grey-7 q-mb-xs">
                고른 목업은 구현 세션에 파일로 전달되고, 화면 배치·라벨·요소를 그대로 따르라는 지시가 붙습니다. 계획이 가리키는 목업이 미리 골라져 있습니다.
              </div>
              <div v-if="designRequested" class="text-caption text-grey-7" data-test="confirm-mockup-design-note">
                디자인 단계의 출발점으로도 쓰입니다
              </div>
              <div
                v-if="excludedMockupNumbers.length"
                class="text-caption text-deep-orange-10"
                data-test="confirm-mockup-warning"
              >
                계획이 가리키는 목업 {{ excludedMockupNumbers.join(', ') }}을 넘기지 않습니다
              </div>
              <div v-if="mockupLimitReached" class="text-caption text-grey-7" data-test="confirm-mockup-limit">
                구현에 넘길 목업은 {{ MAX_CONFIRM_MOCKUPS }}개까지입니다
              </div>
              <div v-for="m in mockupCandidates" :key="m.id" class="row items-center no-wrap">
                <q-checkbox
                  :model-value="selectedMockupIds.includes(m.id)"
                  :disable="mockupLimitReached && !selectedMockupIds.includes(m.id)"
                  dense
                  :label="mockupLabel(m)"
                  :data-test="`confirm-mockup-${m.id}`"
                  @update:model-value="(v: boolean) => setMockupChecked(m.id, v)"
                />
                <a
                  class="q-ml-sm text-caption"
                  :href="mockupHref(m)"
                  target="_blank"
                  rel="noopener"
                  :data-test="`confirm-mockup-view-${m.id}`"
                >보기</a>
              </div>
            </div>
            <ImplementationModePicker v-model="implementationMode" class="q-mb-sm" />
            <div class="row items-center justify-end q-gutter-sm">
              <q-toggle
                v-model="designRequested"
                dense
                label="디자인 단계 포함"
              >
                <q-tooltip>구현 전에 화면 목업을 먼저 만들어 승인받습니다</q-tooltip>
              </q-toggle>
              <q-btn
                data-test="confirm"
                unelevated
                color="positive"
                icon="task_alt"
                label="구현 진행"
                :loading="confirming"
                :disable="status !== 'PLAN_READY' || confirming"
                @click="confirm"
              />
            </div>
          </div>
        </div>
      </section>
    </div>

    <!-- 대화 취소 확인 -->
    <q-dialog v-model="showCancelConfirm">
      <q-card style="min-width: 320px">
        <q-card-section class="text-subtitle1 text-weight-bold">
          {{ ui.cancelTitle }}
        </q-card-section>
        <q-card-section class="q-pt-none text-grey-8">
          {{ ui.cancelBody }}
        </q-card-section>
        <q-card-actions align="right">
          <q-btn
            data-test="cancel-keep"
            flat
            no-caps
            label="계속하기"
            @click="showCancelConfirm = false"
          />
          <q-btn
            data-test="cancel-confirm"
            unelevated
            color="negative"
            no-caps
            :label="ui.cancelConfirm"
            @click="confirmCancel"
          />
        </q-card-actions>
      </q-card>
    </q-dialog>
  </div>
</template>

<style scoped>
.mockup-card-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 6px;
  width: 100%;
}
.suggest-decided {
  font-size: 11px;
  color: #5b6b7d;
}
.mockup-tab-badge {
  margin-left: 6px;
  min-width: 18px;
  padding: 0 5px;
  border-radius: 9px;
  background: #1976d2;
  color: #fff;
  font-size: 11px;
  line-height: 18px;
  text-align: center;
}
.interview-panel {
  height: 70vh;
  min-height: 420px;
}
.interview-panel--fill {
  height: auto;
  min-height: 0;
  flex: 1 1 auto;
}
.interview-body {
  flex: 1;
  min-height: 0;
}
.chat-col,
.design-col {
  flex: 1;
  min-width: 0;
  min-height: 0;
}
.transcript {
  min-height: 0;
  position: relative;
}
.plan-md {
  white-space: pre-wrap;
  font-family: 'Pretendard', sans-serif;
  font-size: 0.85rem;
}
.cancel-btn:hover {
  color: #c0392b !important;
}
.new-msg-pill {
  position: sticky;
  bottom: 8px;
  width: fit-content;
  margin: 4px auto 0;
  z-index: 5;
  display: block;
  border: 0;
  font-family: inherit;
  background: var(--q-primary);
  color: #fff;
  font-size: 12px;
  font-weight: 600;
  padding: 5px 14px;
  border-radius: 16px;
  cursor: pointer;
  box-shadow: 0 3px 10px rgba(25, 118, 210, 0.4);
}
@media (max-width: 1023px) {
  .mobile-hidden {
    display: none;
  }
}
</style>
