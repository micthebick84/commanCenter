<script setup lang="ts">
import { useQuasar } from 'quasar'
import BrandMark from '~/components/BrandMark.vue'
import { useHydrationSafeAuth } from '~/composables/useHydrationSafeAuth'
import { attentionGroup } from '~/composables/taskStages'
import { countInbox, inboxListParams, type InboxRow } from '~/composables/taskInbox'

const auth = useAuthStore()
// 인증 분기는 SSR(항상 비로그인)과 하이드레이션 결과가 같도록 게이트된 값으로 그린다 — 로그아웃 동작만 스토어를 직접 쓴다.
const { isAuthenticated, isAdmin, me } = useHydrationSafeAuth()
const $q = useQuasar()
const route = useRoute()
const isAdminRoute = computed(() => route.path.startsWith('/admin'))

// 요청 탭 배지 — 관리자에게만, 처리가 필요한 요청 수(attention). 조회 실패·빈 응답은 0으로 두고 조용히 넘어간다.
const requestsAttention = ref(0)
async function loadRequestsAttention() {
  if (!auth.isAdmin) {
    requestsAttention.value = 0
    return
  }
  try {
    const summary = await useApi<{ received: number; attention: number }>('/api/admin/requests/summary')
    requestsAttention.value = summary?.attention ?? 0
  } catch {
    requestsAttention.value = 0
  }
}
onMounted(loadRequestsAttention)
watch(() => route.path, loadRequestsAttention)

// 처리함 배지 — 관리자에게만, 처리함 화면과 같은 기준(전체 작업 200건, 후보만)으로 센다. 폭과 무관하게 조회(위 탭·하단 내비 모두).
const inboxCount = ref(0)
async function loadInboxCount() {
  if (!auth.isAdmin) {
    inboxCount.value = 0
    return
  }
  try {
    const page = await useApi<{ content: InboxRow[] }>('/api/tasks', { params: inboxListParams() })
    inboxCount.value = countInbox(page?.content ?? [])
  } catch {
    inboxCount.value = 0
  }
}
onMounted(loadInboxCount)
watch(() => route.path, loadInboxCount)

// 하단 내비 "작업" 배지 — 일반 사용자의 모바일 목록 "확인 필요" 그룹 건수(attentionGroup, 목록과 같은 조건·50건 기준), 내 작업만.
// 관리자는 위 처리함 배지가 대신하므로 조회하지 않는다. 하단 내비가 있는 lt.md에서만 조회.
const tasksAttention = ref(0)
async function loadTasksAttention() {
  if (!auth.isAuthenticated || auth.isAdmin || !$q.screen.lt.md) {
    tasksAttention.value = 0
    return
  }
  try {
    const page = await useApi<{ content: { status: string }[] }>('/api/tasks', {
      params: { mine: 'true', excludeClosed: 'true', size: 50, sort: 'updatedAt,desc' },
    })
    tasksAttention.value = (page?.content ?? []).filter((t) => attentionGroup(t, false) === 'attention').length
  } catch {
    tasksAttention.value = 0
  }
}
onMounted(loadTasksAttention)
watch([() => route.path, () => $q.screen.lt.md], loadTasksAttention)

function handleLogout() {
  $q.dialog({
    title: '로그아웃',
    message: '정말로 로그아웃 하시겠습니까?',
    ok: { label: '로그아웃', color: 'primary', unelevated: true },
    cancel: { label: '취소', flat: true },
    persistent: true,
  }).onOk(() => {
    auth.logout()
  })
}
</script>

