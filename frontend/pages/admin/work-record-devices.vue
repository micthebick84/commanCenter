<script setup lang="ts">
// 관리 > 기록 연결 — 직접 작업 기록을 보내는 PC의 토큰 발급·목록·폐기 (설계 2026-12-26 §5.7).
// 일반 사용자 차단은 다른 관리 화면처럼 전역 미들웨어(/admin)가 한다.
import { onBeforeUnmount, ref } from 'vue'
import { useQuasar, type QInput } from 'quasar'
import { failMsg } from '~/composables/failMessage'
import { confirmDialog } from '~/composables/confirmDialog'
import { useFullscreenDialog } from '~/composables/dialogLayout'
import { ageOf } from '~/composables/taskStages'
import AdminSectionTabs from '~/components/tasks/AdminSectionTabs.vue'
import AdminFormDialog from '~/components/AdminFormDialog.vue'
import AdminCatalogCard from '~/components/AdminCatalogCard.vue'

definePageMeta({ layout: 'default' })

// 서버의 WorkRecordDeviceDto.View — 토큰 칸은 없다.
interface Device {
  id: number
  userId: string
  pcName: string
  pluginVersion: string | null
  lastSignalAt: string | null
  lastRejectReason: string | null
  lastRejectAt: string | null
  revoked: boolean
  createdAt: string
}

const API = '/api/admin/work-record-devices'

// 서버가 적는 거절 이유. 표에 없는 이름은 받은 그대로 보인다.
const REJECT_TEXT = new Map([
  ['BAD_JSON', '본문을 읽지 못함'],
  ['BAD_SHAPE', '본문 모양이 다름'],
  ['BAD_FORMAT', '형식 번호가 다름 — 플러그인 버전 확인'],
  ['BAD_SEQ', '순번이 틀림'],
  ['BAD_PROBE', '레포 확인 목록이 틀림'],
  ['TOO_MANY', '한 번에 보낸 수가 너무 많음'],
  ['TOO_LARGE', '본문이 너무 큼'],
])

function signalText(d: Device): string {
  return d.lastSignalAt ? `${ageOf(d.lastSignalAt)} 전` : '신호 없음'
}

/** 거절 이유는 그 뒤 신호가 잘 와도 남으므로 언제 것인지 함께 보인다. */
function errorText(d: Device): string | null {
  if (!d.lastRejectReason) return null
  const reason = REJECT_TEXT.get(d.lastRejectReason) ?? d.lastRejectReason
  return d.lastRejectAt ? `${reason} · ${ageOf(d.lastRejectAt)} 전` : reason
}

const columns = [
  { name: 'pcName', label: 'PC 이름', field: 'pcName', align: 'left' as const },
  { name: 'userId', label: '사용자', field: 'userId', align: 'left' as const },
  { name: 'signal', label: '마지막 신호', field: signalText, align: 'left' as const },
  { name: 'plugin', label: '플러그인 버전', field: (d: Device) => d.pluginVersion ?? '-', align: 'left' as const },
  { name: 'error', label: '마지막 오류', field: (d: Device) => errorText(d) ?? '-', align: 'left' as const },
  { name: 'state', label: '상태', field: 'revoked', align: 'center' as const },
  { name: 'actions', label: '', field: () => '', align: 'right' as const },
]

const $q = useQuasar()
const devices = ref<Device[]>([])
const loading = ref(false)

function notifyFail(e: unknown, action: string) {
  $q.notify({ type: 'negative', message: (e as { data?: { message?: string } })?.data?.message ?? failMsg(action) })
}

async function load() {
  loading.value = true
  try {
    devices.value = await useApi<Device[]>(API)
  } catch (e: unknown) {
    notifyFail(e, 'PC 목록 조회')
  } finally {
    loading.value = false
  }
}
onMounted(load)

const showForm = ref(false)
const pcName = ref('')
const submitting = ref(false)

// 토큰 평문이 있는 곳은 이 ref 하나뿐이다 — 저장소·주소·콘솔·알림에 싣지 않고, 창이 닫히거나 화면을 떠나면 지운다.
const issuedToken = ref<string | null>(null)
const showToken = ref(false)
const tokenInput = ref<QInput | null>(null)
const fullscreen = useFullscreenDialog()

function clearToken() {
  issuedToken.value = null
}
onBeforeUnmount(clearToken)

function closeToken() {
  clearToken() // 닫힘 트랜지션을 기다리지 않는다
  showToken.value = false
}

function openIssue() {
  pcName.value = ''
  showForm.value = true
}

async function issue() {
  if (submitting.value || !pcName.value.trim()) return
  submitting.value = true
  try {
    const res = await useApi<{ token: string }>(API, { method: 'POST', body: { pcName: pcName.value.trim() } })
    showForm.value = false
    issuedToken.value = res.token
    showToken.value = true
    await load()
  } catch (e: unknown) {
    notifyFail(e, '발급')
  } finally {
    submitting.value = false
  }
}

async function copyToken() {
  if (!issuedToken.value) return
  try {
    if (navigator.clipboard?.writeText) {
      await navigator.clipboard.writeText(issuedToken.value)
      $q.notify({ type: 'positive', message: '복사했습니다' })
      return
    }
  } catch {
    // 아래에서 글을 선택해 준다
  }
  tokenInput.value?.select()
  $q.notify({ type: 'warning', message: '복사하지 못했습니다. 선택된 글을 직접 복사해 주세요' })
}

