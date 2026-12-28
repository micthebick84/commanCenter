'use strict'
const { test } = require('node:test')
const { execFileSync } = require('node:child_process')
const assert = require('node:assert/strict')
const fs = require('node:fs')
const path = require('node:path')
const { isolate, tempRepo, emptyRepo, tempDir, remove } = require('./helpers/tempRepo')
const { ownCommits, visitedBranches } = require('../lib/commits')
const { repoOf, dirtyOf } = require('../lib/repo')

process.on('exit', isolate())

/** 저장소 하나를 만들어 시험하고 지운다. */
function repoTest(name, body) {
  test(name, async () => {
    const repo = tempRepo()
    try {
      await body(repo)
    } finally {
      repo.cleanup()
    }
  })
}

const own = (repo, since, extra = {}) =>
  ownCommits({ root: repo.root, branch: 'main', sessionStartedAt: since, ...extra })
const shas = (result) => result.counted.map((c) => c.sha)
const NONE = { counted: [], own: null }

repoTest('새 커밋을 센다', async (repo) => {
  const since = repo.now()
  const at = repo.now() + 10000 // write 다음의 add, 그 다음의 commit
  const a = repo.commit('a')
  const result = await own(repo, since)
  assert.equal(result.own.sha, a)
  assert.equal(result.own.title, 'a')
  assert.ok(result.own.at >= at && result.own.at % 1000 === 0, String(result.own.at))
  assert.deepEqual(result.counted, [result.own])
})

repoTest('첫 커밋(initial)도 센다', async () => {
  const repo = emptyRepo()
  try {
    const since = repo.now()
    const a = repo.commit('first')
    assert.deepEqual(shas(await own(repo, since)), [a])
  } finally {
    repo.cleanup()
  }
})

repoTest('amend·revert·cherry-pick을 센다', async (repo) => {
  repo.git('checkout', '-q', '-b', 'side')
  const side = repo.commit('side')
  repo.git('checkout', '-q', 'main')
  const since = repo.now()
  const original = repo.commit('a')
  repo.write('a.js', 'amended\n')
  repo.git('commit', '-q', '-a', '--amend', '-m', 'a2')
  const amended = repo.head()
  // 닿는 것을 하나 찾으면 더 오래된 것(고치기 전 커밋)은 확인하지 않고 남긴다
  assert.deepEqual(shas(await own(repo, since)), [amended, original])
  repo.git('revert', '--no-edit', 'HEAD')
  const reverted = repo.head()
  repo.git('cherry-pick', side)
  const picked = repo.head()
  assert.deepEqual(shas(await own(repo, since)), [picked, reverted, amended, original])
  // 고친 커밋까지 버리면 고치기 전 것도 닿지 않아 함께 빠진다
  repo.git('reset', '-q', '--hard', 'main~3')
  assert.deepEqual(await own(repo, since), NONE)
})

for (const [name, finish] of [
  ['cherry-pick --continue', (repo) => repo.git('cherry-pick', '--continue')],
  ['commit', (repo) => repo.git('commit', '-q', '-m', 'resolved')],
]) {
  repoTest(`충돌을 풀고 ${name}로 이은 cherry-pick을 센다`, async (repo) => {
    repo.git('checkout', '-q', '-b', 'side')
    repo.write('base.js', 'side\n')
    repo.git('commit', '-q', '-a', '-m', 'side change')
    const side = repo.head()
    repo.git('checkout', '-q', 'main')
    repo.write('base.js', 'main\n')
    repo.git('commit', '-q', '-a', '-m', 'main change')
    const since = repo.now()
    repo.fail('cherry-pick', side)
    repo.write('base.js', 'resolved\n')
    repo.git('add', '-A')
    finish(repo)
    assert.deepEqual(shas(await own(repo, since)), [repo.head()])
  })
}

repoTest('보통 병합과 fast-forward pull은 세지 않는다', async (repo) => {
  const since = repo.now()
  repo.git('checkout', '-q', '-b', 'side')
  repo.commit('s1')
  repo.git('checkout', '-q', 'main')
  repo.git('merge', '-q', '--no-ff', '--no-edit', 'side')
  assert.deepEqual(await own(repo, since), NONE)
  repo.git('checkout', '-q', '-b', 'other')
  repo.commit('o1')
  repo.git('checkout', '-q', 'main')
  repo.git('pull', '-q', '.', 'other')
  assert.deepEqual(await own(repo, since), NONE)
})

repoTest('충돌을 풀고 이은 보통 병합은 세지 않는다', async (repo) => {
  const since = repo.now()
  repo.git('checkout', '-q', '-b', 'side')
  repo.write('base.js', 'side\n')
  repo.git('commit', '-q', '-a', '-m', 'side')
  repo.git('checkout', '-q', 'main')
  repo.write('base.js', 'main\n')
  repo.git('commit', '-q', '-a', '-m', 'main change')
  const main = repo.head()
  repo.fail('merge', 'side')
  repo.write('base.js', 'resolved\n')
  repo.git('add', '-A')
  repo.git('commit', '-q', '--no-edit')
  assert.deepEqual(shas(await own(repo, since)), [main])
})

/** 하위 에이전트처럼 임시 브랜치에서 커밋하고 main으로 돌아온다. */
function agentBranch(repo, name, ...commits) {
  repo.git('checkout', '-q', '-b', name, 'main')
  for (const [message, ...files] of commits) repo.commit(message, ...files)
  repo.git('checkout', '-q', 'main')
}

