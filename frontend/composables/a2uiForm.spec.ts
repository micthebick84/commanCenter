import { beforeAll, describe, it, expect } from 'vitest'
import { FORM_SURFACE_GOLDEN } from '../test/fixtures/formSurface'
import {
  composeAnswer,
  EXTRA_FIELD_ID,
  FORM_TEXT_MAX,
  isFormEmpty,
  newValues,
  parseSurface,
  type FormNode,
  type ParsedSurface,
} from './a2uiForm'

// 메시지를 시험마다 새로 복사해 바꿔 쓴다. 모양을 느슨하게 둔 이유: 일부러 규칙을 어긴 값을 만들기 위해서다.
interface Comp {
  id: string
  component: string
  [k: string]: any
}
interface Msg {
  version: any
  createSurface: { components: Comp[]; dataModel?: any; [k: string]: any }
  [k: string]: any
}

function golden(): Msg {
  return structuredClone(FORM_SURFACE_GOLDEN) as unknown as Msg
}
function comp(m: Msg, id: string): Comp {
  const c = m.createSurface.components.find((x) => x.id === id)
  if (!c) throw new Error(`시험 오류: 컴포넌트 ${id} 없음`)
  return c
}
function addToRoot(m: Msg, ...added: Comp[]) {
  for (const c of added) {
    m.createSurface.components.push(c)
    comp(m, 'root').children.push(c.id)
  }
}
/** 골든을 바꿔 돌려주는 시험 입력 생성기 */
function bad(fn: (m: Msg) => void): () => unknown {
  return () => {
    const m = golden()
    fn(m)
    return m
  }
}
function texts(n: number, text = '글'): Comp[] {
  return Array.from({ length: n }, (_, i) => ({ id: `t${i + 1}`, component: 'Text', text }))
}
function parsed(m: Msg = golden()): ParsedSurface {
  const p = parseSurface(m)
  if (!p) throw new Error('시험 오류: 파싱 실패')
  return p
}
/** 트리를 펴서 잎(입력·글·버튼)만 위에서 아래 순서로 */
function leaves(node: FormNode): FormNode[] {
  if (node.type === 'column') return node.children.flatMap(leaves)
  return [node]
}
type ColumnNode = Extract<FormNode, { type: 'column' }>

const GOLDEN_PARSED: ParsedSurface = {
  root: {
    type: 'column',
    id: 'root',
    children: [
      {
        type: 'choice',
        id: 'q1',
        key: 'q1',
        label: '1. 인증 방식은?',
        multiple: false,
        options: [
          { label: '세션', value: '1' },
          { label: 'JWT', value: '2' },
        ],
      },
      { type: 'field', id: 'q2', key: 'q2', label: '2. 그 밖에 알아야 할 점', multiline: true, numeric: false, placeholder: '' },
      { type: 'field', id: 'extra', key: 'extra', label: '추가로 알려줄 것 (선택)', multiline: true, numeric: false, placeholder: '' },
      { type: 'button', id: 'submit', label: '답변 보내기', primary: true },
    ],
  },
}

