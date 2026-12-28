'use strict'
const assert = require('node:assert/strict')
const { spawn } = require('node:child_process')
const fs = require('node:fs')
const http = require('node:http')
const path = require('node:path')
const { describe, test } = require('node:test')
const { tempDir, remove, isolate, tempRepo } = require('./helpers/tempRepo')
const { openStore } = require('../lib/store')
const { flush } = require('../lib/send')
const { repoHash } = require('../lib/repo')

process.on('exit', isolate())

const SERVER = path.join(__dirname, '..', 'mcp', 'server.js')
const VERSION = require('../package.json').version
const TOKEN = 'swr_FAKE-token-for-tests-only-000000'
const REMOTE = 'https://git.example.com/team/shop.git'
const REPO = repoHash(REMOTE)

function folder(t) {
  const dir = tempDir()
  t.after(() => remove(dir))
  return dir
}

function shop(t) {
  const repo = tempRepo('shop')
  t.after(repo.cleanup)
  repo.git('remote', 'add', 'origin', REMOTE)
  return repo
}

/** 127.0.0.1의 서버. 어떤 답이든 받은 토큰을 되돌려 적어, 답을 그대로 옮기는 코드를 잡는다. */
async function serve(t, { status = 200, unknownRepos = [], stall = false, drop = false, body } = {}) {
  const requests = []
  const server = http.createServer((req, res) => {
    let text = ''
    req.setEncoding('utf8')
    req.on('data', (part) => { text += part })
    req.on('end', () => {
      const sent = JSON.parse(text)
      requests.push({ url: req.url, headers: req.headers, body: sent })
      if (drop) return req.socket.destroy()
      if (stall) return
      res.writeHead(status, { 'Content-Type': 'application/json' })
      const echo = req.headers.authorization
      const results = sent.items.map((i) => ({ seq: i.seq, code: 'OK' }))
      res.end(body ?? JSON.stringify(status === 200 ? { results, unknownRepos, echo } : { error: echo }))
    })
  })
  await new Promise((resolve) => { server.listen(0, '127.0.0.1', resolve) })
  t.after(() => {
    server.closeAllConnections?.()
    server.close()
  })
  return { url: `http://127.0.0.1:${server.address().port}`, requests }
}

/** 진짜 MCP 서버를 띄워 조각들을 차례로 쓰고 입력을 닫는다. 시험을 돌리는 곳의 환경과 진짜 보관함은 물려주지 않는다. */
function talk(t, chunks, { home = path.join(folder(t), 'home'), url = '', token = TOKEN, cwd, env = {} } = {}) {
  const inherited = Object.entries(process.env).filter(([name]) => !/^(CLAUDE|SYMPHONY|NODE_)/i.test(name))
  const child = spawn(process.execPath, [SERVER], {
    cwd: cwd ?? folder(t),
    env: {
      ...Object.fromEntries(inherited),
      HOME: path.dirname(home),
      USERPROFILE: path.dirname(home),
      SYMPHONY_RECORD_HOME: home,
      SYMPHONY_RECORD_SERVER_URL: url,
      SYMPHONY_RECORD_TOKEN: token,
      ...env,
    },
  })
  t.after(() => child.kill())
  let out = ''
  let err = ''
  child.stdout.setEncoding('utf8').on('data', (part) => { out += part })
  child.stderr.setEncoding('utf8').on('data', (part) => { err += part })
  const done = new Promise((resolve, reject) => {
    const late = setTimeout(() => reject(new Error('입력이 닫혔는데 서버가 끝나지 않는다')), 15_000)
    child.on('error', reject)
    child.on('close', (code) => {
      clearTimeout(late)
      if (token && !token.startsWith('${') && `${out}${err}`.includes(token)) return reject(new Error('출력에 토큰이 있다'))
      resolve({ code, out, err, replies: out.split('\n').filter(Boolean).map((line) => JSON.parse(line)) })
    })
  })
  const write = async () => {
    for (const chunk of chunks) {
      child.stdin.write(chunk)
      if (chunks.length > 1) await new Promise((resolve) => { setTimeout(resolve, 150) })
    }
    child.stdin.end()
  }
  write()
  return done
}

