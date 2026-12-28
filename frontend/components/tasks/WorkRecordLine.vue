<script setup lang="ts">
// 작업 카드 마지막 줄 (설계 2026-12-26 §5.10) — 누가 어디서 무엇을 하는지. PC 이름은 보간으로만 그린다.
import { useNowTick } from '../../composables/useNowTick'
import { workRecordLine, type WorkRecordView } from '../../composables/workRecord'

const props = defineProps<{ view: WorkRecordView }>()
// 나이("3분 전")가 화면을 켜 둔 동안에도 흐르게 한다
const now = useNowTick()
const text = computed(() => workRecordLine(props.view, now.value ?? Date.now()))
</script>

<template>
  <div v-if="text" class="work-record-line" data-test="work-record-line">{{ text }}</div>
</template>

<style scoped>
.work-record-line {
  font-size: 12px;
  color: #616161;
  line-height: 1.4;
  overflow-wrap: anywhere;
}
</style>
