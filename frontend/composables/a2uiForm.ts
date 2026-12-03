// 간단 인터뷰의 입력 폼(A2UI 1.0 부분집합) — 검증·값·답변 합성 (스펙 2026-12-03 §5.5·§7). 순수 함수만 둔다.
//
// 이 파일이 폼의 최종 방어선(보안 경계)이다. surface JSON은 모델이 쓴 글에서 나온 값이 API를 거쳐 오므로
// (프롬프트 주입 가능) 적대적 입력으로 본다 — 모든 허용 목록은 닫혀 있고, 하나라도 어긋나면 폼 전체를 버린다(null).
//  - 들어온 값은 먼저 `typeof`/`Array.isArray`로 모양을 확인한다. 정규식·enum·Map 조회에 모양 모를 값을 넘기지 않는다
//    (`RegExp.test`·`includes`가 인자를 문자열로 바꿔 `['/q2']` 같은 배열이 통과하는 것을 막는다).
//  - 부품 이름·키를 일반 객체의 색인으로 쓰지 않는다(`constructor` 같은 이름이 프로토타입에서 새는 것을 막는다) — Map·Set과 own 속성만 읽는다.
//  - 작업량은 입력 크기와 상수 상한으로 묶는다: 직렬화 16KB → 컴포넌트 40개 → 그래프 한 번 걷기(깊이 4, 같은 id를 두 번 만나면 거절).
//  - 결과 트리는 원본 객체를 참조하지 않고 복사한 원시값으로만 만든다.

/** 서술 칸·추가 입력칸 글자 수 상한 — 입력 칸이 막는다(합성은 자르지 않는다). */
export const FORM_TEXT_MAX = 2000
/** 코드가 항상 더하는 선택 입력칸의 부품 id — 비면 합성 글에서 줄을 뺀다. */
export const EXTRA_FIELD_ID = 'extra'

/** 값 맵: 키는 바인딩 키(`/q1` → `q1`), 선택은 고른 선택지 `value` 배열, 서술은 글. */
export type FormValues = Record<string, string | string[]>

export type FormNode =
  | { type: 'column'; id: string; children: FormNode[] }
  | { type: 'text'; id: string; text: string; caption: boolean }
  | { type: 'choice'; id: string; key: string; label: string; multiple: boolean; options: Array<{ label: string; value: string }> }
  | { type: 'field'; id: string; key: string; label: string; multiline: boolean; numeric: boolean; placeholder: string }
  | { type: 'button'; id: string; label: string; primary: boolean }

export interface ParsedSurface {
  root: FormNode
}

const CATALOG_ID = 'https://a2ui.org/specification/v1_0/catalogs/basic/catalog.json'
const EXTRA_LINE_LABEL = '추가로 알려줄 것'
const NO_CHOICE = '(선택 안 함)'
const NO_TEXT = '(답 없음)'

// 상한 — Java TurnSurfaceGuard·인터뷰 서비스 formExtract와 같은 값(스펙 §6·§7)
const MAX_BYTES = 16 * 1024
const MAX_COMPONENTS = 40
const MAX_DEPTH = 4
const MAX_OPTIONS = 12
const MAX_STRING = 500
const MAX_KEY = 32

// 바인딩 키·부품 id 규칙. 앵커가 있고 문자 집합 하나에 {0,31}뿐이라 되짚기(backtracking)가 선형이다.
// 그래도 정규식 앞에서 길이를 먼저 자른다.
const KEY_RE = /^[A-Za-z][A-Za-z0-9_-]{0,31}$/
const POINTER_RE = /^\/[A-Za-z][A-Za-z0-9_-]{0,31}$/

/**
 * 허용 속성 표(스펙 §7) — 이 표 밖의 속성은 거부한다.
 * required: 반드시 있어야 함 / interpreted: 있으면 해석함 / ignored: 받되 무시함(값은 원시값만) / enums: 속성별 허용 값.
 */
interface PropSpec {
  required: ReadonlySet<string>
  interpreted: ReadonlySet<string>
  ignored: ReadonlySet<string>
  enums: ReadonlyMap<string, ReadonlySet<string>>
}

function propSpec(required: string[], interpreted: string[], ignored: string[], enums: Record<string, string[]> = {}): PropSpec {
  return {
    required: new Set(required),
    interpreted: new Set(interpreted),
    ignored: new Set(ignored),
    enums: new Map(Object.entries(enums).map(([k, values]) => [k, new Set(values)])),
  }
}