const REJECTS: Array<[string, () => unknown]> = [
  // 메시지 틀
  ['version이 1.0이 아님', bad((m) => { m.version = '0.9' })],
  ['version이 숫자 1.0', bad((m) => { m.version = 1.0 })],
  ['메시지 최상위에 모르는 키', bad((m) => { m.updateComponents = {} })],
  ['createSurface 없음', () => ({ version: '1.0' })],
  ['createSurface에 sendDataModel', bad((m) => { m.createSurface.sendDataModel = true })],
  ['createSurface에 metadata', bad((m) => { m.createSurface.metadata = {} })],
  ['catalogId가 다른 카탈로그', bad((m) => { m.createSurface.catalogId = 'https://evil.example/catalog.json' })],
  ['surfaceId가 문자열이 아님', bad((m) => { m.createSurface.surfaceId = 7 })],
  ['surfaceId 없음', bad((m) => { delete m.createSurface.surfaceId })],
  ['components가 배열이 아님', bad((m) => { m.createSurface.components = {} as any })],
  ['메시지가 배열(한 요소)', () => [golden()]],
  ['null', () => null],
  ['문자열', () => 'form'],
  ['숫자', () => 42],
  ['undefined', () => undefined],
  // 부품·속성 허용 목록
  ['허용 밖 부품 Image', bad((m) => addToRoot(m, { id: 'img', component: 'Image', url: 'https://x.example/a.png' }))],
  ['허용 밖 부품 CheckBox', bad((m) => addToRoot(m, { id: 'cb', component: 'CheckBox', label: '동의', value: { '@path': '/cb' } }))],
  ['부품 이름이 프로토타입 키 constructor', bad((m) => addToRoot(m, { id: 'c9', component: 'constructor' }))],
  ['부품 이름이 문자열이 아님', bad((m) => addToRoot(m, { id: 'c9', component: ['Text'] as any, text: 'a' }))],
  ['표 밖 속성 foo (TextField)', bad((m) => { comp(m, 'q2').foo = 'x' })],
  ['표 밖 속성 foo (Text)', bad((m) => { comp(m, 'submit-label').foo = 'x' })],
  ['Text에 ChoicePicker 전용 속성 label', bad((m) => { comp(m, 'submit-label').label = 'x' })],
  ['Column에 variant', bad((m) => { comp(m, 'root').variant = 'x' })],
  ['@checks', bad((m) => { comp(m, 'q2')['@checks'] = [] })],
  ['@accessibility', bad((m) => { comp(m, 'submit-label')['@accessibility'] = { label: 'x' } })],
  ['@metadata', bad((m) => { comp(m, 'q2')['@metadata'] = {} })],
  ['필수 속성 text 없음', bad((m) => { delete comp(m, 'submit-label').text })],
  ['필수 속성 label 없음 (TextField)', bad((m) => { delete comp(m, 'q2').label })],
  ['필수 속성 value 없음', bad((m) => { delete comp(m, 'q1').value })],
  ['필수 속성 options 없음', bad((m) => { delete comp(m, 'q1').options })],
  ['필수 속성 action 없음', bad((m) => { delete comp(m, 'submit').action })],
  ['필수 속성 child 없음', bad((m) => { delete comp(m, 'submit').child })],
  ['컴포넌트가 객체가 아님', bad((m) => { m.createSurface.components.push('x' as any) })],
  ['컴포넌트 id가 문자열이 아님', bad((m) => addToRoot(m, { id: 5 as any, component: 'Text', text: 'a' }))],
  ['컴포넌트 id가 키 규칙 밖(공백)', bad((m) => addToRoot(m, { id: 'a b', component: 'Text', text: 'a' }))],
  ['컴포넌트에 own 속성 __proto__ (JSON 파싱)', () => {
    const m = golden()
    m.createSurface.components[2] = JSON.parse('{"id":"q2","component":"TextField","label":"a","value":{"@path":"/q2"},"__proto__":{"x":1}}')
    return m
  }],
  // 템플릿·동작·변형
  ['템플릿 children(객체)', bad((m) => { comp(m, 'root').children = { componentId: 'q1', path: '/items' } })],
  ['children 원소가 문자열이 아님', bad((m) => { comp(m, 'root').children.push({ id: 'q1' }) })],
  ['action.functionCall', bad((m) => { comp(m, 'submit').action = { functionCall: { call: 'openUrl', args: { url: 'https://x.example' } } } })],
  ['action.event와 functionCall 같이', bad((m) => { comp(m, 'submit').action.functionCall = { call: 'openUrl' } })],
  ['action.event.name 없음', bad((m) => { delete comp(m, 'submit').action.event.name })],
  ['action.event에 모르는 키', bad((m) => { comp(m, 'submit').action.event.url = 'x' })],
  ['action.event.context 값이 모르는 모양', bad((m) => { comp(m, 'submit').action.event.context.q1 = { '@call': 'x' } })],
  ['action.event.context 키가 규칙 밖', bad((m) => { comp(m, 'submit').action.event.context['a b'] = { '@path': '/q1' } })],
  ['action.event.userMessage가 객체', bad((m) => { comp(m, 'submit').action.event.userMessage = { '@path': '/q1' } })],
  ['TextField variant obscured', bad((m) => { comp(m, 'q2').variant = 'obscured' })],
  ['TextField variant 모르는 값', bad((m) => { comp(m, 'q2').variant = 'rich' })],
  ['ChoicePicker variant 모르는 값', bad((m) => { comp(m, 'q1').variant = 'chips' })],
  ['Button variant 모르는 값', bad((m) => { comp(m, 'submit').variant = 'danger' })],
  ['Text variant h1', bad((m) => { comp(m, 'submit-label').variant = 'h1' })],
  // 문자열은 리터럴만
  ['TextField.label이 @path 객체', bad((m) => { comp(m, 'q2').label = { '@path': '/title' } })],
  ['ChoicePicker.label이 @call 객체', bad((m) => { comp(m, 'q1').label = { '@call': 'now', args: {} } })],
  ['Text.text가 @path 객체', bad((m) => { comp(m, 'submit-label').text = { '@path': '/t' } })],
  ['선택지 label이 @path 객체', bad((m) => { comp(m, 'q1').options[0].label = { '@path': '/o' } })],
  ['placeholder가 @path 객체', bad((m) => { comp(m, 'q2').placeholder = { '@path': '/p' } })],
  ['선택지에 모르는 키', bad((m) => { comp(m, 'q1').options[0].icon = 'x' })],
  ['선택지 label 비어 있음', bad((m) => { comp(m, 'q1').options[0].label = '' })],
  ['선택지 value가 같음', bad((m) => { comp(m, 'q1').options[1].value = '1' })],
  ['선택지가 없음', bad((m) => { comp(m, 'q1').options = [] })],
  ['선택지가 배열이 아님', bad((m) => { comp(m, 'q1').options = { label: 'a', value: '1' } })],
  ['무시 속성 weight에 객체', bad((m) => { comp(m, 'q2').weight = { '@call': 'x' } })],
  ['무시 속성 justify에 배열', bad((m) => { comp(m, 'root').justify = ['start'] })],
  // 바인딩
  ['ChoicePicker.value가 배열 리터럴', bad((m) => { comp(m, 'q1').value = ['2'] })],
  ['TextField.value가 문자열 리터럴', bad((m) => { comp(m, 'q2').value = '글' })],
  ['value 키가 /a/b', bad((m) => { comp(m, 'q2').value = { '@path': '/a/b' } })],
  ['value 키가 /1x', bad((m) => { comp(m, 'q2').value = { '@path': '/1x' } })],
  ['value 키가 /q 1', bad((m) => { comp(m, 'q2').value = { '@path': '/q 1' } })],
  ['value 키가 33자', bad((m) => { comp(m, 'q2').value = { '@path': `/a${'b'.repeat(32)}` } })],
  ['value 포인터 맨 앞 슬래시 없음', bad((m) => { comp(m, 'q2').value = { '@path': 'q2' } })],
  ['value 포인터가 /q2 뒤 개행', bad((m) => { comp(m, 'q2').value = { '@path': '/q2\n' } })],
  ['value 포인터가 /__proto__', bad((m) => { comp(m, 'q2').value = { '@path': '/__proto__' } })],
  ['value 포인터가 /constructor', bad((m) => { comp(m, 'q2').value = { '@path': '/constructor' } })],
  ['value 포인터가 /toString', bad((m) => { comp(m, 'q2').value = { '@path': '/toString' } })],
  ['value @path가 문자열 배열(정규식 강제 변환 우회)', bad((m) => { comp(m, 'q2').value = { '@path': ['/q2'] } })],
  ['value @path가 toString 가진 객체', bad((m) => { comp(m, 'q2').value = { '@path': { toString: () => '/q2' } } })],
  ['선택지 value가 숫자', bad((m) => { comp(m, 'q1').options[0].value = 1 })],
  ['선택지 value가 문자열 배열', bad((m) => { comp(m, 'q1').options[0].value = ['1'] })],
  ['선택지 label이 숫자', bad((m) => { comp(m, 'q1').options[0].label = 1 })],
  ['선택지 value가 501자', bad((m) => { comp(m, 'q1').options[0].value = 'a'.repeat(501) })],
  ['variant가 문자열 배열(enum 강제 변환 우회)', bad((m) => { comp(m, 'q2').variant = ['longText'] })],
  ['Button.child가 문자열 배열', bad((m) => { comp(m, 'submit').child = ['submit-label'] })],
  ['id가 문자열 배열', bad((m) => { comp(m, 'q2').id = ['q2'] as any })],
  ['value에 @path 말고 다른 키도',bad((m) => { comp(m, 'q2').value = { '@path': '/q2', '@call': 'x' } })],
  ['value @path가 문자열이 아님', bad((m) => { comp(m, 'q2').value = { '@path': 5 } })],
  ['같은 키를 두 입력이 묶음', bad((m) => { comp(m, 'q2').value = { '@path': '/q1' } })],
  ['dataModel에 __proto__ 키 (JSON 파싱)', bad((m) => { m.createSurface.dataModel = JSON.parse('{"__proto__":{"polluted":true},"q1":[]}') })],
  ['dataModel 키가 규칙 밖', bad((m) => { m.createSurface.dataModel = { '1x': '' } })],
  ['dataModel 키가 constructor', bad((m) => { m.createSurface.dataModel = { constructor: '' } })],
  ['dataModel 값이 객체', bad((m) => { m.createSurface.dataModel = { q1: { a: 1 } } })],
  ['dataModel이 배열', bad((m) => { m.createSurface.dataModel = [] })],
  // 구조
  ['id 중복', bad((m) => { m.createSurface.components.push({ id: 'q2', component: 'Text', text: 'dup' }) })],
  ['root 없음', bad((m) => { comp(m, 'root').id = 'top' })],
  ['root가 Column 아님', bad((m) => { m.createSurface.components[0] = { id: 'root', component: 'Text', text: '제목' } })],
  ['없는 id 참조 (children)', bad((m) => { comp(m, 'root').children.push('ghost') })],
  ['없는 id 참조 (child)', bad((m) => { comp(m, 'submit').child = 'ghost' })],
  ['순환', bad((m) => {
    m.createSurface.components.push({ id: 'c1', component: 'Column', children: ['c2'] }, { id: 'c2', component: 'Column', children: ['c1'] })
    comp(m, 'root').children.push('c1')
  })],
  ['자기 자신을 자식으로', bad((m) => {
    m.createSurface.components.push({ id: 'c1', component: 'Column', children: ['c1'] })
    comp(m, 'root').children.push('c1')
  })],
  ['root를 자식으로 (순환)', bad((m) => {
    m.createSurface.components.push({ id: 'c1', component: 'Column', children: ['root'] })
    comp(m, 'root').children.push('c1')
  })],
  ['root에서 닿지 않는 컴포넌트', bad((m) => { m.createSurface.components.push({ id: 'orphan', component: 'Text', text: '고아' }) })],
  ['같은 자식을 두 번 가리킴(한 부모)', bad((m) => { comp(m, 'root').children.push('q1') })],
  ['같은 자식을 두 부모가 가리킴', bad((m) => {
    m.createSurface.components.push({ id: 'c1', component: 'Column', children: ['q1'] })
    comp(m, 'root').children.push('c1')
  })],
  ['Button.child가 Text가 아님', bad((m) => {
    m.createSurface.components = m.createSurface.components.filter((c) => c.id !== 'submit-label')
    m.createSurface.components.push({ id: 'grp', component: 'Column', children: [] })
    comp(m, 'submit').child = 'grp'
  })],
  ['Button이 깊이 4, 그 Text 라벨이 깊이 5(child 간선도 깊이에 센다)', bad((m) => {
    // root(0) → c1(1) → c2(2) → c3(3) → submit(4) → submit-label(5)
    m.createSurface.components.push(
      { id: 'c1', component: 'Column', children: ['c2'] },
      { id: 'c2', component: 'Column', children: ['c3'] },
      { id: 'c3', component: 'Column', children: ['submit'] },
    )
    comp(m, 'root').children = ['q1', 'q2', 'extra', 'c1']
  })],
  ['깊이 5', bad((m) => {
    // root(0) → c1(1) → c2(2) → c3(3) → c4(4) → deep(5)
    m.createSurface.components.push(
      { id: 'c1', component: 'Column', children: ['c2'] },
      { id: 'c2', component: 'Column', children: ['c3'] },
      { id: 'c3', component: 'Column', children: ['c4'] },
      { id: 'c4', component: 'Column', children: ['deep'] },
      { id: 'deep', component: 'Text', text: '깊음' },
    )
    comp(m, 'root').children.push('c1')
  })],
  ['컴포넌트 41개', bad((m) => addToRoot(m, ...texts(35)))],
  ['선택지 13개', bad((m) => {
    comp(m, 'q1').options = Array.from({ length: 13 }, (_, i) => ({ label: `선택${i}`, value: String(i) }))
  })],
  ['직렬화가 UTF-8 기준 16KB 초과(글자 수로는 안 넘음)', bad((m) => addToRoot(m, ...texts(12, '가'.repeat(500))))],
  ['Text 501자', bad((m) => { comp(m, 'submit-label').text = 'a'.repeat(501) })],
  ['선택지 label 501자', bad((m) => { comp(m, 'q1').options[0].label = 'a'.repeat(501) })],
  ['TextField.label 501자', bad((m) => { comp(m, 'q2').label = 'a'.repeat(501) })],
  ['Button 0개', bad((m) => {
    m.createSurface.components = m.createSurface.components.filter((c) => c.id !== 'submit' && c.id !== 'submit-label')
    comp(m, 'root').children.pop()
  })],
  ['Button 2개', bad((m) => {
    addToRoot(m, { id: 'submit2', component: 'Button', child: 'label2', action: { event: { name: 'submit2' } } })
    m.createSurface.components.push({ id: 'label2', component: 'Text', text: '또 보내기' })
  })],
  // 던질 수 있는 입력
  ['순환 참조 객체(JSON 직렬화 불가)', () => {
    const m = golden()
    m.createSurface.dataModel = {}
    m.createSurface.dataModel.q1 = m
    return m
  }],
  ['BigInt 포함(JSON 직렬화 불가)', bad((m) => { comp(m, 'q2').weight = BigInt(10) })],
]

