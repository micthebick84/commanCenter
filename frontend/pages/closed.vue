<script setup lang="ts">
// 종료 작업 — 작업종료된 작업을 레포와 종료일로 찾는다. 작업 화면(/tasks)은 진행 중인 작업만 보여 준다.
// 조건은 주소 쿼리가 원본이다(replace — 조건을 바꿀 때마다 방문 기록을 쌓지 않는다). 끝난 작업이라 폴링하지 않는다.
import { useQuasar } from 'quasar'
import { failMsg } from '~/composables/failMessage'
import { confirmDialog } from '~/composables/confirmDialog'
import { mrRef } from '~/composables/mergeRequestLabel'
import { isRecordOnly, landedText } from '~/composables/workRecord'
import { taskTypeLabel } from '~/composables/taskType'
import { patchButtonState, startPatchDownload, isKeepBranchClose, KEEP_BRANCH_CHIP } from '~/composables/taskClose'
import { useOneTimeDownload, downloadErrorMessage } from '~/composables/useOneTimeDownload'
import { useHydrationSafeAuth } from '~/composables/useHydrationSafeAuth'
import {
  closedListParams,
  costText,
  filterFromQuery,
  filterToQuery,
  hasCondition,
  isReversedRange,
  seoulDate,
  type ClosedFilter,
  type ClosedPage,
  type ClosedRepo,
  type ClosedTask,
} from '~/composables/closedTasks'

definePageMeta({ layout: 'default' })

const $q = useQuasar()
const route = useRoute()
const { isAdmin } = useHydrationSafeAuth()

const filter = computed(() => filterFromQuery(route.query))
const reversed = computed(() => isReversedRange(filter.value))

// 날짜 칸은 치는 중인 값을 따로 들고 잠깐 기다렸다 조건에 넣는다 — 연도를 고쳐 치면 0002·0020년처럼 온전한 날짜가
// 글자마다 들어온다. q-input의 debounce는 date 칸이 함께 내는 change 이벤트에서 바로 풀려 쓸 수 없다.
const DATE_WAIT_MS = 500
const dates = reactive({ from: filter.value.from ?? '', to: filter.value.to ?? '' })
let dateTimer: ReturnType<typeof setTimeout> | undefined
function onDateInput(key: 'from' | 'to', v: string | number | null) {
  dates[key] = v ? String(v) : ''
  clearTimeout(dateTimer)
  dateTimer = setTimeout(() => setFilter({}), DATE_WAIT_MS)
}
onUnmounted(() => clearTimeout(dateTimer))
watch(() => [filter.value.from, filter.value.to], ([from, to]) => {
  dates.from = from ?? ''
  dates.to = to ?? ''
})

/** 조건을 바꾸면 첫 쪽으로 돌아간다 — 쪽만 옮길 때는 page를 함께 준다. 아직 넣지 않은 날짜 입력도 같이 넣는다. */
function setFilter(patch: Partial<ClosedFilter>) {
  clearTimeout(dateTimer)
  const next = { ...filter.value, from: dates.from || null, to: dates.to || null, page: 0, ...patch }
  dates.from = next.from ?? ''
  dates.to = next.to ?? ''
  return navigateTo({ path: '/closed', query: filterToQuery(next) }, { replace: true })
}
function clearConditions() {
  return setFilter({ repo: null, from: null, to: null })
}

// ── 목록 ─────────────────────────────────────────────────────────
const rows = ref<ClosedTask[]>([])
const total = ref(0)
const totalPages = ref(0)
const loading = ref(true)
// 못 읽은 것을 "0건"으로 보이지 않게 따로 둔다
const loadError = ref<string | null>(null)