for (const [name, args] of [['빨리 감기', []], ['--no-ff', ['--no-ff', '--no-edit']], ['refs/heads/', ['--no-ff', '--no-edit']]]) {
  repoTest(`임시 브랜치를 ${name}로 병합한 것을 센다`, async (repo) => {
    const since = repo.now()
    agentBranch(repo, 'worktree-agent-ab12', ['agent work'])
    repo.git('merge', '-q', ...args, name === 'refs/heads/' ? 'refs/heads/worktree-agent-ab12' : 'worktree-agent-ab12')
    const result = await own(repo, since)
    assert.deepEqual(shas(result), [repo.head()])
    assert.equal(result.own.title, 'agent work')
  })
}

for (const branch of ['main', 'dev']) {
  repoTest(`임시 브랜치의 충돌을 풀고 이은 병합을 센다(${branch})`, async (repo) => {
    if (branch !== 'main') repo.git('checkout', '-q', '-b', branch)
    const since = repo.now()
    repo.git('checkout', '-q', '-b', 'worktree-agent-e1')
    repo.write('base.js', 'agent\n')
    repo.git('commit', '-q', '-a', '-m', 'agent change')
    repo.git('checkout', '-q', branch)
    repo.write('base.js', 'mine\n')
    repo.git('commit', '-q', '-a', '-m', 'mine')
    const mine = repo.head()
    repo.fail('merge', 'worktree-agent-e1')
    repo.write('base.js', 'resolved\n')
    repo.git('add', '-A')
    repo.git('commit', '-q', '--no-edit')
    const result = await own(repo, since, { branch })
    assert.deepEqual(shas(result), [repo.head(), mine])
    assert.equal(result.own.title, 'agent change')
  })
}

repoTest('임시 브랜치 둘을 한꺼번에 병합한 것을 센다', async (repo) => {
  const since = repo.now()
  agentBranch(repo, 'worktree-agent-f1', ['one'])
  agentBranch(repo, 'worktree-wf_dc376c6e-a20-1', ['two'])
  const mine = repo.commit('mine')
  repo.git('merge', '-q', '--no-edit', 'worktree-agent-f1', 'worktree-wf_dc376c6e-a20-1')
  assert.deepEqual(shas(await own(repo, since)), [repo.head(), mine])
})

repoTest('들어온 것이 문서뿐인 임시 브랜치 병합은 건너뛴다', async (repo) => {
  const since = repo.now()
  agentBranch(repo, 'worktree-agent-ab12', ['doc', 'docs/a.txt'], ['note', 'NOTE.md'])
  repo.git('merge', '-q', 'worktree-agent-ab12')
  assert.deepEqual(await own(repo, since), NONE)
  agentBranch(repo, 'worktree-agent-cd34', ['doc2', 'docs/b.txt'])
  repo.git('merge', '-q', '--no-ff', '--no-edit', 'worktree-agent-cd34')
  assert.deepEqual(await own(repo, since), NONE)
})

repoTest('빨리 감기로 들어온 마지막 커밋이 문서여도 센다', async (repo) => {
  const since = repo.now()
  agentBranch(repo, 'worktree-agent-ab12', ['code', 'a.js'], ['doc', 'docs/a.txt'])
  repo.git('merge', '-q', 'worktree-agent-ab12')
  assert.deepEqual(shas(await own(repo, since)), [repo.head()])
})

repoTest('보통 브랜치가 섞이거나 사람의 worktree- 브랜치면 세지 않는다', async (repo) => {
  const since = repo.now()
  agentBranch(repo, 'worktree-agent-f1', ['one'])
  agentBranch(repo, 'feature', ['two'])
  repo.commit('mine', 'docs/x.txt')
  repo.git('merge', '-q', '--no-edit', 'worktree-agent-f1', 'feature')
  assert.deepEqual(await own(repo, since), NONE)
  agentBranch(repo, 'worktree-feat-x', ['three'])
  repo.git('merge', '-q', '--no-ff', '--no-edit', 'worktree-feat-x')
  assert.deepEqual(await own(repo, since), NONE)
})

repoTest('임시 브랜치 병합도 앞서 남긴 파일을 담았는지 본다', async (repo) => {
  repo.write('left.js')
  const checked = repo.now()
  agentBranch(repo, 'worktree-agent-ab12', ['agent', 'left.js'])
  repo.git('merge', '-q', 'worktree-agent-ab12')
  const result = await own(repo, repo.now() + 100000, { hadDirtyFiles: ['left.js'], dirtyCheckedAt: checked })
  assert.deepEqual(shas(result), [repo.head()])
})

repoTest('문서만 든 커밋은 건너뛴다', async (repo) => {
  const since = repo.now()
  const code = repo.commit('code')
  repo.commit('doc', 'docs/a.txt', 'README.md')
  assert.deepEqual(shas(await own(repo, since)), [code])
})

repoTest('세션 전 커밋은 세지 않는다. 같은 초는 센다', async (repo) => {
  const a = repo.commit('a')
  const at = (await own(repo, 0)).own.at
  assert.deepEqual(await own(repo, at + 1000), NONE)
  assert.equal((await own(repo, at + 999)).own.sha, a)
})

