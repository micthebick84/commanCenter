import { mount } from '@vue/test-utils'
import { describe, it, expect } from 'vitest'
import { QBtn, QInput, QOptionGroup } from 'quasar'
import A2uiSurface from './A2uiSurface.vue'
import { FORM_TEXT_MAX, parseSurface } from '~/composables/a2uiForm'
import type { FormValues, ParsedSurface } from '~/composables/a2uiForm'
import { FORM_SURFACE_GOLDEN } from '~/test/fixtures/formSurface'

// 골든 메시지를 복사해 바꾼 뒤 parseSurface에 통과시킨다 — 렌더러는 검증된 트리만 받으므로 시험도 그렇게 만든다.
type Raw = { createSurface: { components: Array<Record<string, unknown>> } }
function surfaceOf(mutate: (raw: Raw) => void = () => {}): ParsedSurface {
  const raw = structuredClone(FORM_SURFACE_GOLDEN) as unknown as Raw
  mutate(raw)
  const parsed = parseSurface(raw)
  if (!parsed) throw new Error('시험용 surface가 검증을 통과하지 못했다')
  return parsed
}
const part = (raw: Raw, id: string) => {
  const c = raw.createSurface.components.find((x) => x.id === id)
  if (!c) throw new Error(`부품 ${id} 없음`)
  return c
}
const values = (over: FormValues = {}): FormValues => ({ q1: [], q2: '', extra: '', ...over })
function deepFreeze<T>(x: T): T {
  if (x && typeof x === 'object') {
    Object.values(x).forEach(deepFreeze)
    Object.freeze(x)
  }
  return x
}

const GOLDEN = surfaceOf()
// 복수 선택으로 바꾼 q1
const MULTI = surfaceOf((raw) => {
  part(raw, 'q1').variant = 'multipleSelection'
})

type Props = { surface: ParsedSurface; modelValue: FormValues; disabled: boolean; sending: boolean }
function mountForm(props: Partial<Props> = {}) {
  return mount(A2uiSurface, { props: { surface: GOLDEN, modelValue: values(), disabled: false, sending: false, ...props } })
}
type W = ReturnType<typeof mountForm>
const field = (w: W, id: string) => w.find(`[data-test="form-field-${id}"]`)
const choice = (w: W, id: string) => w.find(`[data-test="form-choice-${id}"]`)
const options = (w: W, id: string, role: 'radio' | 'checkbox') => w.findAll(`[data-test="form-choice-${id}"] [role="${role}"]`)
const submit = (w: W) => w.find('[data-test="form-submit"]')
const hint = (w: W) => w.find('[data-test="form-empty-hint"]')
const updates = (w: W) => (w.emitted('update:modelValue') ?? []).map((a) => a[0] as FormValues)
const lastUpdate = (w: W) => updates(w).at(-1) as FormValues

