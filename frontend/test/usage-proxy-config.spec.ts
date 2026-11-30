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

  it('claude_panel_path_is_not_routed', () => {
    const rules = usageProxyRules('http://localhost:8095')
    expect(Object.keys(rules)).not.toContain('/api/usage/claude')
    expect(Object.keys(rules).some((k) => k.includes('**'))).toBe(false)
  })
})