repoTest('앞 확인 때 남긴 파일을 담은 커밋은 세션 전이어도 센다', async (repo) => {
  repo.commit('old', 'left.js') // 같은 파일을 담았지만 앞 확인보다 오래됐다
  const checked = repo.now()
  repo.commit('unrelated', 'other.js')
  const left = repo.commit('left', 'left.js')
  repo.commit('after', 'third.js')
  const since = repo.now() + 100000
  const result = await own(repo, since, { hadDirtyFiles: ['left.js'], dirtyCheckedAt: checked })
  assert.deepEqual(shas(result), [left])
  assert.deepEqual(await own(repo, since, { hadDirtyFiles: [], dirtyCheckedAt: checked }), NONE)
  assert.deepEqual(await own(repo, since), NONE)
  const same = await own(repo, since, { hadDirtyFiles: ['left.js'], dirtyCheckedAt: result.own.at + 999 })
  assert.deepEqual(shas(same), [left])
})

repoTest('한 번 센 커밋은 세션이 바뀌어도 센다', async (repo) => {
  const since = repo.now()
  const a = repo.commit('a')
  const first = await own(repo, since)
  const later = await own(repo, repo.now() + 100000, { prev: first.counted })
  assert.deepEqual(later, first)
  assert.equal(later.own.sha, a)
})

repoTest('새 브랜치만 만들면 센 것이 없다', async (repo) => {
  const since = repo.now()
  repo.git('checkout', '-q', '-b', 'feat')
  assert.deepEqual(await own(repo, since, { branch: 'feat' }), NONE)
})

repoTest('reset으로 버리면 앞의 것으로 돌아간다', async (repo) => {
  const since = repo.now()
  const a = repo.commit('a')
  const b = repo.commit('b')
  const first = await own(repo, since)
  assert.equal(first.own.sha, b)
  repo.git('reset', '-q', '--hard', 'HEAD~1')
  assert.deepEqual(shas(await own(repo, since, { prev: first.counted })), [a])
  repo.git('reset', '-q', '--hard', 'HEAD~1')
  assert.deepEqual(await own(repo, since, { prev: first.counted }), NONE)
})

repoTest('닿는지 알 수 없는 커밋은 그대로 둔다', async (repo) => {
  const prev = [{ sha: 'f'.repeat(40), at: 1000, title: '알 수 없음' }]
  const result = await own(repo, repo.now(), { prev })
  assert.deepEqual(result, { counted: prev, own: prev[0] })
})

repoTest('센 것은 최근 50개', async (repo) => {
  const since = repo.now()
  for (let i = 0; i < 52; i++) repo.commit(`c${i}`, 'a.js')
  const result = await own(repo, since)
  assert.equal(result.counted.length, 50)
  assert.equal(result.own.title, 'c51')
  assert.equal(result.counted[49].title, 'c2')
})

/** origin에서 main을 받은 저장소와, origin에 남의 커밋을 올리는 함수. */
function withOrigin(repo) {
  const base = tempDir()
  const origin = path.join(base, 'origin.git')
  repo.git('init', '-q', '--bare', '-b', 'main', origin)
  repo.git('remote', 'add', 'origin', origin)
  repo.git('push', '-q', 'origin', 'main')
  repo.git('clone', '-q', origin, path.join(base, 'other'))
  const other = repo.at(path.join(base, 'other'))
  let count = 0
  const upstream = () => {
    other.commit(`upstream ${++count}`)
    other.git('push', '-q', 'origin', 'main')
  }
  return { upstream, done: () => remove(base) }
}

for (const [name, rebase] of [
  ['git rebase', (repo) => { repo.git('fetch', '-q'); repo.git('rebase', '-q', 'origin/main') }],
  ['pull --rebase origin main', (repo) => repo.git('pull', '-q', '--rebase', 'origin', 'main')],
  ['pull.rebase=true의 pull', (repo) => {
    repo.git('config', 'pull.rebase', 'true')
    repo.git('branch', '-q', '-u', 'origin/main')
    repo.git('pull', '-q')
  }],
]) {
  repoTest(`${name}: 번호는 새것, 시각은 원래 것`, async (repo) => {
    const { upstream, done } = withOrigin(repo)
    try {
      const since = repo.now()
      repo.git('checkout', '-q', '-b', 'feat')
      const a = repo.commit('mine')
      const first = await own(repo, since, { branch: 'feat' })
      upstream()
      rebase(repo)
      const b = repo.head()
      assert.notEqual(a, b)
      const expected = { sha: b, at: first.own.at, title: 'mine' }
      // 앞 결과가 있을 때와 처음 셀 때
      assert.deepEqual(await own(repo, since, { branch: 'feat', prev: first.counted }), { counted: [expected], own: expected })
      assert.deepEqual((await own(repo, since, { branch: 'feat' })).own, expected)

      upstream()
      rebase(repo)
      const again = { sha: repo.head(), at: first.own.at, title: 'mine' }
      assert.deepEqual((await own(repo, since, { branch: 'feat', prev: [expected] })).own, again)
      assert.deepEqual((await own(repo, since, { branch: 'feat' })).own, again)

      // rebase만 있고 센 것이 없으면 rebase 줄은 보지 않는다
      assert.deepEqual(await own(repo, repo.now(), { branch: 'feat' }), NONE)

      repo.git('reset', '-q', '--hard', 'origin/main')
      assert.deepEqual(await own(repo, since, { branch: 'feat', prev: first.counted }), NONE)
    } finally {
      done()
    }
  })
}

