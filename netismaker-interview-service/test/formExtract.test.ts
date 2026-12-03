import { describe, expect, it } from 'vitest';
import { FORM_LIMITS, buildSurface, extractForm, type FormQuestion } from '../src/runner/formExtract.js';

/**
 * 간단 인터뷰 질문 표기 → A2UI 폼 (스펙 2026-12-03 인터뷰 A2UI 폼 §5.3·§5.4).
 * 시험에 쓰는 질문·선택지는 지어낸 것만 쓴다(실제 고객·사이트 이름 금지).
 */

const INPUT = '소개 문장.\n\n**1. 인증 방식은?** `단일`\n- 세션\n- JWT\n\n**2. 그 밖에 알아야 할 점** `서술`\n\n맺음.';
/** INPUT에서 두 표지(` `단일``·` `서술``)만 뺀 것 — 표지 말고는 한 글자도 바뀌지 않는다. */
const INPUT_CONTENT = '소개 문장.\n\n**1. 인증 방식은?**\n- 세션\n- JWT\n\n**2. 그 밖에 알아야 할 점**\n\n맺음.';

/** 프론트 Task 4의 FORM_SURFACE_GOLDEN 픽스처로 그대로 복사되는 값 — 모양을 바꾸면 그쪽도 같이 바꾼다. */
const GOLDEN = {
  version: '1.0',
  createSurface: {
    surfaceId: 'form',
    catalogId: 'https://a2ui.org/specification/v1_0/catalogs/basic/catalog.json',
    components: [
      { id: 'root', component: 'Column', children: ['q1', 'q2', 'extra', 'submit'] },
      {
        id: 'q1',
        component: 'ChoicePicker',
        label: '1. 인증 방식은?',
        variant: 'mutuallyExclusive',
        options: [
          { label: '세션', value: '1' },
          { label: 'JWT', value: '2' },
        ],
        value: { '@path': '/q1' },
      },
      { id: 'q2', component: 'TextField', label: '2. 그 밖에 알아야 할 점', variant: 'longText', value: { '@path': '/q2' } },
      { id: 'extra', component: 'TextField', label: '추가로 알려줄 것 (선택)', variant: 'longText', value: { '@path': '/extra' } },
      {
        id: 'submit',
        component: 'Button',
        child: 'submit-label',
        variant: 'primary',
        action: { event: { name: 'submit', context: { q1: { '@path': '/q1' }, q2: { '@path': '/q2' }, extra: { '@path': '/extra' } } } },
      },
      { id: 'submit-label', component: 'Text', text: '답변 보내기' },
    ],
    dataModel: { q1: [], q2: '', extra: '' },
  },
};

/** 질문 헤더 줄 — `**{n}. {문장}** `{유형}``. */
const header = (n: number, text: string, kind: '단일' | '복수' | '서술' = '단일'): string => `**${n}. ${text}** \`${kind}\``;
/** 선택지 `- ` 줄 여러 개. */
const bullets = (...labels: string[]): string => labels.map((l) => `- ${l}`).join('\n');
/** 입력에서 단일 표지만 뺀다(리터럴 치환 — 구현의 정규식을 흉내 내지 않는다). */
const withoutMarkers = (s: string): string => s.replaceAll(' `단일`', '').replaceAll(' `복수`', '').replaceAll(' `서술`', '');
const comp = (text: string, id: string): Record<string, unknown> | undefined =>
  extractForm(text).surface?.createSurface.components.find((c) => c['id'] === id);

describe('FORM_LIMITS', () => {
  it('스펙 §5.3의 한도와 API 가드의 크기 상한(16KB, TurnSurfaceGuard.MAX_BYTES) 그대로다', () => {
    expect(FORM_LIMITS).toEqual({ maxQuestions: 5, minOptions: 2, maxOptions: 8, maxLabel: 200, maxText: 300, maxBytes: 16 * 1024 });
  });
});