// TextField.variant의 obscured(비밀번호 입력)는 enum에 넣지 않는다 → 거부.
const ALLOWED_PROPS: ReadonlyMap<string, PropSpec> = new Map([
  ['Column', propSpec(['id', 'component', 'children'], [], ['justify', 'align', 'weight'])],
  ['Text', propSpec(['id', 'component', 'text'], ['variant'], ['weight'], { variant: ['caption', 'body'] })],
  [
    'ChoicePicker',
    propSpec(['id', 'component', 'options', 'value'], ['label', 'variant'], ['displayStyle', 'filterable', 'weight'], {
      variant: ['mutuallyExclusive', 'multipleSelection'],
    }),
  ],
  [
    'TextField',
    propSpec(['id', 'component', 'label', 'value'], ['variant', 'placeholder'], ['weight'], {
      variant: ['shortText', 'longText', 'number'],
    }),
  ],
  ['Button', propSpec(['id', 'component', 'child', 'action'], ['variant'], ['weight'], { variant: ['default', 'primary', 'borderless'] })],
])

type Rec = Record<string, unknown>

/** 거절 — parseSurface 안에서만 던지고 맨 바깥에서 잡아 null로 바꾼다(사유는 디버깅용). */
function fail(reason: string): never {
  throw new Error(`a2ui: ${reason}`)
}

function hasOwn(o: object, k: string): boolean {
  return Object.prototype.hasOwnProperty.call(o, k)
}

/** 배열이 아닌 평범한 객체(JSON.parse·structuredClone 결과)만. Map·Date 같은 클래스 인스턴스는 받지 않는다(Vue 반응형 프록시는 프로토타입이 같아 통과한다). */
function isRecord(x: unknown): x is Rec {
  if (typeof x !== 'object' || x === null || Array.isArray(x)) return false
  const proto = Object.getPrototypeOf(x)
  return proto === Object.prototype || proto === null
}

/** 객체의 own 키 집합이 허용 집합 안에 있고 필수 키를 모두 가졌는지 */
function checkKeys(o: Rec, required: ReadonlySet<string>, optional: ReadonlySet<string>, what: string) {
  for (const k of required) if (!hasOwn(o, k)) fail(`${what}: 필수 속성 ${k} 없음`)
  for (const k of Object.keys(o)) if (!required.has(k) && !optional.has(k)) fail(`${what}: 허용 밖 속성`)
}

/** 부품 id·바인딩 키·context 키 — 정규식 + Object.prototype 이름 금지(constructor·toString 등). `__proto__`는 정규식이 막는다. */
function isKey(x: unknown): x is string {
  return typeof x === 'string' && x.length <= MAX_KEY && KEY_RE.test(x) && !(x in Object.prototype)
}

function literal(x: unknown, what: string): string {
  if (typeof x !== 'string') fail(`${what}: 문자열 리터럴이 아님`)
  if (x.length > MAX_STRING) fail(`${what}: ${MAX_STRING}자 초과`)
  return x
}

function req(c: Rec, k: string, what: string): string {
  return literal(c[k], `${what}.${k}`)
}

function opt(c: Rec, k: string, what: string): string | undefined {
  return hasOwn(c, k) ? literal(c[k], `${what}.${k}`) : undefined
}

/** variant 같은 열거형 — 문자열이고 허용 값일 때만(없으면 undefined). */
function optEnum(c: Rec, spec: PropSpec, k: string, what: string): string | undefined {
  if (!hasOwn(c, k)) return undefined
  const v = c[k]
  if (typeof v !== 'string' || !spec.enums.get(k)?.has(v)) fail(`${what}.${k}: 허용 값이 아님`)
  return v
}

/** `{"@path": "/키"}` 하나뿐인 바인딩에서 키를 꺼낸다. 포인터는 세그먼트 하나. */
function bindingKey(x: unknown, what: string): string {
  if (!isRecord(x)) fail(`${what}: 바인딩이 객체가 아님`)
  const keys = Object.keys(x)
  if (keys.length !== 1 || keys[0] !== '@path') fail(`${what}: @path 하나뿐이어야 함`)
  const pointer = x['@path']
  if (typeof pointer !== 'string' || pointer.length > MAX_KEY + 1 || !POINTER_RE.test(pointer)) fail(`${what}: 포인터 모양 불량`)
  const key = pointer.slice(1)
  if (key in Object.prototype) fail(`${what}: 금지된 키`)
  return key
}

