'use strict'
const { execFileSync } = require('node:child_process')
const { test } = require('node:test')
const assert = require('node:assert/strict')
const fs = require('node:fs')
const path = require('node:path')
const { isolate, tempRepo, tempDir, remove } = require('./helpers/tempRepo')
const { git } = require('../lib/git')
const { dirtyOf, editedSince } = require('../lib/repo')
const { ownCommits } = require('../lib/commits')
const LIMITS = require('../lib/limits')

process.on('exit', isolate())

function alive(pid) {
  try {
    process.kill(pid, 0)
    return true
  } catch {
    return false
  }
}

async function gone(pid) {
  for (let i = 0; i < 100 && alive(pid); i++) await new Promise((r) => setTimeout(r, 50))
  return !alive(pid)
}

test('허용하지 않은 명령은 던진다', async () => {
  const refused = [
    ['commit', '-m', 'x'], ['push'], ['init'], ['branch'], ['gc'], [],
    ['remote', 'add', 'x', 'y'], ['remote', 'remove', 'origin'], ['config', 'user.name', 'x'],
    ['config', '--unset', 'user.name'], ['reflog', 'expire', '--all'], ['reflog'],
    ['--literal-pathspecs', 'push'], ['-c', 'alias.x=!echo', 'x'],
  ]
  const dir = tempDir()
  try {
    for (const args of refused) await assert.rejects(git(dir, args), /허용/, args.join(' '))
  } finally {
    remove(dir)
  }
})

test('앞 인자와 환경을 붙여 부른다', async () => {
  const dir = tempDir()
  try {
    const script = path.join(dir, 'echo.js')
    fs.writeFileSync(script, `process.stdout.write(JSON.stringify({ args: process.argv.slice(2),
      env: [process.env.GIT_OPTIONAL_LOCKS, process.env.GIT_TERMINAL_PROMPT, process.env.LC_ALL, process.env.GIT_DIR ?? null] }))`)
    process.env.GIT_DIR = path.join(dir, 'elsewhere')
    let result
    try {
      result = await git(dir, ['rev-parse', 'HEAD'], { file: process.execPath, prefix: [script] })
    } finally {
      delete process.env.GIT_DIR
    }
    const seen = JSON.parse(result.out)
    assert.deepEqual(seen.args, [
      '-c', 'core.longpaths=true', '-c', 'core.quotePath=false', '-c', 'core.fsmonitor=false',
      '-c', 'i18n.logOutputEncoding=UTF-8', '-c', 'log.showSignature=false', 'rev-parse', 'HEAD',
    ])
    assert.deepEqual(seen.env, ['0', '0', 'C', null])
  } finally {
    remove(dir)
  }
})

test('실패 코드는 그대로 주고, 실행할 수 없으면 null', async () => {
  const repo = tempRepo()
  try {
    assert.equal((await git(repo.root, ['rev-parse', '--verify', '-q', 'refs/heads/none'])).code, 1)
    assert.equal(await git(path.join(repo.root, 'none'), ['rev-parse', 'HEAD']), null)
    assert.equal(await git(repo.root, ['rev-parse'], { file: path.join(repo.root, 'no-such-program') }), null)
  } finally {
    repo.cleanup()
  }
})

test('3초를 넘으면 null이고 띄운 것이 남지 않는다', async () => {
  assert.equal(LIMITS.gitTimeoutMs, 3000)
  const dir = tempDir()
  const pidFile = path.join(dir, 'pids')
  const script = path.join(dir, 'slow.js')
  fs.writeFileSync(script, `
    const { spawn } = require('node:child_process')
    const child = spawn(process.execPath, ['-e', 'setTimeout(() => {}, 30000)'], { stdio: 'inherit' })
    require('node:fs').writeFileSync(${JSON.stringify(pidFile)}, process.pid + ' ' + child.pid)
    setTimeout(() => {}, 30000)`)
  let pids = []
  try {
    const started = Date.now()
    const result = await git(dir, ['status'], { file: process.execPath, prefix: [script] })
    const took = Date.now() - started
    pids = fs.readFileSync(pidFile, 'utf8').split(' ').map(Number)
    assert.equal(result, null)
    assert.ok(took >= 2900 && took < 15000, `${took}ms`)
    assert.ok(await gone(pids[0]), '자식이 남았다')
    // 트리째 끝내는 것은 Windows만이다(git 런처 밑의 진짜 git).
    if (process.platform === 'win32') assert.ok(await gone(pids[1]), '손자가 남았다')
  } finally {
    for (const pid of pids) if (alive(pid)) process.kill(pid, 'SIGKILL')
    for (const pid of pids) await gone(pid)
    remove(dir)
  }
})

