<script setup lang="ts">
// A2UI 입력 폼 렌더러 (스펙 2026-12-03 §5.5·§5.6·§7) — parseSurface가 검증한 트리(ParsedSurface)를 그리기만 한다.
// 값은 부모가 쥔다(v-model): prop을 바꾸지 않고, 바뀔 때마다 새 값 맵을 update:modelValue로 올린다.
// 제출 글 합성·전송 상태·전송 호출은 부모(InterviewPanel)의 몫이고 여기서는 submit만 알린다.
// 트리 안의 모든 글(label·text·선택지·placeholder·버튼)은 모델이 쓴 것이라 텍스트 보간·속성 바인딩으로만 그린다 —
// v-html·innerHTML·마크다운·링크·이미지 금지(스펙 §7 "렌더").
// 클래스명은 Quasar 반응형 표시 헬퍼(xs/sm/md/lg/xl, gt-*, lt-*, *-hide)와 겹치지 않게 유지할 것(전역 CSS가 그런 요소를 숨긴다).
import { computed, ref, useId } from 'vue'
// defineProps 타입이 쓰는 import는 상대 경로로 둔다 — vitest는 .nuxt 없이 돌아 SFC 매크로 타입의 `~/`를 못 푼다.
import { FORM_TEXT_MAX, isFormEmpty } from '../../composables/a2uiForm'
import type { FormNode, FormValues, ParsedSurface } from '../../composables/a2uiForm'

type ChoiceNode = Extract<FormNode, { type: 'choice' }>
type FieldNode = Extract<FormNode, { type: 'field' }>

const props = defineProps<{ surface: ParsedSurface; modelValue: FormValues; disabled: boolean; sending: boolean }>()
const emit = defineEmits<{ 'update:modelValue': [values: FormValues]; submit: [] }>()

// 한 화면 안에서 라벨 연결용 id가 겹치지 않게 — useId는 SSR 하이드레이션에서도 같은 값이 나온다. node.id는 검증된 키라 id 속성에 안전하다.
const uid = useId()
const domId = (node: FormNode, part: 'label' | 'input') => `${uid}-${node.id}-${part}`

// 열 하나에 한 줄씩 쌓는 단일 컬럼 폼이라 Column은 묶음 표시가 따로 없다 — 트리를 위에서 아래로 펴서 잎만 그린다(깊이는 검증이 4로 묶었다).
function leaves(node: FormNode, out: Array<Exclude<FormNode, { type: 'column' }>> = []) {
  if (node.type === 'column') for (const child of node.children) leaves(child, out)
  else out.push(node)
  return out
}
const nodes = computed(() => leaves(props.surface.root))

// 값 맵은 일반 객체일 수도, 프로토타입 없는 객체일 수도, 반응형 프록시일 수도 있다 — own 속성만 읽고 모양이 틀리면 빈 값으로 본다.
function valueAt(key: string): string | string[] | undefined {
  return Object.prototype.hasOwnProperty.call(props.modelValue, key) ? props.modelValue[key] : undefined
}
const pickedOf = (node: ChoiceNode): string[] => {
  const x = valueAt(node.key)
  return Array.isArray(x) ? x : []
}
const textOf = (node: FieldNode): string => {
  const x = valueAt(node.key)
  return typeof x === 'string' ? x : ''
}

// 단일 선택 라디오는 값 하나(없으면 null), 복수는 배열을 모델로 받는다(q-option-group은 모양이 어긋나면 console.error를 낸다).
const radioModel = (node: ChoiceNode) => pickedOf(node)[0] ?? null

// 안내가 떠 있는 동안 사용자가 값을 고치면 바로 지운다.
const showEmptyHint = ref(false)

/** 한 키만 바꾼 새 값 맵을 올린다 — 프로토타입 없는 새 객체라 `constructor` 같은 키가 새지 않고 prop은 그대로다. */
function commit(key: string, value: string | string[]) {
  const next: FormValues = Object.create(null)
  for (const k of Object.keys(props.modelValue)) {
    const v = props.modelValue[k]
    next[k] = Array.isArray(v) ? [...v] : v
  }
  next[key] = value
  showEmptyHint.value = false
  emit('update:modelValue', next)
}

// disabled 가드는 q-* 컴포넌트가 이미 꺼지지만 꺼진 요소가 이벤트를 삼키지 않는 경우에도 안전하도록 핸들러에서도 건다.
function onChoice(node: ChoiceNode, picked: unknown) {
  if (props.disabled) return
  if (node.multiple) {
    // QCheckbox는 누른 순서대로 배열을 만든다 — 선택지 순서로 고르고, 모르는 값은 버린다.
    const chosen = Array.isArray(picked) ? picked : []
    commit(
      node.key,
      node.options.map((o) => o.value).filter((v) => chosen.includes(v)),
    )
  } else if (typeof picked === 'string' && node.options.some((o) => o.value === picked)) {
    commit(node.key, [picked])
  }
}

