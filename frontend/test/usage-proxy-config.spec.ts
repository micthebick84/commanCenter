import { describe, expect, it } from 'vitest'
import { usageProxyRules } from '../config/usageProxyRules'

describe('usageProxyRules', () => {
  it('no_target_adds_nothing', () => {
    expect(usageProxyRules(undefined)).toEqual({})
    expect(usageProxyRules('')).toEqual({})
    expect(usageProxyRules('   ')).toEqual({})
  })

  it('target_adds_exactly_three_paths', () => {
    expect(usageProxyRules('http://localhost:8095')).toEqual({
      '/api/usage/summary': { proxy: 'http://localhost:8095/api/usage/summary' },
      '/api/usage/summary.csv': { proxy: 'http://localhost:8095/api/usage/summary.csv' },
      '/api/usage/subscription-fees': {
        proxy: 'http://localhost:8095/api/usage/subscription-fees',
      },
    })
  })

  it('trailing_slash_and_whitespace_in_target_are_normalized', () => {
    const rules = usageProxyRules(' http://localhost:8095/ ')
    expect(rules['/api/usage/summary']).toEqual({
      proxy: 'http://localhost:8095/api/usage/summary',
    })
  })

  it('blank_variants_never_throw', () => {
    for (const blank of [undefined, '', ' ', '\t', '\n', ' \t\r\n ']) {
      expect(() => usageProxyRules(blank)).not.toThrow()
      expect(usageProxyRules(blank)).toEqual({})
    }
  })

  it('invalid_target_throws_naming_the_variable', () => {
    for (const bad of ['localhost:8095', 'ftp://x', 'http://', 'https://', 'not a url', '/api']) {
      expect(() => usageProxyRules(bad), bad).toThrowError(/NUXT_USAGE_PROXY_TARGET/)
    }
  })

  it('https_target_is_accepted', () => {
    expect(usageProxyRules('https://usage.example.test')['/api/usage/summary']).toEqual({
      proxy: 'https://usage.example.test/api/usage/summary',
    })
  })

  it('multiple_trailing_slashes_are_removed', () => {
    expect(usageProxyRules('http://localhost:8095///')).toEqual({
      '/api/usage/summary': { proxy: 'http://localhost:8095/api/usage/summary' },
      '/api/usage/summary.csv': { proxy: 'http://localhost:8095/api/usage/summary.csv' },
      '/api/usage/subscription-fees': {
        proxy: 'http://localhost:8095/api/usage/subscription-fees',
      },
    })
  })

  it('path_prefix_is_kept_and_its_trailing_slashes_removed', () => {
    expect(usageProxyRules('http://h:1/p//')).toEqual({
      '/api/usage/summary': { proxy: 'http://h:1/p/api/usage/summary' },
      '/api/usage/summary.csv': { proxy: 'http://h:1/p/api/usage/summary.csv' },
      '/api/usage/subscription-fees': { proxy: 'http://h:1/p/api/usage/subscription-fees' },
    })
  })

  it('claude_panel_path_is_not_routed', () => {
    const rules = usageProxyRules('http://localhost:8095')
    expect(Object.keys(rules)).not.toContain('/api/usage/claude')
    expect(Object.keys(rules).some((k) => k.includes('**'))).toBe(false)
  })
})
