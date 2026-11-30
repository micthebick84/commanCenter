// 사용량 리포트 세 경로만 별도 서비스(usage-rs)로 보내는 빌드 시점 프록시 규칙.
// NUXT_USAGE_PROXY_TARGET(예: http://localhost:8095)이 비면 아무 규칙도 더하지 않는다 → 라우팅은 지금과 같다.
// /api/usage/claude(사이드바 패널)와 나머지 /api/**는 Java API에 남는다.
// 경로·쿼리 문자열은 그대로 전달되며(정확 경로 규칙은 /api/** 보다 먼저 적용된다 — 빌드 산출물로 실측) 별도 서비스도 같은 경로를 서빙한다.
export const USAGE_PROXY_PATHS = [
  '/api/usage/summary',
  '/api/usage/summary.csv',
  '/api/usage/subscription-fees',
] as const

// 값이 있는데 http(s)://호스트 모양이 아니면 빌드를 실패시킨다(깨진 프록시 규칙을 내보내지 않게).
// 비었거나 공백뿐이면 절대 던지지 않는다 — 라이브 프론트 빌드는 이 값 없이 돈다.
export function usageProxyRules(target?: string): Record<string, { proxy: string }> {
  const trimmed = (target ?? '').trim()
  if (!trimmed) return {}
  if (!isHttpUrl(trimmed)) {
    // 값 자체는 싣지 않는다 — 사용자 정보가 든 주소가 빌드 로그에 남지 않게.
    throw new Error(
      'NUXT_USAGE_PROXY_TARGET must be an http:// or https:// URL with a host (e.g. http://localhost:8095)',
    )
  }
  const base = trimmed.replace(/\/+$/, '')
  return Object.fromEntries(USAGE_PROXY_PATHS.map((path) => [path, { proxy: base + path }]))
}

function isHttpUrl(value: string): boolean {
  if (!/^https?:\/\//i.test(value)) return false
  try {
    const url = new URL(value)
    return (url.protocol === 'http:' || url.protocol === 'https:') && url.hostname !== ''
  } catch {
    return false
  }
}