// 조건을 빠르게 바꾸면 먼저 보낸 응답이 늦게 올 수 있다 — 마지막 요청의 응답만 쓴다
let loadSeq = 0
async function load() {
  const seq = ++loadSeq
  loadError.value = null
  if (reversed.value) {
    rows.value = []
    total.value = 0
    totalPages.value = 0
    loading.value = false
    return
  }
  loading.value = true
  const asked = filter.value
  try {
    const page = await useApi<ClosedPage>('/api/tasks/closed', { params: closedListParams(asked) })
    if (seq !== loadSeq) return
    rows.value = page.content
    total.value = page.totalElements
    totalPages.value = page.totalPages
    // 마지막 쪽의 마지막 건을 지웠거나 오래된 링크로 들어와 빈 쪽이면 있는 마지막 쪽으로 옮긴다
    if (page.content.length === 0 && asked.page > 0) await setFilter({ page: Math.max(page.totalPages - 1, 0) })
  } catch (e: unknown) {
    if (seq !== loadSeq) return
    rows.value = []
    total.value = 0
    totalPages.value = 0
    loadError.value = (e as { data?: { message?: string } })?.data?.message ?? failMsg('종료 작업 조회')
  } finally {
    if (seq === loadSeq) loading.value = false
  }
}

// ── 레포 고르기 ──────────────────────────────────────────────────
const repos = ref<ClosedRepo[]>([])
const repoNeedle = ref('')
async function loadRepos() {
  try {
    repos.value = (await useApi<ClosedRepo[]>('/api/tasks/closed/repos', { params: { mine: String(filter.value.mine) } })) ?? []
  } catch {
    repos.value = [] // 고를 목록만 비고 조회는 된다 — 목록 조회가 실패하면 그쪽이 알린다
  }
}
const repoOptions = computed(() => {
  const needle = repoNeedle.value.trim().toLowerCase()
  return repos.value
    .filter((r) => !needle || r.name.toLowerCase().includes(needle))
    .map((r) => ({ value: r.name, label: r.name, count: r.count }))
})
function onRepoFilter(val: string, update: (fn: () => void) => void) {
  update(() => {
    repoNeedle.value = val
  })
}

// 토큰이 브라우저에만 있어 마운트 뒤에 읽는다
onMounted(() => {
  load()
  loadRepos()
})
// 주소가 바뀌면 다시 읽는다 — 같은 조건이면(객체만 새것) 읽지 않는다
watch(() => JSON.stringify(filterToQuery(filter.value)), load)
watch(() => filter.value.mine, loadRepos)

const emptyText = computed(() =>
  reversed.value
    ? '시작 날짜가 끝 날짜보다 늦습니다'
    : hasCondition(filter.value)
      ? '조건에 맞는 종료 작업이 없습니다'
      : '종료된 작업이 없습니다',
)

// 직접 작업(설계 2026-12-26 §5.10) — PR 자리에 MR, 없으면 올라간 커밋. 납품 파일·부분 패치 단추는 없다.
const manualText = (t: ClosedTask) => (t.workRecord ? landedText(t.workRecord) : null) ?? '사람이 끝냄'

// ── 한 줄의 동작 ─────────────────────────────────────────────────
function open(t: ClosedTask) {
  navigateTo(`/tasks/${t.id}`)
}

// 부분 패치(스펙 2026-11-10) — 주소 토큰은 1회용이라 연타·쿨다운 잠금은 useOneTimeDownload가 맡는다.
// 이 목록에는 자기 작업(관리자는 전체)만 오므로 내려받기·삭제 권한을 따로 가르지 않는다.
const patchDownload = useOneTimeDownload((id) => startPatchDownload(id, (u, o) => useApi<{ url: string }>(u, o)))
async function downloadPatch(t: ClosedTask) {
  try {
    await patchDownload.run(t.id)
  } catch (e: unknown) {
    $q.notify({ type: 'negative', message: downloadErrorMessage(e) })
  }
}

async function remove(t: ClosedTask) {
  if (!(await confirmDialog($q, `작업 #${t.id}을 삭제하시겠습니까? (복구 불가)`, { title: '작업 삭제', ok: '삭제' }))) return
  try {
    await useApi(`/api/tasks/${t.id}`, { method: 'DELETE' })
    await Promise.all([load(), loadRepos()])
  } catch (e: unknown) {
    $q.notify({ type: 'negative', message: (e as { data?: { message?: string } })?.data?.message ?? failMsg('삭제') })
  }
}