describe('parseSurface', () => {
  it('parses the service golden', () => {
    const p = parseSurface(FORM_SURFACE_GOLDEN)
    expect(p).toEqual(GOLDEN_PARSED)
    expect((parsed().root as ColumnNode).children.map((n) => n.type)).toEqual(['choice', 'field', 'field', 'button'])
  })

  it('원본 메시지를 바꿔도 결과가 바뀌지 않는다(참조를 들고 있지 않음)', () => {
    const m = golden()
    const p = parsed(m)
    comp(m, 'q1').options[0].label = '바뀜'
    comp(m, 'q2').label = '바뀜'
    expect(p).toEqual(GOLDEN_PARSED)
  })

  it.each(REJECTS)('rejects %s', (_name, make) => {
    expect(() => parseSurface(make())).not.toThrow()
    expect(parseSurface(make())).toBeNull()
  })

  it('수만 겹 중첩된 값도 던지지 않고 null', () => {
    let deep: unknown = []
    for (let i = 0; i < 100_000; i++) deep = [deep]
    const m = golden()
    comp(m, 'q2').weight = deep
    expect(() => parseSurface(m)).not.toThrow()
    expect(parseSurface(m)).toBeNull()
  })

  it('__proto__ 거부가 Object.prototype을 오염시키지 않는다', () => {
    const m = golden()
    m.createSurface.dataModel = JSON.parse('{"__proto__":{"polluted":true}}')
    expect(parseSurface(m)).toBeNull()
    expect(({} as Record<string, unknown>).polluted).toBeUndefined()
  })

  it('받되 무시하는 속성(weight·justify·align·displayStyle·filterable)은 통과하고 결과에 영향이 없다', () => {
    const m = golden()
    Object.assign(comp(m, 'root'), { justify: 'start', align: 'center', weight: 1 })
    Object.assign(comp(m, 'q1'), { displayStyle: 'chips', filterable: false, weight: 2 })
    Object.assign(comp(m, 'q2'), { weight: 1 })
    Object.assign(comp(m, 'submit'), { weight: 0 })
    Object.assign(comp(m, 'submit-label'), { weight: 3 })
    expect(parseSurface(m)).toEqual(GOLDEN_PARSED)
  })

  it('선택 속성이 없는 최소 메시지도 받는다(catalogId·dataModel·variant 생략)', () => {
    const m = golden()
    delete m.createSurface.catalogId
    delete m.createSurface.dataModel
    delete comp(m, 'q1').variant
    delete comp(m, 'q2').variant
    delete comp(m, 'submit').variant
    delete comp(m, 'submit').action.event.context
    const p = parsed(m)
    const [q1, q2, , btn] = (p.root as ColumnNode).children
    expect(q1).toMatchObject({ type: 'choice', multiple: false })
    expect(q2).toMatchObject({ type: 'field', multiline: false, numeric: false })
    expect(btn).toMatchObject({ type: 'button', primary: false })
  })

  it('Button action의 event: userMessage와 리터럴·바인딩 context 값을 받는다', () => {
    const m = golden()
    Object.assign(comp(m, 'submit').action.event, {
      userMessage: '보냅니다',
      context: { q1: { '@path': '/q1' }, tag: 'form', n: 3, ok: true },
    })
    expect(parseSurface(m)).toEqual(GOLDEN_PARSED)
  })

  it('variant를 해석한다: multipleSelection·number·shortText·caption·default', () => {
    const m = golden()
    comp(m, 'q1').variant = 'multipleSelection'
    comp(m, 'q2').variant = 'number'
    comp(m, 'q2').placeholder = '숫자'
    comp(m, 'extra').variant = 'shortText'
    comp(m, 'submit').variant = 'default'
    addToRoot(m, { id: 'note', component: 'Text', text: '참고', variant: 'caption' }, { id: 'note2', component: 'Text', text: '본문', variant: 'body' })
    const nodes = leaves(parsed(m).root)
    expect(nodes.find((n) => n.id === 'q1')).toMatchObject({ multiple: true })
    expect(nodes.find((n) => n.id === 'q2')).toMatchObject({ numeric: true, multiline: false, placeholder: '숫자' })
    expect(nodes.find((n) => n.id === 'extra')).toMatchObject({ multiline: false })
    expect(nodes.find((n) => n.id === 'submit')).toMatchObject({ primary: false })
    expect(nodes.find((n) => n.id === 'note')).toEqual({ type: 'text', id: 'note', text: '참고', caption: true })
    expect(nodes.find((n) => n.id === 'note2')).toEqual({ type: 'text', id: 'note2', text: '본문', caption: false })
  })

  it('Button이 깊이 3, 그 Text 라벨이 깊이 4면 받는다(child 간선도 깊이에 센다)', () => {
    const m = golden()
    // root(0) → c1(1) → c2(2) → submit(3) → submit-label(4)
    m.createSurface.components.push(
      { id: 'c1', component: 'Column', children: ['c2'] },
      { id: 'c2', component: 'Column', children: ['submit'] },
    )
    comp(m, 'root').children = ['q1', 'q2', 'extra', 'c1']
    expect(parseSurface(m)).not.toBeNull()
  })

  it('트리 순서는 children 순서를 따르고 중첩 Column도 받는다(깊이 4까지)', () => {
    const m = golden()
    // root(0) → c1(1) → c2(2) → c3(3) → deep(4)
    m.createSurface.components.push(
      { id: 'c1', component: 'Column', children: ['c2'] },
      { id: 'c2', component: 'Column', children: ['c3'] },
      { id: 'c3', component: 'Column', children: ['deep'] },
      { id: 'deep', component: 'Text', text: '깊이 4' },
    )
    comp(m, 'root').children.splice(1, 0, 'c1')
    const root = parsed(m).root as ColumnNode
    expect(root.children.map((n) => n.id)).toEqual(['q1', 'c1', 'q2', 'extra', 'submit'])
    const c3 = ((root.children[1] as ColumnNode).children[0] as ColumnNode).children[0]
    expect(c3).toMatchObject({ type: 'column', id: 'c3' })
  })

  it('경계값은 받는다: 컴포넌트 40개·선택지 12개·문자열 500자·ASCII 직렬화', () => {
    const forty = golden()
    addToRoot(forty, ...texts(34))
    expect(forty.createSurface.components).toHaveLength(40)
    expect(parseSurface(forty)).not.toBeNull()

    const twelve = golden()
    comp(twelve, 'q1').options = Array.from({ length: 12 }, (_, i) => ({ label: `선택${i}`, value: String(i) }))
    expect(parseSurface(twelve)).not.toBeNull()

    const long = golden()
    comp(long, 'submit-label').text = 'a'.repeat(500)
    comp(long, 'q2').label = '가'.repeat(500)
    expect(parseSurface(long)).not.toBeNull()

    const key32 = golden()
    comp(key32, 'q2').value = { '@path': `/a${'b'.repeat(31)}` }
    expect(parseSurface(key32)).not.toBeNull()

    const ascii = golden()
    addToRoot(ascii, ...texts(12, 'a'.repeat(500)))
    expect(parseSurface(ascii)).not.toBeNull()
  })

  it('Button.child 텍스트가 버튼 라벨이 된다', () => {
    const m = golden()
    comp(m, 'submit-label').text = '제출'
    const btn = leaves(parsed(m).root).find((n) => n.type === 'button')
    expect(btn).toEqual({ type: 'button', id: 'submit', label: '제출', primary: true })
  })
})