/** 받되 무시하는 속성 — 객체·배열은 막는다(`@call` 같은 것을 몰래 싣지 못하게). */
function checkIgnored(c: Rec, spec: PropSpec, what: string) {
  for (const k of spec.ignored) {
    if (!hasOwn(c, k)) continue
    const v = c[k]
    if (typeof v === 'string') literal(v, `${what}.${k}`)
    else if (typeof v === 'number') {
      if (!Number.isFinite(v)) fail(`${what}.${k}: 유한한 수가 아님`)
    } else if (typeof v !== 'boolean') fail(`${what}.${k}: 원시값이 아님`)
  }
}

/** Button.action — `{event: {name, userMessage?, context?}}`만. functionCall 등은 거부. 이번 제출은 이 값을 쓰지 않는다. */
function checkAction(action: unknown) {
  if (!isRecord(action)) fail('Button.action: 객체가 아님')
  checkKeys(action, new Set(['event']), new Set(), 'Button.action')
  const event = action['event']
  if (!isRecord(event)) fail('Button.action.event: 객체가 아님')
  checkKeys(event, new Set(['name']), new Set(['userMessage', 'context']), 'Button.action.event')
  if (literal(event['name'], 'event.name') === '') fail('event.name: 비어 있음')
  opt(event, 'userMessage', 'event')
  if (!hasOwn(event, 'context')) return
  const context = event['context']
  if (!isRecord(context)) fail('event.context: 객체가 아님')
  for (const [k, v] of Object.entries(context)) {
    if (!isKey(k)) fail('event.context: 키 규칙 위반')
    if (typeof v === 'string') literal(v, 'event.context 값')
    else if (typeof v === 'number') {
      if (!Number.isFinite(v)) fail('event.context 값: 유한한 수가 아님')
    } else if (typeof v !== 'boolean') bindingKey(v, 'event.context 값')
  }
}

/** dataModel — 이번 렌더는 초기값을 쓰지 않지만 모양은 확인한다(키 규칙·값은 글 또는 글 배열). */
function checkDataModel(dm: unknown) {
  if (!isRecord(dm)) fail('dataModel: 객체가 아님')
  for (const [k, v] of Object.entries(dm)) {
    if (!isKey(k)) fail('dataModel: 키 규칙 위반')
    if (Array.isArray(v)) {
      if (v.length > MAX_OPTIONS) fail('dataModel: 배열이 너무 김')
      for (const item of v) literal(item, 'dataModel 값')
    } else literal(v, 'dataModel 값')
  }
}

/** 검증을 통과한 부품 하나 — 그래프를 걷기 전 단계의 모양. column·button은 자식 id를 들고 있다. */
type Draft =
  | { type: 'column'; id: string; refs: string[] }
  | { type: 'button'; id: string; refs: [string]; primary: boolean }
  | { type: 'leaf'; id: string; node: Exclude<FormNode, { type: 'column' | 'button' }> }

