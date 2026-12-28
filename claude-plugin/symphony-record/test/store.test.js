'use strict'
const { spawn } = require('node:child_process')
const assert = require('node:assert/strict')
const crypto = require('node:crypto')
const fs = require('node:fs')
const path = require('node:path')
const { test } = require('node:test')
const { tempDir, remove } = require('./helpers/tempRepo')
const { openStore } = require('../lib/store')
const LIMITS = require('../lib/limits')

const MIN = 60_000
const DAY = 24 * 60 * MIN
const CASES = require('../contract/outbox.json')

function tempStore(t) {
  const dir = tempDir()
  t.after(() => remove(dir))
  return openStore(path.join(dir, 'home'))
}

/** 잠금 안에서 하고 결과를 준다. */
async function within(store, work) {
  let result
  assert.equal(await store.update(() => { result = work() }), true)
  return result
}

const SIGNAL_FIELD = {
  interview: 'interviewAt', plan: 'planWrittenAt', exec: 'planExecAt', newjob: 'newJobAt', report: 'reportAt',
}
const OPENS = new Set(['interview', 'exec', 'newjob'])

/** 토막 하나에 같은 줄이 두 번 있으면 서버가 막지 않는다. */
function assertDistinctLines(items) {
  for (const item of items) {
    const places = item.lines.map((l) => `${l.checkout}\0${l.branch}`)
    assert.equal(new Set(places).size, places.length, '한 토막에 같은 줄이 둘')
  }
}

/** 순번을 크기 순서(1부터)로 바꾼다. 줄의 순번은 같은 줄끼리만 견준다. */
function ranked(items) {
  const rank = (values) => {
    const sorted = [...new Set(values)].sort((a, b) => a - b)
    return (v) => sorted.indexOf(v) + 1
  }
  const itemRank = rank(items.map((i) => i.seq))
  const place = (l) => `${l.checkout}\0${l.branch}`
  const lineRanks = new Map()
  for (const l of items.flatMap((i) => i.lines)) {
    if (!lineRanks.has(place(l))) {
      lineRanks.set(place(l), rank(items.flatMap((i) => i.lines).filter((o) => place(o) === place(l)).map((o) => o.seq)))
    }
  }
  return items.map((i) => ({
    seq: itemRank(i.seq),
    session: i.session,
    lines: i.lines.map((l) => ({ ...l, seq: lineRanks.get(place(l))(l.seq) })),
  }))
}

const byPlace = (a, b) => (`${a.checkout}\0${a.branch}` < `${b.checkout}\0${b.branch}` ? -1 : 1)
const sortedLines = (items) => items.map((i) => ({ ...i, lines: [...i.lines].sort(byPlace) }))

for (const c of CASES) {
  test(`토막 사례 ${c.name}`, async (t) => {
    const store = tempStore(t)
    const sessions = {}
    const sent = []
    for (const e of c.events) {
      if (e.sent) {
        await within(store, () => {
          for (const item of store.outbox.list()) {
            sent.push(item)
            store.outbox.remove(item)
          }
        })
        continue
      }
      // 훅이 하는 두 번과 같다: 신호를 먼저 적고, 그다음에 git에서 본 줄을 싣는다.
      const now = e.at * MIN
      const session = (sessions[e.session] ??= { id: e.session })
      if (SIGNAL_FIELD[e.signal]) session[SIGNAL_FIELD[e.signal]] = e.at
      const opens = OPENS.has(e.signal)
      const order = await within(store, () => store.outbox.add({ ...session }, { opens, now }))
      if (e.observed.length) {
        await within(store, () => {
          const lines = e.observed.map((l) => ({ ...l, seq: store.nextSeq(now) }))
          store.outbox.observe({ ...session }, lines, { opened: opens ? order : undefined, now })
        })
      }
    }
    assertDistinctLines(sent)
    const orders = sent.map((i) => i.order)
    assert.deepEqual(orders, [...orders].sort((a, b) => a - b), '만들어진 순서로 나간다')
    assert.deepEqual(sortedLines(ranked(sent)), sortedLines(c.expectedItems))
  })
}

