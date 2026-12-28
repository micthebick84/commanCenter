'use strict'
const assert = require('node:assert/strict')
const { test } = require('node:test')
const { newLine, addEdit, until } = require('../lib/lines')
const LIMITS = require('../lib/limits')

const SIGNAL = 100_000
const line = (...edits) => {
  const main = newLine('X', { root: '/r', branch: 'main', repo: 'R' })
  for (const [rel, at, session = 'S1'] of edits) addEdit(main, { rel, at, session })
  return main
}
/** `dirty`만 아직 커밋 안 됐다고 git이 답했다. */
const look = (lines, dirty, commits = []) => ({
  at: SIGNAL + 5000, dirtyAt: SIGNAL + 5000, dirty: new Set(dirty), edits: [],
  checked: new Set(lines.flatMap((l) => Object.keys(l.files))), commits: new Map([['main', commits]]),
})
const commit = (at) => ({ sha: 'a'.repeat(40), at, title: 'x' })

/** 신호 때의 줄 값과, 그때 커밋 안 돼 있던 파일. */
function atSignal(main, dirty, commits) {
  const [[then], seen] = until(SIGNAL, [main], look([main], dirty, commits))
  const left = Object.entries(then.files).filter(([rel]) => seen.dirty.has(rel))
  return { editedAt: then.editedAt, session: then.session, left: Object.fromEntries(left), commits: seen.commits.get('main').length }
}

test('신호 뒤의 수정을 빼면 덮이기 전 시각과 세션이 돌아온다', () => {
  const main = line(['a.js', SIGNAL - 5000, 'S0'], ['a.js', SIGNAL + 10], ['b.js', SIGNAL + 20], ['c.js', SIGNAL - 10])
  assert.deepEqual([main.editedAt, main.session], [SIGNAL + 20, 'S1'])
  assert.deepEqual(atSignal(main, ['a.js', 'b.js', 'c.js']), {
    editedAt: SIGNAL - 10, session: 'S1', left: { 'a.js': SIGNAL - 5000, 'c.js': SIGNAL - 10 }, commits: 0,
  })
})

test('신호 뒤에 처음 고친 줄이면 고친 때가 없고, 커밋만 있던 줄의 세션은 남는다', () => {
  assert.deepEqual(atSignal(line(['a.js', SIGNAL + 10]), ['a.js']), { editedAt: undefined, session: undefined, left: {}, commits: 0 })
  const committed = Object.assign(line(), { session: 'S0' })
  addEdit(committed, { rel: 'a.js', at: SIGNAL + 10, session: 'S1' })
  assert.equal(atSignal(committed, ['a.js'], [commit(SIGNAL - 50_000)]).session, 'S0')
})

test('신호 때 커밋돼 있었는가', () => {
  const again = [['a.js', SIGNAL - 5000], ['a.js', SIGNAL + 10]]
  assert.deepEqual(atSignal(line(...again), ['a.js'], [commit(SIGNAL - 3000)]).left, {}, '커밋한 뒤 신호 뒤에 다시 고쳤다')
  assert.deepEqual(atSignal(line(...again), ['a.js'], [commit(SIGNAL - 9000)]).left, { 'a.js': SIGNAL - 5000 }, '고치기 전의 커밋뿐이다')

  const once = line(['a.js', SIGNAL - 5000])
  assert.deepEqual(atSignal(once, [], [commit(SIGNAL - 3000)]).left, {})
  assert.deepEqual(atSignal(once, [], [commit(SIGNAL + 3000)]), {
    editedAt: SIGNAL - 5000, session: 'S1', left: { 'a.js': SIGNAL - 5000 }, commits: 0,
  }, '신호 뒤에 커밋했다')
  assert.deepEqual(atSignal(once, ['a.js'], [commit(SIGNAL + 3000), commit(SIGNAL - 3000)]).left, { 'a.js': SIGNAL - 5000 },
    '다른 파일만 커밋했다')
})

test('신호 바로 뒤에 도구가 고친 파일을 신호 전에 셸로 고친 것으로 보지 않는다', () => {
  const main = line(['a.js', SIGNAL + 10]) // 파일은 훅이 시작하기 조금 전에 바뀐다
  const [, seen] = until(SIGNAL, [main], { ...look([main], ['a.js']), edits: [['a.js', SIGNAL - 5]] })
  assert.deepEqual(seen.edits, [])
})

test('덮인 값은 훅 하나가 도는 동안만 남긴다', () => {
  const main = line(['a.js', SIGNAL], ['a.js', SIGNAL + 1000], ['b.js', SIGNAL + 1000 + LIMITS.hookMs])
  assert.deepEqual(main.recent.map((edit) => edit.until), [SIGNAL + 1000 + LIMITS.hookMs, SIGNAL + 1000 + LIMITS.hookMs])
})