describe('A2uiSurface — 그리기', () => {
  it('루트·질문·선택지·입력칸·제출 버튼을 골든 그대로 그린다', () => {
    const w = mountForm()
    expect(w.find('[data-test="a2ui-form"]').exists()).toBe(true)
    expect(w.text()).toContain('1. 인증 방식은?')
    expect(options(w, 'q1', 'radio').map((o) => o.text())).toEqual(['세션', 'JWT'])
    expect(w.text()).toContain('2. 그 밖에 알아야 할 점')
    expect(w.text()).toContain('추가로 알려줄 것 (선택)')
    expect(field(w, 'q2').exists()).toBe(true)
    expect(field(w, 'extra').exists()).toBe(true)
    expect(submit(w).text()).toBe('답변 보내기')
    expect(hint(w).exists()).toBe(false) // 처음에는 안내가 없다
    w.unmount()
  })

  it('입력 종류: longText는 textarea, shortText는 text, number는 number 입력이고 placeholder가 걸린다', () => {
    const w = mountForm({
      surface: surfaceOf((raw) => {
        part(raw, 'q2').variant = 'shortText'
        part(raw, 'q2').placeholder = '예: 3명'
        part(raw, 'extra').variant = 'number'
      }),
    })
    expect(field(w, 'q2').element.tagName).toBe('INPUT')
    expect(field(w, 'q2').attributes('type')).toBe('text')
    expect(field(w, 'q2').attributes('placeholder')).toBe('예: 3명')
    expect(field(w, 'extra').element.tagName).toBe('INPUT')
    expect(field(w, 'extra').attributes('type')).toBe('number')
    w.unmount()
    const longText = mountForm()
    expect(field(longText, 'q2').element.tagName).toBe('TEXTAREA')
    longText.unmount()
  })

  it('모델이 쓴 글은 어느 칸에서든 평문으로만 그린다(태그가 요소가 되지 않는다)', () => {
    const markup = (name: string) => `<b>${name}</b><img src=x onerror=alert(1)>`
    const w = mountForm({
      surface: surfaceOf((raw) => {
        part(raw, 'q1').label = markup('choiceLabel')
        ;(part(raw, 'q1').options as Array<{ label: string }>)[0].label = markup('optionLabel')
        part(raw, 'q2').label = markup('fieldLabel')
        part(raw, 'q2').placeholder = markup('placeholder')
        part(raw, 'submit-label').text = markup('buttonLabel')
        raw.createSurface.components.push(
          { id: 'intro', component: 'Text', text: markup('plainText') },
          { id: 'note', component: 'Text', text: markup('captionText'), variant: 'caption' },
        )
        ;(part(raw, 'root').children as string[]).splice(0, 0, 'intro', 'note')
      }),
    })
    for (const name of ['choiceLabel', 'optionLabel', 'fieldLabel', 'buttonLabel', 'plainText', 'captionText']) {
      expect(w.text()).toContain(`<b>${name}</b><img src=x onerror=alert(1)>`) // 글자 그대로 보인다
    }
    expect(field(w, 'q2').attributes('placeholder')).toBe('<b>placeholder</b><img src=x onerror=alert(1)>')
    expect(w.find('b').exists()).toBe(false)
    expect(w.find('img').exists()).toBe(false)
    expect(w.element.querySelectorAll('[onerror]').length).toBe(0)
    w.unmount()
  })

  it('접근성: 선택지 묶음은 라벨에, 입력칸은 라벨 for에 연결된다', () => {
    const w = mountForm({ surface: surfaceOf((raw) => void (part(raw, 'q2').variant = 'shortText')) })
    const group = choice(w, 'q1')
    expect(group.attributes('role')).toBe('radiogroup')
    const labelId = group.attributes('aria-labelledby')!
    expect(labelId).toBeTruthy()
    expect(w.find(`#${labelId}`).text()).toBe('1. 인증 방식은?')
    const q2 = field(w, 'q2')
    const forLabel = w.findAll('label.a2ui-label').find((l) => l.attributes('for') === q2.attributes('id'))
    expect(forLabel?.text()).toBe('2. 그 밖에 알아야 할 점')
    w.unmount()

    const multi = mountForm({ surface: MULTI })
    expect(choice(multi, 'q1').attributes('role')).toBe('group')
    multi.unmount()
  })

  it('선택지 라벨이 없으면 라벨 요소도 aria-labelledby도 만들지 않는다', () => {
    const w = mountForm({ surface: surfaceOf((raw) => void delete part(raw, 'q1').label) })
    expect(choice(w, 'q1').attributes('aria-labelledby')).toBeUndefined()
    expect(w.find('.a2ui-label').text()).toBe('2. 그 밖에 알아야 할 점') // 첫 라벨이 q2의 것
    w.unmount()
  })

  it('고른 값을 표시한다(단일은 라디오 하나, 복수는 체크박스 여럿)', () => {
    const single = mountForm({ modelValue: values({ q1: ['2'] }) })
    expect(options(single, 'q1', 'radio').map((o) => o.attributes('aria-checked'))).toEqual(['false', 'true'])
    single.unmount()
    const multi = mountForm({ surface: MULTI, modelValue: values({ q1: ['1', '2'] }) })
    expect(options(multi, 'q1', 'checkbox').map((o) => o.attributes('aria-checked'))).toEqual(['true', 'true'])
    multi.unmount()
  })

  it('입력칸은 모델 값을 보여준다', () => {
    const w = mountForm({ modelValue: values({ q2: '이미 쓴 글' }) })
    expect((field(w, 'q2').element as HTMLTextAreaElement).value).toBe('이미 쓴 글')
    w.unmount()
  })
})