/** 한 줄을 본 신호 하나. */
const work = (extra) => ({ checkout: 'X', branch: 'main', session: 'S1', dirty: false, ...extra })
async function signal(store, session, seen, { opens = false, now }) {
  const order = await within(store, () => store.outbox.add(session, { opens, now }))
  await within(store, () => store.outbox.observe(session, [{ ...seen, seq: store.nextSeq(now) }], { opened: opens ? order : undefined, now }))
}
const shape = (items) => items.map((i) => [i.session.newJobAt, ...i.lines.map((l) => [l.editedAt, l.ownSha])])

test('끊긴 채 새 일을 거듭 시작해도 일마다 끝난 값이 남는다', async (t) => {
  const store = tempStore(t)
  await signal(store, { id: 'S1', newJobAt: 40 }, work({ editedAt: 10, ownSha: 'c1', ownAt: 20 }), { opens: true, now: 1000 })
  // 둘째 일을 고치고 커밋하기까지 한 번도 보지 못했고, 셋째 일을 시작하며 처음 본다
  await signal(store, { id: 'S1', newJobAt: 60 }, work({ editedAt: 45, ownSha: 'c2', ownAt: 50 }), { opens: true, now: 1000 })
  await signal(store, { id: 'S1', newJobAt: 60 }, work({ editedAt: 65, dirty: true, ownSha: 'c2', ownAt: 50 }), { now: 1000 })
  const items = store.outbox.list()
  assert.deepEqual(shape(items), [[40, [10, 'c1']], [40, [45, 'c2']], [60, [65, 'c2']]])
  const orders = items.map((i) => i.order)
  assert.equal(new Set(orders).size, orders.length)
})

test('끼운 토막이 가득 차도 그 토막을 덮어쓰지 않는다', async (t) => {
  const store = tempStore(t)
  const job = async (newJobAt, ...folders) => {
    const session = { id: 'S1', newJobAt }
    const opened = await within(store, () => store.outbox.add(session, { opens: true, now: 1000 }))
    for (const lines of folders) {
      await within(store, () => store.outbox.observe(session, lines.map((l) => ({ ...l, seq: store.nextSeq(1000) })), { opened, now: 1000 }))
    }
  }
  const full = (editedAt) => Array.from({ length: LIMITS.linesPerItem }, (_, i) => work({ branch: `b${i}`, editedAt }))
  await job(40, full(10))
  await job(60, full(45), [work({ checkout: 'Y', editedAt: 45 })])
  const between = store.outbox.list().filter((i) => i.session.newJobAt === 40 && i.lines.some((l) => l.editedAt === 45))
  assert.ok(between.some((i) => i.lines.length === LIMITS.linesPerItem))
})

test('한 일이 없는 줄 값은 새 일의 값으로 덮는다', async (t) => {
  const store = tempStore(t)
  await signal(store, { id: 'S1', newJobAt: 40 }, work(), { opens: true, now: 1000 })
  await signal(store, { id: 'S1', newJobAt: 40 }, work({ editedAt: 45, dirty: true }), { now: 1000 })
  assert.deepEqual(shape(store.outbox.list()), [[40, [45, undefined]]])
})

test('들고 있는 앞 토막은 앞일의 값을 대신 전하지 않는다', async (t) => {
  const store = tempStore(t)
  await signal(store, { id: 'S1', reportAt: 5 }, work({ editedAt: 4, dirty: true }), { now: 1000 })
  await within(store, () => {
    const [item] = store.outbox.list()
    store.outbox.save({ ...item, held: item.seq })
  })
  await signal(store, { id: 'S1', reportAt: 5, newJobAt: 40 }, work({ editedAt: 10, ownSha: 'c1', ownAt: 20 }), { opens: true, now: 1000 })
  await signal(store, { id: 'S1', reportAt: 5, newJobAt: 40 }, work({ editedAt: 45, dirty: true, ownSha: 'c1', ownAt: 20 }), { now: 1000 })
  assert.deepEqual(shape(store.outbox.list()).slice(1), [[40, [10, 'c1']], [40, [45, 'c1']]])
})

