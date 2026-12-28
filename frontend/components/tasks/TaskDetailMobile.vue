<script setup lang="ts">
// 모바일 상세 본문 (스펙 2026-09-06 §4.2, 캔버스 Detail/DetailHistory): 아코디언 섹션. 현재 단계 섹션만 기본 펼침.
// 데이터 조회/액션은 부모([id].vue) 소유. 인터뷰 패널·디자인 카드·이력은 슬롯으로 받는다.
import MarkdownViewerDialog from '~/components/MarkdownViewerDialog.vue'
import { renderMarkdown } from '~/composables/useMarkdown'
import type { StageStep } from '~/composables/taskStages'
import { mrNoun, mrRef } from '~/composables/mergeRequestLabel'
import { implementationModeText } from '~/composables/implementationMode'
import { SIMPLE_INTERVIEW_LABEL } from '~/composables/interviewMode'
import RefRepoChips from '~/components/RefRepoChips.vue'
// DetailTask는 defineProps 타입에 쓰이므로 상대 경로 — vitest는 .nuxt 없이 돌아 SFC 매크로 타입의 `~/` import를 못 푼다.
import { taskRefContext, type RefRepoView } from '../../composables/refRepos'
import { taskTypeLabel } from '../../composables/taskType'
import { cardBranch, isRecordOnly, type WorkRecordView } from '../../composables/workRecord'

// [id].vue의 TaskResponse 중 이 컴포넌트가 읽는 부분집합
export interface DetailTask {
  id: number
  description: string
  status: string
  statusLabel: string
  repoAlias: string | null
  githubRepo: string
  githubBranch: string
  model: string
  effort: string
  failureReason: string | null
  retryCount: number
  maxRetry: number
  totalCostUsd: number | null
  totalTokens: number | null
  mcpsExtra: { name: string; transport: string }[]
  dbConnectionIds?: number[]
  deployDbSelection?: { slot: string; connectionId: number | null }[]
  implementationMode?: string
  implementationAttempt?: number
  attachments: { id: number; fileName: string; sizeBytes: number }[]
  envVars: { key: string; value: string; secret: boolean }[]
  analysis: { markdownResult: string; subtasksJson: string; approved: boolean } | null
  design: { designMarkdown: string } | null
  implementation: { prUrl: string | null; prNumber: number | null; headBranch: string | null; headSha: string | null } | null
  deployment: { deployUrl: string | null; deployHostPort: number | null; deployImage: string | null; deployedAt: string | null; deployLog: string | null } | null
  /** 읽기 전용 참조 repo (작업 스펙 2026-10-24 §4.9·§7.4) — 정보 영역 칩 줄. 바꾸는 "✎"은 부모의 모바일 대화 시트에 있다. */
  refRepos?: RefRepoView[]
  /** 질문 대화에서 이어 등록했으면 그 질문 id — 정보 영역 출처 링크 */
  sourceQuestionId?: number | null
  sourceRequestId?: number | null
  /** 작업 타입(스펙 2026-11-03 §4) — 요청 상세 섹션 머리의 칩. null·없음은 타입 없음이라 칩이 없다. */
  taskType?: string | null
  /** 이 작업 인터뷰의 superpowers 켬/끔(설계 2026-11-03 interview-superpowers-toggle §4) — false(간단 인터뷰)일 때만 정보 영역에 줄을 그린다. null·없음은 켬이다. */
  interviewSuperpowersEnabled?: boolean | null
  /** 직접 작업 묶음 — recordOnly면 워커·배포의 칸(구현·배포·지난 인터뷰·모델)을 그리지 않는다. */
  workRecord?: WorkRecordView | null
}