describe('A2uiSurface — 입력은 새 값 맵으로 올라간다', () => {
  it('단일 선택은 [값]을 내고 다른 키는 그대로 두며 prop을 바꾸지 않는다', async () => {
    const original = deepFreeze(values({ q2: '쓰던 글', extra: '메모' })) // 바꾸려 들면 TypeError
    const w = mountForm({ modelValue: original })
    await options(w, 'q1', 'radio')[1].trigger('click')
    const next = lastUpdate(w)
    expect({ ...next }).toEqual({ q1: ['2'], q2: '쓰던 글', extra: '메모' })
    expect(next).not.toBe(original)
    expect(Object.getPrototypeOf(next)).toBeNull() // newValues와 같은 프로토타입 없는 객체
    expect({ ...original }).toEqual({ q1: [], q2: '쓰던 글', extra: '메모' })
    w.unmount()
  })

  it('단일 선택은 이미 고른 것을 다시 눌러도 올리지 않고, 다른 것을 누르면 값이 바뀐다', async () => {
    const w = mountForm({ modelValue: values({ q1: ['1'] }) })
    await options(w, 'q1', 'radio')[0].trigger('click') // 이미 고른 것을 다시 눌러도 올리지 않는다(라디오는 해제되지 않는다)
    expect(w.emitted('update:modelValue')).toBeUndefined()
    await options(w, 'q1', 'radio')[1].trigger('click')
    expect(updates(w)).toHaveLength(1)
    expect(lastUpdate(w).q1).toEqual(['2'])
    w.unmount()
  })

  it('복수 선택은 누른 것을 토글하고 선택지 순서로 낸다', async () => {
    const original = deepFreeze(values({ q1: ['2'] }))
    const w = mountForm({ surface: MULTI, modelValue: original })
    await options(w, 'q1', 'checkbox')[0].trigger('click') // 1을 더한다 — 누른 순서(2,1)가 아니라 선택지 순서
    expect(lastUpdate(w).q1).toEqual(['1', '2'])
    await options(w, 'q1', 'checkbox')[1].trigger('click') // 2를 뺀다
    expect(lastUpdate(w).q1).toEqual([])
    expect(original.q1).toEqual(['2'])
    w.unmount()
  })

  it('서술 입력은 문자열로 갱신하고 나머지 키는 유지한다', async () => {
    const w = mountForm({ modelValue: values({ q1: ['1'], extra: '메모' }) })
    await field(w, 'q2').setValue('로그인은 SSO')
    expect({ ...lastUpdate(w) }).toEqual({ q1: ['1'], q2: '로그인은 SSO', extra: '메모' })
    await field(w, 'extra').setValue('')
    expect(lastUpdate(w).extra).toBe('')
    w.unmount()
  })

  it('숫자 칸도 문자열로 올린다', async () => {
    const w = mountForm({ surface: surfaceOf((raw) => void (part(raw, 'q2').variant = 'number')) })
    await field(w, 'q2').setValue('42')
    expect(lastUpdate(w).q2).toBe('42')
    expect(typeof lastUpdate(w).q2).toBe('string')
    w.unmount()
  })

  it('서술·추가 입력칸에 FORM_TEXT_MAX 글자 제한이 걸린다', () => {
    const w = mountForm()
    expect(FORM_TEXT_MAX).toBe(2000)
    expect(field(w, 'q2').attributes('maxlength')).toBe(String(FORM_TEXT_MAX))
    expect(field(w, 'extra').attributes('maxlength')).toBe(String(FORM_TEXT_MAX))
    w.unmount()
  })

  it('숫자 칸은 maxlength를 무시하는 브라우저를 대비해 글자 수를 직접 자른다', () => {
    const w = mountForm({ surface: surfaceOf((raw) => void (part(raw, 'q2').variant = 'number')) })
    w.findAllComponents(QInput)[0].vm.$emit('update:modelValue', '9'.repeat(FORM_TEXT_MAX + 5))
    expect(lastUpdate(w).q2).toBe('9'.repeat(FORM_TEXT_MAX))
    w.unmount()
  })
})

