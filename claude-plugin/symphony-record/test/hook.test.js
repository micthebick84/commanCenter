'use strict'
const assert = require('node:assert/strict')
const { execFileSync, spawn } = require('node:child_process')
const fs = require('node:fs')
const http = require('node:http')
const path = require('node:path')
const { describe, test } = require('node:test')
const { tempDir, remove, isolate, tempRepo } = require('./helpers/tempRepo')
const { openStore } = require('../lib/store')

process.on('exit', isolate())

const HOOK = path.join(__dirname, '..', 'scripts', 'hook.js')
const TOKEN = 'swr_FAKE-token-for-tests-only-000000'

function folder(t) {
  const dir = tempDir()
  t.after(() => remove(dir))
  return dir
}

/** 127.0.0.1의 서버. `stall`이면 받기만 하고 답하지 않는다. */
async function serve(t, { stall = false } = {}) {
  const bodies = []
  const waiting = []
  const server = http.createServer((req, res) => {
    let text = ''
    req.setEncoding('utf8')
    req.on('data', (part) => { text += part })
    req.on('end', () => {
      const body = JSON.parse(text)
      bodies.push(body)
      waiting.splice(0).forEach((resolve) => resolve())
      if (stall) return
      res.writeHead(200, { 'Content-Type': 'application/json' })
      res.end(JSON.stringify({ results: body.items.map((i) => ({ seq: i.seq, code: 'OK' })), unknownRepos: [] }))
    })
  })
  await new Promise((resolve) => { server.listen(0, '127.0.0.1', resolve) })
  t.after(() => {
    server.closeAllConnections?.()
    server.close()
  })
  return {
    url: `http://127.0.0.1:${server.address().port}`,
    bodies,
    items: () => bodies.flatMap((body) => body.items),
    received: () => (bodies.length ? Promise.resolve() : new Promise((resolve) => { waiting.push(resolve) })),
  }
}

/** 진짜 훅처럼 띄운다. 시험을 돌리는 Claude Code의 환경과 진짜 보관함은 물려주지 않는다. */
function spawnHook(t, input, { home, url = 'http://127.0.0.1:1', script = HOOK, env = {}, cwd, keepOpen = false }) {
  const inherited = Object.entries(process.env).filter(([name]) => !/^(CLAUDE|SYMPHONY|NODE_)/i.test(name))
  const own = {
    SYMPHONY_RECORD_HOME: home,
    USERPROFILE: path.dirname(home),
    HOME: path.dirname(home),
    CLAUDE_CODE_ENTRYPOINT: 'cli',
    CLAUDE_PLUGIN_OPTION_SERVER_URL: url,
    CLAUDE_PLUGIN_OPTION_TOKEN: TOKEN,
    ...env,
  }
  const names = new Set(Object.keys(own).map((name) => name.toUpperCase())) // Windows의 Path
  const started = performance.now()
  const child = spawn(process.execPath, [script], {
    env: { ...Object.fromEntries(inherited.filter(([name]) => !names.has(name.toUpperCase()))), ...own },
    cwd,
    windowsHide: true,
  })
  t.after(() => child.kill('SIGKILL'))
  let output = ''
  child.stdout.on('data', (part) => { output += part })
  child.stderr.on('data', (part) => { output += part })
  child.stdin.on('error', () => {})
  const text = typeof input === 'string' ? input : JSON.stringify(input)
  if (keepOpen) child.stdin.write(text)
  else child.stdin.end(text)
  const done = new Promise((resolve) => {
    child.on('close', (code) => resolve({ code, output, took: performance.now() - started }))
  })
  return { child, done }
}

const runHook = (t, input, options) => spawnHook(t, input, options).done

function assertQuiet({ code, output }, message) {
  assert.deepEqual({ code, output }, { code: 0, output: '' }, message)
}

