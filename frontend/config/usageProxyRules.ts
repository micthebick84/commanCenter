// 사용량 리포트 세 경로만 별도 서비스(usage-rs)로 보내는 빌드 시점 프록시 규칙.
// NUXT_USAGE_PROXY_TARGET(예: http://localhost:8095)이 비면 아무 규칙도 더하지 않는다 → 라우팅은 지금과 같다.
// /api/usage/claude(사이드바 패널)와 나머지 /api/**는 Java API에 남는다.
// 경로·쿼리 문자열은 그대로 전달되며(정확 경로 규칙은 /api/** 보다 먼저 적용된다 — 빌드 산출물로 실측) 별도 서비스도 같은 경로를 서빙한다.
export const USAGE_PROXY_PATHS = [
  '/api/usage/summary',
  '/api/usage/summary.csv',
  '/api/usage/subscription-fees',
] as const

export function usageProxyRules(target?: string): Record<string, { proxy: string }> {
  const base = (target ?? '').trim().replace(/\/+$/, '')
  if (!base) return {}
  return Object.fromEntries(USAGE_PROXY_PATHS.map((path) => [path, { proxy: base + path }]))
}
