<script setup lang="ts">
// 배포 작업 고르기 — 새 질문 화면의 메뉴와 추천 카드가 같이 쓴다. 상한 MAX_DEPLOY_SELECTION.
// 이미 붙어 있는데 목록에 없거나 쓸 수 없게 된 작업(삭제·재배포 실패 등)은 흐린 줄로 남겨 해제만 허용한다
// (해제할 길이 없으면 그 id에 갇힌다 — DbConnectionPicker와 같은 규칙). known은 그 줄에 제목을 보여 줄 때만 쓴다.
import { useQuasar } from 'quasar'
import { MAX_DEPLOY_SELECTION, deployTaskLabel, type DeployTaskItem } from '~/composables/deployTasks'

const props = withDefaults(defineProps<{ items: DeployTaskItem[]; known?: DeployTaskItem[]; disabled?: boolean }>(), {
  known: () => [],
  disabled: false,
})
const model = defineModel<number[]>({ default: () => [] })
const $q = useQuasar()

const hiddenIds = computed(() => model.value.filter((id) => !props.items.some((i) => i.id === id)))
function hiddenLabel(id: number) {
  const k = props.known.find((t) => t.id === id)
  return k ? `#${k.id} ${k.title}` : `배포 작업 #${id}`
}

function toggle(id: number) {
  if (props.disabled) return
  const next = [...model.value]
  const idx = next.indexOf(id)
  if (idx >= 0) next.splice(idx, 1) // 해제는 항상 가능
  else {
    const it = props.items.find((i) => i.id === id)
    if (!it || !it.usable) return
    if (next.length >= MAX_DEPLOY_SELECTION) {
      $q.notify({ type: 'warning', message: `배포 작업은 최대 ${MAX_DEPLOY_SELECTION}개까지 고를 수 있습니다` })
      return
    }
    next.push(id)
  }
  model.value = next
}

defineExpose({ toggle })
</script>

<template>
  <div class="deploy-picker">
    <div v-if="items.length === 0 && hiddenIds.length === 0" class="text-caption text-grey-7 q-px-sm">
      고를 수 있는 배포 작업이 없습니다
    </div>
    <q-item v-for="i in items" :key="i.id" dense tag="label" :disable="disabled || (!i.usable && !model.includes(i.id))">
      <q-item-section side>
        <q-checkbox
          :model-value="model.includes(i.id)"
          :disable="disabled || (!i.usable && !model.includes(i.id))"
          dense
          :aria-label="deployTaskLabel(i)"
          :data-test="`deploy-item-${i.id}`"
          @update:model-value="toggle(i.id)"
        />
      </q-item-section>
      <q-item-section>
        <q-item-label class="deploy-label">{{ deployTaskLabel(i) }}</q-item-label>
      </q-item-section>
    </q-item>
    <q-item v-for="id in hiddenIds" :key="`x${id}`" dense tag="label" :data-test="`deploy-unavailable-${id}`">
      <q-item-section side>
        <q-checkbox :model-value="true" dense :disable="disabled" :aria-label="hiddenLabel(id)" @update:model-value="toggle(id)" />
      </q-item-section>
      <q-item-section>
        <q-item-label class="text-grey-7 deploy-label">{{ hiddenLabel(id) }} · 지금은 볼 수 없음</q-item-label>
        <q-item-label caption>해제하면 다시 고를 수 없습니다</q-item-label>
      </q-item-section>
    </q-item>
  </div>
</template>

<style scoped>
.deploy-label {
  white-space: normal;
  word-break: break-word;
}
</style>