test('20줄이 넘으면 같은 세션 값으로 토막을 하나 더 연다', async (t) => {
  const store = tempStore(t)
  const session = { id: 'S1', interviewAt: 5 }
  await within(store, () => {
    store.outbox.add(session, { now: 10 })
    const lines = Array.from({ length: 23 }, (_, i) => ({ checkout: 'X', branch: `b${i}`, dirty: false, seq: store.nextSeq(10) }))
    store.outbox.observe(session, lines, { now: 10 })
  })
  const items = store.outbox.list()
  assert.deepEqual(items.map((i) => i.lines.length), [LIMITS.linesPerItem, 3])
  assert.deepEqual(items.map((i) => i.session), [session, session])
  assert.ok(items[0].seq < items[1].seq)
})

const fileOf = (store, folder) => path.join(store.dir, folder, fs.readdirSync(path.join(store.dir, folder)).filter((f) => f.endsWith('.json'))[0])
const cutInHalf = (file) => fs.writeFileSync(file, fs.readFileSync(file, 'utf8').slice(0, 25))

async function filled(store) {
  await within(store, () => {
    store.saveLine({ checkout: 'c1', branch: 'main', files: { 'a.js': 1 }, seq: store.nextSeq(1000) })
    store.saveSession({ id: 'S1', startedAt: 1 })
    store.outbox.add({ id: 'S1' }, { now: 1000 })
  })
}

test('깨진 상태 파일', async (t) => {
  const breakage = {
    줄: (store) => cutInHalf(fileOf(store, 'lines')),
    상태: (store) => fs.writeFileSync(path.join(store.dir, 'state.json'), '{"seq": 10'),
    토막: (store) => cutInHalf(fileOf(store, 'outbox')),
    세션: (store) => cutInHalf(fileOf(store, 'sessions')),
    '모두 배열': (store) => ['lines', 'outbox', 'sessions'].forEach((f) => fs.writeFileSync(fileOf(store, f), '[]')),
    '빈 상태': (store) => fs.writeFileSync(path.join(store.dir, 'state.json'), ''),
  }
  for (const [name, broken] of Object.entries(breakage)) {
    await t.test(name, async (t) => {
      const store = tempStore(t)
      await filled(store)
      const before = await within(store, () => store.nextSeq(1000))
      broken(store)
      const again = openStore(store.dir)
      assert.equal(again.secret, store.secret, 'id가 그대로라 같은 폴더가 같은 표시를 갖는다')
      const after = await within(again, () => {
        again.line({ checkout: 'c1', branch: 'main' })
        again.session('S1')
        again.outbox.list()
        return again.nextSeq(1000)
      })
      // 상태가 사라지면 남은 파일의 가장 큰 순번에서 잇는다
      const floor = name.includes('상태') ? before - 1 : before
      assert.ok(after > floor, `${after} > ${floor}`)
      await filled(again)
      assert.equal(again.outbox.list().length, 1)
      assert.deepEqual(again.line({ checkout: 'c1', branch: 'main' }).files, { 'a.js': 1 })
    })
  }
  await t.test('깨진 파일은 .bad로 남는다', async (t) => {
    const store = tempStore(t)
    await filled(store)
    const file = fileOf(store, 'lines')
    cutInHalf(file)
    assert.equal(store.line({ checkout: 'c1', branch: 'main' }), null, '잠금 밖에서는 읽기만 한다')
    assert.ok(fs.existsSync(file))
    await within(store, () => assert.equal(store.line({ checkout: 'c1', branch: 'main' }), null))
    assert.ok(fs.existsSync(`${file}.bad`))
  })
})

test('순번은 시계가 뒤로 가도 커진다', async (t) => {
  const store = tempStore(t)
  const seqs = await within(store, () => [store.nextSeq(5000), store.nextSeq(5000), store.nextSeq(10), store.nextSeq(9000)])
  assert.deepEqual(seqs, [5000, 5001, 5002, 9000])
  assert.throws(() => store.nextSeq(1), '순번은 잠금 안에서만 딴다')
})