describe('A2uiSurface — 제출', () => {
  it('모든 칸이 비어 있으면 submit을 내지 않고 안내를 보인다(버튼은 막혀 있지 않다)', async () => {
    const w = mountForm()
    expect(submit(w).attributes('disabled')).toBeUndefined()
    expect(submit(w).attributes('aria-disabled')).not.toBe('true')
    await submit(w).trigger('click')
    expect(w.emitted('submit')).toBeUndefined()
    expect(hint(w).text()).toBe('한 칸 이상 입력해 주세요')
    expect(hint(w).attributes('role')).toBe('alert')
    w.unmount()
  })

  it('공백만 쓴 서술 칸은 빈 것으로 본다', async () => {
    const w = mountForm({ modelValue: values({ q2: '  \n ', extra: ' ' }) })
    await submit(w).trigger('click')
    expect(w.emitted('submit')).toBeUndefined()
    expect(hint(w).exists()).toBe(true)
    w.unmount()
  })

  it('값이 하나라도 있으면 submit을 한 번 내고 안내가 없다', async () => {
    for (const filled of [values({ q1: ['2'] }), values({ q2: '답' }), values({ extra: '추가' })]) {
      const w = mountForm({ modelValue: filled })
      await submit(w).trigger('click')
      expect(w.emitted('submit')).toHaveLength(1)
      expect(w.emitted('submit')![0]).toEqual([])
      expect(hint(w).exists()).toBe(false)
      w.unmount()
    }
  })

  it('안내는 값을 고치는 순간 사라진다(prop이 아직 안 바뀌어도)', async () => {
    const w = mountForm()
    await submit(w).trigger('click')
    expect(hint(w).exists()).toBe(true)
    await field(w, 'q2').setValue('쓰기 시작')
    expect(hint(w).exists()).toBe(false)
    await submit(w).trigger('click') // prop은 그대로 비어 있으니 다시 막히고 안내가 다시 뜬다
    expect(hint(w).exists()).toBe(true)
    await options(w, 'q1', 'radio')[0].trigger('click')
    expect(hint(w).exists()).toBe(false)
    expect(w.emitted('submit')).toBeUndefined()
    w.unmount()
  })
})