repoTest('reset으로 버린 뒤 rebase하면 세지 않는다', async (repo) => {
  repo.git('checkout', '-q', '-b', 'feat')
  const since = repo.now()
  repo.commit('dropped')
  const first = await own(repo, since, { branch: 'feat' })
  repo.git('reset', '-q', '--hard', 'HEAD~1')
  repo.commit('keep', 'docs/keep.txt') // 옮길 것이 있어야 rebase 줄이 남는다
  repo.git('checkout', '-q', 'main')
  repo.commit('upstream')
  repo.git('checkout', '-q', 'feat')
  repo.git('rebase', '-q', 'main')
  assert.deepEqual(await own(repo, since, { branch: 'feat', prev: first.counted }), NONE)
  assert.deepEqual(await own(repo, since, { branch: 'feat' }), NONE)
})

repoTest('둘 가운데 뒤의 것만 버리고 rebase하면 앞 것의 시각', async (repo) => {
  repo.git('checkout', '-q', '-b', 'feat')
  const since = repo.now()
  repo.commit('first')
  const one = await own(repo, since, { branch: 'feat' })
  repo.commit('second')
  const two = await own(repo, since, { branch: 'feat', prev: one.counted })
  repo.git('reset', '-q', '--hard', 'HEAD~1')
  repo.git('checkout', '-q', 'main')
  repo.commit('upstream')
  repo.git('checkout', '-q', 'feat')
  repo.git('rebase', '-q', 'main')
  const result = await own(repo, since, { branch: 'feat', prev: two.counted })
  assert.deepEqual(result.own, { sha: repo.head(), at: one.own.at, title: 'first' })
  assert.deepEqual(result.counted, [result.own])
})

repoTest('브랜치를 지우면 앞의 것 그대로', async (repo) => {
  const since = repo.now()
  repo.git('checkout', '-q', '-b', 'feat')
  repo.commit('a')
  const first = await own(repo, since, { branch: 'feat' })
  repo.git('checkout', '-q', 'main')
  repo.git('branch', '-q', '-D', 'feat')
  assert.deepEqual(await own(repo, since, { branch: 'feat', prev: first.counted }), first)
  assert.deepEqual(await own(repo, since, { branch: 'feat' }), NONE)
  repo.git('checkout', '-q', '-b', 'feat/sub') // 이름이 앞부분만 같은 브랜치는 다른 것
  assert.deepEqual(await own(repo, since, { branch: 'feat', prev: first.counted }), first)
})

repoTest('체크아웃돼 있지 않은 브랜치에도 답한다', async (repo) => {
  const since = repo.now()
  repo.git('checkout', '-q', '-b', 'feat')
  const a = repo.commit('a')
  repo.git('checkout', '-q', 'main')
  assert.equal((await own(repo, since, { branch: 'feat' })).own.sha, a)
})

repoTest('모르는 reflog 줄은 무시한다', async (repo) => {
  repo.git('checkout', '-q', '-b', 'side')
  const side = repo.commit('side')
  repo.git('checkout', '-q', 'main')
  const since = repo.now()
  repo.git('update-ref', '-m', 'sparkle (finish): 모르는 줄', 'refs/heads/main', side)
  assert.deepEqual(await own(repo, since), NONE)
  repo.git('update-ref', '-m', 'commitment 모르는 줄', 'refs/heads/main', `${side}~1`)
  assert.deepEqual(await own(repo, since), NONE)
})

repoTest('커밋을 읽을 수 없으면 null', async (repo) => {
  assert.equal(await own(repo, 0, { branch: null }), null)
  const dir = tempDir()
  try {
    assert.equal(await ownCommits({ root: dir, branch: 'main', sessionStartedAt: 0 }), null)
    assert.deepEqual(await visitedBranches(dir, 0, 'main'), [])
    assert.equal(await repoOf(dir), null)
  } finally {
    remove(dir)
  }
})

test('커밋 없는 레포와 detached HEAD는 던지지 않는다', async () => {
  const empty = emptyRepo()
  const repo = tempRepo()
  try {
    assert.deepEqual(await own(empty, 0), NONE)
    assert.deepEqual(await visitedBranches(empty.root, 0, 'main'), [])
    repo.git('checkout', '-q', '--detach')
    const { branch } = await repoOf(repo.root)
    assert.equal(branch, null)
    assert.equal(await own(repo, 0, { branch }), null)
    assert.deepEqual(await visitedBranches(repo.root, 0, branch), ['main']) // 떼어 낸 HEAD라 main도 거쳐 간 것이다
  } finally {
    empty.cleanup()
    repo.cleanup()
  }
})

repoTest('한 턴 안에 만들어 커밋하고 돌아온 브랜치', async (repo) => {
  const since = repo.now()
  repo.git('checkout', '-q', '-b', 'feat')
  const a = repo.commit('a')
  repo.git('switch', '-q', 'main')
  const visited = await visitedBranches(repo.root, since, 'main')
  assert.deepEqual(visited, ['feat'])
  assert.equal((await own(repo, since, { branch: visited[0] })).own.sha, a)
})