const request = (id, method, params) => `${JSON.stringify({ jsonrpc: '2.0', id, method, params })}\n`
const toolCall = (id, name, args) => request(id, 'tools/call', { name, arguments: args })

async function call(t, name, args, options) {
  const { code, err, replies } = await talk(t, [toolCall(1, name, args)], options)
  assert.deepEqual([code, err, replies.length], [0, '', 1])
  const { content, isError } = replies[0].result
  assert.deepEqual(content.map((c) => c.type), ['text'])
  return { text: content[0].text, isError: isError === true }
}

const check = async (t, options, args = {}) => (await call(t, 'check', args, options)).text.split('\n')
const lineOf = (lines, start) => lines.find((line) => line.startsWith(start))

describe('MCP', { concurrency: 4 }, () => {
  test('initialize: 아는 판은 그대로, 모르면 최신 것', async (t) => {
    const versions = ['2025-11-25', '2025-06-18', '2024-11-05', '2099-01-01', undefined]
    const { replies } = await talk(t, [versions.map((v, i) => request(i, 'initialize', { protocolVersion: v })).join('')])
    assert.deepEqual(replies.map((r) => r.id), [0, 1, 2, 3, 4])
    assert.deepEqual(replies.map((r) => r.result.protocolVersion),
      ['2025-11-25', '2025-06-18', '2024-11-05', '2025-11-25', '2025-11-25'])
    assert.deepEqual(replies[0].result.capabilities, { tools: {} })
    assert.deepEqual(replies[0].result.serverInfo, { name: 'record', version: VERSION })
  })

  // Node 18은 첫 fetch에서 실험 기능 경고를 낸다
  test('경고는 표준 오류에 쓰지 않는다', async (t) => {
    const noise = path.join(folder(t), 'noise.js')
    fs.writeFileSync(noise, "setImmediate(() => process.emitWarning('MARK'))\n")
    const env = { NODE_OPTIONS: `--require=${noise.replace(/\\/g, '/')}` }
    const { code, err, replies } = await talk(t, [request(1, 'ping')], { env })
    assert.deepEqual([code, err, replies.length], [0, '', 1])
  })

  test('tools/list·ping·모르는 요청·모르는 도구', async (t) => {
    const { code, replies } = await talk(t, [
      request('a', 'tools/list') + request(2, 'ping') + request(3, 'server/discover') + toolCall(4, 'nope', {}),
    ])
    assert.equal(code, 0)
    const [list, ping, unknown, tool] = replies
    assert.equal(list.id, 'a')
    assert.deepEqual(list.result.tools.map((x) => x.name), ['report_work', 'check'])
    for (const x of list.result.tools) assert.equal(x.inputSchema.type, 'object')
    assert.ok(list.result.tools[0].description.includes(
      '카탈로그 레포에서 할 일이 정해졌을 때 한 번, 다른 일로 넘어갈 때, 디자인을 시작할 때 부른다. 질문에 답만 할 때는 부르지 않는다.'))
    assert.deepEqual(ping, { jsonrpc: '2.0', id: 2, result: {} })
    assert.equal(unknown.error.code, -32601)
    assert.equal(tool.error.code, -32602)
  })

  test('알림·응답·빈 줄에는 답하지 않고, 깨진 줄은 -32700', async (t) => {
    const { code, replies } = await talk(t, [
      '{"jsonrpc":"2.0","method":"notifications/initialized"}\n{"jsonrpc":"2.0","id":9,"result":{}}\n\r\n{oops\nnull\n' +
      request(1, 'ping'),
    ])
    assert.equal(code, 0)
    assert.deepEqual(replies.map((r) => [r.id, r.error?.code]), [[null, -32700], [null, -32600], [1, undefined]])
  })

  test('두 줄이 한 덩어리로, 한 줄이 두 덩어리로(글자 가운데에서도) 와도 읽는다', async (t) => {
    const bytes = Buffer.from(toolCall(2, 'report_work', { title: '한글 제목' }).replace('\n', '\r\n'))
    const cut = bytes.indexOf(Buffer.from('글')) + 1
    const { replies } = await talk(t, [request(1, 'ping') + request(3, 'ping'), bytes.subarray(0, cut), bytes.subarray(cut)])
    assert.deepEqual(replies.map((r) => r.id), [1, 3, 2])
    assert.equal(replies[2].result.content[0].text, '기록했습니다')
  })

  test('report_work는 아무것도 적지 않고 답만 한다', async (t) => {
    const home = path.join(folder(t), 'home')
    const server = await serve(t)
    const options = { home, url: server.url }
    for (const args of [{}, { title: '제목', steps_done: 2, steps_total: 2, design: true, new_job: true }]) {
      assert.deepEqual(await call(t, 'report_work', args, options), { text: '기록했습니다', isError: false })
    }
    const over = await call(t, 'report_work', { steps_done: 3, steps_total: 2 }, options)
    assert.equal(over.isError, true)
    assert.match(over.text, /steps_done/)
    assert.equal(fs.existsSync(home), false)
    assert.equal(server.requests.length, 0)
  })
})