const props = defineProps<{
  task: DetailTask
  isAdmin: boolean
  steps: StageStep[]
  /** 진행 이력 아코디언 헤더 캡션용 건수 — null/undefined면 캡션을 아예 안 보여준다(아직 조회 전). */
  historyCount?: number | null
  /** 부모가 이미 연 빌드 로그(배포중·배포중지중). 연결은 부모([id].vue) 소유라 이 컴포넌트는 그대로 그리기만 한다 (스펙 2026-11-03 §5). */
  liveLog?: string
  /** 앱 로그 칸을 보일지 — 부모의 `appLogViewable`. 칸 안의 카드는 부모가 슬롯 `applog`로 넘기고, 칸을 펼칠 때만 마운트된다. */
  appLogViewable?: boolean
  /** 고른 DB 연결 중 구현 단계 쓰기가 열릴 수 있는 것이 있는가(스펙 2026-11-03 §6.1) — 정보 영역 "읽기 전용" 문구를 바꾼다. 없으면 읽기 전용 그대로. */
  dbWritable?: boolean
  /** 배포 때 고른 DB 연결 칩 라벨(스펙 2026-11-24) — 부모가 연결 목록으로 만들어 넘긴다. 비면 칩을 안 그린다. */
  deployDbChips?: string[]
}>()
const emit = defineEmits<{
  (e: 'retry'): void
  (e: 'download', attachment: { id: number; fileName: string; sizeBytes: number }): void
}>()

const recordOnly = computed(() => isRecordOnly(props.task))
const currentKey = computed(() => props.steps.find((s) => s.state === 'current' || s.state === 'failed')?.key ?? 'analysis')
const open = reactive<Record<string, boolean>>({
  history: false, request: false,
  analysis: currentKey.value === 'analysis', design: currentKey.value === 'design',
  impl: currentKey.value === 'impl', deploy: currentKey.value === 'deploy', interviews: false, info: false,
  // 앱 로그 칸은 접힌 채로 둔다 — 펼칠 때만 카드가 마운트돼 연결한다. 빌드 로그 칸도 접힌 채(연결은 부모가 이미 열었다).
  applog: false, buildlog: false,
})
// 빌드 로그 칸은 부모가 로그를 모으는 두 상태에서만 — 데스크톱 "실시간 로그"와 같다([id].vue의 status watch).
const BUILD_LOG_STATUSES = ['DEPLOYING', 'UNDEPLOYING']
const buildLogVisible = computed(() => BUILD_LOG_STATUSES.includes(props.task.status))
// 칸이 숨겨지면 접힌 상태로 되돌린다 — 다시 보여도 저절로 펼쳐져 연결하지 않게(앱 로그: 허용 상태 밖 → 안, 빌드 로그: 배포 끝 → 재배포).
watch(() => props.appLogViewable, (v) => { if (!v) open.applog = false })
watch(buildLogVisible, (v) => { if (!v) open.buildlog = false })
// 헤더 aria-controls ↔ 콘텐츠 id 연결 — 인스턴스 두 개가 동시에 마운트돼도 충돌하지 않도록 task.id를 접두어로 둔다.
function contentId(key: string) {
  return `task-${props.task.id}-${key}-content`
}
const analysisPreview = computed(() => renderMarkdown(props.task.analysis?.markdownResult))
const viewer = reactive({ open: false, title: '', markdown: null as string | null })
function openViewer(title: string, markdown: string | null) {
  viewer.title = title
  viewer.markdown = markdown
  viewer.open = true
}
// 구현 방식 (스펙 2026-10-15 §7) — 플랜 확정 이후에만(아니면 null)
const modeText = computed(() => implementationModeText(props.task))
function fmtTokens(n: number) {
  if (n >= 1_000_000) return (n / 1_000_000).toFixed(1) + 'M'
  if (n >= 1_000) return (n / 1_000).toFixed(1) + 'k'
  return String(n)
}
function fmtSize(bytes: number) {
  if (bytes >= 1024 * 1024) return `${(bytes / 1024 / 1024).toFixed(1)}MB`
  if (bytes >= 1024) return `${Math.round(bytes / 1024)}KB`
  return `${bytes}B`
}