repoTest('거쳐 간 브랜치에서 앞선 이동·번호·지운 브랜치·지금 브랜치는 뺀다', async (repo) => {
  repo.git('checkout', '-q', '-b', 'early')
  repo.git('checkout', '-q', 'main')
  const since = repo.now()
  repo.git('checkout', '-q', repo.head()) // 커밋 번호로 이동
  repo.git('checkout', '-q', 'main')
  repo.git('checkout', '-q', '-b', 'deleted')
  repo.git('checkout', '-q', 'main')
  repo.git('branch', '-q', '-D', 'deleted')
  assert.deepEqual(await visitedBranches(repo.root, since, 'main'), [])
  assert.deepEqual(await visitedBranches(repo.root, since, null), ['main'])
})

repoTest('거쳐 간 브랜치는 같은 초를 넣고, 최근 것부터 10개', async (repo) => {
  const since = repo.now()
  for (let i = 1; i <= 11; i++) {
    repo.git('checkout', '-q', '-b', `b${i}`)
    repo.git('checkout', '-q', 'main')
  }
  assert.deepEqual(await visitedBranches(repo.root, since + 999, 'main'),
    ['b11', 'b10', 'b9', 'b8', 'b7', 'b6', 'b5', 'b4', 'b3', 'b2'])
})

repoTest('worktree에서는 그 worktree의 이동만', async (repo) => {
  const base = tempDir()
  try {
    const since = repo.now()
    repo.git('worktree', 'add', '-q', '-b', 'wt-main', path.join(base, 'wt'))
    const worktree = repo.at(path.join(base, 'wt'))
    worktree.git('switch', '-q', '-c', 'wt-feat')
    worktree.git('switch', '-q', 'wt-main')
    repo.git('checkout', '-q', '-b', 'mine')
    repo.git('checkout', '-q', 'main')
    assert.deepEqual(await visitedBranches(worktree.root, since, 'wt-main'), ['wt-feat'])
    assert.deepEqual(await visitedBranches(repo.root, since, 'main'), ['mine'])
  } finally {
    remove(base)
  }
})

test('한글과 공백이 든 폴더와 파일 이름', async () => {
  const repo = tempRepo('작업 폴더 하나')
  try {
    const since = repo.now()
    const a = repo.commit('한글 커밋 제목', '화면 설정/로그인 창.js')
    assert.equal((await repoOf(path.join(repo.root, '화면 설정', '로그인 창.js'))).root, repo.root)
    assert.deepEqual((await own(repo, since)).own.title, '한글 커밋 제목')
    const dirty = await own(repo, repo.now() + 100000, { hadDirtyFiles: ['화면 설정/로그인 창.js'], dirtyCheckedAt: since })
    assert.equal(dirty.own.sha, a)
    if (process.platform === 'win32') {
      const windows = await own(repo, repo.now() + 100000, { hadDirtyFiles: ['화면 설정\\로그인 창.js'], dirtyCheckedAt: since })
      assert.equal(windows.own.sha, a)
    }
    repo.write('화면 설정/로그인 창.js', '고침\n')
    assert.deepEqual(await dirtyOf(repo.root, ['화면 설정/로그인 창.js']), ['화면 설정/로그인 창.js'])
  } finally {
    repo.cleanup()
  }
})

test('260자를 넘는 경로', { skip: process.platform !== 'win32' }, async () => {
  const repo = tempRepo()
  try {
    const rel = `${'a'.repeat(60)}/${'b'.repeat(60)}/${'c'.repeat(60)}/${'d'.repeat(60)}.js`
    const since = repo.now()
    const a = repo.commit('long', rel)
    assert.ok(path.join(repo.root, rel).length > 260)
    assert.equal((await own(repo, since, { hadDirtyFiles: [rel], dirtyCheckedAt: since })).own.sha, a)
    fs.appendFileSync(path.join(repo.root, rel), 'x\n')
    assert.deepEqual(await dirtyOf(repo.root, [rel]), [rel])
    assert.equal((await repoOf(path.join(repo.root, rel))).root, repo.root)
  } finally {
    repo.cleanup()
  }
})

/** feat에서 base.js를 고친 내 커밋을 만들고, main에도 같은 파일을 고쳐 rebase가 충돌하게 한다. */
function conflicting(repo, ...before) {
  repo.git('checkout', '-q', '-b', 'feat')
  for (const [message, ...files] of before) repo.commit(message, ...files)
  repo.write('base.js', 'mine\n')
  repo.git('commit', '-q', '-a', '-m', 'conflict')
  repo.git('checkout', '-q', 'main')
  repo.write('base.js', 'theirs\n')
  repo.git('commit', '-q', '-a', '-m', 'theirs')
  repo.git('checkout', '-q', 'feat')
}