const event = (name, cwd, extra) => ({
  session_id: 'S1', transcript_path: '/t/transcript.jsonl', cwd, permission_mode: 'default', hook_event_name: name, ...extra,
})
const edit = (cwd, file) => event('PostToolUse', cwd, { tool_name: 'Edit', tool_input: { file_path: file } })

function repoWithRemote(t) {
  const repo = tempRepo('shop')
  t.after(repo.cleanup)
  repo.git('remote', 'add', 'origin', 'https://git.example.com/team/shop.git')
  return repo
}

describe('무엇이 와도 조용히 0으로 끝난다', { concurrency: 4 }, () => {
  test('빈 입력·깨진 JSON·객체가 아닌 것·모르는 사건', async (t) => {
    const dir = folder(t)
    const server = await serve(t)
    for (const input of ['', '{"session_id":', 'null', '[]', '7', '{}', event('FutureEvent', dir)]) {
      assertQuiet(await runHook(t, input, { home: path.join(dir, 'home'), url: server.url }), JSON.stringify(input))
    }
    assert.equal(server.bodies.length, 0)
  })

  test('쓸 수 없는 보관 폴더', async (t) => {
    const dir = folder(t)
    fs.writeFileSync(path.join(dir, 'file'), '')
    for (const name of ['SessionStart', 'UserPromptSubmit', 'Stop', 'Interrupt']) {
      assertQuiet(await runHook(t, event(name, dir), { home: path.join(dir, 'file', 'home') }), name)
    }
  })

  test('git이 없어도 활동은 적고 보낸다', async (t) => {
    const repo = repoWithRemote(t)
    const home = path.join(folder(t), 'home')
    const server = await serve(t)
    const options = { home, url: server.url, env: { PATH: '' } }
    for (const input of [event('SessionStart', repo.root), event('UserPromptSubmit', repo.root), edit(repo.root, repo.write('a.js')), event('Stop', repo.root)]) {
      assertQuiet(await runHook(t, input, options), input.hook_event_name)
    }
    assert.deepEqual(server.items().map((i) => i.session.activity), ['WORKING', 'IDLE'])
    assert.deepEqual(server.items().flatMap((i) => i.lines), [])
  })

  test('경고·잡히지 않은 오류·출력', async (t) => {
    const dir = folder(t)
    const noises = {
      warning: 'process.emitWarning("MARK")',
      output: 'console.log("MARK"); console.error("MARK")',
      throw: 'throw new Error("MARK")',
      reject: 'Promise.reject(new Error("MARK"))',
    }
    for (const [name, code] of Object.entries(noises)) {
      const file = path.join(dir, `${name}.js`)
      fs.writeFileSync(file, `setTimeout(() => { ${code} }, 0)`)
      const env = { NODE_OPTIONS: `--require "${file.replaceAll('\\', '/')}"` }
      assertQuiet(await runHook(t, event('UserPromptSubmit', dir), { home: path.join(dir, name), env }), name)
    }
  })

  test('설치가 반쯤 된 플러그인', async (t) => {
    const dir = folder(t)
    fs.mkdirSync(path.join(dir, 'scripts'))
    const script = path.join(dir, 'scripts', 'hook.js')
    fs.copyFileSync(HOOK, script)
    assertQuiet(await runHook(t, event('Stop', dir), { home: path.join(dir, 'home'), script }))
  })
})

describe('기록하지 않는 때', { concurrency: 4 }, () => {
  const cases = {
    'SDK로 도는 세션': { CLAUDE_CODE_ENTRYPOINT: 'sdk-ts' },
    '꺼 둠': { SYMPHONY_RECORD_OFF: '1' },
    '주소가 빔': { CLAUDE_PLUGIN_OPTION_SERVER_URL: '' },
    '토큰이 빔': { CLAUDE_PLUGIN_OPTION_TOKEN: '' },
  }
  for (const [name, env] of Object.entries(cases)) {
    test(`${name}: 보관 폴더도 만들지 않는다`, async (t) => {
      const dir = folder(t)
      const server = await serve(t)
      const options = { home: path.join(dir, 'home'), url: server.url, env }
      for (const hook of ['SessionStart', 'UserPromptSubmit', 'Interrupt']) assertQuiet(await runHook(t, event(hook, dir), options))
      assert.deepEqual(fs.readdirSync(dir), [])
      assert.equal(server.bodies.length, 0)
    })
  }
})

