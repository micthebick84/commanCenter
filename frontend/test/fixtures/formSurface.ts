// 인터뷰 서비스 formExtract.ts의 buildSurface가 내는 골든 메시지를 그대로 옮긴 것(질문 2개 + 추가 입력칸 + 제출 버튼).
// composables/ 밖에 둔다 — Nuxt가 composables/ 안의 모든 export를 자동 import하기 때문이다.
// 시험이 바꿔 쓸 때는 structuredClone으로 복사한다.
export const FORM_SURFACE_GOLDEN = {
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
        action: {
          event: {
            name: 'submit',
            context: { q1: { '@path': '/q1' }, q2: { '@path': '/q2' }, extra: { '@path': '/extra' } },
          },
        },
      },
      { id: 'submit-label', component: 'Text', text: '답변 보내기' },
    ],
    dataModel: { q1: [], q2: '', extra: '' },
  },
}