for (const [name, start] of [
  ['rebase', (repo) => repo.fail('rebase', 'main')],
  ['pull --rebase', (repo) => repo.fail('pull', '--rebase', '.', 'main')],
]) {
  repoTest(`${name}에서 내 커밋을 skip하면 남의 커밋을 세지 않는다`, async (repo) => {
    const since = repo.now()
    conflicting(repo)
    const first = await own(repo, since, { branch: 'feat' })
    start(repo)
    repo.git('rebase', '--skip')
    assert.equal(repo.head(), repo.head('main'))
    assert.deepEqual(await own(repo, since, { branch: 'feat', prev: first.counted }), NONE)
    assert.deepEqual(await own(repo, since, { branch: 'feat' }), NONE)

    // 그 뒤에 새로 한 커밋은 센다. 다시 rebase해도 버린 것은 돌아오지 않는다.
    const fresh = repo.commit('fresh')
    const counted = await own(repo, since, { branch: 'feat', prev: first.counted })
    assert.equal(counted.own.sha, fresh)
    repo.git('checkout', '-q', 'main')
    repo.commit('theirs2')
    repo.git('checkout', '-q', 'feat')
    repo.git('rebase', '-q', 'main')
    const moved = await own(repo, since, { branch: 'feat', prev: first.counted })
    assert.equal(moved.own.sha, repo.head())
    assert.equal(moved.own.title, 'fresh')
    repo.git('reset', '-q', '--hard', 'HEAD~1')
    assert.deepEqual(await own(repo, repo.now(), { branch: 'feat', prev: moved.counted }), NONE)
  })

  repoTest(`${name}에서 둘 가운데 하나만 skip하면 남은 것의 새 번호`, async (repo) => {
    const since = repo.now()
    conflicting(repo, ['kept'])
    const first = await own(repo, since, { branch: 'feat' })
    start(repo)
    repo.git('rebase', '--skip')
    const result = await own(repo, since, { branch: 'feat', prev: first.counted })
    // 닿는 것을 하나 찾으면 더 오래된 것은 확인하지 않고 남기므로 own만 본다
    assert.equal(result.own.sha, repo.head())
    assert.equal(result.own.title, 'kept')
  })
}

repoTest('내 커밋을 skip하면 앞서 병합된 내 커밋으로 돌아간다', async (repo) => {
  const since = repo.now()
  repo.git('checkout', '-q', '-b', 'feat')
  const merged = repo.commit('merged')
  repo.git('checkout', '-q', 'main')
  repo.git('merge', '-q', 'feat')
  repo.git('checkout', '-q', 'feat')
  repo.write('base.js', 'mine\n')
  repo.git('commit', '-q', '-a', '-m', 'conflict')
  const first = await own(repo, since, { branch: 'feat' })
  repo.git('checkout', '-q', 'main')
  repo.write('base.js', 'theirs\n')
  repo.git('commit', '-q', '-a', '-m', 'theirs')
  repo.git('checkout', '-q', 'feat')
  repo.fail('rebase', 'main')
  repo.git('rebase', '--skip')
  assert.deepEqual(shas(await own(repo, since, { branch: 'feat', prev: first.counted })), [merged])
})

/** 세션에서 센 커밋 둘을 만든 뒤, 새 세션이 시작되기 전에 마지막 것을 amend한다. */
async function amendedOutside(repo) {
  repo.git('checkout', '-q', '-b', 'feat')
  const since = repo.now()
  repo.commit('older')
  repo.commit('mine')
  const first = await own(repo, since, { branch: 'feat' })
  repo.write('mine.js', 'amended\n')
  repo.git('commit', '-q', '-a', '--amend', '-m', 'mine amended')
  return { first, later: repo.now() }
}

repoTest('세션 밖 amend는 번호와 제목만 바뀐 것이다', async (repo) => {
  const { first, later } = await amendedOutside(repo)
  const expected = { sha: repo.head(), at: first.own.at, title: 'mine amended' }
  const result = await own(repo, later, { branch: 'feat', prev: first.counted })
  assert.deepEqual(result.own, expected)

  repo.git('commit', '-q', '--amend', '-m', 'mine twice')
  const latest = repo.now() // 두 번째 amend도 세션 밖이다
  assert.deepEqual((await own(repo, latest, { branch: 'feat', prev: result.counted })).own,
    { sha: repo.head(), at: first.own.at, title: 'mine twice' })

  // 그 뒤의 rebase도 따라간다
  repo.git('checkout', '-q', 'main')
  repo.commit('upstream')
  repo.git('checkout', '-q', 'feat')
  repo.git('rebase', '-q', 'main')
  assert.deepEqual((await own(repo, latest, { branch: 'feat', prev: first.counted })).own,
    { sha: repo.head(), at: first.own.at, title: 'mine twice' })
})

repoTest('세션 밖에서 amend한 것을 reset으로 버리면 앞의 내 커밋', async (repo) => {
  const { first, later } = await amendedOutside(repo)
  repo.git('reset', '-q', '--hard', 'HEAD~1')
  const result = await own(repo, later, { branch: 'feat', prev: first.counted })
  assert.equal(result.own.title, 'older')
  assert.equal(result.counted.length, 1)
})

const OTHER = 'other <other@example.com>'

/** 남의 커밋(다른 작성자, 또는 세션 전)처럼 세지 않을 것을 곁가지에서 만들어 빨리 감기로 들인다. */
function bringIn(repo, message, ...options) {
  repo.git('checkout', '-q', '-b', 'incoming')
  repo.write(`incoming-${message}.js`)
  repo.git('add', '-A')
  repo.git('commit', '-q', '-m', message, ...options)
  repo.git('checkout', '-q', 'feat')
  repo.git('merge', '-q', 'incoming')
}

/** main을 한 커밋 앞서게 하고 feat로 돌아온다. */
function moveMain(repo) {
  repo.git('checkout', '-q', 'main')
  repo.commit('upstream')
  repo.git('checkout', '-q', 'feat')
}

const todo = (script) => ['-c', `sequence.editor=sed -i -e '${script}'`]

