'use strict'
const { test } = require('node:test')
const assert = require('node:assert/strict')
const { clean } = require('../lib/mask')
const contract = require('../contract/secret-mask.json')

test('계약 파일대로 가리고 정리하고 자른다', () => {
  assert.ok(contract.length > 40)
  for (const c of contract) assert.equal(clean(c.text, c.max), c.expected, c.name)
})

test('가린 글을 다시 가려도 그대로다', () => {
  for (const c of contract) {
    const once = clean(c.text, c.max)
    assert.equal(clean(once, c.max), once, c.name)
  }
})

test('글이 아니면 null', () => {
  for (const value of [null, undefined, 5, {}]) assert.equal(clean(value, 200), null)
})

test('긴 글에도 되짚기가 폭발하지 않는다', () => {
  const units = ['password=', 'pwd="', 'token   ', 'secret:::::', '://a:', '://@@', 'swr_', 'sk-ant-', '암호 =\u3000', "api_key'", 'pwd=***']
  for (const unit of units) {
    const started = Date.now()
    clean(unit.repeat(Math.floor(65536 / unit.length)), 300)
    clean(unit + ' '.repeat(65536), 300)
    assert.ok(Date.now() - started < 5000, unit)
  }
})
