<script setup lang="ts">
import { failMsg } from '~/composables/failMessage'
import { useQuasar } from 'quasar'
import { confirmDialog } from '~/composables/confirmDialog'
import AdminSectionTabs from '~/components/tasks/AdminSectionTabs.vue'
import AdminFormDialog from '~/components/AdminFormDialog.vue'
import AdminCatalogCard from '~/components/AdminCatalogCard.vue'
import AdminInfoBanner from '~/components/AdminInfoBanner.vue'
import DbConnectionAdminDialog from '~/components/DbConnectionAdminDialog.vue'
import DeployConfigEditor from '~/components/admin/DeployConfigEditor.vue'
import { cloneDeployConfig, deployConfigChanged, emptyDeployConfig, isEmptyDeployConfig, toWireDeployConfig, type DeployConfig } from '~/composables/deployConfig'

definePageMeta({ layout: 'default' })

interface RepoEntry {
  id: number
  alias: string
  gitUrl: string
  host: string
  ownerRepo: string | null
  defaultBranch: string | null
  description: string | null
  /** 질문 레포 추천에 외부로 보내는 말 — 서버 PUT/POST는 null=유지, 빈 문자열=비움 */
  routeHint: string | null
  enabled: boolean
  createdBy: string | null
  createdAt: string
  updatedAt: string
  artifactEnabled: boolean
  artifactPath: string | null
  prebuildEnabled: boolean
  /** 종료 부분 패치 만들기(스펙 2026-11-10) — 미리 빌드 명령이 있어야 켤 수 있다 */
  patchEnabled?: boolean
  prebuildCommand: string | null
  prebuildArtifact: string | null
  prebuildToolchain: string | null
  noteFolder: string | null
  /** 여러 고객사가 함께 쓰는 공용 레포 — 종료 때 작업을 보고 노트 폴더를 고른다(스펙 2026-12-09). 옛 API 응답에는 없다 */
  noteFolderPerTask?: boolean
  dbMigrationManaged: boolean
  dbScriptDir: string | null
  /** 배포 설정(DB 자리·변수) — 관리자 목록에서만 채워진다, 없으면 null */
  deployConfig?: DeployConfig | null
}

const $q = useQuasar()
const entries = ref<RepoEntry[]>([])
const loading = ref(false)
const checkingIds = ref<Set<number>>(new Set())

// 목록 검색 — 별칭·경로·Git URL·브랜치·설명·노트 폴더·호스트에서 대소문자 없이 찾는다(공백으로 나눈 낱말이 모두 들어 있어야 함)
const search = ref<string | null>('')
const searchActive = computed(() => !!search.value?.trim())
const filteredEntries = computed(() => {
  const words = (search.value ?? '').trim().toLowerCase().split(/\s+/).filter(Boolean)
  if (!words.length) return entries.value
  return entries.value.filter((e) => {
    const text = [e.alias, e.ownerRepo, e.gitUrl, e.defaultBranch, e.description, e.routeHint, e.noteFolder, e.host]
      .filter(Boolean)
      .join(' ')
      .toLowerCase()
    return words.every((w) => text.includes(w))
  })
})

// 레포별 공용 DB 접속정보 (스펙 2026-10-02 §7)
const dbAdminOpen = ref(false)
const dbAdminRepo = ref<{ id: number; alias: string } | null>(null)
function openDbAdmin(e: RepoEntry) {
  dbAdminRepo.value = { id: e.id, alias: e.alias }
  dbAdminOpen.value = true
}

async function load() {
  loading.value = true
  try {
    entries.value = await useApi<RepoEntry[]>('/api/admin/repo-catalog')
  } catch (e: any) {
    $q.notify({ type: 'negative', message: e?.data?.message ?? failMsg('카탈로그 조회') })
  } finally {
    loading.value = false
  }
}

// 부분 패치 전역 스위치(CLOSE_PATCH_ENABLED) — 꺼져 있으면 레포의 "부분 패치 만들기"가 효과가 없다.
// 조회 실패·응답 전에는 false로 두어 안내를 그리지 않는다(잘못된 경고보다 없음)
const patchSwitchOff = ref(false)
async function loadPatchSwitch() {
  try {
    const res = await useApi<{ enabled: boolean }>('/api/admin/repo-catalog/close-patch-switch')
    patchSwitchOff.value = res?.enabled === false
  } catch {
    patchSwitchOff.value = false
  }
}
const PATCH_SWITCH_OFF_TEXT = '전역 스위치(CLOSE_PATCH_ENABLED)가 꺼져 있어 지금은 효과가 없습니다'
onMounted(() => {
  load()
  loadPatchSwitch()
})