const CHILD = `
const { openStore } = require(process.argv[1])
const store = openStore(process.argv[2])
const name = process.argv[3]
;(async () => {
  for (let i = 0; i < 3; i++) {
    const ok = await store.update(() => {
      const place = { checkout: 'c1', branch: 'main' }
      const line = store.line(place) ?? { ...place, files: {}, seqs: [] }
      line.files[name] = i
      line.seq = store.nextSeq(1000)
      line.seqs.push(line.seq)
      store.saveLine(line)
      const session = { id: 'S' + (Number(name) % 3) }
      store.outbox.add(session, { now: 1000, opens: i === 1 })
      store.outbox.observe(session, [{ ...place, seq: line.seq }], { now: 1000 })
    })
    if (!ok) process.exit(3)
  }
})()
`

function child(code, args) {
  return new Promise((resolve) => {
    const p = spawn(process.execPath, ['-e', code, ...args], { stdio: ['ignore', 'pipe', 'pipe'], windowsHide: true })
    let out = ''
    p.stdout.on('data', (d) => { out += d })
    p.stderr.on('data', (d) => { out += d })
    p.on('close', (code) => resolve({ code, out }))
  })
}

test('동시에 쓰는 훅 20개', async (t) => {
  const store = tempStore(t)
  const lib = path.join(__dirname, '..', 'lib', 'store.js')
  const names = Array.from({ length: 20 }, (_, i) => String(i))
  const results = await Promise.all(names.map((n) => child(CHILD, [lib, store.dir, n])))
  assert.deepEqual(results, names.map(() => ({ code: 0, out: '' })))
  const line = store.line({ checkout: 'c1', branch: 'main' })
  assert.deepEqual(Object.keys(line.files).sort(), [...names].sort())
  assert.equal(line.seqs.length, 60)
  assert.equal(new Set(line.seqs).size, 60, '순번이 겹치지 않는다')
  const items = store.outbox.list()
  assertDistinctLines(items)
  assert.equal(new Set(items.map((i) => i.seq)).size, items.length)
  const lineSeqs = items.flatMap((i) => i.lines.map((l) => l.seq))
  assert.deepEqual(lineSeqs, [...lineSeqs].sort((a, b) => a - b), '보내는 순서로 줄의 번호가 작아지지 않는다')
  assert.deepEqual(fs.readdirSync(store.dir).sort(), ['id', 'lines', 'outbox', 'sessions', 'state.json'])
})

const DEAD_PID = 2 ** 30

async function lockHeldBy(store, pid, ageMs) {
  const file = path.join(store.dir, 'lock')
  fs.writeFileSync(file, `${pid}-other`)
  const at = new Date(Date.now() - ageMs)
  fs.utimesSync(file, at, at)
  const started = performance.now()
  const ok = await store.update(() => store.saveSession({ id: 'S1' }))
  return { ok, ms: performance.now() - started }
}

test('낡은 잠금을 빼앗는다', async (t) => {
  await t.test('10초가 지났으면 바로', async (t) => {
    const { ok, ms } = await lockHeldBy(tempStore(t), process.pid, 11_000)
    assert.equal(ok, true)
    assert.ok(ms < 1000, `${ms}ms`)
  })
  await t.test('시계가 뒤로 가서 앞날의 잠금이어도', async (t) => {
    assert.equal((await lockHeldBy(tempStore(t), process.pid, -11_000)).ok, true)
  })
  await t.test('잡은 프로세스가 죽었으면 10초를 기다리지 않는다', async (t) => {
    const { ok, ms } = await lockHeldBy(tempStore(t), DEAD_PID, 0)
    assert.equal(ok, true)
    assert.ok(ms < 1000, `${ms}ms`)
  })
  await t.test('살아 있는 프로세스의 새 잠금이면 5초 뒤에 이번 신호를 버린다', async (t) => {
    const store = tempStore(t)
    const { ok, ms } = await lockHeldBy(store, process.pid, 0)
    assert.equal(ok, false)
    assert.ok(ms >= 4900 && ms < 7000, `${ms}ms`)
    assert.equal(store.session('S1'), null)
    assert.ok(fs.existsSync(path.join(store.dir, 'lock')), '남의 잠금은 지우지 않는다')
  })
})