describe('check', { concurrency: 4 }, () => {
  test('카탈로그에 있는 레포: 빈 목록과 레포 표시로 묻는다', async (t) => {
    const repo = shop(t)
    const server = await serve(t)
    const home = path.join(folder(t), 'home')
    const lines = await check(t, { url: `${server.url}/`, home }, { folder: repo.root })
    assert.deepEqual(lines, [
      `플러그인 ${VERSION} · Node ${process.versions.node}`,
      '서버 연결: 됨',
      '토큰: 맞음',
      '이 폴더의 레포: 카탈로그에 있음',
      '못 보낸 토막: 아직 기록한 것이 없음',
      '멈춘 레포: 없음',
    ])
    const [sent] = server.requests
    assert.equal(sent.url, '/api/work-records/ingest/v1/snapshots')
    assert.equal(sent.headers.authorization, `Bearer ${TOKEN}`)
    assert.deepEqual(sent.body, { format: 1, plugin: VERSION, items: [], probe: [REPO] })
    assert.equal(fs.existsSync(home), false, '점검은 보관함을 만들지 않는다')
    assert.ok(!lines.join('\n').includes(repo.root) && !lines.join('\n').includes(REPO))
  })

  test('폴더를 안 주면 CLAUDE_PROJECT_DIR, 그것도 없으면 서버가 뜬 폴더', async (t) => {
    const repo = shop(t)
    const server = await serve(t)
    await check(t, { url: server.url, env: { CLAUDE_PROJECT_DIR: repo.root } })
    await check(t, { url: server.url, cwd: repo.root })
    assert.deepEqual(server.requests.map((r) => r.body.probe), [[REPO], [REPO]])
  })

  test('기록하지 않는 레포', async (t) => {
    const server = await serve(t, { unknownRepos: [REPO] })
    const lines = await check(t, { url: server.url }, { folder: shop(t).root })
    assert.equal(lineOf(lines, '이 폴더의 레포'), '이 폴더의 레포: 기록하지 않는 레포(카탈로그에 없거나 기본 브랜치가 없음)')
  })

  test('원격을 셀 수 없는 폴더', async (t) => {
    const server = await serve(t)
    const repo = tempRepo('local')
    t.after(repo.cleanup)
    for (const dir of [repo.root, folder(t)]) {
      const lines = await check(t, { url: server.url }, { folder: dir })
      assert.match(lineOf(lines, '이 폴더의 레포'), /^이 폴더의 레포: 원격을 셀 수 없음/)
      assert.equal(lineOf(lines, '토큰'), '토큰: 맞음')
    }
    assert.deepEqual(server.requests.map((r) => r.body.probe), [[], []])
  })

  for (const [name, condition, repoLine] of [
    ['status만', "args.includes('status')", '이 폴더의 레포: 카탈로그에 있음'],
    ['git마다', 'true', '이 폴더의 레포: 원격을 셀 수 없음(git 저장소가 아니거나 원격 주소를 셀 수 없음)'],
  ]) {
    test(`${name} 끝나지 않는 저장소면 기록하지 못한다고 말한다`, async (t) => {
      const file = path.join(folder(t), 'slow.js')
      fs.writeFileSync(file, `
        const childProcess = require('node:child_process')
        const { execFile } = childProcess
        childProcess.execFile = (file, args, options, done) => (file === 'git' && ${condition}
          ? execFile(process.execPath, ['-e', 'setTimeout(() => {}, 60000)'], options, done)
          : execFile(file, args, options, done))`)
      const server = await serve(t)
      const env = { NODE_OPTIONS: `--require "${file.replaceAll('\\', '/')}"` }
      assert.deepEqual(await check(t, { url: server.url, env }, { folder: shop(t).root }), [
        `플러그인 ${VERSION} · Node ${process.versions.node}`,
        '서버 연결: 됨',
        '토큰: 맞음',
        repoLine,
        '이 폴더의 git이 3초 안에 답하지 않아 기록하지 못함',
        '못 보낸 토막: 아직 기록한 것이 없음',
        '멈춘 레포: 없음',
      ])
    })
  }

  test('git status가 바로 실패하는 저장소에서는 느리다고 하지 않는다', async (t) => {
    const repo = shop(t)
    fs.writeFileSync(path.join(repo.root, '.git', 'index'), 'broken')
    const server = await serve(t)
    const lines = await check(t, { url: server.url }, { folder: repo.root })
    assert.equal(lineOf(lines, '이 폴더의 레포'), '이 폴더의 레포: 카탈로그에 있음')
    assert.equal(lineOf(lines, '이 폴더의 git'), undefined)
  })

  const failures = {
    '401': [{ status: 401 }, '됨', '토큰: 거절됨'],
    '404': [{ status: 404 }, '기록을 받는 주소가 없음(404) — 서버의 기록 기능이 꺼져 있거나 주소가 틀림', '토큰: 확인하지 못함'],
    '500': [{ status: 500 }, '서버가 HTTP 500로 답함', '토큰: 확인하지 못함'],
    '끊김': [{ drop: true }, '연결 안 됨', '토큰: 확인하지 못함'],
    '답을 안 함': [{ stall: true }, '5초 안에 답이 없음(주소는 맞을 수 있음 — 잠시 뒤 다시)', '토큰: 확인하지 못함'],
    '기록 서버가 아닌 200': [{ body: '<html>' }, '답이 기록 서버의 것이 아님 — 주소 확인', '토큰: 확인하지 못함'],
  }
  for (const [name, [answer, connection, token]] of Object.entries(failures)) {
    test(`${name}: 그렇다고 말하고 거절 표시와 멈춤은 그대로 둔다`, async (t) => {
      const server = await serve(t, answer)
      const home = path.join(folder(t), 'home')
      const store = openStore(home)
      await store.update(() => {
        store.rejectToken('f'.repeat(64))
        store.pause(REPO, Date.now() + 3_600_000)
      })
      const lines = await check(t, { url: server.url, home }, { folder: shop(t).root })
      assert.equal(lineOf(lines, '서버 연결'), `서버 연결: ${connection}`)
      assert.equal(lineOf(lines, '토큰'), token)
      assert.equal(lineOf(lines, '이 폴더의 레포'), '이 폴더의 레포: 확인하지 못함')
      assert.match(lineOf(lines, '멈춘 레포'), /^멈춘 레포: 1개/)
      assert.equal(store.rejectedToken(), 'f'.repeat(64))
      assert.deepEqual(Object.keys(store.paused()), [REPO])
    })
  }

  test('200이면 거절 표시를 지워 다음 보내기가 나간다', async (t) => {
    const home = path.join(folder(t), 'home')
    const store = openStore(home)
    const now = Date.now()
    await store.update(() => store.outbox.add({ id: 'S1', repo: REPO, activity: 'IDLE', activityAt: now }, { now }))
    const to = (url) => flush(store, { serverUrl: url, token: TOKEN, pluginVersion: VERSION, now })
    const refusing = await serve(t, { status: 401 })
    assert.equal((await to(refusing.url)).status, 401)
    const server = await serve(t)
    assert.equal((await to(server.url)).status, 'rejected')
    const lines = await check(t, { url: server.url, home }, { folder: folder(t) })
    assert.equal(lineOf(lines, '토큰'), '토큰: 맞음')
    assert.match(lineOf(lines, '못 보낸 토막'), /^못 보낸 토막: 1개, 가장 오래된 것 \d{4}-\d{2}-\d{2} \d{2}:\d{2}$/)
    assert.equal((await to(server.url)).status, 200)
    assert.deepEqual(store.outbox.list(), [])
  })

  test('카탈로그에 있다고 하면 그 레포의 멈춤만 푼다', async (t) => {
    const home = path.join(folder(t), 'home')
    const store = openStore(home)
    const other = 'b'.repeat(64)
    await store.update(() => store.pause([REPO, other], Date.now() + 3_600_000))
    const server = await serve(t)
    const lines = await check(t, { url: server.url, home }, { folder: shop(t).root })
    assert.match(lineOf(lines, '멈춘 레포'), /^멈춘 레포: 1개/)
    assert.deepEqual(Object.keys(store.paused()), [other])
    assert.ok(!lines.join('\n').includes(other))
  })

  test('기록하지 않는 레포의 멈춤은 그대로 둔다', async (t) => {
    const home = path.join(folder(t), 'home')
    const store = openStore(home)
    await store.update(() => store.pause(REPO, Date.now() + 3_600_000))
    const server = await serve(t, { unknownRepos: [REPO] })
    const lines = await check(t, { url: server.url, home }, { folder: shop(t).root })
    assert.match(lineOf(lines, '멈춘 레포'), /^멈춘 레포: 1개/)
    assert.deepEqual(Object.keys(store.paused()), [REPO])
  })

  test('보관함의 잠금을 못 잡으면 반영하지 못했다고 말한다', async (t) => {
    const home = path.join(folder(t), 'home')
    const store = openStore(home)
    await store.update(() => store.rejectToken('f'.repeat(64)))
    fs.writeFileSync(path.join(home, 'lock'), `${process.pid}-held`) // 살아 있는 프로세스의 새 잠금
    const server = await serve(t)
    const lines = await check(t, { url: server.url, home }, { folder: folder(t) })
    assert.equal(lineOf(lines, '토큰'), '토큰: 맞음')
    assert.ok(lines.includes('보관함에 반영하지 못함 — 잠시 뒤 다시 점검'), lines.join('\n'))
    assert.equal(store.rejectedToken(), 'f'.repeat(64))
  })

  test('읽을 수 없는 보관함: 그렇다고 말하고 경로를 찍지 않는다', async (t) => {
    const home = path.join(folder(t), 'home')
    fs.writeFileSync(home, '')
    const server = await serve(t)
    const lines = await check(t, { url: server.url, home }, { folder: folder(t) })
    assert.equal(lineOf(lines, '못 보낸 토막'), '못 보낸 토막: 보관함을 읽을 수 없음')
    assert.equal(lineOf(lines, '토큰'), '토큰: 맞음')
    assert.ok(!lines.join('\n').includes(home))
  })

  for (const [name, url, token] of [
    ['빈 값', '', ''],
    ['바뀌지 않은 자리표', '${user_config.server_url}', '${user_config.token}'],
  ]) {
    test(`설정이 ${name}이면 묻지 않고 넣는 법을 말한다`, async (t) => {
      const lines = await check(t, { url, token })
      assert.equal(lineOf(lines, '서버 연결'), '서버 연결: 주소가 비어 있음')
      assert.equal(lineOf(lines, '토큰'), '토큰: 비어 있음')
      assert.ok(lines.some((line) => line.includes('claude plugin configure symphony-record@symphony')))
    })
  }

  test('토큰만 비었으면 서버에 묻지 않는다', async (t) => {
    const server = await serve(t)
    const lines = await check(t, { url: server.url, token: '' })
    assert.equal(lineOf(lines, '토큰'), '토큰: 비어 있음')
    assert.equal(server.requests.length, 0)
  })

  test('https가 아닌 주소', async (t) => {
    const lines = await check(t, { url: 'http://user:FAKEpass@symphony.example.com?key=FAKEkey' })
    assert.match(lineOf(lines, '서버 연결'), /주소가 틀림/)
    assert.doesNotMatch(lines.join('\n'), /FAKEpass|FAKEkey/)
  })

  test('Node 18 미만은 표시한다', () => {
    const { versionLine } = require('../mcp/server')
    assert.equal(versionLine('1.0.0', '18.0.0'), '플러그인 1.0.0 · Node 18.0.0')
    assert.equal(versionLine('1.0.0', '16.20.2'), '플러그인 1.0.0 · Node 16.20.2 — Node 18 이상이 필요합니다')
  })
})