async function check(e: RepoEntry) {
  checkingIds.value.add(e.id)
  try {
    const res = await useApi<{
      reachable: boolean
      defaultBranch: string | null
      branchCount: number
      error: string | null
    }>(`/api/admin/repo-catalog/${e.id}/check`, { method: 'POST' })
    if (res.reachable) {
      $q.notify({
        type: 'positive',
        message: `${e.alias}: 연결 성공 (브랜치 ${res.branchCount}개, 기본 ${res.defaultBranch ?? '-'})`,
        timeout: 4000,
      })
    } else {
      $q.notify({ type: 'negative', message: `${e.alias}: 연결 실패`, caption: res.error ?? undefined })
    }
  } catch (err: any) {
    $q.notify({ type: 'negative', message: err?.data?.message ?? failMsg('체크 호출') })
  } finally {
    checkingIds.value.delete(e.id)
  }
}

// 등록/수정 다이얼로그
const showForm = ref(false)
const editingId = ref<number | null>(null)
const form = reactive({
  alias: '',
  gitUrl: '',
  defaultBranch: '',
  description: '',
  routeHint: '',
  enabled: true,
  artifactEnabled: false,
  artifactPath: '',
  prebuildEnabled: false,
  patchEnabled: false,
  prebuildCommand: '',
  prebuildArtifact: '',
  prebuildToolchain: '',
  noteFolder: '',
  noteFolderPerTask: false,
  dbMigrationManaged: false,
  dbScriptDir: '',
})
// 부분 패치는 미리 빌드 명령이 있어야 켤 수 있다(서버도 400) — 명령을 지우면 체크도 내린다
const patchBlocked = computed(() => !form.prebuildCommand.trim())
watch(patchBlocked, (blocked) => {
  if (blocked) form.patchEnabled = false
})
// 수정 창을 열 때의 노트 폴더 — 바뀌었을 때만 보낸다(그 사이 첫 종료가 자동 기록한 값을 덮지 않게, 스펙 2026-10-28 close-note-folder §3-1)
let originalNoteFolder = ''
// '작업마다 정함'도 바꿨을 때만 보낸다(서버는 null이면 그대로 둔다 — 켜기/끄기 토글 같은 부분 바디가 이 칸을 건드리지 않게)
let originalNoteFolderPerTask = false
// DB 쓰기 두 칸도 같은 이유로 바꿨을 때만 보낸다(스펙 2026-11-03 task-type-db-write §6.6·§6.8 — 서버는 null이면 그대로 둔다)
let originalDbMigrationManaged = false
let originalDbScriptDir = ''
// 배포 설정도 바꿨을 때만 보낸다(서버는 키 없음·null이면 그대로 둔다)
const deployConfig = ref<DeployConfig>(emptyDeployConfig())
const deployConfigProblems = ref<string[]>([])
let originalDeployConfig: DeployConfig | null = null
const deployCopySources = computed(() =>
  entries.value
    .filter((r) => r.id !== editingId.value && r.deployConfig)
    .map((r) => ({ id: r.id, alias: r.alias, deployConfig: r.deployConfig as DeployConfig })),
)
const submitting = ref(false)

function openCreate() {
  editingId.value = null
  form.alias = ''
  form.gitUrl = ''
  form.defaultBranch = ''
  form.description = ''
  form.routeHint = ''
  form.enabled = true
  form.artifactEnabled = false
  form.artifactPath = ''
  form.prebuildEnabled = false
  form.patchEnabled = false
  form.prebuildCommand = ''
  form.prebuildArtifact = ''
  form.prebuildToolchain = ''
  form.noteFolder = ''
  form.noteFolderPerTask = false
  form.dbMigrationManaged = false
  form.dbScriptDir = ''
  deployConfig.value = emptyDeployConfig()
  deployConfigProblems.value = [] // 편집기가 다시 마운트되며 새로 알리지만, 닫힌 창의 문제가 남지 않게 먼저 비운다
  originalDeployConfig = null
  showForm.value = true
}