describe('보내기', { concurrency: 4 }, () => {
  test('SessionStart는 보낼 것이 없어도 빈 목록과 플러그인 버전을 보낸다', async (t) => {
    const dir = folder(t)
    const server = await serve(t)
    assertQuiet(await runHook(t, event('SessionStart', dir, { source: 'startup' }), { home: path.join(dir, 'home'), url: server.url }))
    assert.deepEqual(server.bodies, [{ format: 1, plugin: require('../package.json').version, items: [] }])
  })

  test('한 턴이 서버까지 간다. 프롬프트·경로·원격 주소는 나가지 않는다', async (t) => {
    const repo = repoWithRemote(t)
    const home = path.join(folder(t), 'home')
    const server = await serve(t)
    const options = { home, url: server.url }
    const inputs = [
      event('SessionStart', repo.root, { source: 'startup' }),
      event('UserPromptSubmit', repo.root, { prompt: 'MARKprompt' }),
      event('UserPromptExpansion', repo.root, { command_name: 'superpowers:brainstorming', command_args: 'MARKargs' }),
      edit(repo.root, repo.write('src/MARKfile.js', 'MARKcontent')),
      event('Stop', repo.root, { last_assistant_message: 'MARKanswer' }),
    ]
    for (const input of inputs) assertQuiet(await runHook(t, input, options), input.hook_event_name)
    const items = server.items()
    assert.deepEqual([items.at(-1).session.activity, items.at(-1).lines.map((l) => [l.branch, l.dirty])], ['IDLE', [['main', true]]])
    assert.match(items.at(-1).session.repo, /^[0-9a-f]{64}$/)
    assert.deepEqual(openStore(home).outbox.list(), [])

    const text = JSON.stringify(server.bodies)
    for (const secret of ['MARK', 'git.example.com', 'src', path.basename(path.dirname(repo.root)), 'transcript', TOKEN]) {
      assert.ok(!text.includes(secret), secret)
    }
    const fields = (values) => new Set(values.flatMap((value) => Object.keys(value)))
    const allowed = {
      session: ['id', 'repo', 'activity', 'activityAt', 'interviewAt', 'planWrittenAt', 'planExecAt', 'designAt',
        'planApprovedAt', 'reportAt', 'newJobAt', 'docTitle', 'reportTitle', 'reportSummary'],
      line: ['seq', 'repo', 'checkout', 'branch', 'session', 'editedAt', 'dirty', 'ownSha', 'ownAt', 'ownTitle',
        'stepsDone', 'stepsTotal', 'stepsAt'],
    }
    assert.deepEqual([...fields(items)].sort(), ['lines', 'seq', 'session'])
    assert.deepEqual([...fields(items.map((i) => i.session))].filter((f) => !allowed.session.includes(f)), [])
    assert.deepEqual([...fields(items.flatMap((i) => i.lines))].filter((f) => !allowed.line.includes(f)), [])
  })

  test('멈춘 서버에서 20초 안에 끝나고 보낼 것은 남는다', async (t) => {
    const home = path.join(folder(t), 'home')
    const server = await serve(t, { stall: true })
    const result = await runHook(t, event('UserPromptSubmit', path.dirname(home)), { home, url: server.url })
    assertQuiet(result)
    assert.ok(result.took < 20_000, `${result.took}ms`)
    assert.equal(openStore(home).outbox.list().length, 1)
  })

  test('답을 기다리는 동안 세션의 폴더를 지울 수 있다', async (t) => {
    const dir = folder(t)
    const work = path.join(dir, 'work')
    fs.mkdirSync(work)
    const server = await serve(t, { stall: true })
    const { done } = spawnHook(t, event('UserPromptSubmit', work), { home: path.join(dir, 'home'), url: server.url, cwd: work })
    await Promise.race([server.received(), done])
    assert.equal(server.bodies.length, 1)
    let refused = null
    try {
      fs.rmdirSync(work) // Windows는 어느 프로세스의 현재 폴더이면 거절한다
    } catch ({ code }) {
      refused = code
    }
    assertQuiet(await done)
    assert.equal(refused, null)
    assert.ok(!fs.existsSync(work))
  })

  test('보내다 죽어도 신호가 남고 다음 훅이 보낸다', async (t) => {
    const dir = folder(t)
    const home = path.join(dir, 'home')
    const stalled = await serve(t, { stall: true })
    const skill = event('UserPromptExpansion', dir, { command_name: 'superpowers:brainstorming' })
    const { child, done } = spawnHook(t, skill, { home, url: stalled.url })
    await Promise.race([stalled.received(), done])
    child.kill('SIGKILL')
    await done
    assert.equal(stalled.bodies.length, 1)
    const [{ session }] = openStore(home).outbox.list()
    assert.ok(session.interviewAt)

    const server = await serve(t)
    assertQuiet(await runHook(t, event('Stop', dir), { home, url: server.url }))
    assert.deepEqual(server.items().map((i) => [i.session.interviewAt, i.session.activity]), [[session.interviewAt, 'IDLE']])
  })
})