describe('extractForm — 정상', () => {
  it('표지만 지운 본문과 골든 surface를 낸다', () => {
    const r = extractForm(INPUT);
    expect(r.content).toBe(INPUT_CONTENT);
    expect(r.surface).toEqual(GOLDEN);
    expect(r.reason).toBeNull();
    expect(r.questions).toBe(2);
  });

  it('복수는 multipleSelection이고 선택지 value는 질문 안 순번 문자열이다', () => {
    const r = extractForm(`${header(1, '쓰는 기능은?', '복수')}\n${bullets('가', '나', '다')}\n\n${header(2, '방식은?')}\n${bullets('라', '마')}`);
    const q1 = r.surface?.createSurface.components.find((c) => c['id'] === 'q1');
    const q2 = r.surface?.createSurface.components.find((c) => c['id'] === 'q2');
    expect(q1).toMatchObject({
      component: 'ChoicePicker',
      variant: 'multipleSelection',
      options: [
        { label: '가', value: '1' },
        { label: '나', value: '2' },
        { label: '다', value: '3' },
      ],
    });
    // 순번은 질문마다 1부터 다시 센다.
    expect(q2).toMatchObject({ variant: 'mutuallyExclusive', options: [{ label: '라', value: '1' }, { label: '마', value: '2' }] });
    expect(r.surface?.createSurface.dataModel).toEqual({ q1: [], q2: [], extra: '' });
  });

  it('한도 경계(선택지 2·8개, 질문 5개, 라벨 200자, 문장 300자)는 통과한다', () => {
    const labelMax = 'ㄱ'.repeat(FORM_LIMITS.maxLabel);
    const textMax = 'ㄴ'.repeat(FORM_LIMITS.maxText);
    const eight = Array.from({ length: 8 }, (_, i) => `선택 ${i + 1}`);
    const five = [
      `${header(1, textMax)}\n${bullets('a', labelMax)}`,
      `${header(2, '둘')}\n${bullets(...eight)}`,
      header(3, '셋', '서술'),
      header(4, '넷', '서술'),
      header(5, '다섯', '서술'),
    ].join('\n\n');
    const r = extractForm(five);
    expect(r.reason).toBeNull();
    expect(r.questions).toBe(5);
    expect(r.surface?.createSurface.components).toHaveLength(1 + 5 + 1 + 1 + 1); // root + 질문 5 + extra + submit + submit-label
  });

  it('빈 줄 뒤의 불릿과 목록 밖의 말은 선택지가 아니고 본문에 그대로 남는다', () => {
    const input = `${header(1, '방식은?')}\n${bullets('가', '나')}\n\n- 따로 쓴 불릿\n설명 문장에 \`단일\` 이라는 말이 있다.`;
    const r = extractForm(input);
    expect(r.content).toBe('**1. 방식은?**\n- 가\n- 나\n\n- 따로 쓴 불릿\n설명 문장에 `단일` 이라는 말이 있다.');
    expect(comp(input, 'q1')).toMatchObject({ options: [{ label: '가', value: '1' }, { label: '나', value: '2' }] });
  });

  it('목록이 끝난 뒤의 빈 불릿이나 들여쓴 빈 불릿은 선택지가 아니라 거부 사유도 아니다', () => {
    const input = `${header(1, '방식은?')}\n- 가\n- 나\n  -\n\n-`;
    const r = extractForm(input);
    expect(r.reason).toBeNull();
    expect(comp(input, 'q1')).toMatchObject({ options: [{ label: '가', value: '1' }, { label: '나', value: '2' }] });
  });

  it('들여쓴 헤더는 헤더이고, 들여쓴 `- ` 줄은 선택지가 아니다', () => {
    const ok = extractForm(`  ${header(1, '방식은?')}\n${bullets('가', '나')}`);
    expect(ok.surface).not.toBeNull();
    expect(ok.content).toBe('  **1. 방식은?**\n- 가\n- 나');

    const indented = extractForm(`${header(1, '방식은?')}\n  - 가\n  - 나`);
    expect(indented.surface).toBeNull();
    expect(indented.reason).toContain('선택지');
  });

  it('질문과 질문 사이의 설명 문장과 앞뒤 글은 자유다', () => {
    const r = extractForm(`앞말\n${header(1, '하나?')}\n${bullets('가', '나')}\n사이 설명.\n${header(2, '둘?', '서술')}\n뒷말`);
    expect(r.surface).not.toBeNull();
    expect(r.content).toBe('앞말\n**1. 하나?**\n- 가\n- 나\n사이 설명.\n**2. 둘?**\n뒷말');
  });
});