test('status를 돌려도 index를 다시 쓰지 않는다', async () => {
  const repo = tempRepo()
  try {
    const index = path.join(repo.root, '.git', 'index')
    const old = new Date('2020-01-01T00:00:00Z')
    fs.utimesSync(path.join(repo.root, 'base.js'), old, old) // 내용은 같고 시각만 달라 보통은 index를 새로 쓴다
    fs.utimesSync(index, old, old)
    assert.equal((await git(repo.root, ['status', '--porcelain'])).code, 0)
    assert.equal(fs.statSync(index).mtimeMs, old.getTime())
  } finally {
    repo.cleanup()
  }
})

test('저장소의 출력 설정이 답을 바꾸지 않는다', async () => {
  const repo = tempRepo()
  try {
    const since = repo.now()
    repo.commit('한글 제목', 'a.js')
    repo.git('config', 'i18n.logOutputEncoding', 'cp949')
    repo.git('config', 'log.showSignature', 'true')
    repo.git('config', 'status.showUntrackedFiles', 'no')
    repo.write('새 파일.js')
    const result = await ownCommits({ root: repo.root, branch: 'main', sessionStartedAt: since })
    assert.equal(result.own.title, '한글 제목')
    assert.deepEqual(await dirtyOf(repo.root, ['새 파일.js']), ['새 파일.js'])
    assert.deepEqual((await editedSince(repo.root, 0)).paths, ['새 파일.js'])
  } finally {
    repo.cleanup()
  }
})

test('경로는 무늬가 아니라 글자 그대로 묻는다', async () => {
  const repo = tempRepo()
  try {
    repo.commit('pages', 'pages/i.vue', 'pages/[id].vue')
    repo.write('pages/i.vue', 'changed\n')
    assert.deepEqual(await dirtyOf(repo.root, ['pages/[id].vue']), [])
    assert.deepEqual(await dirtyOf(repo.root, ['pages/i.vue', 'pages/[id].vue']), ['pages/i.vue'])
  } finally {
    repo.cleanup()
  }
})

test('새 폴더의 새 파일, 지운 파일, 이름을 바꾼 파일', async () => {
  const repo = tempRepo()
  try {
    repo.commit('files', 'gone.js', 'old.js', 'same.js')
    repo.write('new/deep/file.js')
    fs.rmSync(path.join(repo.root, 'gone.js'))
    repo.git('mv', 'old.js', 'renamed.js')
    assert.deepEqual(
      await dirtyOf(repo.root, ['new/deep/file.js', 'gone.js', 'old.js', 'renamed.js', 'same.js']),
      ['new/deep/file.js', 'gone.js', 'old.js', 'renamed.js'])
    assert.deepEqual(await dirtyOf(repo.root, []), [])
    if (process.platform === 'win32') {
      assert.deepEqual(await dirtyOf(repo.root, ['new\\deep\\file.js']), ['new\\deep\\file.js'])
    }
  } finally {
    repo.cleanup()
  }
})

test('경로 600개(한글 포함)는 나눠 묻는다', async () => {
  const repo = tempRepo()
  try {
    const paths = []
    for (let i = 0; i < 600; i++) paths.push(`src/아주 긴 이름의 폴더와 파일 번호를 붙인 화면 구성 요소/화면-${i}.js`)
    for (const p of paths) repo.write(p, 'x\n')
    assert.deepEqual(await dirtyOf(repo.root, paths), paths)
  } finally {
    repo.cleanup()
  }
})

test('git 저장소가 아니면 dirtyOf는 null', async () => {
  const dir = tempDir()
  try {
    assert.equal(await dirtyOf(dir, ['a.js']), null)
    assert.equal(await editedSince(dir, 0), null)
  } finally {
    remove(dir)
  }
})

test('저장소 안에 든 git.exe를 실행하지 않는다', {
  skip: process.platform !== 'win32' && 'Windows가 프로그램을 찾는 순서',
}, (t) => {
  const repo = tempRepo()
  t.after(repo.cleanup)
  // 이름만 git인 다른 프로그램. 이것이 돌면 브랜치 이름이 나오지 않는다
  fs.copyFileSync(path.join(process.env.SystemRoot, 'System32', 'whoami.exe'), path.join(repo.root, 'git.exe'))
  const env = Object.fromEntries(Object.entries(process.env).filter(([name]) => !/^NoDefaultCurrentDirectoryInExePath$/i.test(name)))
  const code = `require(${JSON.stringify(path.join(__dirname, '..', 'lib', 'git.js'))})
    .git(process.argv[1], ['symbolic-ref', '--short', 'HEAD']).then((result) => process.stdout.write(JSON.stringify(result)))`
  const out = execFileSync(process.execPath, ['-e', code, repo.root], { env, encoding: 'utf8' })
  assert.deepEqual(JSON.parse(out), { code: 0, out: 'main\n' })
})