describe('겹친 훅', { concurrency: 4 }, () => {
  const REPORT = 'mcp__plugin_symphony-record_record__report_work'
  const report = (cwd, input) => event('PostToolUse', cwd, { tool_name: REPORT, tool_input: input })
  const pause = (ms) => new Promise((resolve) => { setTimeout(resolve, ms) })

  /** `code`를 먼저 부르는 훅의 환경. */
  function preload(dir, name, code) {
    const file = path.join(dir, `${name}.js`)
    fs.writeFileSync(file, `const fs = require('node:fs')\nconst path = require('node:path')\n${code}`)
    return { NODE_OPTIONS: `--require "${file.replaceAll('\\', '/')}"` }
  }

  /** `git status`를 부르기 직전에 멈춰 서는 훅. `release()`를 부르면 이어 간다. */
  function heldAtStatus(dir) {
    const gate = path.join(dir, 'gate').replaceAll('\\', '/')
    const env = preload(dir, 'hold', `
      const childProcess = require('node:child_process')
      const { execFile } = childProcess
      childProcess.execFile = (file, args, ...rest) => {
        if (args.includes('status') && !fs.existsSync('${gate}.open')) {
          fs.writeFileSync('${gate}.reached', '')
          while (!fs.existsSync('${gate}.open')) Atomics.wait(new Int32Array(new SharedArrayBuffer(4)), 0, 0, 20)
        }
        return execFile(file, args, ...rest)
      }`)
    return {
      env,
      reached: async () => { while (!fs.existsSync(`${gate}.reached`)) await pause(20) },
      release: () => fs.writeFileSync(`${gate}.open`, ''),
    }
  }

  for (const isOnline of [true, false]) {
    test(`새 일 훅이 git을 보는 사이에 온 수정은 새 일의 값으로 나뉘어 나간다(${isOnline ? '이어짐' : '끊김'})`, async (t) => {
      const repo = repoWithRemote(t)
      const dir = folder(t)
      const home = path.join(dir, 'home')
      const server = await serve(t)
      const options = { home, url: isOnline ? server.url : undefined }
      const git = (...args) => execFileSync('git', args, { cwd: repo.root, encoding: 'utf8' }).trim()
      assertQuiet(await runHook(t, event('UserPromptSubmit', repo.root), options))
      assertQuiet(await runHook(t, edit(repo.root, repo.write('a.js')), options))
      git('add', '-A')
      git('commit', '-q', '-m', '앞일')
      const sha = git('rev-parse', 'HEAD')

      const hold = heldAtStatus(dir)
      const opener = spawnHook(t, report(repo.root, { new_job: true, title: '새 일' }), { ...options, env: hold.env })
      await hold.reached()
      const { newJobAt } = openStore(home).session('S1')
      assertQuiet(await runHook(t, edit(repo.root, repo.write('b.js')), options))
      hold.release()
      assertQuiet(await opener.done)
      assertQuiet(await runHook(t, event('Stop', repo.root), { home, url: server.url }))

      const values = server.items().flatMap((i) => i.lines.map((l) => ({ isNew: Boolean(i.session.newJobAt), ...l })))
      const closing = values.findIndex((l) => l.ownSha === sha && !l.dirty && l.editedAt < newJobAt)
      const next = values.findIndex((l) => l.editedAt > newJobAt)
      assert.ok(closing >= 0 && next > closing, JSON.stringify(values, null, 1))
      assert.ok(values.slice(next).every((l) => l.isNew && l.ownSha === sha && l.dirty))
    })
  }

  test('새 일 토막이 레포를 모른 채 먼저 나갔어도 뒤에 실린 앞일의 끝난 값이 나간다', async (t) => {
    const repo = repoWithRemote(t)
    const dir = folder(t)
    const home = path.join(dir, 'home')
    const server = await serve(t)
    const options = { home, url: server.url }
    assertQuiet(await runHook(t, event('UserPromptSubmit', dir), options))
    assertQuiet(await runHook(t, edit(dir, repo.write('a.js')), options))
    repo.git('add', '-A')
    repo.git('commit', '-q', '-m', '앞일')

    const hold = heldAtStatus(dir)
    const opener = spawnHook(t, report(dir, { new_job: true, title: '새 일' }), { ...options, env: hold.env })
    await hold.reached()
    const isHeld = () => openStore(home).outbox.list().some((item) => item.held !== undefined)
    assertQuiet(await runHook(t, { ...event('UserPromptSubmit', dir), session_id: 'S2' }, options))
    assert.ok(isHeld(), '옆 세션의 훅이 레포 없는 새 일 토막을 보냈다')
    assertQuiet(await runHook(t, edit(dir, repo.write('b.js')), { home }))
    hold.release()
    assertQuiet(await opener.done)

    const lines = server.items().flatMap((i) => i.lines)
    const { newJobAt } = openStore(home).session('S1')
    const closing = lines.findIndex((l) => !l.dirty && l.editedAt < newJobAt)
    const next = lines.findIndex((l) => l.editedAt > newJobAt)
    assert.ok(closing >= 0 && next > closing, JSON.stringify(server.items(), null, 1))
    const seqs = lines.map((l) => l.seq)
    assert.deepEqual(seqs, [...seqs].sort((a, b) => a - b))
  })

  test('나중에 시작한 보고가 먼저 적혀도 먼저 시작한 보고의 새 일과 제목이 남는다', async (t) => {
    const repo = repoWithRemote(t)
    const home = path.join(folder(t), 'home')
    const server = await serve(t)
    const options = { home, url: server.url }
    const first = spawnHook(t, report(repo.root, { new_job: true, title: '새 일' }), { ...options, keepOpen: true })
    await pause(300) // 시작한 시각이 뒤의 것보다 앞서게
    assertQuiet(await runHook(t, report(repo.root, { design: true, summary: '설명' }), options))
    first.child.stdin.end()
    assertQuiet(await first.done)
    const { newJobAt, designAt, reportTitle, reportSummary } = server.items().at(-1).session
    assert.ok(newJobAt < designAt, `${newJobAt} ${designAt}`)
    assert.deepEqual([reportTitle, reportSummary], ['새 일', '설명'])
  })

  test('다른 프로그램이 옆 세션의 파일을 쥐고 있는 동안 온 신호도 남는다', async (t) => {
    const dir = folder(t)
    const home = path.join(dir, 'home')
    const gate = path.join(dir, 'free').replaceAll('\\', '/')
    const env = preload(dir, 'busy', `
      const { renameSync } = fs
      fs.renameSync = (from, to) => {
        if (path.basename(to) !== 'S2.json' || fs.existsSync('${gate}')) return renameSync(from, to)
        throw Object.assign(new Error('EBUSY'), { code: 'EBUSY' })
      }`)
    assertQuiet(await runHook(t, { ...event('UserPromptSubmit', dir), session_id: 'S2' }, { home, env }))
    const skill = event('PostToolUse', dir, { tool_name: 'Skill', tool_input: { skill: 'superpowers:brainstorming' } })
    const { done } = spawnHook(t, skill, { home, env })
    await pause(2000)
    fs.writeFileSync(gate, '')
    assertQuiet(await done)
    const store = openStore(home)
    assert.ok(store.session('S1')?.interviewAt)
    assert.equal(store.session('S2').activity, 'WORKING')
  })

  test('잠금을 만들다 죽은 훅 바로 뒤의 신호도 남는다', async (t) => {
    const dir = folder(t)
    const home = path.join(dir, 'home')
    const env = preload(dir, 'die', `
      const { writeFileSync } = fs
      fs.writeFileSync = (file, text, options) => {
        if (!path.basename(file).startsWith('lock')) return writeFileSync(file, text, options)
        writeFileSync(file, '', options)
        process.kill(process.pid, 'SIGKILL')
      }`)
    await runHook(t, event('UserPromptSubmit', dir), { home, env })
    const skill = event('PostToolUse', dir, { tool_name: 'Skill', tool_input: { skill: 'superpowers:brainstorming' } })
    assertQuiet(await runHook(t, skill, { home }))
    assert.ok(openStore(home).session('S1')?.interviewAt)
  })
})