<template>
  <q-layout view="hHh lpR fFf">
    <q-header elevated class="bg-primary text-white">
      <q-toolbar>
        <!-- 좁은 화면(lt.md)에서는 제목이 탭에 밀려 "n"까지 줄어들므로 flex-shrink:0으로 고정 — Quasar shrink(col-shrink)는
             flex: 0 1 auto라 여전히 줄어든다. 데스크톱 배치는 그대로 (2026-09-06 모바일 QA)
             넓은 화면도 제목이 남는 폭을 q-space와 반씩 나눠 가져, 관리자 위 탭이 7개가 된 1024px 부근에서 "Symphon"으로 잘렸다 —
             toolbar-brand(min-width: max-content)로 내용 폭 아래로만 줄지 않게 막는다. 몫이 더 큰 넓은 화면의 배치는 그대로 (2026-11-24) -->
        <q-toolbar-title class="toolbar-brand" :class="{ 'toolbar-brand--fixed': $q.screen.lt.md }">
          <!-- 브랜드: 마크(A4) + 워드마크 "Symphony" — 2026-10-11 디자인 승인. 마크는 currentColor라 헤더 글자색(흰색)을 따른다. -->
          <NuxtLink to="/tasks" class="brand-link" data-test="brand-link">
            <BrandMark :size="24" />
            <span class="brand-link__name">Symphony</span>
          </NuxtLink>
        </q-toolbar-title>
        <q-tabs v-if="isAuthenticated && !$q.screen.lt.md" shrink>
          <q-route-tab to="/tasks" label="작업" />
          <q-route-tab v-if="isAdmin" to="/inbox" label="처리함">
            <q-badge v-if="inboxCount > 0" color="warning" text-color="dark" floating data-test="inbox-badge">{{ inboxCount }}</q-badge>
          </q-route-tab>
          <q-route-tab to="/closed" label="종료 작업" />
          <q-route-tab to="/questions" label="질문" />
          <q-route-tab to="/requests" label="요청">
            <q-badge v-if="isAdmin && requestsAttention > 0" color="red-9" floating data-test="requests-badge">{{ requestsAttention }}</q-badge>
          </q-route-tab>
          <q-route-tab v-if="isAdmin" to="/admin/workers" label="워커 헬스" />
          <q-route-tab v-if="isAdmin" to="/admin/mcp-catalog" label="MCP 카탈로그" />
          <q-route-tab v-if="isAdmin" to="/admin/repo-catalog" label="레포 카탈로그" />
          <q-route-tab v-if="isAdmin" to="/admin/work-record-devices" label="기록 연결" />
        </q-tabs>
        <q-space />
        <!-- xs(<600px)에서는 사용자명을 숨기고 역할 칩만 남긴다 — 사용자 블록이 두 줄로 꺾여 툴바가 깨지던 것 방지 -->
        <div v-if="me" class="row items-center no-wrap q-mr-sm" data-test="toolbar-user">
          <span v-if="!$q.screen.xs" class="q-mr-xs">{{ me.username || me.email }}</span>
          <q-chip
            v-if="isAdmin"
            color="amber"
            text-color="black"
            size="sm"
            label="ADMIN"
            dense
          />
        </div>
        <q-btn v-if="isAuthenticated" flat dense icon="logout" aria-label="로그아웃" @click="handleLogout" />
      </q-toolbar>
    </q-header>
    <q-footer v-if="isAuthenticated && $q.screen.lt.md" bordered class="bg-white bottom-nav" data-test="bottom-nav">
      <q-tabs dense no-caps align="justify" active-color="primary" indicator-color="transparent" class="text-grey-7">
        <q-route-tab to="/tasks" icon="assignment" label="작업">
          <q-badge v-if="!isAdmin && tasksAttention > 0" color="warning" text-color="dark" floating data-test="tasks-badge">{{ tasksAttention }}</q-badge>
        </q-route-tab>
        <q-route-tab v-if="isAdmin" to="/inbox" icon="inbox" label="처리함">
          <q-badge v-if="inboxCount > 0" color="warning" text-color="dark" floating data-test="inbox-badge">{{ inboxCount }}</q-badge>
        </q-route-tab>
        <q-route-tab to="/closed" icon="task_alt" label="종료 작업" />
        <q-route-tab to="/questions" icon="forum" label="질문" />
        <q-route-tab to="/requests" icon="campaign" label="요청">
          <q-badge v-if="isAdmin && requestsAttention > 0" color="red-9" floating data-test="requests-badge">{{ requestsAttention }}</q-badge>
        </q-route-tab>
        <q-route-tab v-if="isAdmin" to="/admin/workers" icon="settings" label="관리" :class="{ 'q-tab--active text-primary': isAdminRoute }" />
      </q-tabs>
    </q-footer>
    <q-page-container>
      <slot />
    </q-page-container>
  </q-layout>
</template>

<style scoped>
/* 좁은 화면 브랜드: 내용 폭 고정(줄어들지 않음). q-toolbar(.row)의 .col-shrink/.q-toolbar__title 규칙보다 구체적이어야 한다. */
.q-toolbar > .toolbar-brand--fixed {
  flex: 0 0 auto;
}
/* 모든 폭: 브랜드(마크 + 워드마크)는 내용 폭 아래로 줄지 않는다 — Quasar .q-toolbar__title의 min-width: 1px보다 구체적이어야 한다 */
.q-toolbar > .toolbar-brand {
  min-width: max-content;
}
.brand-link {
  display: inline-flex;
  align-items: center;
  gap: 10px;
  color: inherit;
  text-decoration: none;
}
.brand-link__name {
  font-weight: 500;
  letter-spacing: 0.01em;
}
.bottom-nav {
  padding-bottom: env(safe-area-inset-bottom);
}
/* 관리자는 6칸 — Quasar 기본 좌우 여백 16px로는 375px에서 "관리"가 화면 밖으로 밀린다. 4px이면 320px에도 다 들어간다. */
.bottom-nav :deep(.q-tab) {
  min-height: 56px;
  padding: 0 4px;
}
</style>