function openEdit(e: RepoEntry) {
  editingId.value = e.id
  form.alias = e.alias
  form.gitUrl = e.gitUrl
  form.defaultBranch = e.defaultBranch ?? ''
  form.description = e.description ?? ''
  form.routeHint = e.routeHint ?? ''
  form.enabled = e.enabled
  form.artifactEnabled = e.artifactEnabled ?? false
  form.artifactPath = e.artifactPath ?? ''
  form.prebuildEnabled = e.prebuildEnabled ?? false
  form.patchEnabled = e.patchEnabled ?? false
  form.prebuildCommand = e.prebuildCommand ?? ''
  form.prebuildArtifact = e.prebuildArtifact ?? ''
  form.prebuildToolchain = e.prebuildToolchain ?? ''
  form.noteFolder = e.noteFolder ?? ''
  originalNoteFolder = form.noteFolder
  form.noteFolderPerTask = e.noteFolderPerTask ?? false
  originalNoteFolderPerTask = form.noteFolderPerTask
  form.dbMigrationManaged = e.dbMigrationManaged ?? false
  form.dbScriptDir = e.dbScriptDir ?? ''
  originalDbMigrationManaged = form.dbMigrationManaged
  originalDbScriptDir = form.dbScriptDir
  deployConfig.value = cloneDeployConfig(e.deployConfig)
  deployConfigProblems.value = []
  originalDeployConfig = cloneDeployConfig(e.deployConfig)
  showForm.value = true
}

async function submit() {
  // 편집기가 알린 문제(같은 항목 키 두 행 등)가 있으면 보내지 않는다 — 보내면 같은 키의 뒤 값만 남는다
  if (deployConfigProblems.value.length) {
    $q.notify({ type: 'negative', message: deployConfigProblems.value[0] })
    return
  }
  submitting.value = true
  try {
    const body: Record<string, unknown> = {
      alias: form.alias,
      gitUrl: form.gitUrl,
      defaultBranch: form.defaultBranch || null,
      description: form.description || null,
      // 빈 문자열 = 비움(수정), 등록은 서버가 null로 저장 — null을 보내면 서버가 '유지'로 읽는다
      routeHint: form.routeHint,
      enabled: form.enabled,
      artifactEnabled: form.artifactEnabled,
      artifactPath: form.artifactPath || null,
      prebuildEnabled: form.prebuildEnabled,
      patchEnabled: form.patchEnabled,
      prebuildCommand: form.prebuildCommand.trim() || null,
      prebuildArtifact: form.prebuildArtifact.trim() || null,
      prebuildToolchain: form.prebuildToolchain.trim() || null,
    }
    // 등록은 비면 null, 수정은 바꿨을 때만(빈 문자열 = 비움 → 다음 종료 때 다시 정함)
    if (!editingId.value) body.noteFolder = form.noteFolder.trim() || null
    else if (form.noteFolder.trim() !== originalNoteFolder.trim()) body.noteFolder = form.noteFolder.trim()
    // 작업마다 정함: 등록은 켰을 때만(예전 등록 바디 그대로), 수정은 바꿨을 때만
    if (!editingId.value) {
      if (form.noteFolderPerTask) body.noteFolderPerTask = true
    } else if (form.noteFolderPerTask !== originalNoteFolderPerTask) body.noteFolderPerTask = form.noteFolderPerTask
    // DB 쓰기 칸: 등록은 기본값이 아닐 때만(예전 등록 바디 그대로), 수정은 바꿨을 때만(빈 폴더 = 기본 폴더로 되돌림)
    if (!editingId.value) {
      if (form.dbMigrationManaged) body.dbMigrationManaged = true
      if (form.dbScriptDir.trim()) body.dbScriptDir = form.dbScriptDir.trim()
    } else {
      if (form.dbMigrationManaged !== originalDbMigrationManaged) body.dbMigrationManaged = form.dbMigrationManaged
      if (form.dbScriptDir.trim() !== originalDbScriptDir.trim()) body.dbScriptDir = form.dbScriptDir.trim()
    }
    // 배포 설정: 등록은 비어 있지 않을 때만, 수정은 바뀌었을 때만(비우면 빈 설정을 보내 지운다)
    if (!editingId.value) {
      if (!isEmptyDeployConfig(deployConfig.value)) body.deployConfig = toWireDeployConfig(deployConfig.value)
    } else if (deployConfigChanged(originalDeployConfig, deployConfig.value)) {
      body.deployConfig = toWireDeployConfig(deployConfig.value)
    }
    if (editingId.value) {
      await useApi(`/api/admin/repo-catalog/${editingId.value}`, { method: 'PUT', body })
      $q.notify({ type: 'positive', message: '수정 완료' })
    } else {
      await useApi('/api/admin/repo-catalog', { method: 'POST', body })
      $q.notify({ type: 'positive', message: '등록 완료' })
    }
    showForm.value = false
    await load()
  } catch (e: any) {
    $q.notify({ type: 'negative', message: e?.data?.message ?? failMsg('저장') })
  } finally {
    submitting.value = false
  }
}