test('보내다 죽은 훅의 잠금은 다음 훅이 바로 이어받는다', async (t) => {
  const store = tempStore(t)
  const file = path.join(store.dir, 'send.lock')
  fs.writeFileSync(file, `${DEAD_PID}-other`)
  const lock = await store.lockSending()
  assert.ok(lock)
  assert.equal(await store.lockSending(), null, '살아 있으면 기다리지 않고 돌아간다')
  lock.release()
  assert.ok(!fs.existsSync(file))
})

/** 잠금 파일에 내용을 쓰는 도중에 죽은 훅. 파일만 생기고 내용은 없다. */
const DIE_WRITING = `
const fs = require('node:fs')
const { writeFileSync } = fs
fs.writeFileSync = (file, text, options) => {
  if (!require('node:path').basename(file).startsWith(process.argv[3])) return writeFileSync(file, text, options)
  writeFileSync(file, '', options)
  process.exit(7)
}
const store = require(process.argv[1]).openStore(process.argv[2])
if (process.argv[4] === 'send') store.lockSending()
else store.update(() => {})
`

test('잠금을 쓰다 죽은 훅은 주인 모르는 빈 잠금을 남기지 않는다', async (t) => {
  const lib = path.join(__dirname, '..', 'lib', 'store.js')
  for (const [name, { how = 'update', stale } = {}] of [['lock'], ['send.lock', { how: 'send' }], ['lock.steal', { stale: true }]]) {
    await t.test(name, async (t) => {
      const store = tempStore(t)
      if (stale) fs.writeFileSync(path.join(store.dir, 'lock'), `${DEAD_PID}-gone`)
      assert.equal((await child(DIE_WRITING, [lib, store.dir, name, how])).code, 7)
      assert.ok(!fs.existsSync(path.join(store.dir, name)))
      const started = performance.now()
      assert.ok(how === 'send' ? await store.lockSending() : await store.update(() => store.saveSession({ id: 'S1' })))
      assert.ok(performance.now() - started < 1000)
    })
  }
  await t.test('남은 임시 파일은 세션을 열 때 치운다', async (t) => {
    const store = tempStore(t)
    const old = new Date(Date.now() - LIMITS.lockStaleMs - 1000)
    for (const name of ['lock.1.tmp', 'send.lock.22.tmp', 'lock.steal.3.tmp', 'id.4.tmp']) {
      fs.writeFileSync(path.join(store.dir, name), '')
      fs.utimesSync(path.join(store.dir, name), old, old)
    }
    fs.writeFileSync(path.join(store.dir, 'lock.5.tmp'), '') // 지금 잠금을 잡으려는 훅
    await within(store, () => store.purge(Date.now()))
    assert.deepEqual(fs.readdirSync(store.dir).sort(), ['id', 'lines', 'lock.5.tmp', 'outbox', 'sessions'])
  })
})

/** 다른 프로그램이 `name` 파일을 쥐고 있는 것처럼 만든다. `release`를 부를 때까지 그 파일은 바뀌지 않는다. */
function hold(t, name) {
  const { renameSync } = fs
  fs.renameSync = (from, to) => {
    if (path.basename(to) === name) throw Object.assign(new Error('EBUSY'), { code: 'EBUSY' })
    return renameSync(from, to)
  }
  const release = () => { fs.renameSync = renameSync }
  t.after(release)
  return release
}