const columns = computed(() => [
  { name: 'closedAt', label: '종료일', field: 'closedAt', align: 'left' as const, style: 'width: 110px' },
  { name: 'repo', label: '레포', field: 'repo', align: 'left' as const },
  { name: 'title', label: '작업', field: 'title', align: 'left' as const },
  ...(isAdmin.value ? [{ name: 'requesterId', label: '등록자', field: 'requesterId', align: 'left' as const }] : []),
  { name: 'createdAt', label: '등록일', field: 'createdAt', align: 'left' as const, style: 'width: 110px' },
  { name: 'cost', label: '비용', field: 'totalCostUsd', align: 'right' as const },
  { name: 'result', label: '결과물', field: 'prUrl', align: 'left' as const },
  { name: 'actions', label: '', field: 'id', align: 'right' as const },
])
</script>

<template>
  <q-page padding>
    <div class="row items-center q-mb-md">
      <h1 class="text-h5 q-my-none">종료 작업</h1>
      <q-space />
      <span class="text-grey-8" data-test="closed-total">총 {{ total }}건</span>
    </div>

    <div class="filters q-mb-md" data-test="closed-filters">
      <q-select
        :model-value="filter.repo"
        :options="repoOptions"
        emit-value
        map-options
        use-input
        hide-selected
        fill-input
        input-debounce="0"
        clearable
        dense
        outlined
        label="레포"
        class="filters__repo"
        data-test="closed-repo"
        @filter="onRepoFilter"
        @update:model-value="(v: string | null) => setFilter({ repo: v })"
      >
        <template #option="{ itemProps, opt }">
          <q-item v-bind="itemProps">
            <q-item-section>{{ opt.label }}</q-item-section>
            <q-item-section side>{{ opt.count }}</q-item-section>
          </q-item>
        </template>
        <template #no-option>
          <q-item><q-item-section class="text-grey-7">맞는 레포가 없습니다</q-item-section></q-item>
        </template>
      </q-select>
      <!-- max가 있어야 연도 칸이 네 자리에서 끝나 20261224처럼 이어 칠 수 있다 -->
      <q-input
        :model-value="dates.from"
        type="date"
        max="9999-12-31"
        label="종료일 시작"
        stack-label
        dense
        outlined
        :error="reversed"
        hide-bottom-space
        class="filters__date"
        data-test="closed-from"
        @update:model-value="(v) => onDateInput('from', v)"
      />
      <q-input
        :model-value="dates.to"
        type="date"
        max="9999-12-31"
        label="종료일 끝"
        stack-label
        dense
        outlined
        :error="reversed"
        hide-bottom-space
        class="filters__date"
        data-test="closed-to"
        @update:model-value="(v) => onDateInput('to', v)"
      />
      <q-toggle
        v-if="isAdmin"
        :model-value="filter.mine"
        label="내 작업만"
        data-test="closed-mine"
        @update:model-value="(v: boolean) => setFilter({ mine: v })"
      />
      <q-btn
        v-if="hasCondition(filter)"
        flat
        no-caps
        color="primary"
        label="조건 지우기"
        data-test="closed-clear"
        @click="clearConditions"
      />
    </div>

    <q-banner v-if="loadError" rounded class="bg-red-1 text-red-10 q-mb-md" data-test="closed-error">
      {{ loadError }}
      <template #action>
        <q-btn flat no-caps label="다시 시도" @click="load" />
      </template>
    </q-banner>

    <template v-else>
      <!-- 좁은 화면: 카드 -->
      <div v-if="$q.screen.lt.md" data-test="closed-cards">
        <div v-if="loading && !rows.length" class="text-center q-pa-lg"><q-spinner size="28px" color="primary" /></div>
        <div v-else-if="!rows.length" class="text-center text-grey-8 q-pa-lg" data-test="closed-empty">{{ emptyText }}</div>
        <q-card v-for="t in rows" :key="t.id" flat bordered class="q-mb-sm cursor-pointer" :data-test="`closed-row-${t.id}`" @click="open(t)">
          <q-card-section class="closed-card">
            <div class="row no-wrap items-start">
              <NuxtLink :to="`/tasks/${t.id}`" class="col title-link text-weight-medium" @click.stop>
                <span class="text-grey-7">#{{ t.id }}</span> {{ t.title }}
              </NuxtLink>
              <q-btn
                flat
                round
                icon="delete"
                color="grey-7"
                class="closed-card__delete"
                :aria-label="`작업 #${t.id} 삭제`"
                data-test="closed-delete"
                @click.stop="remove(t)"
              />
            </div>
            <div class="text-body2 text-grey-9">{{ t.repo }}</div>
            <div class="text-caption text-grey-8">
              종료 {{ seoulDate(t.closedAt) }} · 등록 {{ seoulDate(t.createdAt) }}<span v-if="isAdmin"> · {{ t.requesterId }}</span>
            </div>
            <div class="closed-meta">
              <span v-if="t.taskType" class="closed-chip" data-test="task-type-chip">{{ taskTypeLabel(t.taskType) }}</span>
              <span v-if="isKeepBranchClose(t.close)" class="closed-chip" data-test="closed-keep-chip">{{ KEEP_BRANCH_CHIP }}</span>
              <span v-if="costText(t.totalCostUsd)" class="text-caption">{{ costText(t.totalCostUsd) }}</span>
              <template v-if="isRecordOnly(t)">
                <a v-if="t.workRecord!.mr" :href="t.workRecord!.mr.url" target="_blank" rel="noopener" class="closed-link" @click.stop>
                  {{ mrRef(t.workRecord!.mr.url, t.workRecord!.mr.iid) }}<q-icon name="open_in_new" size="13px" />
                </a>
                <span v-else class="text-caption text-grey-8" data-test="closed-result">{{ manualText(t) }}</span>
              </template>
              <a v-else-if="t.prUrl" :href="t.prUrl" target="_blank" rel="noopener" class="closed-link" @click.stop>
                {{ mrRef(t.prUrl, t.prNumber!) }}<q-icon name="open_in_new" size="13px" />
              </a>
              <q-btn
                v-if="!isRecordOnly(t) && patchButtonState(t.close) === 'download'"
                dense
                flat
                no-caps
                size="sm"
                color="primary"
                icon="download"
                label="부분 패치"
                :disable="patchDownload.busy.value"
                data-test="closed-patch-download"
                @click.stop="downloadPatch(t)"
              />
              <span v-else-if="!isRecordOnly(t) && patchButtonState(t.close) === 'empty'" class="text-caption text-grey-8" data-test="closed-patch-empty">패치 변경 없음</span>
            </div>
          </q-card-section>
        </q-card>
      </div>

      <!-- 쪽 나누기는 서버가 한다 — 표는 받은 쪽을 그대로 그린다 -->
      <q-table
        v-else
        :rows="rows"
        :columns="columns"
        :loading="loading"
        row-key="id"
        flat
        bordered
        hide-pagination
        :pagination="{ rowsPerPage: 0 }"
        :no-data-label="emptyText"
        data-test="closed-table"
        @row-click="(_evt: Event, t: ClosedTask) => open(t)"
      >
        <template #body-cell-closedAt="props">
          <q-td :props="props" class="cursor-pointer">{{ seoulDate(props.row.closedAt) }}</q-td>
        </template>
        <template #body-cell-title="props">
          <q-td :props="props" class="cursor-pointer closed-title-cell" :data-test="`closed-row-${props.row.id}`">
            <NuxtLink :to="`/tasks/${props.row.id}`" class="title-link text-weight-medium" @click.stop>
              <span class="text-grey-7">#{{ props.row.id }}</span> {{ props.row.title }}
            </NuxtLink>
            <span v-if="props.row.taskType" class="closed-chip q-ml-sm" data-test="task-type-chip">{{ taskTypeLabel(props.row.taskType) }}</span>
            <span v-if="isKeepBranchClose(props.row.close)" class="closed-chip q-ml-xs" data-test="closed-keep-chip">{{ KEEP_BRANCH_CHIP }}</span>
          </q-td>
        </template>
        <template #body-cell-createdAt="props">
          <q-td :props="props" class="cursor-pointer">{{ seoulDate(props.row.createdAt) }}</q-td>
        </template>
        <template #body-cell-cost="props">
          <q-td :props="props">{{ costText(props.row.totalCostUsd) ?? '—' }}</q-td>
        </template>
        <template #body-cell-result="props">
          <q-td :props="props" @click.stop>
            <template v-if="isRecordOnly(props.row)">
              <a v-if="props.row.workRecord.mr" :href="props.row.workRecord.mr.url" target="_blank" rel="noopener" class="closed-link">
                {{ mrRef(props.row.workRecord.mr.url, props.row.workRecord.mr.iid) }}<q-icon name="open_in_new" size="13px" />
              </a>
              <span v-else class="text-grey-8" data-test="closed-result">{{ manualText(props.row) }}</span>
            </template>
            <a v-else-if="props.row.prUrl" :href="props.row.prUrl" target="_blank" rel="noopener" class="closed-link">
              {{ mrRef(props.row.prUrl, props.row.prNumber) }}<q-icon name="open_in_new" size="13px" />
            </a>
            <q-btn
              v-if="!isRecordOnly(props.row) && patchButtonState(props.row.close) === 'download'"
              dense
              flat
              no-caps
              size="sm"
              color="primary"
              icon="download"
              label="부분 패치"
              class="q-ml-sm"
              :disable="patchDownload.busy.value"
              data-test="closed-patch-download"
              @click="downloadPatch(props.row)"
            />
            <span v-else-if="!isRecordOnly(props.row) && patchButtonState(props.row.close) === 'empty'" class="text-grey-8 q-ml-sm" data-test="closed-patch-empty">패치 변경 없음</span>
          </q-td>
        </template>
        <template #body-cell-actions="props">
          <q-td :props="props" @click.stop>
            <q-btn
              flat
              round
              dense
              size="sm"
              icon="delete"
              color="grey-8"
              :aria-label="`작업 #${props.row.id} 삭제`"
              data-test="closed-delete"
              @click="remove(props.row)"
            >
              <q-tooltip>삭제</q-tooltip>
            </q-btn>
          </q-td>
        </template>
      </q-table>

      <div v-if="totalPages > 1" class="row justify-center q-mt-md">
        <q-pagination
          :model-value="filter.page + 1"
          :max="totalPages"
          :max-pages="$q.screen.lt.md ? 5 : 9"
          direction-links
          data-test="closed-pagination"
          @update:model-value="(p: number) => setFilter({ page: p - 1 })"
        />
      </div>
    </template>
  </q-page>