async function toggleEnabled(e: RepoEntry) {
  try {
    await useApi(`/api/admin/repo-catalog/${e.id}`, {
      method: 'PUT',
      body: {
        alias: e.alias,
        gitUrl: e.gitUrl,
        defaultBranch: e.defaultBranch,
        description: e.description,
        enabled: !e.enabled,
      },
    })
    await load()
  } catch (err: any) {
    $q.notify({ type: 'negative', message: err?.data?.message ?? failMsg('활성화 토글') })
  }
}

async function remove(e: RepoEntry) {
  if (!(await confirmDialog($q, `'${e.alias}' 레포 카탈로그 항목을 삭제하시겠습니까? (이미 등록된 작업의 스냅샷은 보존됨)`, { title: '레포 카탈로그 항목 삭제', ok: '삭제' }))) return
  try {
    await useApi(`/api/admin/repo-catalog/${e.id}`, { method: 'DELETE' })
    $q.notify({ type: 'positive', message: '삭제 완료' })
    await load()
  } catch (err: any) {
    $q.notify({ type: 'negative', message: err?.data?.message ?? failMsg('삭제') })
  }
}

const canSubmit = computed(
  () => !submitting.value && !!form.alias.trim() && !!form.gitUrl.trim(),
)

// 목록의 노트 폴더 줄 — '작업마다 정함'이면 카탈로그 값은 Claude가 못 정할 때의 대체 폴더다
function noteFolderLabel(e: Pick<RepoEntry, 'noteFolder' | 'noteFolderPerTask'>): string {
  if (e.noteFolderPerTask) return `작업마다 정함 (대체: ${e.noteFolder ?? '레포 별칭 폴더'})`
  return e.noteFolder ?? '자동'
}
</script>