function draftOf(c: Rec, bindings: Set<string>): Draft {
  const name = c['component']
  const spec = typeof name === 'string' ? ALLOWED_PROPS.get(name) : undefined
  if (!spec || typeof name !== 'string') fail('허용 밖 부품')
  checkKeys(c, spec.required, new Set([...spec.interpreted, ...spec.ignored]), name)
  checkIgnored(c, spec, name)
  const id = c['id']
  if (!isKey(id)) fail(`${name}: id 규칙 위반`)

  switch (name) {
    case 'Column': {
      const children = c['children']
      // 템플릿 children({componentId, path})은 배열이 아니므로 여기서 걸러진다.
      if (!Array.isArray(children) || children.length > MAX_COMPONENTS) fail('Column.children: 배열이 아님')
      const refs: string[] = []
      for (const ref of children) {
        if (!isKey(ref)) fail('Column.children: id 문자열이 아님')
        refs.push(ref)
      }
      return { type: 'column', id, refs }
    }
    case 'Text': {
      const caption = optEnum(c, spec, 'variant', name) === 'caption'
      return { type: 'leaf', id, node: { type: 'text', id, text: req(c, 'text', name), caption } }
    }
    case 'ChoicePicker': {
      const raw = c['options']
      if (!Array.isArray(raw) || raw.length < 1 || raw.length > MAX_OPTIONS) fail('ChoicePicker.options: 개수 불량')
      const options: Array<{ label: string; value: string }> = []
      const seenValues = new Set<string>()
      for (const o of raw) {
        if (!isRecord(o)) fail('ChoicePicker.options: 객체가 아님')
        checkKeys(o, new Set(['label', 'value']), new Set(), 'ChoicePicker.options')
        const label = literal(o['label'], 'option.label')
        const value = literal(o['value'], 'option.value')
        if (label === '' || value === '') fail('ChoicePicker.options: 빈 라벨·값')
        // 값이 같으면 어느 쪽을 골랐는지 알 수 없다
        if (seenValues.has(value)) fail('ChoicePicker.options: 값 중복')
        seenValues.add(value)
        options.push({ label, value })
      }
      const key = bindingKey(c['value'], 'ChoicePicker.value')
      if (bindings.has(key)) fail('바인딩 키 중복')
      bindings.add(key)
      const multiple = optEnum(c, spec, 'variant', name) === 'multipleSelection'
      return { type: 'leaf', id, node: { type: 'choice', id, key, label: opt(c, 'label', name) ?? '', multiple, options } }
    }
    case 'TextField': {
      const label = req(c, 'label', name)
      const key = bindingKey(c['value'], 'TextField.value')
      if (bindings.has(key)) fail('바인딩 키 중복')
      bindings.add(key)
      const variant = optEnum(c, spec, 'variant', name)
      const placeholder = opt(c, 'placeholder', name) ?? ''
      return { type: 'leaf', id, node: { type: 'field', id, key, label, multiline: variant === 'longText', numeric: variant === 'number', placeholder } }
    }
    case 'Button': {
      const child = c['child']
      if (!isKey(child)) fail('Button.child: id 문자열이 아님')
      checkAction(c['action'])
      return { type: 'button', id, refs: [child], primary: optEnum(c, spec, 'variant', name) === 'primary' }
    }
    default:
      // ALLOWED_PROPS에 부품을 더하고 여기를 빠뜨렸을 때 조용히 통과시키지 않는다.
      return fail('해석할 수 없는 부품')
  }
}

function parse(raw: unknown): ParsedSurface {
  // 1. 메시지 틀: version·createSurface 둘뿐(메시지 배열은 받지 않는다 — 생성기는 메시지 하나만 저장한다)
  if (!isRecord(raw)) fail('메시지가 객체가 아님')
  checkKeys(raw, new Set(['version', 'createSurface']), new Set(), '메시지')
  if (raw['version'] !== '1.0') fail('version이 1.0이 아님')

  // 2. 크기 — UTF-8 바이트. 글자 수가 아니라 바이트로 잰다(한글 3바이트). 직렬화가 던지면(순환·BigInt·너무 깊음) 바깥 catch가 null로 바꾼다.
  const json = JSON.stringify(raw)
  if (typeof json !== 'string' || new TextEncoder().encode(json).length > MAX_BYTES) fail('직렬화 크기 초과')

  // 3. createSurface
  const cs = raw['createSurface']
  if (!isRecord(cs)) fail('createSurface가 객체가 아님')
  checkKeys(cs, new Set(['surfaceId', 'components']), new Set(['catalogId', 'dataModel']), 'createSurface')
  if (literal(cs['surfaceId'], 'surfaceId') === '') fail('surfaceId 비어 있음')
  if (hasOwn(cs, 'catalogId') && cs['catalogId'] !== CATALOG_ID) fail('모르는 catalogId')
  if (hasOwn(cs, 'dataModel')) checkDataModel(cs['dataModel'])

  // 4. 컴포넌트 목록 — 개수를 먼저 잘라 이후 작업량을 묶는다
  const components = cs['components']
  if (!Array.isArray(components) || components.length > MAX_COMPONENTS) fail('components: 배열이 아니거나 너무 많음')

  const drafts = new Map<string, Draft>()
  const bindings = new Set<string>()
  let buttons = 0
  for (const c of components) {
    if (!isRecord(c)) fail('컴포넌트가 객체가 아님')
    const d = draftOf(c, bindings)
    if (drafts.has(d.id)) fail('id 중복')
    drafts.set(d.id, d)
    if (d.type === 'button') buttons++
  }
  if (buttons !== 1) fail('제출 Button이 정확히 하나가 아님')

  // 5. 그래프 — root에서 children·Button.child를 따라 한 번 걷는다. 같은 id를 두 번 만나면(순환·여러 부모·중복 자식) 거절하므로
  //    걷는 양은 컴포넌트 수 이하이고 트리가 지수로 부풀지 않는다. 깊이는 root가 0, 간선마다 +1(Button→Text 포함).
  const seen = new Set<string>()
  const visit = (id: string, depth: number): FormNode => {
    if (depth > MAX_DEPTH) fail('깊이 초과')
    const d = drafts.get(id)
    if (!d) fail('없는 id를 가리킴')
    if (seen.has(id)) fail('순환 또는 중복 참조')
    seen.add(id)
    if (d.type === 'column') return { type: 'column', id, children: d.refs.map((ref) => visit(ref, depth + 1)) }
    if (d.type === 'button') {
      const label = visit(d.refs[0], depth + 1)
      if (label.type !== 'text') fail('Button.child가 Text가 아님')
      return { type: 'button', id, label: label.text, primary: d.primary }
    }
    return d.node
  }
  const rootDraft = drafts.get('root')
  if (!rootDraft || rootDraft.type !== 'column') fail('root가 없거나 Column이 아님')
  const root = visit('root', 0)
  if (seen.size !== drafts.size) fail('root에서 닿지 않는 컴포넌트')
  return { root }
}

