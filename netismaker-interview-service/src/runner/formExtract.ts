/**
 * 간단 인터뷰 질문 → A2UI 폼 (스펙 2026-12-03 인터뷰 A2UI 폼 §5.3·§5.4). 부수 효과 없는 순수 모듈이다.
 *
 * 모델이 정해진 마크다운 표기(`**1. 질문** \`단일\`` + 선택지 `- ` 줄)로 쓴 질문 글을 받아
 *  (a) 유형 표지만 지운 같은 글(`content`)과 (b) A2UI 1.0 `createSurface` 메시지(`surface`)로 바꾼다.
 * 러너가 `postQuestion` 직전에 부르고, 프론트는 `surface`를 엄격 재검증해 그린다.
 *
 * 규칙에서 하나라도 벗어나면 폼 전체를 포기한다 — 부분 폼은 번호와 화면이 어긋나 혼란스럽다. 그래도 표지 제거는 폼 성공·실패와
 * 무관하게 한다(모델이 표기를 일부 어겨도 사용자 글에 표지가 새지 않게). 표지 말고는 본문을 한 글자도 바꾸지 않는다.
 */

/**
 * 폼 한도 — 질문 수·선택지 수·글자 수(스펙 §5.3)와 `surface` JSON의 UTF-8 바이트 상한. `maxBytes`는 API 가드
 * (`TurnSurfaceGuard.MAX_BYTES`)와 같은 값이다 — 가드가 어차피 버릴 폼을 러너가 "성공"으로 세지 않게 먼저 거른다.
 */
export const FORM_LIMITS = { maxQuestions: 5, minOptions: 2, maxOptions: 8, maxLabel: 200, maxText: 300, maxBytes: 16 * 1024 } as const;

export type FormKind = '단일' | '복수' | '서술';

export interface FormQuestion {
  n: number;
  text: string;
  kind: FormKind;
  options: string[];
}

export interface A2uiSurfaceMessage {
  version: '1.0';
  createSurface: {
    surfaceId: string;
    catalogId: string;
    components: Array<Record<string, unknown>>;
    dataModel: Record<string, unknown>;
  };
}

export interface ExtractedForm {
  /** 표지를 지운 본문. 매칭된 헤더가 없으면 입력 그대로다. */
  content: string;
  /** 폼을 만들 수 있을 때만. 헤더가 없거나 규칙을 벗어나면 null. */
  surface: A2uiSurfaceMessage | null;
  /** surface가 null인 이유(한국어 한 줄, 로그용). 폼이 만들어지면 null. */
  reason: string | null;
  /** 센 질문 헤더 수(거부된 경우에도 센 만큼). */
  questions: number;
}

const CATALOG_ID = 'https://a2ui.org/specification/v1_0/catalogs/basic/catalog.json';

/**
 * 질문 헤더 — 줄 전체가 `**{번호}. {문장}** \`{단일|복수|서술}\`` 모양일 때만. 그룹 1(`**…**`까지)과 그룹 4(표지)를 따로 잡아
 * 표지만 도려내고 앞부분은 그대로 둔다.
 *
 * 공백이 길게 이어진 줄에서 정규식 역추적이 제곱으로 늘지 않게(10만 칸이면 수 초) 두 가지를 지킨다.
 *  - 줄 끝 공백(`\r` 포함)은 정규식의 `\s*$`가 아니라 호출 쪽 `trimEnd()`로 먼저 뗀다.
 *  - 공백 뒤 문장은 `\S`로 시작한다 — `\s+`와 `.`이 같은 공백을 서로 나눠 가질 수 없게 한다(문장이 공백뿐인 헤더는 헤더가 아니다).
 */
const HEADER = /^(\s*\*\*(\d+)\.\s+(\S.*?)\*\*)(\s*`(단일|복수|서술)`)$/;
/**
 * 선택지 줄 — 열 0의 `- `만(들여쓴 줄은 선택지가 아니다). 줄 끝 공백은 위와 같은 이유로 미리 떼고, 라벨은 `\S`로 시작한다.
 * 라벨 없는 불릿(`-`만 남은 줄)도 선택지 줄로 잡아 빈 라벨('')로 센다 — 조용히 목록을 끊으면 본문에는 보이는 선택지가 폼에서 빠지므로
 * 규칙 위반(라벨이 비었음)으로 폼 전체를 포기하게 한다.
 */
const OPTION = /^-(?:\s+(\S.*))?$/;
const FENCE = /^\s*```/;
const QUOTE = /^\s*>/;

/**
 * 질문 글을 폼으로 바꾼다 — 스펙 §5.3.
 *  - 코드 펜스(```) 안과 `>` 인용 줄은 무시한다(헤더도 선택지도 아니다).
 *  - 선택지는 헤더 바로 다음에 이어진 `- ` 줄뿐이다(빈 줄·다른 줄·다음 헤더가 목록을 끝낸다).
 *  - `서술`의 `- ` 줄은 선택지로 보지 않는다(본문에는 남는다) — 모델이 서술 아래 힌트를 불릿으로 단 적이 있어, 그것만으로 폼을 포기하지 않는다.
 */