describe('상수', () => {
  it('FORM_TEXT_MAX는 2000, 추가 입력칸 id는 extra', () => {
    expect(FORM_TEXT_MAX).toBe(2000)
    expect(EXTRA_FIELD_ID).toBe('extra')
  })
})

describe('newValues', () => {
  it('choice는 [], field는 \'\', 결과의 프로토타입은 null', () => {
    const v = newValues(parsed())
    expect(Object.getPrototypeOf(v)).toBeNull()
    expect(v.q1).toEqual([])
    expect(v.q2).toBe('')
    expect(v.extra).toBe('')
    expect(Object.keys(v).sort()).toEqual(['extra', 'q1', 'q2'])
  })

  it('호출마다 새 배열을 준다', () => {
    const p = parsed()
    const a = newValues(p)
    const b = newValues(p)
    expect(a.q1).not.toBe(b.q1)
  })

  it('입력 부품이 없는 메시지는 빈 값 맵', () => {
    const m = golden()
    m.createSurface.components = m.createSurface.components.filter((c) => c.id === 'root' || c.id === 'submit' || c.id === 'submit-label')
    comp(m, 'root').children = ['submit']
    expect(Object.keys(newValues(parsed(m)))).toEqual([])
  })
})

describe('isFormEmpty', () => {
  let p: ParsedSurface
  beforeAll(() => {
    p = parsed()
  })

  it('모두 비면 true', () => {
    expect(isFormEmpty(p, newValues(p))).toBe(true)
  })

  it('질문 하나라도 차면 false', () => {
    expect(isFormEmpty(p, { q1: ['1'], q2: '', extra: '' })).toBe(false)
    expect(isFormEmpty(p, { q1: [], q2: '글', extra: '' })).toBe(false)
  })

  it('추가칸만 채워도 false', () => {
    expect(isFormEmpty(p, { q1: [], q2: '', extra: '하나 더' })).toBe(false)
  })

  it('공백만 있는 서술은 비어 있음', () => {
    expect(isFormEmpty(p, { q1: [], q2: '  \n\t ', extra: '   ' })).toBe(true)
  })

  it('선택지에 없는 값만 들어 있으면 비어 있음(합성 글에 안 나오므로)', () => {
    expect(isFormEmpty(p, { q1: ['zzz'], q2: '', extra: '' })).toBe(true)
  })

  it('값 맵에 키가 없어도 던지지 않는다', () => {
    expect(isFormEmpty(p, {})).toBe(true)
  })
})