/**
 * surface 메시지(JSON.parse 결과)를 검증하고 그릴 트리로 바꾼다. 하나라도 어긋나면 null(폼을 그리지 않는다) — 던지지 않는다.
 */
export function parseSurface(raw: unknown): ParsedSurface | null {
  try {
    return parse(raw)
  } catch {
    return null
  }
}

/** 트리를 위에서 아래로 훑어 입력 부품(choice·field)만 순서대로 */
function inputsOf(node: FormNode, out: Array<Extract<FormNode, { type: 'choice' | 'field' }>> = []) {
  if (node.type === 'column') for (const child of node.children) inputsOf(child, out)
  else if (node.type === 'choice' || node.type === 'field') out.push(node)
  return out
}

/** 입력마다 빈 값 — Object.create(null)이라 `constructor` 같은 키가 프로토타입에서 새지 않는다. */
export function newValues(p: ParsedSurface): FormValues {
  const values: FormValues = Object.create(null)
  for (const n of inputsOf(p.root)) values[n.key] = n.type === 'choice' ? [] : ''
  return values
}

// 값 맵은 호출자가 일반 객체로 줄 수도 있다 — own 속성만 읽고 모양이 틀리면 빈 값으로 본다.
function textOf(v: FormValues, key: string): string {
  const x = hasOwn(v, key) ? v[key] : undefined
  return typeof x === 'string' ? x : ''
}

/** 고른 선택지의 라벨 — 선택 순서가 아니라 선택지 순서대로(같은 라벨 두 선택지를 다 고르면 두 번 나온다). */
function pickedLabels(n: Extract<FormNode, { type: 'choice' }>, v: FormValues): string[] {
  const x = hasOwn(v, n.key) ? v[n.key] : undefined
  const picked = Array.isArray(x) ? x : []
  return n.options.filter((o) => picked.includes(o.value)).map((o) => o.label)
}

/** 모든 입력(질문·추가칸)이 비었으면 true — 서술은 공백만 있어도 빈 것으로 본다. */
export function isFormEmpty(p: ParsedSurface, v: FormValues): boolean {
  return inputsOf(p.root).every((n) => (n.type === 'choice' ? pickedLabels(n, v).length === 0 : textOf(v, n.key).trim() === ''))
}

/**
 * 제출 글 — 입력 부품마다 한 줄 `{라벨} → {답}`을 `\n`으로 잇는다(스펙 §5.5).
 * 글은 있는 그대로다: 이스케이프·마크다운 처리·길이 절단을 하지 않는다(길이는 입력 칸이 막는다).
 */
export function composeAnswer(p: ParsedSurface, v: FormValues): string {
  const lines: string[] = []
  for (const n of inputsOf(p.root)) {
    if (n.type === 'choice') {
      const labels = pickedLabels(n, v)
      lines.push(`${n.label} → ${labels.length > 0 ? labels.join(' / ') : NO_CHOICE}`)
      continue
    }
    const text = textOf(v, n.key).trim()
    if (n.id === EXTRA_FIELD_ID) {
      if (text !== '') lines.push(`${EXTRA_LINE_LABEL} → ${text}`)
    } else lines.push(`${n.label} → ${text !== '' ? text : NO_TEXT}`)
  }
  return lines.join('\n')
}