describe('extractForm — 서술 아래 불릿', () => {
  it('선택지로 보지 않고 무시한다 — 폼은 성공하고 TextField에 options가 없으며 줄은 본문에 남는다', () => {
    // 한도(라벨 200자)를 넘는 불릿이 있어도 서술이면 거부 사유가 아니다.
    const long = 'ㄷ'.repeat(FORM_LIMITS.maxLabel + 1);
    // 라벨이 빈 불릿도 서술 아래면 거부 사유가 아니다.
    const input = `${header(1, '자유롭게 써 주세요', '서술')}\n- 예: 힌트 하나\n-  \n- ${long}\n\n맺음.`;
    const r = extractForm(input);
    expect(r.reason).toBeNull();
    expect(r.surface).not.toBeNull();
    expect(r.content).toBe(`**1. 자유롭게 써 주세요**\n- 예: 힌트 하나\n-  \n- ${long}\n\n맺음.`);
    const q1 = comp(input, 'q1');
    expect(q1).toEqual({ id: 'q1', component: 'TextField', label: '1. 자유롭게 써 주세요', variant: 'longText', value: { '@path': '/q1' } });
    expect(q1).not.toHaveProperty('options');
  });

  it('서술 불릿 1개라도 다음 질문의 선택지 수에는 섞이지 않는다', () => {
    const input = `${header(1, '서술?', '서술')}\n- 힌트\n${header(2, '방식은?')}\n${bullets('가', '나')}`;
    const r = extractForm(input);
    expect(r.reason).toBeNull();
    expect(comp(input, 'q2')).toMatchObject({ options: [{ label: '가', value: '1' }, { label: '나', value: '2' }] });
  });
});

describe('extractForm — 규칙 위반은 폼 전체를 포기하고 표지만 지운다', () => {
  const sixQuestions = Array.from({ length: 6 }, (_, i) => header(i + 1, `질문 ${i + 1}`, '서술')).join('\n\n');
  const cases: Array<{ name: string; input: string; reason: string; questions: number }> = [
    { name: '단일 선택지 1개', input: `${header(1, '방식은?')}\n${bullets('가')}`, reason: '선택지', questions: 1 },
    { name: '복수 선택지 1개', input: `${header(1, '방식은?', '복수')}\n${bullets('가')}`, reason: '선택지', questions: 1 },
    { name: '단일 선택지 9개', input: `${header(1, '방식은?')}\n${bullets(...Array.from({ length: 9 }, (_, i) => `선택 ${i + 1}`))}`, reason: '선택지', questions: 1 },
    { name: '선택지 0개(헤더 바로 다음 헤더)', input: `${header(1, '하나?')}\n${header(2, '둘?')}\n${bullets('가', '나')}`, reason: '선택지', questions: 2 },
    {
      name: '번호가 1부터 이어지지 않음(1,3)',
      input: `${header(1, '하나?', '서술')}\n\n${header(3, '셋?', '서술')}`,
      reason: '번호',
      questions: 2,
    },
    { name: '번호가 1이 아닌 것으로 시작(2)', input: header(2, '둘?', '서술'), reason: '번호', questions: 1 },
    { name: '번호 중복(1,1)', input: `${header(1, '하나?', '서술')}\n\n${header(1, '또 하나?', '서술')}`, reason: '번호', questions: 2 },
    { name: '질문 6개', input: sixQuestions, reason: '질문이 너무 많음', questions: 6 },
    { name: '선택지 라벨 201자', input: `${header(1, '방식은?')}\n${bullets('가', 'ㄱ'.repeat(FORM_LIMITS.maxLabel + 1))}`, reason: '라벨이 200자를 넘음', questions: 1 },
    // 라벨 없는 불릿을 조용히 건너뛰면 본문에는 보이는 선택지가 폼에서 빠진다 — 폼 전체를 포기한다.
    { name: '라벨이 빈 불릿(공백만)이 목록 가운데에 있음', input: `${header(1, '방식은?')}\n- 가\n- 나\n-  \n- 다`, reason: '라벨이 비었음', questions: 1 },
    { name: '라벨이 빈 불릿(`-`만)이 목록 끝에 있음', input: `${header(1, '방식은?', '복수')}\n- 가\n- 나\n-`, reason: '라벨이 비었음', questions: 1 },
    { name: '질문 문장 301자', input: header(1, 'ㄴ'.repeat(FORM_LIMITS.maxText + 1), '서술'), reason: '문장', questions: 1 },
    { name: '헤더와 첫 불릿 사이 빈 줄', input: `${header(1, '방식은?')}\n\n${bullets('가', '나')}`, reason: '선택지', questions: 1 },
  ];

  it.each(cases)('$name → 폼 없음·표지는 지움', ({ input, reason, questions }) => {
    const r = extractForm(`앞말\n\n${input}\n\n뒷말`);
    expect(r.surface).toBeNull();
    expect(r.reason).toContain(reason);
    expect(r.questions).toBe(questions);
    expect(r.content).toBe(withoutMarkers(`앞말\n\n${input}\n\n뒷말`));
    expect(r.content).not.toMatch(/`(단일|복수|서술)`/);
  });

  it('거부 사유는 한국어 한 줄이다', () => {
    for (const { input } of cases) {
      const reason = extractForm(input).reason ?? '';
      expect(reason).toMatch(/[가-힣]/);
      expect(reason).not.toContain('\n');
    }
  });
});

