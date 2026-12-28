'use strict'
const assert = require('node:assert/strict')
const fs = require('node:fs')
const path = require('node:path')
const { test } = require('node:test')
const { tempDir, remove } = require('./helpers/tempRepo')
const { titleOf, progressOf } = require('../lib/plans')

function folder(t) {
  const root = tempDir()
  t.after(() => remove(root))
  const write = (rel, text) => {
    const file = path.join(root, rel)
    fs.mkdirSync(path.dirname(file), { recursive: true })
    fs.writeFileSync(file, text)
    return file
  }
  return { root, write }
}

test('문서 제목은 첫 # 줄에서 끝의 종류 이름을 뗀 것', (t) => {
  const { root, write } = folder(t)
  const cases = [
    ['# 로그인 개선 Implementation Plan\n\n본문', '로그인 개선'],
    ['머리말\n\n# 로그인 개선 — 설계\n# 다음', '로그인 개선'],
    ['# 로그인 개선 (설계)\n', '로그인 개선'],
    ['# 로그인 개선: 구현 계획\r\n본문', '로그인 개선'],
    ['# 로그인 재설계\n', '로그인 재설계'],
    ['# 설계 문서 정리\n', '설계 문서 정리'],
    ['## 작은 제목뿐\n', null],
    ['# 설계\n', null],
    ['', null],
    ['# password=FAKEsecret 옮기기\n', 'password=*** 옮기기'],
    [`# ${'가'.repeat(300)}\n`, '가'.repeat(200)],
  ]
  for (const [text, title] of cases) assert.equal(titleOf(write('a.md', text)), title, text.slice(0, 40))
  assert.equal(titleOf(path.join(root, 'none.md')), null)
})

test('아주 긴 줄에 붙들리지 않는다', (t) => {
  const { root, write } = folder(t)
  const long = ' '.repeat(120_000)
  const started = performance.now()
  assert.equal(titleOf(write('a.md', `# 로그인${long}설계 b\n`)), '로그인')
  write('.superpowers/sdd/p/progress.md', `# plan: a${long}b\nTask 1: complete\n`)
  assert.equal(progressOf(root, 0), null)
  assert.ok(performance.now() - started < 1000)
})

const PLAN = '# 계획\n### Task 1: 가\n### Task 2: 나\n### Task 3: 다\n본문의 ### Task 9\n'
const ledger = (body, plan = 'docs/superpowers/plans/p.md') => `# SDD ledger — plan: ${plan}\n\n${body}`

test('진행 수는 진행 기록과 계획 문서에서', async (t) => {
  const { root, write } = folder(t)
  assert.equal(progressOf(root, 0), null, '진행 기록이 없다')
  write('docs/superpowers/plans/p.md', PLAN)
  const file = write('.superpowers/sdd/p/progress.md',
    ledger('Task 1: complete (commits a..b)\nTask 1: complete (다시)\n- Task 3: complete\nTask 2: in progress\n앞에 글이 있는 Task 2: complete\n'))
  const at = new Date(1_700_000_000_500)
  fs.utimesSync(file, at, at)
  assert.deepEqual(progressOf(root, 0), { done: 2, total: 3, at: 1_700_000_000_500 })
  assert.deepEqual(progressOf(root, 1_700_000_000_500), progressOf(root, 0))
  assert.equal(progressOf(root, 1_700_000_000_501), null, '그 뒤에 바뀌지 않은 기록은 지난 일의 것이다')

  await t.test('가장 최근 기록을 쓴다', () => {
    write('docs/superpowers/plans/q.md', '### Task 1\n')
    const newer = write('.superpowers/sdd/q/progress.md', ledger('', 'docs/superpowers/plans/q.md'))
    const later = new Date(at.getTime() + 5000)
    fs.utimesSync(newer, later, later)
    assert.deepEqual(progressOf(root, 0), { done: 0, total: 1, at: later.getTime() })
    fs.rmSync(path.dirname(newer), { recursive: true })
  })
  await t.test('계획 문서를 못 찾거나 작업이 없으면 없음', () => {
    write('docs/superpowers/plans/p.md', '# 계획\n')
    assert.equal(progressOf(root, 0), null)
    fs.rmSync(path.join(root, 'docs'), { recursive: true })
    assert.equal(progressOf(root, 0), null)
    fs.writeFileSync(file, 'Task 1: complete\n')
    assert.equal(progressOf(root, 0), null)
  })
})

test('끝난 수는 전체를 넘지 않는다', (t) => {
  const { root, write } = folder(t)
  write('plan.md', '### Task 1\n')
  write('.superpowers/sdd/p/progress.md', ledger('Task 1: complete\nTask 2: complete\n', '`plan.md`'))
  const { done, total } = progressOf(root, 0)
  assert.deepEqual({ done, total }, { done: 1, total: 1 })
})