repoTest('남의 커밋 위의 내 커밋을 skip하면 남의 것을 세지 않는다', async (repo) => {
  repo.git('checkout', '-q', '-b', 'feat')
  repo.write('coworker.js')
  repo.git('add', '-A')
  repo.git('commit', '-q', '-m', 'coworker', '--author', OTHER)
  const since = repo.now()
  repo.write('base.js', 'mine\n')
  repo.git('commit', '-q', '-a', '-m', 'mine')
  const first = await own(repo, since, { branch: 'feat' })
  repo.git('checkout', '-q', 'main')
  repo.write('base.js', 'theirs\n')
  repo.git('commit', '-q', '-a', '-m', 'theirs')
  repo.git('checkout', '-q', 'feat')
  repo.fail('rebase', 'main')
  repo.git('rebase', '--skip')
  assert.deepEqual(await own(repo, since, { branch: 'feat', prev: first.counted }), NONE)
  assert.deepEqual(await own(repo, since, { branch: 'feat' }), NONE)
})

repoTest('세션 전의 내 커밋 위의 것을 -i로 drop하면 세지 않는다', async (repo) => {
  repo.git('checkout', '-q', '-b', 'feat')
  repo.commit('before')
  const since = repo.now()
  repo.commit('mine')
  const first = await own(repo, since, { branch: 'feat' })
  moveMain(repo)
  repo.git(...todo('/mine/d'), 'rebase', '-q', '-i', 'main')
  assert.equal(repo.git('log', '-1', '--format=%s'), 'before')
  assert.deepEqual(await own(repo, since, { branch: 'feat', prev: first.counted }), NONE)
})

repoTest('내 커밋 위에 남의 커밋이 있어도 짝은 내 커밋이다', async (repo) => {
  repo.git('checkout', '-q', '-b', 'feat')
  const since = repo.now()
  repo.commit('mine')
  const first = await own(repo, since, { branch: 'feat' })
  bringIn(repo, 'theirs', '--author', OTHER)
  moveMain(repo)
  repo.git('rebase', '-q', 'main')
  const expected = { sha: repo.head('HEAD~1'), at: first.own.at, title: 'mine' }
  assert.deepEqual(await own(repo, since, { branch: 'feat', prev: first.counted }), { counted: [expected], own: expected })
  assert.deepEqual((await own(repo, since, { branch: 'feat' })).own, expected)
})

repoTest('같은 제목의 커밋 둘 가운데 작성 시각이 같은 쪽이 짝이다', async (repo) => {
  repo.git('checkout', '-q', '-b', 'feat')
  const since = repo.now()
  repo.commit('same', 'mine.js')
  const first = await own(repo, since, { branch: 'feat' })
  bringIn(repo, 'same')
  moveMain(repo)
  repo.git('rebase', '-q', 'main')
  assert.equal((await own(repo, since, { branch: 'feat', prev: first.counted })).own.sha, repo.head('HEAD~1'))
})

repoTest('충돌을 git commit으로 풀어 작성 시각이 바뀌어도 제목으로 찾는다', async (repo) => {
  const since = repo.now()
  conflicting(repo)
  const first = await own(repo, since, { branch: 'feat' })
  repo.fail('rebase', 'main')
  repo.write('base.js', 'resolved\n')
  repo.git('add', '-A')
  repo.git('commit', '-q', '--no-edit')
  repo.git('rebase', '--continue')
  assert.notEqual(repo.git('log', '-1', '--format=%at'), String(first.own.at / 1000))
  const result = await own(repo, since, { branch: 'feat', prev: first.counted })
  assert.deepEqual(result.own, { sha: repo.head(), at: first.own.at, title: 'conflict' })
})

repoTest('reword하면 새 번호와 새 제목', async (repo) => {
  repo.git('checkout', '-q', '-b', 'feat')
  const since = repo.now()
  repo.commit('mine')
  const first = await own(repo, since, { branch: 'feat' })
  bringIn(repo, 'theirs', '--author', OTHER)
  moveMain(repo)
  // 시험 도구는 GIT_EDITOR를 막아 두므로 제목을 바꾸는 편집기를 따로 준다.
  execFileSync('git', [...todo('s/^pick \\(.*mine\\)$/reword \\1/'), 'rebase', '-q', '-i', 'main'], {
    cwd: repo.root,
    env: { ...process.env, GIT_EDITOR: "sed -i -e '1s/.*/reworded/'", GIT_COMMITTER_DATE: `${repo.now() / 1000} +0000` },
    stdio: 'pipe',
  })
  assert.equal(repo.git('log', '-1', '--format=%s', 'HEAD~1'), 'reworded')
  const result = await own(repo, since, { branch: 'feat', prev: first.counted })
  assert.deepEqual(result.own, { sha: repo.head('HEAD~1'), at: first.own.at, title: 'reworded' })
})

repoTest('새 것을 앞 것에 fixup하면 앞 것의 새 번호', async (repo) => {
  repo.git('checkout', '-q', '-b', 'feat')
  const since = repo.now()
  repo.commit('a', 'a.js')
  const one = await own(repo, since, { branch: 'feat' })
  repo.write('a.js', 'more\n')
  repo.git('commit', '-q', '-a', '--fixup', 'HEAD')
  const two = await own(repo, since, { branch: 'feat', prev: one.counted })
  repo.git('rebase', '-q', '-i', '--autosquash', 'main')
  const expected = { sha: repo.head(), at: one.own.at, title: 'a' }
  assert.deepEqual(await own(repo, since, { branch: 'feat', prev: two.counted }), { counted: [expected], own: expected })
})