export function extractForm(text: string): ExtractedForm {
  // `\n`으로만 가르고 `\r`은 줄 끝에 둔다 — 다시 `\n`으로 이으면 `\r\n`이 입력대로 돌아온다.
  const lines = text.split('\n');
  const found: FormQuestion[] = [];
  let inFence = false;
  // 방금 본 헤더의 선택지 목록 — 헤더 바로 다음에 이어진 줄에서만 채우고, 다른 줄을 만나면 닫는다.
  let list: string[] | null = null;

  for (let i = 0; i < lines.length; i++) {
    const raw = lines[i] ?? '';
    const body = raw.trimEnd();

    if (FENCE.test(body)) {
      inFence = !inFence;
      list = null;
      continue;
    }
    if (inFence || QUOTE.test(body)) {
      list = null;
      continue;
    }

    const h = HEADER.exec(body);
    if (h) {
      const [, lead = '', num = '', question = '', , kind = ''] = h;
      const options: string[] = [];
      found.push({ n: Number.parseInt(num, 10), text: question.trimEnd(), kind: kind as FormKind, options });
      // 표지(그룹 4)만 빼고 앞부분 + 줄 끝 공백을 그대로 잇는다.
      lines[i] = lead + raw.slice(body.length);
      list = options;
      continue;
    }

    const o = list ? OPTION.exec(body) : null;
    if (list && o) {
      list.push(o[1] ?? ''); // 라벨이 없는 불릿이면 ''
      continue;
    }
    list = null;
  }

  const content = lines.join('\n');
  if (found.length === 0) return { content, surface: null, reason: '질문 헤더 없음', questions: 0 };

  const violation = findViolation(found);
  if (violation) return { content, surface: null, reason: violation, questions: found.length };
  const surface = buildSurface(found);
  // API 가드와 같은 잣대(UTF-8 직렬화 바이트 > 상한)로 먼저 거른다. 한도를 꽉 채운 합법적 폼(5질문·8선택지·긴 라벨)은 30KB쯤 된다.
  const bytes = Buffer.byteLength(JSON.stringify(surface), 'utf8');
  if (bytes > FORM_LIMITS.maxBytes) {
    return { content, surface: null, reason: `폼이 ${FORM_LIMITS.maxBytes / 1024}KB를 넘음(${bytes}바이트)`, questions: found.length };
  }
  return { content, surface, reason: null, questions: found.length };
}

/** 첫 번째 규칙 위반의 사유(한국어 한 줄). 위반이 없으면 null. */
function findViolation(qs: FormQuestion[]): string | null {
  const { maxQuestions, minOptions, maxOptions, maxLabel, maxText } = FORM_LIMITS;
  if (qs.length > maxQuestions) return `질문이 너무 많음(${qs.length}개, 최대 ${maxQuestions}개)`;
  if (qs.some((q, i) => q.n !== i + 1)) return '질문 번호가 1부터 이어지지 않음';
  for (const q of qs) {
    if (q.text.length > maxText) return `${q.n}번 질문 문장이 ${maxText}자를 넘음`;
    if (q.kind === '서술') continue; // 서술의 불릿은 쓰지 않으므로 선택지 규칙도 적용하지 않는다.
    if (q.options.length < minOptions || q.options.length > maxOptions) {
      return `${q.n}번 질문의 선택지가 ${q.options.length}개(${minOptions}~${maxOptions}개 필요)`;
    }
    if (q.options.some((label) => label === '')) return `${q.n}번 질문의 선택지 라벨이 비었음`;
    if (q.options.some((label) => label.length > maxLabel)) return `${q.n}번 질문의 선택지 라벨이 ${maxLabel}자를 넘음`;
  }
  return null;
}

/**
 * A2UI 1.0 `createSurface` 메시지를 만든다 — 스펙 §5.4. 부품은 `Column`·`Text`·`ChoicePicker`·`TextField`·`Button`뿐이다.
 * id는 `q{n}`·`extra`·`submit`·`submit-label`이고, 맨 아래 선택 입력칸 `extra`는 모델이 아니라 코드가 항상 더한다.
 * 선택지 `value`는 질문 안 순번 문자열("1", "2"…)이다. `서술`의 `options`는 쓰지 않는다(키도 만들지 않는다).
 * 프론트의 `FORM_SURFACE_GOLDEN` 픽스처가 이 모양을 그대로 복사해 쓴다 — 바꾸면 그쪽 시험도 같이 고친다.
 */
export function buildSurface(qs: FormQuestion[]): A2uiSurfaceMessage {
  const ids = qs.map((q) => `q${q.n}`);
  const components: Array<Record<string, unknown>> = [{ id: 'root', component: 'Column', children: [...ids, 'extra', 'submit'] }];
  const dataModel: Record<string, unknown> = {};
  const context: Record<string, unknown> = {};

  for (const q of qs) {
    const id = `q${q.n}`;
    const label = `${q.n}. ${q.text}`;
    const path = `/${id}`;
    if (q.kind === '서술') {
      components.push({ id, component: 'TextField', label, variant: 'longText', value: { '@path': path } });
      dataModel[id] = '';
    } else {
      components.push({
        id,
        component: 'ChoicePicker',
        label,
        variant: q.kind === '복수' ? 'multipleSelection' : 'mutuallyExclusive',
        options: q.options.map((optionLabel, i) => ({ label: optionLabel, value: String(i + 1) })),
        value: { '@path': path },
      });
      dataModel[id] = [];
    }
    context[id] = { '@path': path }; // 부품의 value와 같은 모양이지만 객체는 따로 만든다(한쪽을 고쳐도 다른 쪽이 안 변하게).
  }

  components.push(
    { id: 'extra', component: 'TextField', label: '추가로 알려줄 것 (선택)', variant: 'longText', value: { '@path': '/extra' } },
    {
      id: 'submit',
      component: 'Button',
      child: 'submit-label',
      variant: 'primary',
      action: { event: { name: 'submit', context: { ...context, extra: { '@path': '/extra' } } } },
    },
    { id: 'submit-label', component: 'Text', text: '답변 보내기' },
  );
  dataModel['extra'] = '';

  return { version: '1.0', createSurface: { surfaceId: 'form', catalogId: CATALOG_ID, components, dataModel } };
}