</template>

<style scoped>
.filters {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px 12px;
}
.filters__repo {
  flex: 0 1 280px;
  min-width: 220px;
}
.filters__date {
  width: 160px;
}
/* 폰: 레포는 한 줄, 날짜 둘은 반씩 */
@media (max-width: 599px) {
  .filters__repo {
    flex: 1 1 100%;
  }
  .filters__date {
    flex: 1 1 calc(50% - 6px);
    width: auto;
    min-width: 0;
  }
}
.title-link {
  color: inherit;
  text-decoration: none;
}
.title-link:hover {
  text-decoration: underline;
}
/* 긴 제목은 표를 밀지 않고 줄을 바꾼다 */
.closed-title-cell {
  white-space: normal;
  min-width: 240px;
}
.closed-chip {
  display: inline-block;
  font-size: 11.5px;
  font-weight: 600;
  padding: 2px 8px;
  border-radius: 4px;
  white-space: nowrap;
  color: #455a64;
  background: rgba(69, 90, 100, 0.1);
}
.closed-link {
  display: inline-flex;
  align-items: center;
  gap: 2px;
  font-weight: 600;
  color: #1976d2;
  text-decoration: none;
}
.closed-card {
  display: flex;
  flex-direction: column;
  gap: 4px;
  padding: 12px;
}
.closed-card__delete {
  min-width: 44px;
  min-height: 44px;
  margin: -10px -10px -10px 4px;
}
.closed-meta {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 4px 10px;
}
</style>