describe('git이 3초를 넘기는 폴더 다섯을 들른 턴', { concurrency: 2 }, () => {
  for (const [name, last] of [
    ['Stop', {}],
    ['새 일', { tool_name: 'mcp__plugin_symphony-record_record__report_work', tool_input: { new_job: true } }],
  ]) {
    test(`${name} 훅은 고친 폴더의 커밋부터 싣는다`, async (t) => {
      const repo = repoWithRemote(t)
      const dir = folder(t)
      const slow = Array.from({ length: 5 }, () => repoWithRemote(t).root)
      const file = path.join(dir, 'slow.js')
      fs.writeFileSync(file, `
        const childProcess = require('node:child_process')
        const { execFile } = childProcess
        childProcess.execFile = (file, args, options, done) => {
          const isSlow = args.includes('status') && ${JSON.stringify(slow)}.includes(options.cwd)
          return isSlow ? execFile(process.execPath, ['-e', 'setTimeout(() => {}, 60000)'], options, done) : execFile(file, args, options, done)
        }`)
      const server = await serve(t)
      const options = { home: path.join(dir, 'home'), url: server.url, env: { NODE_OPTIONS: `--require "${file.replaceAll('\\', '/')}"` } }
      assertQuiet(await runHook(t, event('UserPromptSubmit', dir), options))
      for (const root of slow) assertQuiet(await runHook(t, event('PostToolUse', root, { tool_name: 'AskUserQuestion' }), options))
      assertQuiet(await runHook(t, edit(dir, repo.write('a.js')), options))
      const git = (...args) => execFileSync('git', args, { cwd: repo.root, encoding: 'utf8' }).trim()
      git('add', '-A')
      git('commit', '-q', '-m', '이 턴에')
      const sha = git('rev-parse', 'HEAD')

      assertQuiet(await runHook(t, event(name === 'Stop' ? 'Stop' : 'PostToolUse', dir, last), options))
      const line = server.items().flatMap((i) => i.lines).at(-1)
      assert.deepEqual([line.ownSha, line.dirty], [sha, false])
      if (name === 'Stop') assert.equal(openStore(options.home).session('S1').turnAt, null)
    })
  }
})