describe('extractForm — surface JSON 16KB 상한(API 가드 TurnSurfaceGuard와 같은 잣대)', () => {
  /** 질문 목록을 표기 글로 쓴다(`buildSurface`에 넣는 같은 목록이라 글의 폼과 크기 계산이 어긋나지 않는다). */
  const formText = (qs: FormQuestion[]): string => qs.map((q) => `${header(q.n, q.text, q.kind)}\n${bullets(...q.options)}`).join('\n\n');
  const bytesOf = (qs: FormQuestion[]): number => Buffer.byteLength(JSON.stringify(buildSurface(qs)), 'utf8');

  it('한도를 꽉 채운 폼(5질문 × 선택지 8 × 한글 200자 라벨, 문장 300자)은 폼 없이 16KB 사유로 거부하고 표지는 지운다', () => {
    const qs: FormQuestion[] = Array.from({ length: 5 }, (_, i) => ({
      n: i + 1,
      text: '가'.repeat(FORM_LIMITS.maxText),
      kind: '단일',
      options: Array.from({ length: 8 }, (_, j) => `${j}`.padEnd(FORM_LIMITS.maxLabel, '나')),
    }));
    const input = `소개.\n\n${formText(qs)}\n\n맺음.`;
    expect(bytesOf(qs)).toBeGreaterThan(FORM_LIMITS.maxBytes); // 시험 전제 — 이 입력은 다른 규칙은 다 지킨다

    const r = extractForm(input);
    expect(r.surface).toBeNull();
    expect(r.reason).toContain('16KB');
    expect(r.reason).toBe(`폼이 16KB를 넘음(${bytesOf(qs)}바이트)`);
    expect(r.questions).toBe(5);
    expect(r.content).toBe(withoutMarkers(input)); // 표지는 폼이 거부돼도 지운다
    expect(r.content).not.toContain('`단일`');
  });

  it('보통의 폼(5질문 × 선택지 4 × 30자 안팎)은 그대로 성공한다', () => {
    const qs: FormQuestion[] = Array.from({ length: 5 }, (_, i) => ({
      n: i + 1,
      text: `${i + 1}번째로 정할 것은 무엇인가요?`,
      kind: i % 2 === 0 ? '단일' : '복수',
      options: Array.from({ length: 4 }, (_, j) => `선택지 ${j + 1} — 서른 글자 안팎의 짧은 설명 문장입니다`),
    }));
    const r = extractForm(formText(qs));
    expect(r.surface).not.toBeNull();
    expect(r.reason).toBeNull();
    expect(r.questions).toBe(5);
    expect(bytesOf(qs)).toBeLessThan(FORM_LIMITS.maxBytes / 2);
  });

  it('정확히 16384바이트인 폼은 성공하고 1바이트만 넘어도 거부한다(가드와 같은 `>` 비교)', () => {
    // 한글 라벨 길이(40개 라벨 전부)로 120바이트 단위를 맞추고, 마지막 질문 문장 끝의 ASCII 글자 수로 나머지를 1바이트 단위로 맞춘다.
    const build = (korean: number, pad: number): FormQuestion[] =>
      Array.from({ length: 5 }, (_, i) => ({
        n: i + 1,
        text: i === 4 ? '가'.repeat(100) + 'a'.repeat(pad) : '가',
        kind: '단일',
        options: Array.from({ length: 8 }, () => '나'.repeat(korean)),
      }));
    let korean = 1;
    while (bytesOf(build(korean + 1, 0)) <= FORM_LIMITS.maxBytes) korean += 1;
    const pad = FORM_LIMITS.maxBytes - bytesOf(build(korean, 0));
    expect(pad).toBeGreaterThanOrEqual(0);
    expect(korean).toBeLessThanOrEqual(FORM_LIMITS.maxLabel);
    expect(100 + pad).toBeLessThanOrEqual(FORM_LIMITS.maxText);
    expect(bytesOf(build(korean, pad))).toBe(FORM_LIMITS.maxBytes);

    const exact = extractForm(formText(build(korean, pad)));
    expect(exact.surface).not.toBeNull();
    expect(exact.reason).toBeNull();

    const over = extractForm(formText(build(korean, pad + 1)));
    expect(over.surface).toBeNull();
    expect(over.reason).toBe(`폼이 16KB를 넘음(${FORM_LIMITS.maxBytes + 1}바이트)`);
  });
});

