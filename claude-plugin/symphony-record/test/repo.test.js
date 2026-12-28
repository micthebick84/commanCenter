'use strict'
const { test } = require('node:test')
const assert = require('node:assert/strict')
const fs = require('node:fs')
const path = require('node:path')
const { isolate, tempRepo, emptyRepo, tempDir, remove } = require('./helpers/tempRepo')
const repoLib = require('../lib/repo')
const contract = require('../contract/repo-hash.json')

const { repoOf, isAgentBranch, isAgentFolder, isProductFile, isIgnored, editedSince, normalize, repoHash } = repoLib

process.on('exit', isolate())

test('계약 파일의 주소를 같은 해시로 줄인다', () => {
  assert.ok(contract.length > 20)
  for (const c of contract) {
    assert.equal(normalize(c.url), c.normalized, c.name)
    assert.equal(repoHash(c.url), c.sha256, c.name)
  }
  assert.equal(normalize(null), null)
  assert.equal(repoHash(undefined), null)
})

test('저장소의 루트·브랜치·원격 주소', async () => {
  const repo = tempRepo()
  try {
    const file = repo.write('src/deep/a.js')
    assert.deepEqual(await repoOf(file), { root: repo.root, branch: 'main', remoteUrl: null })
    assert.equal((await repoOf(path.join(repo.root, 'no/such/file.js'))).root, repo.root)

    repo.git('remote', 'add', 'upstream', 'https://git.example.com/g/up.git')
    assert.equal((await repoOf(repo.root)).remoteUrl, 'https://git.example.com/g/up.git')
    repo.git('remote', 'add', 'fork', 'https://git.example.com/g/fork.git')
    assert.equal((await repoOf(repo.root)).remoteUrl, null)
    repo.git('remote', 'add', 'origin', 'git@git.example.com:g/r.git')
    assert.equal((await repoOf(repo.root)).remoteUrl, 'git@git.example.com:g/r.git')

    repo.git('checkout', '-q', '-b', 'feature/한글')
    assert.equal((await repoOf(repo.root)).branch, 'feature/한글')
    repo.git('tag', 'feature/한글')
    assert.equal((await repoOf(repo.root)).branch, 'feature/한글')
    repo.git('checkout', '-q', '--detach')
    assert.equal((await repoOf(repo.root)).branch, null)
  } finally {
    repo.cleanup()
  }
})

test('커밋 없는 레포에서도 답하고, git 아닌 폴더는 null', async () => {
  const repo = emptyRepo()
  const dir = tempDir()
  try {
    assert.deepEqual(await repoOf(repo.root), { root: repo.root, branch: 'main', remoteUrl: null })
    repo.write('a.js')
    assert.deepEqual((await editedSince(repo.root, 0)).paths, ['a.js'])
    assert.equal(await repoOf(dir), null)
    assert.equal(await repoOf(path.join(repo.root, '.git')), null)
  } finally {
    repo.cleanup()
    remove(dir)
  }
})

test('하위 에이전트의 임시 이름', () => {
  for (const name of ['worktree-agent-ab12', 'worktree-agent-0123456789abcdef', 'worktree-wf_dc376c6e-a20-1']) {
    assert.ok(isAgentBranch(name), name)
  }
  for (const name of ['worktree-feat-x', 'worktree-agent-', 'worktree-agent-xyz', 'agent-ab12', 'x/worktree-agent-ab12', 'main', null]) {
    assert.ok(!isAgentBranch(name), String(name))
  }
  for (const root of ['/w/repo/.claude/worktrees/agent-ab12', 'C:\\w\\repo\\.claude\\worktrees\\wf_dc376c6e-a20-1', '/w/.claude/worktrees/agent-ab12/']) {
    assert.ok(isAgentFolder(root), root)
  }
  for (const root of ['/w/repo/.claude/worktrees/feat-x', '/w/repo/worktrees/agent-ab12', '/w/repo/agent-ab12', '/w/.claude/worktrees/agent-ab12/sub']) {
    assert.ok(!isAgentFolder(root), root)
  }
})

test('제품 파일은 docs/ 아래와 md를 뺀 것', () => {
  for (const p of ['a.js', 'src/docs/a.js', 'docsite/a.js', 'a.mdx', 'md']) assert.ok(isProductFile(p), p)
  for (const p of ['docs/a.js', 'docs/sub/b.png', 'README.md', 'src/NOTE.MD']) assert.ok(!isProductFile(p), p)
})

test('무시되는 파일', async () => {
  const repo = tempRepo()
  try {
    repo.commit('tracked', 'keep.log')
    repo.write('.gitignore', '*.log\nbuild/\n')
    assert.equal(await isIgnored(repo.root, 'x.log'), true)
    assert.equal(await isIgnored(repo.root, 'build/out.js'), true)
    assert.equal(await isIgnored(repo.root, 'keep.log'), false) // 추적 중인 파일은 무시하지 않는다
    assert.equal(await isIgnored(repo.root, 'a.js'), false)
  } finally {
    repo.cleanup()
  }
})

test('editedSince: 그 시각 뒤에 고친 커밋 안 된 제품 파일', async () => {
  const repo = tempRepo()
  try {
    repo.commit('files', 'tracked.js', 'before.js', 'gone.js', 'done.js')
    repo.write('.gitignore', '*.log\n')
    repo.git('add', '-A')
    repo.git('commit', '-q', '-m', 'ignore')
    const since = 1_600_000_000_500
    const stamp = (rel, ms) => fs.utimesSync(path.join(repo.root, rel), new Date(ms), new Date(ms))
    const change = (rel, ms) => { repo.write(rel, `${rel} changed\n`); stamp(rel, ms) }
    change('tracked.js', since + 5000)
    change('untracked.js', 1_600_000_000_000) // 같은 초
    change('new/dir/file.js', since + 9000)
    change('before.js', since - 1000)
    change('x.log', since + 20000)
    change('docs/a.js', since + 20000)
    change('NOTE.md', since + 20000)
    change('done.js', since + 20000)
    repo.git('add', 'done.js')
    repo.git('commit', '-q', '-m', 'done')
    fs.rmSync(path.join(repo.root, 'gone.js'))
    assert.deepEqual(await editedSince(repo.root, since), {
      paths: ['new/dir/file.js', 'tracked.js', 'untracked.js'],
      at: since + 9000,
    })
    assert.deepEqual(await editedSince(repo.root, since + 30000), { paths: [], at: 0 })
  } finally {
    repo.cleanup()
  }
})

test('editedSince: 앞날의 시각은 지금으로, 200개가 넘으면 늦은 것부터 200개', async () => {
  const repo = tempRepo()
  try {
    for (let i = 0; i < 201; i++) {
      const file = repo.write(`f${i}.js`, 'x\n')
      const at = new Date(1_600_000_000_000 + i * 1000)
      fs.utimesSync(file, at, at)
    }
    const many = await editedSince(repo.root, 0)
    assert.equal(many.paths.length, 200)
    assert.equal(many.paths[0], 'f200.js')
    assert.ok(!many.paths.includes('f0.js'))

    const future = new Date(Date.now() + 3600_000)
    fs.utimesSync(path.join(repo.root, 'f0.js'), future, future)
    const { at, paths } = await editedSince(repo.root, 0)
    assert.equal(paths[0], 'f0.js')
    assert.ok(at <= Date.now())
  } finally {
    repo.cleanup()
  }
})