repoTest('하위 에이전트 병합을 센 뒤 rebase하면 들어온 커밋의 새 번호', async (repo) => {
  repo.git('checkout', '-q', '-b', 'feat')
  const since = repo.now()
  agentBranch(repo, 'worktree-agent-ab12', ['agent work'])
  repo.git('checkout', '-q', 'feat')
  repo.git('merge', '-q', '--no-ff', '--no-edit', 'worktree-agent-ab12')
  const first = await own(repo, since, { branch: 'feat' })
  bringIn(repo, 'theirs', '--author', OTHER)
  moveMain(repo)
  repo.git('rebase', '-q', 'main')
  const result = await own(repo, since, { branch: 'feat', prev: first.counted })
  assert.deepEqual(result.own, { sha: repo.head('HEAD~1'), at: first.own.at, title: 'agent work' })
})

repoTest('충돌을 git commit -m 새 글로 풀면 rebase 동안 새로 쓴 그 커밋이 짝이다', async (repo) => {
  repo.git('checkout', '-q', '-b', 'feat')
  const since = repo.now()
  repo.commit('merged')
  repo.git('checkout', '-q', 'main')
  repo.git('merge', '-q', 'feat') // 앞 커밋은 이미 병합됐다
  repo.git('checkout', '-q', 'feat')
  repo.write('base.js', 'mine\n')
  repo.git('commit', '-q', '-a', '-m', 'conflict')
  const first = await own(repo, since, { branch: 'feat' })
  repo.commit('later') // 뒤따라 옮겨지는 커밋. 작성 시각이 남으므로 새로 쓴 것이 아니다
  const laterAuthored = repo.git('log', '-1', '--format=%at')
  repo.git('checkout', '-q', 'main')
  repo.write('base.js', 'theirs\n')
  repo.git('commit', '-q', '-a', '-m', 'theirs')
  repo.git('checkout', '-q', 'feat')
  repo.fail('rebase', 'main')
  repo.write('base.js', 'resolved\n')
  repo.git('add', '-A')
  repo.git('commit', '-q', '-m', '새 제목')
  repo.git('rebase', '--continue')
  // 시험 도구가 주는 작성 시각이 옮겨지는 다른 커밋의 것을 덮지 않는다
  assert.equal(repo.git('log', '-1', '--format=%at'), laterAuthored)
  assert.ok(Number(repo.git('log', '-1', '--format=%at', 'HEAD~1')) > Number(laterAuthored))
  const result = await own(repo, repo.now(), { branch: 'feat', prev: first.counted })
  assert.deepEqual(result.own, { sha: repo.head('HEAD~1'), at: first.own.at, title: '새 제목' })
})

repoTest('버린 것과 제목만 같은 내 다른 커밋은 짝이 아니다', async (repo) => {
  repo.git('checkout', '-q', '-b', 'feat')
  repo.commit('wip', 'before.js') // 세션 전
  const since = repo.now()
  repo.write('base.js', 'mine\n')
  repo.git('commit', '-q', '-a', '-m', 'wip')
  const first = await own(repo, since, { branch: 'feat' })
  repo.git('checkout', '-q', 'main')
  repo.write('base.js', 'theirs\n')
  repo.git('commit', '-q', '-a', '-m', 'theirs')
  repo.git('checkout', '-q', 'feat')
  repo.fail('rebase', 'main')
  repo.git('rebase', '--skip')
  assert.deepEqual(await own(repo, since, { branch: 'feat', prev: first.counted }), NONE)
  assert.deepEqual(await own(repo, since, { branch: 'feat' }), NONE)
})

repoTest('rebase가 옮기지 않은 내 커밋은 그 rebase에서 새로 쓴 커밋으로 바뀌지 않는다', async (repo) => {
  repo.git('checkout', '-q', '-b', 'feat')
  const since = repo.now()
  const merged = repo.commit('merged')
  repo.git('checkout', '-q', 'main')
  repo.git('merge', '-q', 'feat')
  repo.git('checkout', '-q', 'feat')
  const mine = repo.commit('mine')
  const first = await own(repo, since, { branch: 'feat' })
  assert.deepEqual(shas(first), [mine, merged])
  bringIn(repo, 'coworker', '--author', OTHER)

  // 위의 남의 커밋만 edit로 멈추고 하나를 더 쓴다. mine은 옮겨지지 않는다.
  repo.git(...todo('s/^pick/edit/'), 'rebase', '-q', '-i', 'HEAD~1')
  repo.commit('extra')
  repo.git('rebase', '--continue')
  assert.equal(repo.head('HEAD~2'), mine)
  const edited = await own(repo, since, { branch: 'feat', prev: first.counted })
  assert.deepEqual(edited.own, first.own)

  moveMain(repo)
  repo.git('rebase', '-q', 'main')
  const expected = { sha: repo.head('HEAD~2'), at: first.own.at, title: 'mine' }
  const rebased = await own(repo, since, { branch: 'feat', prev: edited.counted })
  assert.deepEqual(rebased.own, expected)

  repo.git('reset', '-q', '--hard', 'HEAD~1') // extra를 버린다
  const after = await own(repo, since, { branch: 'feat', prev: rebased.counted })
  assert.deepEqual(after.own, expected)
})