describe('extractForm — 헤더 없음', () => {
  it.each([
    ['빈 입력', ''],
    ['질문 없는 글', '계획을 씁니다.\n\n# 구현 계획\n- 항목 하나'],
    ['코드 펜스 안의 헤더', `설명\n\`\`\`\n${header(1, '방식은?')}\n${bullets('가', '나')}\n\`\`\`\n끝`],
    ['언어 표시가 붙은 코드 펜스 안의 헤더', `\`\`\`md\n${header(1, '방식은?', '서술')}\n\`\`\``],
    ['닫히지 않은 코드 펜스 안의 헤더', `\`\`\`\n${header(1, '방식은?', '서술')}`],
    ['인용 안의 헤더', `> ${header(1, '방식은?')}\n> - 가\n> - 나`],
    ['들여쓴 인용 안의 헤더', `  > ${header(1, '방식은?', '서술')}`],
  ])('%s → 폼 없음, content는 입력 그대로', (_name, input) => {
    const r = extractForm(input);
    expect(r.surface).toBeNull();
    expect(r.reason).toBe('질문 헤더 없음');
    expect(r.questions).toBe(0);
    expect(r.content).toBe(input);
  });

  it('코드 펜스가 닫힌 뒤의 진짜 헤더는 읽는다', () => {
    const input = `\`\`\`\n${header(1, '가짜?', '서술')}\n\`\`\`\n${header(1, '진짜?')}\n${bullets('가', '나')}`;
    const r = extractForm(input);
    expect(r.questions).toBe(1);
    expect(r.surface).not.toBeNull();
    expect(comp(input, 'q1')).toMatchObject({ label: '1. 진짜?' });
    // 펜스 안의 표지는 그대로 남는다.
    expect(r.content).toBe(`\`\`\`\n${header(1, '가짜?', '서술')}\n\`\`\`\n**1. 진짜?**\n- 가\n- 나`);
  });

  it.each([
    ['번호가 굵게 밖에 있는 `1. **질문** `단일``', '1. **질문** `단일`'],
    ['표지가 `단일선택`', '**1. 질문** `단일선택`'],
    ['번호 없는 `**질문** `단일``', '**질문** `단일`'],
    ['표지 뒤에 말이 더 붙음', '**1. 질문** `단일` 이어서'],
    ['굵게 뒤에 점 없는 번호', '**1 질문** `단일`'],
    ['표지에 백틱이 하나만 있음', '**1. 질문** `단일'],
    ['문장이 공백뿐', '**1.   ** `단일`'],
  ])('헤더 모양이 아니면 헤더가 아니다 — %s', (_name, line) => {
    const input = `앞말\n${line}\n- 가\n- 나\n뒷말`;
    const r = extractForm(input);
    expect(r.surface).toBeNull();
    expect(r.reason).toBe('질문 헤더 없음');
    expect(r.questions).toBe(0);
    expect(r.content).toBe(input); // 표지도 그대로
  });

  it('모양이 틀린 줄의 표지는 남기고, 올바른 헤더의 표지만 지운다', () => {
    const input = `${header(1, '방식은?')}\n${bullets('가', '나')}\n\n**질문** \`단일\``;
    const r = extractForm(input);
    expect(r.surface).not.toBeNull();
    expect(r.content).toBe('**1. 방식은?**\n- 가\n- 나\n\n**질문** `단일`');
  });
});