// 배포 아코디언 헤더 캡션 — 배포 실패/진행 중일 때 "아직 배포 전"으로 잘못 보이던 것을 바로잡는다
// (리뷰 파인딩 8).
const IN_FLIGHT_DEPLOY_STATUSES = ['DEPLOY_PENDING', 'DEPLOYING', 'UNDEPLOY_PENDING', 'UNDEPLOYING']
const deployCaption = computed(() => {
  const t = props.task
  if (t.deployment?.deployUrl) return t.deployment.deployUrl
  if (t.status === 'DEPLOY_FAILED') return '배포 실패'
  if (IN_FLIGHT_DEPLOY_STATUSES.includes(t.status)) return '배포 진행 중'
  return '아직 배포 전'
})
</script>

<template>
  <div class="detail-mobile">
    <!--
      Quasar q-expansion-item은 접힌 상태에서도 .q-expansion-item__content를 DOM에 always-mount하고
      v-show로만 숨긴다(quasar.client.js getTransitionChild — withDirectives(div, [[vShow, showing]])).
      "현재 단계만 펼침" 요구(다른 6개 섹션은 진짜 미마운트)를 만족시키려면 q-slide-transition + v-if로
      직접 여닫이를 구현해야 한다 — 헤더(q-item)는 그대로 재사용해 48px 탭 타깃·룩앤필은 유지한다.
    -->
    <q-list bordered class="rounded-borders bg-white sections">
      <div class="acc-section" data-test="section-history">
        <q-item clickable class="acc-header" role="button" :aria-expanded="open.history" :aria-controls="contentId('history')" @click="open.history = !open.history">
          <q-item-section>
            <q-item-label>진행 이력</q-item-label>
            <q-item-label v-if="typeof historyCount === 'number'" caption>{{ historyCount }}건</q-item-label>
          </q-item-section>
          <q-item-section side><q-icon :name="open.history ? 'expand_less' : 'expand_more'" /></q-item-section>
        </q-item>
        <q-slide-transition>
          <div v-if="open.history" class="q-expansion-item__content" :id="contentId('history')">
            <slot name="history" />
          </div>
        </q-slide-transition>
      </div>

      <div class="acc-section" data-test="section-request">
        <q-item clickable class="acc-header" role="button" :aria-expanded="open.request" :aria-controls="contentId('request')" @click="open.request = !open.request">
          <q-item-section>
            <q-item-label>요청 상세</q-item-label>
            <q-item-label caption>{{ task.repoAlias ?? task.githubRepo }} · {{ cardBranch(task) }}</q-item-label>
          </q-item-section>
          <!-- 타입 칩 — 접힌 채로도 보이게 첫 섹션 머리에 둔다. 타입 없음(기존 작업 전부)이면 칩을 그리지 않는다 -->
          <q-item-section v-if="task.taskType" side>
            <q-chip dense size="sm" outline :label="taskTypeLabel(task.taskType)" data-test="task-type-chip" />
          </q-item-section>
          <q-item-section side><q-icon :name="open.request ? 'expand_less' : 'expand_more'" /></q-item-section>
        </q-item>
        <q-slide-transition>
          <div v-if="open.request" class="q-expansion-item__content" :id="contentId('request')">
            <q-card-section><div class="md-scroll"><pre class="req">{{ task.description }}</pre></div></q-card-section>
          </div>
        </q-slide-transition>
      </div>

      <div v-if="task.analysis" class="acc-section" data-test="section-analysis">
        <q-item clickable class="acc-header" role="button" :aria-expanded="open.analysis" :aria-controls="contentId('analysis')" @click="open.analysis = !open.analysis">
          <q-item-section>
            <q-item-label>분석 결과</q-item-label>
            <q-item-label caption>마크다운</q-item-label>
          </q-item-section>
          <q-item-section side><q-icon :name="open.analysis ? 'expand_less' : 'expand_more'" /></q-item-section>
        </q-item>
        <q-slide-transition>
          <div v-if="open.analysis" class="q-expansion-item__content" :id="contentId('analysis')">
            <q-card-section>
              <div class="md-preview"><div class="md-scroll markdown" v-html="analysisPreview" /><div class="fade" /></div>
              <q-btn outline color="primary" class="full-width q-mt-sm" label="전체 보기" data-test="analysis-open-viewer" @click="openViewer('분석 결과', task.analysis.markdownResult)" />
            </q-card-section>
          </div>
        </q-slide-transition>
      </div>

      <div v-if="task.design" class="acc-section" data-test="section-design">
        <q-item clickable class="acc-header" role="button" :aria-expanded="open.design" :aria-controls="contentId('design')" @click="open.design = !open.design">
          <q-item-section>
            <q-item-label>디자인 문서</q-item-label>
            <q-item-label caption>{{ task.status === 'DESIGN_REVIEW' ? '검토 대기' : '마크다운' }}</q-item-label>
          </q-item-section>
          <q-item-section side><q-icon :name="open.design ? 'expand_less' : 'expand_more'" /></q-item-section>
        </q-item>
        <q-slide-transition>
          <div v-if="open.design" class="q-expansion-item__content" :id="contentId('design')">
            <slot name="design">
              <q-card-section>
                <q-btn outline color="primary" class="full-width" label="전체 보기" @click="openViewer('디자인 문서', task.design.designMarkdown)" />
              </q-card-section>
            </slot>
          </div>
        </q-slide-transition>
      </div>

      <div v-if="!recordOnly" class="acc-section" data-test="section-impl">
        <q-item clickable class="acc-header" role="button" :aria-expanded="open.impl" :aria-controls="contentId('impl')" @click="open.impl = !open.impl">
          <q-item-section>
            <q-item-label>구현 결과</q-item-label>
            <q-item-label caption>{{ task.implementation?.prNumber ? mrRef(task.implementation.prUrl, task.implementation.prNumber) : '아직 구현 전' }}</q-item-label>
          </q-item-section>
          <q-item-section side><q-icon :name="open.impl ? 'expand_less' : 'expand_more'" /></q-item-section>
        </q-item>
        <q-slide-transition>
          <div v-if="open.impl" class="q-expansion-item__content" :id="contentId('impl')">
            <q-card-section v-if="task.implementation" class="kv">
              <div v-if="task.implementation.prUrl"><span class="k">{{ mrNoun(task.implementation.prUrl) }}</span><a :href="task.implementation.prUrl" target="_blank" rel="noopener">{{ mrNoun(task.implementation.prUrl) === 'MR' ? '!' : '#' }}{{ task.implementation.prNumber }} 열기</a></div>
              <div v-if="task.implementation.headBranch"><span class="k">브랜치</span><code>{{ task.implementation.headBranch }}</code></div>
              <div v-if="task.implementation.headSha"><span class="k">커밋</span><code>{{ task.implementation.headSha.slice(0, 7) }}</code></div>
            </q-card-section>
            <q-card-section v-else class="text-grey-7">플랜 확정·승인 뒤 워커가 구현합니다.</q-card-section>
          </div>
        </q-slide-transition>
      </div>

      <div v-if="!recordOnly" class="acc-section" data-test="section-deploy">
        <q-item clickable class="acc-header" role="button" :aria-expanded="open.deploy" :aria-controls="contentId('deploy')" @click="open.deploy = !open.deploy">
          <q-item-section>
            <q-item-label>배포</q-item-label>
            <q-item-label caption>{{ deployCaption }}</q-item-label>
          </q-item-section>
          <q-item-section side><q-icon :name="open.deploy ? 'expand_less' : 'expand_more'" /></q-item-section>
        </q-item>
        <q-slide-transition>
          <div v-if="open.deploy" class="q-expansion-item__content" :id="contentId('deploy')">
            <q-card-section v-if="deployDbChips?.length">
              <q-chip v-for="(label, idx) in deployDbChips" :key="`${idx}-${label}`" dense color="teal-1" text-color="teal-9" icon="storage" data-test="task-deploy-db-chip">배포 DB: {{ label }}</q-chip>
            </q-card-section>
            <q-card-section v-if="task.deployment?.deployUrl" class="kv">
              <div><span class="k">URL</span><a :href="task.deployment.deployUrl" target="_blank" rel="noopener">{{ task.deployment.deployUrl }}</a></div>
              <div><span class="k">포트</span><code>{{ task.deployment.deployHostPort }}</code></div>
              <div v-if="task.deployment.deployedAt"><span class="k">배포</span>{{ new Date(task.deployment.deployedAt).toLocaleString() }}</div>
            </q-card-section>
            <q-card-section v-else-if="task.status === 'DEPLOY_FAILED'" class="text-negative">{{ task.failureReason }}</q-card-section>
            <q-card-section v-else-if="IN_FLIGHT_DEPLOY_STATUSES.includes(task.status)" class="text-grey-7">배포 작업이 진행 중입니다</q-card-section>
            <q-card-section v-else class="text-grey-7">PR생성 상태에서 관리자가 배포할 수 있습니다.</q-card-section>
          </div>
        </q-slide-transition>
      </div>

      <!-- 앱 로그 — 허용 상태에서만. 카드는 슬롯이고, 이 v-if가 펼칠 때만 마운트(= 연결)하는 게이트다 -->
      <div v-if="appLogViewable" class="acc-section" data-test="section-applog">
        <q-item clickable class="acc-header" role="button" :aria-expanded="open.applog" :aria-controls="contentId('applog')" @click="open.applog = !open.applog">
          <q-item-section>
            <q-item-label>앱 로그</q-item-label>
            <q-item-label caption>배포된 앱의 실시간 로그</q-item-label>
          </q-item-section>
          <q-item-section side><q-icon :name="open.applog ? 'expand_less' : 'expand_more'" /></q-item-section>
        </q-item>
        <q-slide-transition>
          <div v-if="open.applog" :id="contentId('applog')" class="q-expansion-item__content">
            <q-card-section><slot name="applog" /></q-card-section>
          </div>
        </q-slide-transition>
      </div>

      <!-- 빌드 로그 — 배포중·배포중지중에만. 본문은 부모가 연 liveLog -->
      <div v-if="buildLogVisible" class="acc-section" data-test="section-buildlog">
        <q-item clickable class="acc-header" role="button" :aria-expanded="open.buildlog" :aria-controls="contentId('buildlog')" @click="open.buildlog = !open.buildlog">
          <q-item-section>
            <q-item-label>빌드 로그</q-item-label>
            <q-item-label caption>{{ task.status === 'UNDEPLOYING' ? '배포 중지 진행 중' : '배포 진행 중' }}</q-item-label>
          </q-item-section>
          <q-item-section side><q-icon :name="open.buildlog ? 'expand_less' : 'expand_more'" /></q-item-section>
        </q-item>
        <q-slide-transition>
          <div v-if="open.buildlog" :id="contentId('buildlog')" class="q-expansion-item__content">
            <q-card-section><pre class="deploy-log">{{ liveLog || '로그 대기 중…' }}</pre></q-card-section>
          </div>
        </q-slide-transition>
      </div>

      <div v-if="!recordOnly" class="acc-section" data-test="section-interviews">
        <q-item clickable class="acc-header" role="button" :aria-expanded="open.interviews" :aria-controls="contentId('interviews')" @click="open.interviews = !open.interviews">
          <q-item-section><q-item-label>지난 인터뷰</q-item-label></q-item-section>
          <q-item-section side><q-icon :name="open.interviews ? 'expand_less' : 'expand_more'" /></q-item-section>
        </q-item>
        <q-slide-transition>
          <div v-if="open.interviews" class="q-expansion-item__content" :id="contentId('interviews')">
            <slot name="interviews" />
          </div>
        </q-slide-transition>
      </div>

      <div class="acc-section" data-test="section-info">
        <q-item clickable class="acc-header" role="button" :aria-expanded="open.info" :aria-controls="contentId('info')" @click="open.info = !open.info">
          <q-item-section>
            <q-item-label>정보</q-item-label>
            <q-item-label caption>{{ recordOnly ? '사용량 · 첨부' : '모델 · 사용량 · 첨부' }}</q-item-label>
          </q-item-section>
          <q-item-section side><q-icon :name="open.info ? 'expand_less' : 'expand_more'" /></q-item-section>
        </q-item>
        <q-slide-transition>
          <div v-if="open.info" class="q-expansion-item__content" :id="contentId('info')">
            <q-card-section class="kv">
              <div v-if="!recordOnly"><span class="k">모델</span>{{ task.model }} · {{ task.effort }}</div>
              <div v-if="task.interviewSuperpowersEnabled === false" data-test="info-simple-interview"><span class="k">인터뷰</span>{{ SIMPLE_INTERVIEW_LABEL }}</div>
              <div v-if="modeText && !recordOnly" data-test="info-impl-mode"><span class="k">구현</span>{{ modeText }}</div>
              <div v-if="task.totalCostUsd != null"><span class="k">사용량</span>{{ fmtTokens(task.totalTokens ?? 0) }} 토큰 · ${{ Number(task.totalCostUsd).toFixed(2) }}</div>
              <div v-if="task.mcpsExtra.length"><span class="k">MCP</span>{{ task.mcpsExtra.map((m) => m.name).join(', ') }}</div>
              <div v-if="task.dbConnectionIds?.length" data-test="task-db-caption"><span class="k">DB</span>{{ task.dbConnectionIds.length }}개 연결 ({{ dbWritable ? '구현 단계에서는 쓰기 가능' : '읽기 전용' }})</div>
              <div v-if="task.refRepos?.length" data-test="info-refs"><RefRepoChips :items="task.refRepos" :context="taskRefContext(task.status)" /></div>
              <div v-if="task.sourceQuestionId"><span class="k">출처</span><NuxtLink :to="`/questions/${task.sourceQuestionId}`" data-test="info-source-question">↩ 질문 #{{ task.sourceQuestionId }}에서 이어짐</NuxtLink></div>
              <div v-if="task.sourceRequestId"><span class="k">출처</span><NuxtLink :to="`/requests/${task.sourceRequestId}`" data-test="info-source-request">↩ 요청 #{{ task.sourceRequestId }}에서 이어짐</NuxtLink></div>
              <div v-if="task.attachments.length" class="column" style="gap: 4px">
                <span class="k">첨부</span>
                <q-chip v-for="a in task.attachments" :key="a.id" clickable dense icon="attach_file" :label="`${a.fileName} (${fmtSize(a.sizeBytes)})`" @click="emit('download', a)" />
              </div>
              <div v-if="task.failureReason" class="text-negative"><span class="k">실패 사유</span>{{ task.failureReason }}</div>
              <q-btn v-if="task.status === 'FAILED' || task.status === 'DESIGN_FAILED'" unelevated color="primary" icon="refresh" :label="task.status === 'DESIGN_FAILED' ? '재시도' : `재시도 (${task.retryCount}/${task.maxRetry})`" :disable="task.status !== 'DESIGN_FAILED' && task.retryCount >= task.maxRetry" @click="emit('retry')" />
            </q-card-section>
          </div>
        </q-slide-transition>
      </div>
    </q-list>
    <MarkdownViewerDialog v-model="viewer.open" :title="viewer.title" :markdown="viewer.markdown" />
  </div>
</template>

<style scoped>
.sections :deep(.q-item) { min-height: 48px; }
.acc-section:not(:last-child) { border-bottom: 1px solid rgba(0, 0, 0, 0.08); }
.req { white-space: pre-wrap; margin: 0; font-family: inherit; font-size: 14px; }
.md-preview { position: relative; max-height: 9.3em; overflow: hidden; }
.fade { position: absolute; left: 0; right: 0; bottom: 0; height: 3em; background: linear-gradient(to bottom, rgba(255, 255, 255, 0), #fff); }
.kv { display: flex; flex-direction: column; gap: 8px; font-size: 13.5px; }
.kv .k { display: inline-block; width: 64px; color: #757575; }
</style>