<template>
  <q-page padding>
    <AdminSectionTabs />
    <div class="row items-center q-mb-md">
      <div class="text-h5">레포 카탈로그</div>
      <q-space />
      <q-btn
        color="primary"
        icon="add"
        label="새 레포 등록"
        unelevated
        data-test="open-create"
        @click="openCreate"
      />
    </div>

    <AdminInfoBanner summary="작업 등록 때 고르는 레포 목록">
      관리자가 등록한 레포. 사용자가 작업 등록 시 활성(enabled)된 항목을 한글 별칭으로 선택합니다.
      등록된 작업의 레포 정보는 작성 시점 스냅샷으로 박제되어, 카탈로그 변경/삭제 후에도 이력이 보존됩니다.
      (GitHub와 사내 GitLab 레포를 등록할 수 있습니다. 그 밖의 호스트는 저장은 되지만 작업 등록은 불가)
    </AdminInfoBanner>

    <q-input
      v-model="search"
      outlined
      dense
      clearable
      placeholder="별칭·경로·URL·설명으로 검색"
      aria-label="레포 카탈로그 검색"
      class="q-mb-md catalog-search"
      autocapitalize="off"
      autocorrect="off"
      spellcheck="false"
      data-test="catalog-search"
    >
      <template #prepend><q-icon name="search" /></template>
    </q-input>
    <div v-if="searchActive && entries.length" class="text-caption text-grey-7 q-mb-sm" data-test="catalog-search-count">
      {{ entries.length }}개 중 {{ filteredEntries.length }}개
    </div>

    <!-- 모바일: 7열 표는 가로 스크롤이 되므로 카드 목록으로 -->
    <div v-if="$q.screen.lt.md" class="catalog-cards" data-test="catalog-cards">
      <div v-if="loading && !entries.length" class="catalog-empty"><q-spinner size="28px" color="primary" /></div>
      <div v-else-if="!entries.length" class="catalog-empty">등록된 레포가 없습니다</div>
      <div v-else-if="!filteredEntries.length" class="catalog-empty" data-test="catalog-search-empty">검색 결과가 없습니다</div>
      <AdminCatalogCard
        v-for="e in filteredEntries"
        :key="e.id"
        :title="e.alias"
        :enabled="e.enabled"
        @toggle="toggleEnabled(e)"
      >
        <template #badges>
          <q-chip v-if="e.host === 'gitlab'" size="sm" dense color="blue-grey-2" text-color="grey-9" label="gitlab" class="q-ma-none" />
          <q-chip
            v-else-if="e.host !== 'github'"
            size="sm"
            dense
            color="orange-3"
            text-color="grey-9"
            :label="`${e.host} · 등록 불가`"
            class="q-ma-none"
          />
          <q-chip
            v-if="e.prebuildEnabled"
            size="sm"
            dense
            color="blue-grey-2"
            text-color="grey-9"
            label="미리 빌드"
            class="q-ma-none"
            data-test="catalog-prebuild-chip"
          />
          <q-chip
            v-if="e.patchEnabled"
            size="sm"
            dense
            color="blue-grey-2"
            text-color="grey-9"
            label="부분 패치"
            class="q-ma-none"
            data-test="catalog-patch-chip"
          />
          <span
            v-if="e.patchEnabled && patchSwitchOff"
            class="text-caption text-grey-7"
            data-test="catalog-patch-switch-off"
          >{{ PATCH_SWITCH_OFF_TEXT }}</span>
          <q-chip
            v-if="e.dbMigrationManaged"
            size="sm"
            dense
            color="blue-grey-2"
            text-color="grey-9"
            label="자동 마이그레이션"
            class="q-ma-none"
            data-test="catalog-db-migration-chip"
          />
        </template>
        <div class="row no-wrap items-center q-gutter-x-xs">
          <q-icon name="folder" size="14px" color="grey-6" />
          <code class="text-grey-9">{{ e.ownerRepo ?? '-' }}</code>
        </div>
        <div class="row no-wrap items-center q-gutter-x-xs">
          <q-icon name="call_split" size="14px" color="grey-6" />
          <span>{{ e.defaultBranch ?? '기본 브랜치 자동 감지' }}</span>
        </div>
        <code class="text-grey-7 card-url">{{ e.gitUrl }}</code>
        <div class="text-caption text-grey-7" data-test="catalog-note-folder">노트 폴더: {{ noteFolderLabel(e) }}</div>
        <div v-if="e.description" class="card-desc">{{ e.description }}</div>
        <template #actions>
          <q-btn
            flat
            no-caps
            icon="cable"
            label="연결 확인"
            color="primary"
            :loading="checkingIds.has(e.id)"
            data-test="card-check"
            @click="check(e)"
          />
          <q-btn flat no-caps icon="storage" label="DB 접속" color="primary" data-test="card-db" @click="openDbAdmin(e)" />
          <q-btn flat no-caps icon="edit" label="수정" color="primary" data-test="card-edit" @click="openEdit(e)" />
          <q-btn flat no-caps icon="delete" label="삭제" color="negative" data-test="card-delete" @click="remove(e)" />
        </template>
      </AdminCatalogCard>
    </div>

    <!-- wrap-cells: 긴 설명·URL이 줄바꿈되게(기본 nowrap이면 표가 넓어져 오른쪽 수정 아이콘이 가로 스크롤 뒤로 숨는다).
         그래도 넘치는 폭에서는 동작 열을 오른쪽에 고정한다(.catalog-table 스타일) -->
    <q-table
      v-else
      :rows="filteredEntries"
      :loading="loading"
      row-key="id"
      flat
      bordered
      wrap-cells
      class="catalog-table"
      :no-data-label="entries.length ? '검색 결과가 없습니다' : '등록된 레포가 없습니다'"
      :pagination="{ rowsPerPage: 50 }"
      :columns="[
        { name: 'enabled', label: '', field: 'enabled', align: 'center', style: 'width:60px' },
        { name: 'alias', label: '별칭', field: 'alias', align: 'left' },
        { name: 'ownerRepo', label: '경로', field: 'ownerRepo', align: 'left' },
        { name: 'gitUrl', label: 'Git URL', field: 'gitUrl', align: 'left' },
        { name: 'defaultBranch', label: '기본 브랜치', field: 'defaultBranch', align: 'center' },
        { name: 'description', label: '설명', field: 'description', align: 'left' },
        { name: 'actions', label: '', field: () => '', align: 'right', headerClasses: 'catalog-actions' },
      ]"
    >
      <template #body-cell-enabled="props">
        <q-td :props="props">
          <q-toggle
            :model-value="props.row.enabled"
            color="positive"
            @update:model-value="toggleEnabled(props.row)"
          />
        </q-td>
      </template>
      <template #body-cell-alias="props">
        <q-td :props="props">
          <span class="text-weight-medium">{{ props.row.alias }}</span>
          <q-chip
            v-if="props.row.host === 'gitlab'"
            size="sm"
            dense
            color="blue-grey-2"
            text-color="grey-9"
            label="gitlab"
          />
          <q-chip
            v-else-if="props.row.host !== 'github'"
            size="sm"
            dense
            color="orange-3"
            text-color="grey-9"
            :label="`${props.row.host} · 등록 불가`"
          />
          <q-chip
            v-if="props.row.prebuildEnabled"
            size="sm"
            dense
            color="blue-grey-2"
            text-color="grey-9"
            label="미리 빌드"
            data-test="catalog-prebuild-chip"
          />
          <q-chip
            v-if="props.row.patchEnabled"
            size="sm"
            dense
            color="blue-grey-2"
            text-color="grey-9"
            label="부분 패치"
            data-test="catalog-patch-chip"
          />
          <span
            v-if="props.row.patchEnabled && patchSwitchOff"
            class="text-caption text-grey-7"
            data-test="catalog-patch-switch-off"
          >{{ PATCH_SWITCH_OFF_TEXT }}</span>
          <q-chip
            v-if="props.row.dbMigrationManaged"
            size="sm"
            dense
            color="blue-grey-2"
            text-color="grey-9"
            label="자동 마이그레이션"
            data-test="catalog-db-migration-chip"
          />
          <div class="text-caption text-grey-7" data-test="catalog-note-folder">노트 폴더: {{ noteFolderLabel(props.row) }}</div>
        </q-td>
      </template>
      <template #body-cell-ownerRepo="props">
        <q-td :props="props"><code>{{ props.row.ownerRepo ?? '-' }}</code></q-td>
      </template>
      <template #body-cell-gitUrl="props">
        <q-td :props="props">
          <code style="word-break: break-all">{{ props.row.gitUrl }}</code>
        </q-td>
      </template>
      <template #body-cell-actions="props">
        <q-td :props="props" class="catalog-actions" data-test="catalog-actions">
          <q-btn
            flat
            dense
            icon="cable"
            color="primary"
            :loading="checkingIds.has(props.row.id)"
            :aria-label="`${props.row.alias} 연결 확인`"
            data-test="check"
            @click="check(props.row)"
          >
            <q-tooltip>연결 확인</q-tooltip>
          </q-btn>
          <q-btn flat dense icon="storage" color="primary" :aria-label="`${props.row.alias} DB 접속`" data-test="db" @click="openDbAdmin(props.row)">
            <q-tooltip>DB 접속(공용)</q-tooltip>
          </q-btn>
          <q-btn flat dense icon="edit" color="primary" :aria-label="`${props.row.alias} 수정`" @click="openEdit(props.row)" />
          <q-btn flat dense icon="delete" color="negative" :aria-label="`${props.row.alias} 삭제`" @click="remove(props.row)" />
        </q-td>
      </template>
    </q-table>

    <AdminFormDialog
      v-model="showForm"
      :title="editingId ? '레포 수정' : '새 레포 등록'"
      :submit-label="editingId ? '수정' : '등록'"
      :submitting="submitting"
      :can-submit="canSubmit"
      @submit="submit"
    >
      <template #default="{ mobile }">
        <q-input
          v-model="form.alias"
          label="별칭 (사용자에게 보일 한글명)"
          placeholder="Netis7.0"
          outlined
          :dense="!mobile"
          data-test="form-alias"
        />
        <!-- 모바일은 긴 placeholder가 잘리므로 GitHub 예시만 — GitLab 형식은 힌트가 안내.
             hide-bottom-space: 기본(20px 예약 + 절대배치)이면 두 줄로 꺾인 힌트가 다음 필드를 덮는다 -->
        <q-input
          v-model="form.gitUrl"
          label="Git URL"
          :placeholder="mobile ? 'https://github.com/owner/repo.git' : 'https://github.com/owner/repo.git 또는 https://gitlab.hamon.vip/group/sub/project.git'"
          outlined
          :dense="!mobile"
          :hide-bottom-space="mobile"
          inputmode="url"
          autocapitalize="off"
          autocorrect="off"
          spellcheck="false"
          hint="GitHub: 전체 URL · owner/repo · git@… / 사내 GitLab: 전체 URL 필수 (서버가 정규화)"
          data-test="form-giturl"
        />
        <q-input
          v-model="form.defaultBranch"
          label="기본 브랜치 (선택)"
          placeholder="비우면 자동 감지"
          outlined
          :dense="!mobile"
          autocapitalize="off"
          autocorrect="off"
          spellcheck="false"
        />
        <q-input
          v-model="form.description"
          label="설명 (선택)"
          type="textarea"
          outlined
          autogrow
          rows="2"
        />
        <q-input
          v-model="form.routeHint"
          label="추천 키워드 (선택)"
          hint="질문에서 이 레포를 찾을 때 쓰는 말(고객사·사이트 별칭, 버전, 주요 화면). 외부 추천 서비스로 전송되니 사람 이름·접속정보는 적지 마세요."
          type="textarea"
          outlined
          autogrow
          rows="2"
          maxlength="500"
          counter
          data-test="route-hint-input"
        />
        <q-toggle v-model="form.enabled" label="활성화 (사용자에게 노출)" color="positive" />
        <q-toggle
          v-model="form.artifactEnabled"
          label="종료 때 산출물 보관 (WAR·JAR·zip, 등록자 메일)"
          color="primary"
          data-test="form-artifact-enabled"
        />
        <q-input
          v-if="form.artifactEnabled"
          v-model="form.artifactPath"
          label="이미지 안 산출물 경로 (선택)"
          placeholder="비우면 자동: /opt/netis-artifact/의 파일 하나 → 없으면 webapps·/app의 WAR·JAR 하나"
          outlined
          :dense="!mobile"
          autocapitalize="off"
          autocorrect="off"
          spellcheck="false"
          data-test="form-artifact-path"
        />
        <q-input
          v-model="form.noteFolder"
          label="노트 폴더 (선택)"
          placeholder="HamonSoft/동부병원"
          hint="옵시디언 볼트 안 경로. 비우면 첫 작업 종료 때 자동으로 정해 여기에 기록됩니다."
          outlined
          :dense="!mobile"
          autocapitalize="off"
          autocorrect="off"
          spellcheck="false"
          data-test="form-note-folder"
        />
        <q-toggle
          v-model="form.noteFolderPerTask"
          label="노트 폴더: 작업마다 정함 (여러 고객사가 함께 쓰는 공용 레포)"
          color="primary"
          data-test="form-note-folder-per-task"
        />
        <div class="text-caption text-grey-7" data-test="form-note-folder-per-task-hint">
          켜면 작업을 종료할 때마다 Claude가 작업의 제목·설명·계획을 보고 고객사·현장 폴더를 고르고, 맞는 폴더가 없으면 새로 만듭니다(위 폴더에는 기록하지 않습니다). 판단하지 못하면 위 '노트 폴더'(비어 있으면 레포 별칭 폴더)에 남깁니다.
        </div>
        <q-toggle
          v-model="form.dbMigrationManaged"
          label="자동 마이그레이션 레포 (구현 단계에서 개발 DB에 직접 쓰지 않음)"
          color="primary"
          data-test="form-db-migration-managed"
        />
        <div class="text-caption text-grey-7">
          앱이 뜰 때 Flyway·Liquibase 등이 테이블 스크립트를 자동 실행하는 레포라면 켜세요. 켜면 구현 세션은 개발 DB에 쓰지 않고 레포의 마이그레이션 파일로 DB 변경을 만듭니다.
        </div>
        <q-input
          v-model="form.dbScriptDir"
          label="DB 변경 스크립트 폴더 (선택)"
          placeholder="db/symphony"
          outlined
          :dense="!mobile"
          autocapitalize="off"
          autocorrect="off"
          spellcheck="false"
          data-test="form-db-script-dir"
        />
        <div class="text-caption text-grey-7">
          구현 단계에서 개발 DB에 적용한 SQL을 task-&lt;번호&gt;.sql로 남기는 레포 안 폴더입니다. 비우면 기본 폴더(db/symphony)를 씁니다. 자동 마이그레이션 레포에서는 쓰이지 않습니다.
        </div>
        <q-toggle
          v-model="form.prebuildEnabled"
          label="배포 전 워커에서 미리 빌드"
          color="primary"
          data-test="form-prebuild-enabled"
        />
        <div class="text-caption text-grey-7">
          사내 라이브러리처럼 원격 Docker 안에서 받을 수 없는 의존성이 있을 때. 명령은 워커 PC에서 운영자 계정으로 실행됩니다. 명령에 비밀번호·토큰을 넣지 마세요 — 배포 로그에 그대로 보입니다.
        </div>
        <template v-if="form.prebuildEnabled || form.patchEnabled">
          <q-input
            v-model="form.prebuildCommand"
            label="빌드 명령"
            placeholder="mvn -B -o package"
            outlined
            :dense="!mobile"
            autocapitalize="off"
            autocorrect="off"
            spellcheck="false"
            data-test="form-prebuild-command"
          />
          <q-input
            v-model="form.prebuildArtifact"
            label="산출물 경로"
            placeholder="hm-dash/target/*.war"
            outlined
            :dense="!mobile"
            autocapitalize="off"
            autocorrect="off"
            spellcheck="false"
            data-test="form-prebuild-artifact"
          />
          <q-input
            v-model="form.prebuildToolchain"
            label="도구 이름 (선택)"
            placeholder="jdk8-maven"
            hint="워커 설정의 툴체인 이름. 비우면 워커 기본 환경"
            outlined
            :dense="!mobile"
            autocapitalize="off"
            autocorrect="off"
            spellcheck="false"
            data-test="form-prebuild-toolchain"
          />
        </template>
        <q-toggle
          v-model="form.patchEnabled"
          label="부분 패치 만들기"
          color="primary"
          :disable="patchBlocked"
          data-test="form-patch-enabled"
        />
        <div v-if="form.patchEnabled && patchSwitchOff" class="text-caption text-grey-7" data-test="form-patch-switch-off">
          {{ PATCH_SWITCH_OFF_TEXT }}
        </div>
        <div class="text-caption text-grey-7">
          종료 때 병합 전·후 빌드 결과를 비교해 바뀐 파일만 담은 패치 파일(zip)을 만들어 보관합니다.
          <span v-if="patchBlocked" data-test="form-patch-hint">미리 빌드 명령이 있어야 켤 수 있습니다</span>
        </div>
        <DeployConfigEditor
          v-model="deployConfig"
          v-model:problems="deployConfigProblems"
          :mobile="mobile"
          :copy-sources="deployCopySources"
        />
      </template>
    </AdminFormDialog>

    <DbConnectionAdminDialog v-model="dbAdminOpen" :repo="dbAdminRepo" />
  </q-page>
</template>

<style scoped>
.catalog-search {
  max-width: 420px;
}
/* 동작 아이콘 4개는 한 줄로, 표가 넘쳐도 오른쪽 끝에 붙어 보이게 */
.catalog-table :deep(.catalog-actions) {
  position: sticky;
  right: 0;
  z-index: 1;
  white-space: nowrap;
  background: #fff;
  box-shadow: -1px 0 0 rgba(0, 0, 0, 0.12);
}
</style>