describe('composeAnswer', () => {
  let p: ParsedSurface
  beforeAll(() => {
    p = parsed()
  })

  it('골든: 선택 + 빈 서술 + 추가칸', () => {
    expect(composeAnswer(p, { q1: ['2'], q2: '', extra: '하나 더' })).toBe(
      '1. 인증 방식은? → JWT\n2. 그 밖에 알아야 할 점 → (답 없음)\n추가로 알려줄 것 → 하나 더',
    )
  })

  it('추가칸이 비면 마지막 줄이 없다', () => {
    expect(composeAnswer(p, { q1: ['2'], q2: '글', extra: '' })).toBe('1. 인증 방식은? → JWT\n2. 그 밖에 알아야 할 점 → 글')
    expect(composeAnswer(p, { q1: ['2'], q2: '글', extra: '  \n ' })).toBe('1. 인증 방식은? → JWT\n2. 그 밖에 알아야 할 점 → 글')
  })

  it('선택 안 함 · 값 맵에 키가 없음', () => {
    expect(composeAnswer(p, { q1: [], q2: '글', extra: '' })).toBe('1. 인증 방식은? → (선택 안 함)\n2. 그 밖에 알아야 할 점 → 글')
    expect(composeAnswer(p, {})).toBe('1. 인증 방식은? → (선택 안 함)\n2. 그 밖에 알아야 할 점 → (답 없음)')
  })

  it('서술은 앞뒤 공백만 뺀다(가운데 줄바꿈은 그대로)', () => {
    expect(composeAnswer(p, { q1: [], q2: '  \n앞\n\n뒤 \n ', extra: '' })).toBe('1. 인증 방식은? → (선택 안 함)\n2. 그 밖에 알아야 할 점 → 앞\n\n뒤')
  })

  it('복수 선택은 옵션 순서대로 " / "로 잇는다(고른 순서와 무관)', () => {
    const m = golden()
    Object.assign(comp(m, 'q1'), {
      variant: 'multipleSelection',
      options: [
        { label: 'A', value: 'a' },
        { label: 'B', value: 'b' },
        { label: 'C', value: 'c' },
      ],
    })
    const mp = parsed(m)
    expect(composeAnswer(mp, { q1: ['c', 'a'], q2: '', extra: '' })).toBe('1. 인증 방식은? → A / C\n2. 그 밖에 알아야 할 점 → (답 없음)')
  })

  it('선택지에 없는 값과 중복 값은 글에 나오지 않는다', () => {
    expect(composeAnswer(p, { q1: ['zzz', '2', '2'], q2: '글', extra: '' })).toBe('1. 인증 방식은? → JWT\n2. 그 밖에 알아야 할 점 → 글')
  })

  it('(Review Focus 4) 마크다운·HTML·이모지·개행이 이스케이프·절단 없이 그대로', () => {
    const text = '줄1\n**굵게** <script>alert(1)</script> 😀'
    const out = composeAnswer(p, { q1: [], q2: text, extra: '' })
    expect(out).toBe(`1. 인증 방식은? → (선택 안 함)\n2. 그 밖에 알아야 할 점 → ${text}`)
    expect(out).toContain('줄1\n**굵게** <script>alert(1)</script> 😀')
  })

  it('합성은 길이를 자르지 않는다(2,000자 상한은 입력 칸이 맡는다)', () => {
    const long = 'x'.repeat(FORM_TEXT_MAX + 500)
    expect(composeAnswer(p, { q1: [], q2: long, extra: '' })).toContain(long)
  })

  it('(Review Focus 5) 같은 라벨 두 선택지를 둘 다 고르면 라벨이 두 번 나온다', () => {
    const m = golden()
    Object.assign(comp(m, 'q1'), {
      variant: 'multipleSelection',
      options: [
        { label: '같음', value: 'a' },
        { label: '같음', value: 'b' },
        { label: '다름', value: 'c' },
      ],
    })
    expect(composeAnswer(parsed(m), { q1: ['b', 'a'], q2: '', extra: '' })).toBe('1. 인증 방식은? → 같음 / 같음\n2. 그 밖에 알아야 할 점 → (답 없음)')
  })

  it('id가 extra인 칸만 비면 줄을 빼고 머리말은 고정 문구(라벨과 무관)', () => {
    const m = golden()
    comp(m, 'extra').label = '다른 이름의 칸'
    expect(composeAnswer(parsed(m), { q1: [], q2: '', extra: '추가' })).toBe(
      '1. 인증 방식은? → (선택 안 함)\n2. 그 밖에 알아야 할 점 → (답 없음)\n추가로 알려줄 것 → 추가',
    )
  })

  it('id가 extra가 아닌 서술 칸은 비어도 (답 없음) 줄이 남는다', () => {
    const m = golden()
    const extra = comp(m, 'extra')
    extra.id = 'more'
    extra.value = { '@path': '/more' }
    comp(m, 'root').children[2] = 'more'
    expect(composeAnswer(parsed(m), { q1: [], q2: '', more: '' })).toBe(
      '1. 인증 방식은? → (선택 안 함)\n2. 그 밖에 알아야 할 점 → (답 없음)\n추가로 알려줄 것 (선택) → (답 없음)',
    )
  })

  it('입력 순서는 트리 순서(중첩 Column 포함)이고 Text·Button은 줄이 되지 않는다', () => {
    const m = golden()
    m.createSurface.components.push(
      { id: 'grp', component: 'Column', children: ['q2'] },
      { id: 'note', component: 'Text', text: '안내' },
    )
    const root = comp(m, 'root')
    root.children = ['note', 'grp', 'q1', 'extra', 'submit']
    expect(composeAnswer(parsed(m), { q1: ['1'], q2: '둘', extra: '' })).toBe(
      '2. 그 밖에 알아야 할 점 → 둘\n1. 인증 방식은? → 세션',
    )
  })

  it('프로토타입 키가 값 맵에서 새어 들지 않는다', () => {
    // 직접 만든 트리(parseSurface는 이런 키를 막지만, 합성은 자기 방어로 own 속성만 읽는다)
    const tree: ParsedSurface = {
      root: {
        type: 'column',
        id: 'root',
        children: [
          { type: 'choice', id: 'c', key: 'constructor', label: '고름', multiple: false, options: [{ label: 'A', value: 'a' }] },
          { type: 'field', id: 'f', key: 'toString', label: '글', multiline: false, numeric: false, placeholder: '' },
        ],
      },
    }
    expect(composeAnswer(tree, {})).toBe('고름 → (선택 안 함)\n글 → (답 없음)')
    expect(isFormEmpty(tree, {})).toBe(true)
  })
})