describe('A2uiSurface — sending·disabled 가드 (부모가 이미 전송 중이면 중복 제출을 막는다)', () => {
  it('sending이면 버튼을 두 번 눌러도 submit 0회이고 안내도 없다', async () => {
    const full = mountForm({ modelValue: values({ q1: ['1'] }), sending: true })
    await submit(full).trigger('click')
    await submit(full).trigger('click')
    // 버튼이 클릭을 삼키지 않는 경우에도(핸들러를 직접 부른다) 컴포넌트가 막는다
    full.findComponent(QBtn).vm.$emit('click', new Event('click'))
    expect(full.emitted('submit')).toBeUndefined()
    full.unmount()

    const empty = mountForm({ sending: true })
    await submit(empty).trigger('click')
    empty.findComponent(QBtn).vm.$emit('click', new Event('click'))
    expect(empty.emitted('submit')).toBeUndefined()
    expect(hint(empty).exists()).toBe(false)
    empty.unmount()
  })

  it('sending이 풀리면 다시 제출된다', async () => {
    const w = mountForm({ modelValue: values({ q1: ['1'] }), sending: true })
    await submit(w).trigger('click')
    expect(w.emitted('submit')).toBeUndefined()
    await w.setProps({ sending: false })
    await submit(w).trigger('click')
    expect(w.emitted('submit')).toHaveLength(1)
    w.unmount()
  })

  it('disabled면 입력과 버튼이 모두 꺼져 아무것도 올리지 않는다', async () => {
    const w = mountForm({ surface: MULTI, modelValue: values({ q1: ['1'], q2: '답' }), disabled: true })
    // 화면 상태: 네이티브 disabled 또는 aria-disabled
    const isOff = (el: { attributes: (n: string) => string | undefined }) =>
      el.attributes('disabled') !== undefined || el.attributes('aria-disabled') === 'true'
    expect(isOff(submit(w))).toBe(true)
    expect(isOff(field(w, 'q2'))).toBe(true)
    expect(isOff(field(w, 'extra'))).toBe(true)
    expect(options(w, 'q1', 'checkbox').every(isOff)).toBe(true)

    // 사용자 조작
    await submit(w).trigger('click')
    await options(w, 'q1', 'checkbox')[1].trigger('click')
    await field(w, 'q2').setValue('바꾼 글')

    // 컴포넌트가 직접 막는지 — 자식이 이벤트를 올려 보내도(꺼진 요소가 삼키지 않는 경우) 올리지 않는다
    w.findComponent(QBtn).vm.$emit('click', new Event('click'))
    w.findComponent(QOptionGroup).vm.$emit('update:modelValue', ['1', '2'])
    w.findAllComponents(QInput)[0].vm.$emit('update:modelValue', '바꾼 글')

    expect(w.emitted('submit')).toBeUndefined()
    expect(w.emitted('update:modelValue')).toBeUndefined()
    expect(hint(w).exists()).toBe(false)
    w.unmount()
  })

  it('disabled가 아니면 같은 직접 호출이 통과한다(가드가 disabled를 보고 있다는 대조)', () => {
    const w = mountForm({ modelValue: values({ q2: '답' }) })
    w.findAllComponents(QInput)[0].vm.$emit('update:modelValue', '바꾼 글')
    w.findComponent(QBtn).vm.$emit('click', new Event('click'))
    expect(lastUpdate(w).q2).toBe('바꾼 글')
    expect(w.emitted('submit')).toHaveLength(1)
    w.unmount()
  })

  it('선택지 컴포넌트가 모르는 값을 올려도 무시한다', () => {
    const w = mountForm()
    w.findComponent(QOptionGroup).vm.$emit('update:modelValue', '없는-값')
    w.findComponent(QOptionGroup).vm.$emit('update:modelValue', null)
    expect(w.emitted('update:modelValue')).toBeUndefined()
    const multi = mountForm({ surface: MULTI })
    multi.findComponent(QOptionGroup).vm.$emit('update:modelValue', ['2', '없는-값', '2', 7])
    expect(lastUpdate(multi).q1).toEqual(['2'])
    multi.unmount()
    w.unmount()
  })
})

describe('A2uiSurface — 클래스 이름', () => {
  it('렌더된 모든 분기에 Quasar 반응형 헬퍼 이름의 클래스가 없다', async () => {
    // 안내가 보이는 빈 폼 + 복수 선택 + 숫자·한 줄 칸 + 캡션 텍스트까지 한 번에
    const surface = surfaceOf((raw) => {
      part(raw, 'q1').variant = 'multipleSelection'
      part(raw, 'q2').variant = 'number'
      part(raw, 'extra').variant = 'shortText'
      raw.createSurface.components.push({ id: 'note', component: 'Text', text: '참고', variant: 'caption' })
      ;(part(raw, 'root').children as string[]).splice(0, 0, 'note')
    })
    const w = mountForm({ surface })
    await submit(w).trigger('click')
    expect(hint(w).exists()).toBe(true)
    const bad = /^(xs|sm|md|lg|xl|gt-.*|lt-.*|.*-hide)$/
    const classes = new Set<string>()
    w.element.querySelectorAll('[class]').forEach((el: Element) => el.classList.forEach((c: string) => classes.add(c)))
    w.element.classList.forEach((c: string) => classes.add(c))
    expect([...classes].filter((c: string) => bad.test(c))).toEqual([])
    w.unmount()

    const single = mountForm()
    const singleClasses = new Set<string>()
    single.element.querySelectorAll('[class]').forEach((el: Element) => el.classList.forEach((c: string) => singleClasses.add(c)))
    expect([...singleClasses].filter((c: string) => bad.test(c))).toEqual([])
    single.unmount()
  })
})