describe('시간', () => {
  test('Interrupt는 1초 안에 끝나고 보내지 않는다', async (t) => {
    const dir = folder(t)
    const home = path.join(dir, 'home')
    const server = await serve(t)
    const result = await runHook(t, event('Interrupt', dir), { home, url: server.url })
    assertQuiet(result)
    assert.ok(result.took < 1000, `${result.took}ms`)
    assert.equal(server.bodies.length, 0)
    assert.deepEqual(openStore(home).outbox.list().map((i) => i.session.activity), ['IDLE'])
  })

  test('보관함이 잠겨 있어도 Interrupt는 1초에 끝난다', async (t) => {
    const dir = folder(t)
    const home = path.join(dir, 'home')
    const store = openStore(home)
    fs.writeFileSync(path.join(store.dir, 'lock'), `${process.pid}-other`) // 살아 있는 훅이 쥐고 있다
    const result = await runHook(t, event('Interrupt', dir), { home })
    assertQuiet(result)
    assert.ok(result.took > 900 && result.took < 2000, `${result.took}ms`)
  })

  test('입력이 닫히지 않아도 20초에 끝난다', async (t) => {
    const dir = folder(t)
    const result = await runHook(t, '{', { home: path.join(dir, 'home'), keepOpen: true })
    assertQuiet(result)
    assert.ok(result.took > 19_000 && result.took < 22_000, `${result.took}ms`)
  })
})