describe('extractForm — 라벨 보존', () => {
  it('같은 라벨 두 선택지는 둘 다 남고 value는 1·2다', () => {
    const input = `${header(1, '방식은?')}\n${bullets('같음', '같음')}`;
    expect(comp(input, 'q1')).toMatchObject({
      options: [
        { label: '같음', value: '1' },
        { label: '같음', value: '2' },
      ],
    });
  });

  it('마크다운·HTML 조각이 든 라벨과 문장은 한 글자도 바꾸지 않는다', () => {
    const input = `**1. **굵게** 질문 <i>y</i>** \`단일\`\n- **굵게** <b>x</b>\n- \`코드\` & <br>`;
    const r = extractForm(input);
    expect(comp(input, 'q1')).toMatchObject({
      label: '1. **굵게** 질문 <i>y</i>',
      options: [
        { label: '**굵게** <b>x</b>', value: '1' },
        { label: '`코드` & <br>', value: '2' },
      ],
    });
    expect(r.content).toBe('**1. **굵게** 질문 <i>y</i>**\n- **굵게** <b>x</b>\n- `코드` & <br>');
  });

  it('선택지 줄 끝의 공백은 라벨에서 빠진다', () => {
    const input = `${header(1, '방식은?')}\n- 가  \n-   나\t`;
    expect(comp(input, 'q1')).toMatchObject({ options: [{ label: '가', value: '1' }, { label: '나', value: '2' }] });
  });
});

describe('extractForm — 줄바꿈과 긴 줄', () => {
  it('\\r\\n 입력도 같은 폼이고, 표지만 빠지며 줄 끝 \\r은 입력대로 남는다', () => {
    const crlf = INPUT.replaceAll('\n', '\r\n');
    const r = extractForm(crlf);
    expect(r.surface).toEqual(GOLDEN);
    expect(r.content).toBe(INPUT_CONTENT.replaceAll('\n', '\r\n'));
    expect(r.questions).toBe(2);
  });

  it('헤더 줄 끝의 공백도 표지만 지우고 그대로 둔다', () => {
    const r = extractForm('**1. 서술?** `서술`  \r\n끝');
    expect(r.content).toBe('**1. 서술?**  \r\n끝');
  });

  it('아주 긴 줄도 빨리 끝난다(공백이 길게 이어진 선택지·헤더 모양이 아닌 긴 줄)', () => {
    const spaces = ' '.repeat(100_000);
    const started = performance.now();
    const rejected = extractForm(`${header(1, '방식은?')}\n- 가\n- 나${spaces}다`);
    const plain = extractForm(`**1.${spaces}질문 끝 표지 없음\n${'a'.repeat(200_000)}`);
    expect(performance.now() - started).toBeLessThan(1500);
    expect(rejected.surface).toBeNull();
    expect(rejected.reason).toContain('라벨'); // 가운데 공백 때문에 라벨이 200자를 넘는다
    expect(plain.reason).toBe('질문 헤더 없음');
  });
});

describe('buildSurface', () => {
  it('서술만 있으면 ChoicePicker 없이 TextField·extra·submit이다', () => {
    const s = buildSurface([{ n: 1, text: '자유 서술', kind: '서술', options: [] }]);
    expect(s.version).toBe('1.0');
    expect(s.createSurface.surfaceId).toBe('form');
    expect(s.createSurface.components.map((c) => c['id'])).toEqual(['root', 'q1', 'extra', 'submit', 'submit-label']);
    expect(s.createSurface.components[0]).toEqual({ id: 'root', component: 'Column', children: ['q1', 'extra', 'submit'] });
    expect(s.createSurface.dataModel).toEqual({ q1: '', extra: '' });
  });

  it('질문이 없어도 extra·submit은 항상 붙는다', () => {
    const s = buildSurface([]);
    expect(s.createSurface.components.map((c) => c['id'])).toEqual(['root', 'extra', 'submit', 'submit-label']);
    expect(s.createSurface.dataModel).toEqual({ extra: '' });
  });

  it('id는 질문 번호(q{n})를 따르고 submit 이벤트가 모든 입력 칸을 가리킨다', () => {
    const s = buildSurface([
      { n: 1, text: '하나', kind: '단일', options: ['가', '나'] },
      { n: 2, text: '둘', kind: '복수', options: ['다', '라'] },
    ]);
    const submit = s.createSurface.components.find((c) => c['id'] === 'submit');
    expect(submit).toMatchObject({
      action: { event: { name: 'submit', context: { q1: { '@path': '/q1' }, q2: { '@path': '/q2' }, extra: { '@path': '/extra' } } } },
    });
    expect(s.createSurface.dataModel).toEqual({ q1: [], q2: [], extra: '' });
  });
});
