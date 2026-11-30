// https://nuxt.com/docs/api/configuration/nuxt-config
import { usageProxyRules } from './config/usageProxyRules'

export default defineNuxtConfig({
  compatibilityDate: '2026-05-01',
  devtools: { enabled: true },

  ssr: true,

  // 브라우저 탭 제목·파비콘 (2026-10-11 Symphony 브랜드). 파비콘은 BrandMark와 같은 패스의 SVG(public/favicon.svg).
  app: {
    head: {
      title: 'Symphony',
      link: [{ rel: 'icon', type: 'image/svg+xml', href: '/favicon.svg' }],
    },
  },

  devServer: {
    port: 3001,
    // 모든 인터페이스 바인딩 → 같은 LAN의 다른 머신에서 http://<this-host-ip>:3001로 접근 가능.
    // localhost only 원하면 '127.0.0.1' 또는 이 줄 제거.
    host: '0.0.0.0',
  },

  modules: ['@pinia/nuxt', 'nuxt-quasar-ui'],

  quasar: {
    plugins: ['Dialog', 'Notify', 'Loading'],
    // 성공 색: Quasar 기본 #21BA45는 흰 글자와 2.57:1이라 칩·버튼·알림 글자가 읽히지 않는다 → green-9(5.13:1).
    // warning(#F2C037)은 알림창이 검은 글자로 쓰므로 그대로 두고, 흰 글자·흰 바탕 글자로 쓰던 곳을 각 위치에서 고친다(2026-11-11 검토).
    config: {
      brand: { positive: '#2E7D32' },
    },
    extras: {
      fontIcons: ['material-icons'],
    },
  },

  runtimeConfig: {
    // 서버 전용 — 앱 로그 SSE 서버 라우트(server/routes/stream/…)가 API를 부르는 주소. 런타임 env NUXT_API_PROXY_TARGET가 덮는다
    // (routeRules 프록시 타깃은 빌드 때 박히지만 이 값은 기동 때 읽는다).
    apiProxyTarget: process.env.NUXT_API_PROXY_TARGET || 'http://localhost:8090',
    public: {
      apiBaseUrl: process.env.NUXT_PUBLIC_API_BASE_URL || '/api',
      authIssuer: process.env.NUXT_PUBLIC_AUTH_ISSUER || 'http://localhost:9000',
      clientId: process.env.NUXT_PUBLIC_CLIENT_ID || 'netis-maker-spa',
      redirectUri:
        process.env.NUXT_PUBLIC_REDIRECT_URI || 'http://localhost:3001/oauth/callback',
      pollIntervalMs: 5000,
      // 작업 종료 노트를 obsidian:// 링크로 여는 볼트 이름 (NUXT_PUBLIC_OBSIDIAN_VAULT). 비면 링크 없이 경로만 보인다.
      obsidianVault: '',
    },
  },

  nitro: {
    devProxy: {
      // 백엔드 사용자 API. nitro가 prefix를 strip 후 target에 append하므로
      // target에 '/api'까지 포함해야 최종 경로가 'http://localhost:8090/api/...'로 도달
      '/api': {
        target: (process.env.NUXT_API_PROXY_TARGET || 'http://localhost:8090') + '/api',
        changeOrigin: true,
      },
      // netis-auth OAuth2 엔드포인트 (브라우저 CORS 우회용)
      // 1) Origin을 same-origin으로 rewrite (netis-auth CorsFilter가 외부 Origin 거부)
      // 2) prefix는 '/oauth2', target에도 '/oauth2' 포함 → nitro가 prefix strip 후
      //    target에 다시 append되어 최종 http://localhost:9000/oauth2/token 도달
      '/oauth2': {
        target: (process.env.NUXT_AUTH_PROXY_TARGET || 'http://localhost:9000') + '/oauth2',
        changeOrigin: true,
        headers: {
          origin: process.env.NUXT_AUTH_PROXY_TARGET || 'http://localhost:9000',
          referer: process.env.NUXT_AUTH_PROXY_TARGET || 'http://localhost:9000',
        },
      },
    },
    // 프로덕션(node .output/server)에서는 devProxy가 적용되지 않으므로 routeRules로 프록시한다.
    // dev에선 devProxy가 먼저 가로채고, prod에선 이 규칙이 사용된다. 타깃은 항상 같은 호스트의
    // origin 서비스(localhost). 공개 Origin은 백엔드/auth CORS 허용목록에 이미 포함되어 재작성 불필요.
    routeRules: {
      // 사용량 리포트 세 경로(빌드 때 NUXT_USAGE_PROXY_TARGET이 있을 때만) — 더 구체적인 규칙이라 아래 /api/**보다 우선
      ...usageProxyRules(process.env.NUXT_USAGE_PROXY_TARGET),
      '/api/**': {
        proxy: (process.env.NUXT_API_PROXY_TARGET || 'http://localhost:8090') + '/api/**',
      },
      '/oauth2/**': {
        proxy: (process.env.NUXT_AUTH_PROXY_TARGET || 'http://localhost:9000') + '/oauth2/**',
      },
    },
  },

  typescript: {
    strict: true,
  },

  css: ['~/assets/css/main.css'],
})