test('잠금은 됐는데 임시 파일을 못 지워도 잠금을 잡은 것이다', async (t) => {
  /** 다른 프로그램이 `ms` 동안 쥐어, 이름이 `held`에 맞는 파일을 못 지운다. */
  function block(t, held, ms = Infinity) {
    const { unlinkSync } = fs
    const until = performance.now() + ms
    fs.unlinkSync = (file) => {
      if (performance.now() < until && held.test(path.basename(file))) throw Object.assign(new Error('EBUSY'), { code: 'EBUSY' })
      return unlinkSync(file)
    }
    const release = () => { fs.unlinkSync = unlinkSync }
    t.after(release)
    return release
  }
  const temporary = (store) => fs.readdirSync(store.dir).filter((name) => name.endsWith('.tmp'))

  await t.test('이어서 적고, 남은 임시 파일은 다음에 적는 것을 막지 않는다', async (t) => {
    const store = tempStore(t)
    const release = block(t, /\.tmp$/)
    const started = performance.now()
    for (const id of ['S1', 'S2']) assert.equal(await store.update(() => store.saveSession({ id })), true)
    await within(store, () => store.purge(Date.now() + LIMITS.keepMs))
    assert.ok(performance.now() - started < LIMITS.lockWaitMs)
    assert.ok(temporary(store).length > 0)
    release()
    const old = new Date(Date.now() - LIMITS.lockStaleMs - 1000)
    for (const name of temporary(store)) fs.utimesSync(path.join(store.dir, name), old, old)
    await within(store, () => store.purge(Date.now()))
    assert.deepEqual(temporary(store), [])
  })
  await t.test('살아 있는 잠금과 한 몸인 임시 파일을 덮어쓰지 않는다', async (t) => {
    const store = tempStore(t)
    const release = block(t, /\.tmp$/)
    const lock = await store.lockSending()
    assert.ok(lock)
    assert.equal(temporary(store).length, 1)
    assert.equal(await store.lockSending(), null)
    assert.ok(lock.touch(), '아직 내 잠금이다')
    release()
    assert.equal(await store.lockSending(), null)
    assert.ok(lock.touch())
    lock.release()
    assert.ok(await store.lockSending())
  })
  await t.test('잠금과 임시 파일이 함께 잠깐 막혀도 적은 것은 적은 것이다', async (t) => {
    const store = tempStore(t)
    block(t, /^lock/, 1500)
    assert.equal(await store.update(() => store.saveSession({ id: 'S1' })), true)
    assert.ok(!fs.existsSync(path.join(store.dir, 'lock')))
  })
})

test('다른 프로그램이 보관함 파일을 쥐고 있는 동안', async (t) => {
  await t.test('풀릴 때까지 5초는 기다렸다 적는다', async (t) => {
    const store = tempStore(t)
    const release = hold(t, 'S2.json')
    assert.equal(await store.update(() => store.saveSession({ id: 'S2', n: 1 })), true)
    assert.ok(fs.existsSync(path.join(store.dir, 'journal.json')), '적다 막힌 것은 저널에 남는다')
    setTimeout(release, 1500)
    assert.equal(await store.update(() => store.saveSession({ id: 'S1' })), true)
    assert.deepEqual([store.session('S1'), store.session('S2')], [{ id: 'S1' }, { id: 'S2', n: 1 }])
    assert.ok(!fs.existsSync(path.join(store.dir, 'lock')))
  })
  await t.test('그래도 안 풀리면 잠금을 못 잡은 때처럼 이번 신호를 버린다', async (t) => {
    const store = tempStore(t)
    const release = hold(t, 'S2.json')
    await store.update(() => store.saveSession({ id: 'S2', n: 1 }))
    const started = performance.now()
    assert.equal(await store.update(() => store.saveSession({ id: 'S1' })), false)
    const took = performance.now() - started
    assert.ok(took >= 4500 && took < 7000, `${took}ms`)
    release()
    await within(store, () => {})
    assert.deepEqual([store.session('S1'), store.session('S2')], [null, { id: 'S2', n: 1 }], '앞 훅의 것은 남는다')
  })
})

test('쓰기 직전에 잠금을 빼앗겼으면 처음부터 다시 한다', async (t) => {
  const store = tempStore(t)
  let runs = 0
  const ok = await store.update(() => {
    runs++
    const seen = store.session('S1')
    if (runs === 1) {
      // 이 사이에 다른 프로세스가 잠금을 빼앗아 쓰고 나갔다
      fs.writeFileSync(path.join(store.dir, 'sessions', 'S1.json'), '{"id":"S1","n":7}')
      fs.unlinkSync(path.join(store.dir, 'lock'))
    }
    store.saveSession({ ...seen, id: 'S1', mine: true })
  })
  assert.equal(ok, true)
  assert.equal(runs, 2)
  assert.deepEqual(store.session('S1'), { id: 'S1', n: 7, mine: true })
})