function onText(node: FieldNode, value: string | number | null) {
  if (props.disabled) return
  // 숫자 칸은 maxlength를 브라우저가 무시하므로 자르기는 여기서도 한다. 값은 항상 글(string)로 올린다 — isFormEmpty·composeAnswer가 글만 읽는다.
  commit(node.key, (value == null ? '' : String(value)).slice(0, FORM_TEXT_MAX))
}

function onSubmit() {
  // 부모가 이미 전송 중이거나 꺼져 있으면 아무것도 하지 않는다(중복 제출 방지)
  if (props.disabled || props.sending) return
  // 비었을 때도 버튼은 막지 않는다 — 눌렀을 때 왜 안 가는지 안내한다(스펙 §5.5)
  if (isFormEmpty(props.surface, props.modelValue)) {
    showEmptyHint.value = true
    return
  }
  showEmptyHint.value = false
  emit('submit')
}
</script>

<template>
  <div class="a2ui-form" data-test="a2ui-form">
    <template v-for="node in nodes" :key="node.id">
      <p v-if="node.type === 'text'" class="a2ui-text" :class="{ 'a2ui-caption': node.caption }">{{ node.text }}</p>

      <div v-else-if="node.type === 'choice'" class="a2ui-block">
        <div v-if="node.label !== ''" :id="domId(node, 'label')" class="a2ui-label">{{ node.label }}</div>
        <q-option-group
          :model-value="node.multiple ? pickedOf(node) : radioModel(node)"
          :options="node.options"
          :type="node.multiple ? 'checkbox' : 'radio'"
          :disable="disabled"
          :aria-labelledby="node.label !== '' ? domId(node, 'label') : undefined"
          class="a2ui-options"
          :data-test="`form-choice-${node.id}`"
          @update:model-value="onChoice(node, $event)"
        />
      </div>

      <div v-else-if="node.type === 'field'" class="a2ui-block">
        <label :for="domId(node, 'input')" class="a2ui-label">{{ node.label }}</label>
        <q-input
          :for="domId(node, 'input')"
          :model-value="textOf(node)"
          :type="node.multiline ? 'textarea' : node.numeric ? 'number' : 'text'"
          :autogrow="node.multiline"
          :placeholder="node.placeholder !== '' ? node.placeholder : undefined"
          :maxlength="FORM_TEXT_MAX"
          :disable="disabled"
          class="a2ui-input"
          outlined
          dense
          :data-test="`form-field-${node.id}`"
          @update:model-value="onText(node, $event)"
        />
      </div>

      <div v-else-if="node.type === 'button'" class="a2ui-submit">
        <q-btn
          :label="node.label"
          :color="node.primary ? 'primary' : 'grey-8'"
          :outline="!node.primary"
          :disable="disabled"
          :loading="sending"
          no-caps
          unelevated
          data-test="form-submit"
          @click="onSubmit"
        />
        <div v-if="showEmptyHint" class="a2ui-hint" role="alert" data-test="form-empty-hint">한 칸 이상 입력해 주세요</div>
      </div>
    </template>
  </div>
</template>

<style scoped>
/* 프레임·글자·색은 SessionSuggestCard(.suggest-card)와 같은 값 */
.a2ui-form {
  width: 100%;
  min-width: 0;
  border: 1px solid #d7dde6;
  border-radius: 12px;
  border-bottom-left-radius: 4px;
  background: #fff;
  padding: 10px 12px;
  display: flex;
  flex-direction: column;
  gap: 12px;
  font-size: 12.5px;
  color: #25303f;
}
@media (max-width: 599px) {
  .a2ui-form {
    flex: 1 1 auto;
    max-width: 100%;
  }
}
.a2ui-block {
  display: flex;
  flex-direction: column;
  gap: 4px;
}
.a2ui-text {
  margin: 0;
  word-break: break-word;
}
.a2ui-caption {
  font-size: 11.5px;
  color: #5b6b7d;
}
.a2ui-label {
  font-weight: 600;
  word-break: break-word;
}
/* 터치하기 쉽게 — 한 줄 전체가 눌리고 높이가 44px 이상이다. 긴 선택지 글은 줄바꿈한다. */
.a2ui-options :deep(.q-radio),
.a2ui-options :deep(.q-checkbox) {
  width: 100%;
  min-height: 44px;
  font-size: 13px;
}
.a2ui-options :deep(.q-radio__label),
.a2ui-options :deep(.q-checkbox__label) {
  word-break: break-word;
}
.a2ui-input :deep(textarea) {
  min-height: 72px;
}
.a2ui-submit {
  display: flex;
  flex-direction: column;
  align-items: flex-end;
  gap: 6px;
}
.a2ui-submit :deep(.q-btn) {
  min-height: 44px;
}
.a2ui-hint {
  font-size: 11.5px;
  color: #c62828;
}
@media (max-width: 599px) {
  .a2ui-submit {
    align-items: stretch;
  }
}
</style>
