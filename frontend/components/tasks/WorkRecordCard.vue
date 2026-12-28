<script setup lang="ts">
// 직접 작업 카드의 상세 묶음과 동작 — 데스크톱·모바일 공용(설계 2026-12-26 §5.10).
// PC에서 온 글(PC 이름·브랜치·커밋 제목)은 보간으로만 그린다.
import { useWorkRecordActions, type WorkStage } from '~/composables/useWorkRecordActions'
import { useNowTick } from '~/composables/useNowTick'
import { ageOf } from '~/composables/taskStages'
// defineProps 타입에 쓰이므로 상대 경로(TaskDetailMobile과 같은 까닭)
import { ACTIVITY_LABEL, mrText, type WorkRecordView } from '../../composables/workRecord'

const props = defineProps<{
  task: { id: number; title: string; status: string; workRecord: WorkRecordView }
  /** 등록자 본인이거나 관리자 */
  canAct: boolean
}>()
const emit = defineEmits<{ (e: 'changed'): void }>()

const record = computed(() => props.task.workRecord)
const closed = computed(() => props.task.status === 'CLOSED')
const steps = computed(() => {
  const v = record.value
  if (v.stepsDone != null && v.stepsTotal) return `${v.stepsTotal}개 중 ${v.stepsDone}개`
  return v.planWritten ? '계획 작성됨' : null
})

// 마지막 신호의 나이 — 마운트 뒤에만 붙는다
const now = useNowTick()
const age = (iso: string | null) => (iso && now.value != null ? `${ageOf(iso, now.value)} 전` : null)
function sessionLine(s: WorkRecordView['sessions'][number]) {
  return [s.pcName, s.activity && ACTIVITY_LABEL[s.activity], age(s.lastSignalAt)].filter(Boolean).join(' · ')
}

const { busy, rename, fixStage, finish, reopen } = useWorkRecordActions(
  computed(() => props.task),
  () => emit('changed'),
)

const STAGE_OPTIONS: { label: string; value: WorkStage }[] = [
  { label: '인터뷰중', value: 'INTERVIEWING' },
  { label: '디자인중', value: 'DESIGNING' },
  { label: '구현중', value: 'IMPLEMENTING' },
]
const stageOpen = ref(false)
const stage = ref<WorkStage>('IMPLEMENTING')
function openStage() {
  stage.value = STAGE_OPTIONS.find((o) => o.value === props.task.status)?.value ?? 'IMPLEMENTING'
  stageOpen.value = true
}
function submitStage() {
  stageOpen.value = false
  fixStage(stage.value)
}
</script>

<template>
  <q-card flat bordered class="q-mb-md" data-test="work-record-card">
    <q-card-section class="row items-center" style="gap: 8px">
      <q-icon name="terminal" color="primary" size="sm" />
      <div class="text-h6">직접 작업</div>
      <q-chip v-if="!closed && record.stagePinned" dense color="orange-2" text-color="orange-10">단계 고정됨</q-chip>
    </q-card-section>

    <!-- 끝난 카드는 다시 확인하지 않아 마지막 값이 남아 있다 -->
    <q-banner v-if="!closed && record.checkError" dense class="bg-orange-1 text-deep-orange-10" data-test="work-check-error">
      <template #avatar><q-icon name="warning" color="deep-orange-10" /></template>
      <div>끝났는지 확인하지 못했습니다: {{ record.checkError }}</div>
      <div>계속되면 "끝났다고 표시"로 끝낼 수 있습니다</div>
    </q-banner>

    <q-separator />
    <q-card-section class="facts">
      <div v-if="record.pcs.length"><span class="k">PC</span>{{ record.pcs.join(', ') }}</div>
      <div v-if="record.branch"><span class="k">작업 브랜치</span><code>{{ record.branch }}</code></div>
      <div v-if="record.commitSha">
        <span class="k">마지막 커밋</span><code>{{ record.commitSha.slice(0, 8) }}</code> {{ record.commitTitle }}
      </div>
      <div v-if="record.mr">
        <span class="k">MR</span><a :href="record.mr.url" target="_blank" rel="noopener" data-test="work-mr">{{ mrText(record.mr) }}</a>
      </div>
      <div v-if="record.landedBranch"><span class="k">올라간 브랜치</span><code>{{ record.landedBranch }}</code></div>
      <div v-if="steps"><span class="k">진행</span>{{ steps }}</div>
      <div v-if="record.sessions.length">
        <span class="k">연결된 세션</span>
        <div v-for="(s, i) in record.sessions" :key="i">{{ sessionLine(s) }}</div>
      </div>
      <div v-if="record.continuedFromTaskId">
        <NuxtLink :to="`/tasks/${record.continuedFromTaskId}`" data-test="work-continued">작업 #{{ record.continuedFromTaskId }}에서 이어짐</NuxtLink>
      </div>
    </q-card-section>

    <template v-if="canAct">
      <q-separator />
      <q-card-actions>
        <q-btn flat color="primary" icon="edit" label="제목 바꾸기" :disable="busy" data-test="work-rename" @click="rename" />
        <q-btn v-if="!closed" flat color="primary" icon="tune" label="단계 바로잡기" :disable="busy" data-test="work-stage" @click="openStage" />
        <q-btn v-if="!closed" flat color="primary" icon="task_alt" label="끝났다고 표시" :disable="busy" data-test="work-finish" @click="finish" />
        <q-btn v-if="closed" flat color="primary" icon="undo" label="다시 열기" :disable="busy" data-test="work-reopen" @click="reopen" />
      </q-card-actions>
    </template>

    <q-dialog v-model="stageOpen">
      <div class="stage-dialog">
        <q-card data-test="work-stage-dialog">
          <q-card-section class="text-h6">단계 바로잡기</q-card-section>
          <q-card-section class="q-pt-none">
            <q-option-group v-model="stage" :options="STAGE_OPTIONS" type="radio" />
            <div class="text-caption text-grey-8 q-mt-sm">고정됩니다 — 새 커밋이나 MR 변화가 생기면 다시 저절로 움직입니다</div>
          </q-card-section>
          <q-card-actions align="right">
            <q-btn v-close-popup flat label="취소" />
            <q-btn flat color="primary" label="바로잡기" data-test="work-stage-ok" @click="submitStage" />
          </q-card-actions>
        </q-card>
      </div>
    </q-dialog>
  </q-card>
</template>

<style scoped>
.facts { display: flex; flex-direction: column; gap: 6px; overflow-wrap: anywhere; }
.facts .k { display: inline-block; min-width: 92px; margin-right: 8px; color: #616161; font-size: 12px; }
.stage-dialog { width: 420px; max-width: 100%; }
</style>