/** 파일을 바꾸는 `n`번째 호출에서 프로세스가 죽은 것처럼 만든다. 죽은 뒤에는 어떤 호출도 되지 않는다. */
function dieAt(n) {
  const names = ['writeFileSync', 'linkSync', 'copyFileSync', 'renameSync', 'unlinkSync']
  const real = names.map((name) => fs[name])
  let calls = 0
  names.forEach((name, i) => {
    fs[name] = (...args) => {
      if (++calls >= n) throw new Error('죽음')
      return real[i](...args)
    }
  })
  return () => {
    names.forEach((name, i) => { fs[name] = real[i] })
    return calls
  }
}

test('어느 단계에서 죽어도 앞 상태 아니면 새 상태다', async (t) => {
  const write = (store) => store.update(() => {
    store.saveLine({ checkout: 'c1', branch: 'main', v: 'new' })
    store.saveSession({ id: 'S1', v: 'new' })
    store.outbox.remove(store.outbox.list()[0])
    store.outbox.add({ id: 'S1', v: 'new' }, { now: 2000 })
  })
  const seen = new Set()
  let n = 1
  for (; ; n++) {
    const store = tempStore(t)
    await within(store, () => {
      store.saveLine({ checkout: 'c1', branch: 'main', v: 'old' })
      store.saveSession({ id: 'S1', v: 'old' })
      store.outbox.add({ id: 'S1', v: 'old' }, { now: 1000 })
    })
    const revive = dieAt(n)
    await write(store).catch(() => {})
    const calls = revive()
    if (calls < n) break
    const lock = path.join(store.dir, 'lock')
    if (fs.existsSync(lock)) fs.writeFileSync(lock, `${DEAD_PID}-gone`)
    const after = openStore(store.dir)
    const state = await within(after, () => ({
      line: after.line({ checkout: 'c1', branch: 'main' }).v,
      session: after.session('S1').v,
      items: after.outbox.list().map((i) => i.session.v).join(),
      seq: after.nextSeq(1),
    }))
    assert.equal(state.line, state.session, `${n}번째`)
    assert.equal(state.line, state.items, `${n}번째`)
    assert.ok(state.seq > (state.line === 'new' ? 2000 : 1000), `${n}번째`)
    assert.deepEqual(fs.readdirSync(store.dir).filter((f) => /lock|journal\.json$/.test(f)), [], `${n}번째`)
    seen.add(state.line)
  }
  assert.ok(n > 8, `단계 ${n}개`)
  assert.deepEqual([...seen].sort(), ['new', 'old'])
})

test('30일 지난 토막과 세션을 버린다', async (t) => {
  const store = tempStore(t)
  const now = 100 * DAY
  await within(store, () => {
    store.outbox.add({ id: 'old' }, { now: now - 31 * DAY })
    store.outbox.add({ id: 'recent' }, { now: now - 29 * DAY })
    store.outbox.add({ id: 'edited' }, { now: now - 40 * DAY })
    store.outbox.add({ id: 'edited' }, { now })
    store.saveSession({ id: 'old', seenAt: now - 31 * DAY })
    store.saveSession({ id: 'recent', seenAt: now - 29 * DAY })
  })
  await within(store, () => store.purge(now))
  assert.deepEqual(store.outbox.list().map((i) => i.session.id), ['recent', 'edited'])
  assert.deepEqual(store.sessions().map((s) => s.id), ['recent'])
})

test('멈춘 레포는 때가 되면 풀린다', async (t) => {
  const store = tempStore(t)
  const repo = crypto.createHash('sha256').update('r').digest('hex')
  await within(store, () => store.pause(repo, 5000))
  assert.deepEqual(store.paused(4999), { [repo]: 5000 })
  assert.deepEqual(store.paused(5000), {})
  await within(store, () => store.unpause(repo))
  assert.deepEqual(store.paused(1), {})
})

test('못 보낸 토막의 수와 가장 오래된 때', async (t) => {
  const store = tempStore(t)
  assert.deepEqual(store.outbox.summary(), { count: 0, oldestAt: null })
  await within(store, () => {
    store.outbox.add({ id: 'S1' }, { now: 1000 })
    store.outbox.add({ id: 'S2' }, { now: 2000 })
    store.outbox.add({ id: 'S1' }, { now: 3000 })
  })
  assert.deepEqual(store.outbox.summary(), { count: 2, oldestAt: 1000 })
})