test('훅 스무 개가 한꺼번에 돌아도 고친 파일이 모두 남고 토막에 같은 줄이 두 번 실리지 않는다', async (t) => {
  const repo = repoWithRemote(t)
  const home = path.join(folder(t), 'home')
  const server = await serve(t)
  const options = { home, url: server.url }
  assertQuiet(await runHook(t, event('UserPromptSubmit', repo.root), options))
  const names = Array.from({ length: 20 }, (_, i) => `src/f${i}.js`)
  const results = await Promise.all(names.map((name) => runHook(t, edit(repo.root, repo.write(name)), options)))
  results.forEach((result) => assertQuiet(result))
  const store = openStore(home)
  assert.deepEqual(store.lines().map((l) => [l.branch, Object.keys(l.files).sort()]), [['main', [...names].sort()]])

  assertQuiet(await runHook(t, event('Stop', repo.root), options))
  assert.deepEqual(store.outbox.list(), [])
  const items = server.items()
  for (const { lines } of items) assert.equal(new Set(lines.map((l) => `${l.checkout} ${l.branch}`)).size, lines.length)
  assert.deepEqual([items.at(-1).session.activity, items.at(-1).lines.map((l) => [l.branch, l.dirty])], ['IDLE', [['main', true]]])
  const seqs = items.map((i) => i.seq)
  assert.deepEqual(seqs, [...seqs].sort((a, b) => a - b))
})

test('hooks.json은 우리가 아는 사건에만 훅을 건다', () => {
  const { hooks } = JSON.parse(fs.readFileSync(path.join(__dirname, '..', 'hooks', 'hooks.json'), 'utf8'))
  const matchers = Object.fromEntries(Object.entries(hooks).map(([name, [group]]) => [name, group.matcher]))
  assert.deepEqual(matchers, {
    SessionStart: undefined,
    UserPromptSubmit: undefined,
    UserPromptExpansion: '^superpowers:',
    PreToolUse: 'AskUserQuestion',
    PostToolUse: 'Edit|Write|NotebookEdit|Skill|AskUserQuestion|mcp__plugin_symphony-record_record__report_work',
    Stop: undefined,
    StopFailure: undefined,
    Interrupt: undefined,
  })
  for (const [name, groups] of Object.entries(hooks)) {
    const command = { type: 'command', command: 'node', args: ['${CLAUDE_PLUGIN_ROOT}/scripts/hook.js'] }
    // Interrupt는 async면 claude가 기다리지 않아 적기 전에 죽는다
    assert.deepEqual(groups.map((g) => g.hooks), [[name === 'Interrupt' ? command : { ...command, async: true }]], name)
  }
})