async function revoke(d: Device) {
  const ok = await confirmDialog($q, `'${d.pcName}' PC의 토큰을 폐기하시겠습니까? 이 PC의 기록 전송이 멈춥니다.`, {
    title: '토큰 폐기',
    ok: '폐기',
  })
  if (!ok) return
  try {
    await useApi(`${API}/${d.id}`, { method: 'DELETE' })
    $q.notify({ type: 'positive', message: '폐기했습니다' })
    await load()
  } catch (e: unknown) {
    notifyFail(e, '폐기')
  }
}
</script>

<template>
  <q-page padding>
    <AdminSectionTabs />
    <div class="row items-center q-mb-md">
      <div class="text-h5">기록 연결</div>
      <q-space />
      <q-btn color="primary" icon="add" label="발급" unelevated data-test="device-issue" @click="openIssue" />
    </div>

    <!-- 모바일: 7열 표는 가로 스크롤이 되므로 카드 목록으로 -->
    <div v-if="$q.screen.lt.md" class="catalog-cards" data-test="catalog-cards">
      <div v-if="loading && !devices.length" class="catalog-empty"><q-spinner size="28px" color="primary" /></div>
      <div v-else-if="!devices.length" class="catalog-empty">연결한 PC가 없습니다</div>
      <AdminCatalogCard v-for="d in devices" :key="d.id" :title="d.pcName">
        <template #badges>
          <q-chip
            size="sm"
            dense
            :color="d.revoked ? 'grey-3' : 'positive'"
            :text-color="d.revoked ? 'grey-9' : 'white'"
            :label="d.revoked ? '폐기됨' : '연결됨'"
            class="q-ma-none"
          />
        </template>
        <dl class="card-kv q-ma-none">
          <dt>사용자</dt>
          <dd>{{ d.userId }}</dd>
          <dt>마지막 신호</dt>
          <dd>{{ signalText(d) }}</dd>
          <dt>플러그인 버전</dt>
          <dd>{{ d.pluginVersion ?? '-' }}</dd>
          <dt>마지막 오류</dt>
          <dd>{{ errorText(d) ?? '-' }}</dd>
        </dl>
        <template v-if="!d.revoked" #actions>
          <q-btn flat no-caps icon="block" label="폐기" color="negative" data-test="device-revoke" @click="revoke(d)" />
        </template>
      </AdminCatalogCard>
    </div>

    <q-table
      v-else
      :rows="devices"
      :loading="loading"
      :columns="columns"
      row-key="id"
      flat
      bordered
      no-data-label="연결한 PC가 없습니다"
      :pagination="{ rowsPerPage: 50 }"
    >
      <template #body-cell-state="props">
        <q-td :props="props">
          <q-chip
            size="sm"
            dense
            :color="props.row.revoked ? 'grey-3' : 'positive'"
            :text-color="props.row.revoked ? 'grey-9' : 'white'"
            :label="props.row.revoked ? '폐기됨' : '연결됨'"
          />
        </q-td>
      </template>
      <template #body-cell-actions="props">
        <q-td :props="props">
          <q-btn
            v-if="!props.row.revoked"
            flat
            dense
            no-caps
            icon="block"
            label="폐기"
            color="negative"
            :aria-label="`${props.row.pcName} 폐기`"
            data-test="device-revoke"
            @click="revoke(props.row)"
          />
        </q-td>
      </template>
    </q-table>

    <AdminFormDialog
      v-model="showForm"
      title="토큰 발급"
      submit-label="발급"
      :submitting="submitting"
      :can-submit="!submitting && !!pcName.trim()"
      @submit="issue"
    >
      <template #default="{ mobile }">
        <q-input
          v-model="pcName"
          label="PC 이름"
          outlined
          :dense="!mobile"
          autocapitalize="off"
          autocorrect="off"
          spellcheck="false"
          hint="같은 PC 이름으로 다시 발급하면 이전 토큰은 못 씁니다"
          data-test="device-pc-name"
        />
      </template>
    </AdminFormDialog>

    <!-- persistent: 바깥 탭·ESC로 닫혀 토큰을 놓치지 않게 -->
    <q-dialog v-model="showToken" persistent :maximized="fullscreen" @hide="clearToken">
      <q-card style="width: min(560px, 100vw)">
        <q-card-section>
          <div class="text-h6">발급한 토큰</div>
        </q-card-section>
        <q-card-section class="q-pt-none">
          <q-banner dense rounded class="bg-orange-1 text-grey-9 q-mb-md">
            <template #avatar><q-icon name="warning" color="warning" /></template>
            이 토큰은 다시 볼 수 없습니다
          </q-banner>
          <q-input
            v-if="issuedToken"
            ref="tokenInput"
            :model-value="issuedToken"
            readonly
            outlined
            aria-label="토큰"
            data-test="device-token"
          />
        </q-card-section>
        <q-card-actions align="right">
          <q-btn flat icon="content_copy" label="복사" color="primary" data-test="device-token-copy" @click="copyToken" />
          <q-btn unelevated color="primary" label="닫기" data-test="device-token-close" @click="closeToken" />
        </q-card-actions>
      </q-card>
    </q-dialog>
  </q-page>
</template>
