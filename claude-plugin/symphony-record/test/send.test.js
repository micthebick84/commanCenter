'use strict'
const assert = require('node:assert/strict')
const fs = require('node:fs')
const http = require('node:http')
const path = require('node:path')
const { describe, test } = require('node:test')
const { tempDir, remove } = require('./helpers/tempRepo')
const { openStore } = require('../lib/store')
const { flush, post } = require('../lib/send')

const TOKEN = 'swr_FAKE-token-for-tests-only-000000'
const DAY = 24 * 60 * 60_000
const NOW = 1_800_000_000_000
const REPO = 'a'.repeat(64)
const OTHER = 'b'.repeat(64)

/** 127.0.0.1의 서버. `answer(body, 번째)`가 `{ status, reply }`를 주거나, 응답을 직접 쓰고 아무것도 주지 않는다. */
async function serve(t, answer = (body) => ok(body)) {
  const requests = []
  const server = http.createServer((req, res) => {
    let text = ''
    req.setEncoding('utf8')
    req.on('data', (part) => { text += part })
    req.on('end', async () => {
      const body = text && JSON.parse(text)
      requests.push({ method: req.method, url: req.url, headers: req.headers, text, body })
      const result = await answer(body, requests.length, res)
      if (!result) return
      res.writeHead(result.status, { 'Content-Type': 'application/json', ...result.headers })
      res.end(typeof result.reply === 'string' ? result.reply : JSON.stringify(result.reply ?? {}))
    })
  })
  await new Promise((resolve) => { server.listen(0, '127.0.0.1', resolve) })
  t.after(() => {
    server.closeAllConnections?.()
    server.close()
  })
  return { url: `http://127.0.0.1:${server.address().port}`, requests, seqs: () => requests.map((r) => r.body.items.map((i) => i.seq)) }
}

const ok = (body, unknownRepos = []) =>
  ({ status: 200, reply: { results: (body.items ?? []).map((i) => ({ seq: i.seq, code: 'OK' })), unknownRepos } })
const codes = (...list) => (body) =>
  ({ status: 200, reply: { results: list.map((code, i) => ({ seq: body.items[i].seq, code })), unknownRepos: [] } })

function tempStore(t) {
  const dir = tempDir()
  t.after(() => remove(dir))
  return openStore(path.join(dir, 'home'))
}

const line = (n, extra) => ({
  seq: n, repo: REPO, checkout: 'c'.repeat(32), branch: `b${n}`, session: 'S1', editedAt: n, dirty: true, ...extra,
})

/** 세션마다 토막 하나씩. */
async function fill(store, count, { session = {}, lines = () => [] } = {}) {
  await store.update(() => {
    for (let i = 1; i <= count; i++) {
      const order = store.outbox.add({ id: `S${i}`, repo: REPO, activity: 'WORKING', activityAt: i, ...session }, { now: NOW + i })
      if (lines(i).length) store.outbox.observe({ id: `S${i}` }, lines(i), { opened: order, now: NOW + i })
    }
  })
  return store.outbox.list()
}

const send = (store, serverUrl, extra) => flush(store, { serverUrl, token: TOKEN, pluginVersion: '1.2.3', now: NOW, ...extra })
const orders = (store) => store.outbox.list().map((i) => i.order)

describe('보내기', { concurrency: 4 }, () => {
  test('주소·머리·본문의 모양', async (t) => {
    const server = await serve(t)
    const store = tempStore(t)
    const [item] = await fill(store, 1, { lines: () => [line(5)] })
    assert.deepEqual(await send(store, `${server.url}/`), { status: 200 })
    const [request] = server.requests
    assert.deepEqual([request.method, request.url], ['POST', '/api/work-records/ingest/v1/snapshots'])
    assert.equal(request.headers.authorization, `Bearer ${TOKEN}`)
    assert.match(request.headers['content-type'], /^application\/json/)
    assert.deepEqual(request.body, {
      format: 1, plugin: '1.2.3', items: [{ seq: item.seq, session: item.session, lines: [line(5)] }],
    })
    assert.deepEqual(store.outbox.list(), [])
  })

  test('만들어진 순서로 20건씩', async (t) => {
    const server = await serve(t)
    const store = tempStore(t)
    await fill(store, 45)
    // 먼저 만든 토막이 나중에 바뀌어 순번이 가장 커도 먼저 나간다
    await store.update(() => store.outbox.add({ id: 'S1', repo: REPO, activity: 'IDLE', activityAt: 99 }, { now: NOW + 99 }))
    const items = store.outbox.list()
    await send(store, server.url)
    assert.deepEqual(server.seqs().map((s) => s.length), [20, 20, 5])
    assert.deepEqual(server.seqs().flat(), items.map((i) => i.seq))
    assert.deepEqual(store.outbox.list(), [])
  })

  test('60KB씩', async (t) => {
    const server = await serve(t)
    const store = tempStore(t)
    const lines = (i) => Array.from({ length: 20 }, (_, n) => line(i * 100 + n, { branch: `${n}`.padEnd(250, '가'), ownTitle: '나'.repeat(200) }))
    await fill(store, 9, { lines })
    await send(store, server.url)
    assert.ok(server.requests.length > 2)
    for (const { text } of server.requests) assert.ok(Buffer.byteLength(text) <= 60 * 1024)
    assert.equal(server.seqs().flat().length, 9)
  })

  test('한 건이 60KB를 넘으면 그것만 보내고, 413이면 그것만 버린다', async (t) => {
    const server = await serve(t, (body) => (JSON.stringify(body).length > 60 * 1024 ? { status: 413 } : ok(body)))
    const store = tempStore(t)
    await fill(store, 3, { lines: (i) => (i === 2 ? [line(1, { ownTitle: 'x'.repeat(61 * 1024) })] : []) })
    await send(store, server.url)
    assert.deepEqual(server.seqs().map((s) => s.length), [1, 1, 1])
    assert.deepEqual(store.outbox.list(), [])
  })

  test('보낼 것이 없으면 묻지 않고, 세션을 열 때는 빈 목록이라도 보낸다', async (t) => {
    const server = await serve(t)
    const store = tempStore(t)
    assert.deepEqual(await send(store, server.url), { status: 'idle' })
    assert.equal(server.requests.length, 0)
    assert.deepEqual(await send(store, server.url, { always: true }), { status: 200 })
    assert.deepEqual(server.requests.map((r) => r.body), [{ format: 1, plugin: '1.2.3', items: [] }])
  })

  test('보내는 사이 바뀐 토막은 지우지 않고 새 값을 보낸다', async (t) => {
    const store = tempStore(t)
    const server = await serve(t, async (body, nth) => {
      if (nth === 1) await store.update(() => store.outbox.add({ id: 'S1', activity: 'IDLE', activityAt: 9 }, { now: NOW + 9 }))
      return ok(body)
    })
    await fill(store, 2)
    await send(store, server.url)
    assert.deepEqual(server.requests.map((r) => r.body.items.map((i) => `${i.session.id} ${i.session.activity}`)),
      [['S1 WORKING', 'S2 WORKING'], ['S1 IDLE']])
    assert.deepEqual(store.outbox.list(), [])
  })

  test('보낸 줄에는 보낸 때가 적힌다', async (t) => {
    const server = await serve(t)
    const store = tempStore(t)
    const place = { checkout: 'c'.repeat(32), branch: 'b5' }
    await store.update(() => store.saveLine({ ...place, files: {}, counted: [] }))
    await fill(store, 1, { lines: () => [line(5)] })
    await send(store, server.url)
    assert.equal(store.line(place).sentAt, NOW)
  })

  test('한 프로세스만 보내고, 그사이 쌓인 것은 보내던 쪽이 마저 보낸다', async (t) => {
    const store = tempStore(t)
    let second
    const server = await serve(t, async (body, nth) => {
      if (nth === 1) {
        await store.update(() => store.outbox.add({ id: 'late' }, { now: NOW + 9 }))
        second = await send(store, server.url)
      }
      return ok(body)
    })
    await fill(store, 1)
    await send(store, server.url)
    assert.deepEqual(second, { status: 'busy' })
    assert.deepEqual(server.requests.map((r) => r.body.items.map((i) => i.session.id)), [['S1'], ['late']])
    assert.ok(!fs.existsSync(path.join(store.dir, 'send.lock')))
  })

  test('잠금을 놓는 순간에 쌓인 것도 나간다', async (t) => {
    const server = await serve(t)
    const store = tempStore(t)
    await fill(store, 1)
    const { lockSending } = store
    let releases = 0
    store.lockSending = async () => {
      const lock = await lockSending()
      return { ...lock, release() {
        if (++releases === 1) fs.writeFileSync(path.join(store.dir, 'outbox', '9000000000000001.json'),
          JSON.stringify({ order: 9_000_000_000_000_001, seq: 9_000_000_000_000_001, createdAt: NOW, changedAt: NOW, session: { id: 'late' }, lines: [] }))
        lock.release()
      } }
    }
    await send(store, server.url)
    assert.deepEqual(server.requests.map((r) => r.body.items.map((i) => i.session.id)), [['S1'], ['late']])
  })
})

describe('답을 받고', { concurrency: 4 }, () => {
  test('결과가 앞부분만 오면 뒤 토막이 남는다', async (t) => {
    const server = await serve(t, codes('OK', 'OK'))
    const store = tempStore(t)
    const items = await fill(store, 4)
    await send(store, server.url)
    assert.equal(server.requests.length, 1)
    assert.deepEqual(orders(store), items.slice(2).map((i) => i.order))
  })

  test('BAD_ITEM은 그 토막만 버리고 이어 간다', async (t) => {
    const server = await serve(t, codes('OK', 'BAD_ITEM', 'OK'))
    const store = tempStore(t)
    await fill(store, 3)
    await send(store, server.url)
    assert.deepEqual(store.outbox.list(), [])
  })

  test('CARD_LIMIT은 남기고 거기서 끝낸다. 하루가 지나도 버리지 않는다', async (t) => {
    const server = await serve(t, codes('OK', 'CARD_LIMIT'))
    const store = tempStore(t)
    const items = await fill(store, 22)
    await send(store, server.url)
    assert.equal(server.requests.length, 1)
    assert.deepEqual(orders(store), items.slice(1).map((i) => i.order))
    const limited = await serve(t, codes('CARD_LIMIT'))
    await send(store, limited.url, { now: NOW + 2 * DAY })
    await send(store, limited.url, { now: NOW + 4 * DAY })
    assert.equal(store.outbox.list().length, 21)
  })

  test('RETRY 뒤에는 뒤 토막을 보내지 않는다', async (t) => {
    const server = await serve(t, codes('RETRY'))
    const store = tempStore(t)
    await fill(store, 25)
    await send(store, server.url)
    assert.equal(server.requests.length, 1)
    assert.equal(store.outbox.list().length, 25)
  })

  test('하루가 지난 RETRY는 그 토막만 버리고 다음 번에 뒤 토막이 나간다', async (t) => {
    const server = await serve(t, codes('RETRY'))
    const store = tempStore(t)
    const [first, second] = await fill(store, 2)
    await send(store, server.url)
    // 이어 고쳐 새 순번을 받아도 처음 받은 때는 그대로다
    await store.update(() => store.outbox.add({ ...first.session, activity: 'IDLE' }, { now: NOW + 60_000 }))
    await send(store, server.url, { now: NOW + DAY })
    assert.deepEqual(orders(store), [second.order])
    const fine = await serve(t)
    await send(store, fine.url, { now: NOW + DAY })
    assert.deepEqual(fine.seqs(), [[second.seq]])
  })

  test('하루가 안 지났으면 RETRY를 몇 번을 받아도 남는다', async (t) => {
    const server = await serve(t, codes('RETRY'))
    const store = tempStore(t)
    await fill(store, 1)
    for (let i = 0; i < 6; i++) await send(store, server.url, { now: NOW + i * (DAY / 6) })
    assert.equal(store.outbox.list().length, 1)
  })

  test('401이면 토큰이 바뀔 때까지 보내지 않고 쌓아 둔다', async (t) => {
    const server = await serve(t, () => ({ status: 401 }))
    const store = tempStore(t)
    await fill(store, 2)
    assert.deepEqual(await send(store, server.url), { status: 401 })
    assert.deepEqual(await send(store, server.url), { status: 'rejected' })
    assert.deepEqual(await send(store, server.url, { always: true }), { status: 'rejected' })
    assert.equal(server.requests.length, 1)
    assert.equal(store.outbox.list().length, 2)
    assert.ok(!fs.readFileSync(path.join(store.dir, 'state.json'), 'utf8').includes('FAKE'), '토큰은 해시로만 적는다')
    await send(store, server.url, { token: `${TOKEN}-new` })
    assert.equal(server.requests.length, 2)
  })

  test('404·429·5xx·이상한 답·끊김은 그대로 두고 끝낸다', async (t) => {
    const answers = {
      404: () => ({ status: 404 }),
      429: () => ({ status: 429 }),
      500: () => ({ status: 500 }),
      503: () => ({ status: 503 }),
      204: (_, __, res) => { res.writeHead(204).end() },
      200: () => ({ status: 200, reply: '<html>로그인</html>' }),
      unreachable: (_, __, res) => { res.destroy() },
    }
    for (const [status, answer] of Object.entries(answers)) {
      const server = await serve(t, answer)
      const store = tempStore(t)
      await fill(store, 25)
      assert.deepEqual(await send(store, server.url), { status: Number(status) || status })
      assert.equal(server.requests.length, 1, status)
      assert.equal(store.outbox.list().length, 25, status)
    }
  })

  test('400이면 한 건씩 다시 보내 걸린 건만 버린다', async (t) => {
    const server = await serve(t, (body) => (body.items.some((i) => i.session.id === 'S3') ? { status: 400 } : ok(body)))
    const store = tempStore(t)
    await fill(store, 25)
    assert.deepEqual(await send(store, server.url), { status: 200 })
    assert.deepEqual(store.outbox.list(), [])
    assert.deepEqual(server.seqs().map((s) => s.length), [20, ...Array(20).fill(1), 5])
  })

  test('한 건씩 보내다 서버가 죽으면 남은 것은 그대로다', async (t) => {
    const server = await serve(t, (body, nth) => (nth === 1 ? { status: 413 } : nth === 2 ? ok(body) : { status: 503 }))
    const store = tempStore(t)
    await fill(store, 4)
    await send(store, server.url)
    assert.equal(store.outbox.list().length, 3)
  })
})

describe('모르는 레포', { concurrency: 4 }, () => {
  test('하루 멈추고, 그 레포의 줄은 보내지 않는다', async (t) => {
    const server = await serve(t, (body) => ok(body, [REPO]))
    const store = tempStore(t)
    await fill(store, 1, { lines: () => [line(1), line(2, { repo: OTHER })] })
    await send(store, server.url)
    assert.deepEqual(store.paused(NOW), { [REPO]: NOW + DAY })
    await fill(store, 1, { lines: () => [line(3), line(4, { repo: OTHER })] })
    await send(store, server.url)
    const [{ session, lines }] = server.requests[1].body.items
    assert.deepEqual(lines.map((l) => l.repo), [OTHER])
    assert.equal(session.repo, undefined)
    assert.equal(session.activity, 'WORKING')
    assert.deepEqual(store.outbox.list(), [], '신호가 없는 세션은 들고 있지 않는다')
  })

  test('방금 보낸 토막에 없던 레포는 답에 있어도 상관하지 않는다', async (t) => {
    const strangers = Array.from({ length: 3000 }, (_, i) => i.toString(16).padStart(64, '0'))
    const server = await serve(t, (body) => ok(body, [...strangers, REPO]))
    const store = tempStore(t)
    await fill(store, 1, { session: { repo: OTHER }, lines: () => [line(1)] })
    const started = performance.now()
    await send(store, server.url)
    assert.ok(performance.now() - started < 2000)
    assert.deepEqual(store.paused(NOW), { [REPO]: NOW + DAY })
  })

  test('세션 신호는 OK를 받아도 들고 있고, 뒤 토막을 막지 않는다', async (t) => {
    const server = await serve(t, (body) => ok(body, [REPO]))
    for (const repo of [REPO, undefined]) {
      const store = tempStore(t)
      await fill(store, 1, { session: { interviewAt: 5, repo } })
      await send(store, server.url)
      assert.equal(store.outbox.list().length, 1)
      assert.deepEqual(store.outbox.summary(), { count: 0, oldestAt: null })
      const before = server.requests.length
      await store.update(() => store.outbox.add({ id: 'other' }, { now: NOW + 50 }))
      await send(store, server.url)
      assert.deepEqual(server.requests.slice(before).map((r) => r.body.items.map((i) => i.session.id)), [['other']], '같은 것을 또 보내지 않는다')

      await store.update(() => {
        const [held] = store.outbox.list()
        held.session = { ...held.session, repo: OTHER }
        store.outbox.touch(held, NOW + 60)
      })
      await send(store, server.url)
      assert.equal(server.requests.at(-1).body.items[0].session.repo, OTHER)
      assert.deepEqual(store.outbox.list(), [], '레포를 찾아 보냈으면 지운다')
    }
  })

  test('하루가 지나 풀리면 들고 있던 신호를 다시 보낸다', async (t) => {
    const server = await serve(t, (body, nth) => ok(body, nth === 1 ? [REPO] : []))
    const store = tempStore(t)
    await fill(store, 1, { session: { interviewAt: 5 } })
    await send(store, server.url)
    await send(store, server.url, { now: NOW + DAY - 1 })
    assert.equal(server.requests.length, 1)
    await send(store, server.url, { now: NOW + DAY })
    assert.equal(server.requests[1].body.items[0].session.repo, REPO)
    assert.deepEqual(store.outbox.list(), [])
  })

  test('들고 있는 동안 활동이 바뀌면 활동만 나간다', async (t) => {
    const server = await serve(t)
    const store = tempStore(t)
    await fill(store, 1, { session: { interviewAt: 5, repo: undefined } })
    await send(store, server.url)
    await store.update(() => store.outbox.add({ id: 'S1', activity: 'IDLE', activityAt: 9, interviewAt: 5 }, { now: NOW + 9 }))
    await send(store, server.url)
    assert.equal(server.requests.at(-1).body.items[0].session.activity, 'IDLE')
    assert.equal(store.outbox.list().length, 1)
  })
})

describe('들고 있던 토막', { concurrency: 4 }, () => {
  const PLACE = { checkout: 'c'.repeat(32), branch: 'main' }

  /** `session`이 줄을 보고 그 값을 제 토막에 실었다. */
  const look = (store, session, extra) => store.update(() => {
    const seen = { ...PLACE, repo: REPO, session: 'S1', editedAt: 5, dirty: true, seq: store.nextSeq(NOW), ...extra }
    store.saveLine({ ...PLACE, repo: seen.repo, files: {}, counted: [], seq: seen.seq })
    store.outbox.observe(session, [seen], { now: NOW })
  })
  const sentLines = (server) => server.requests.flatMap((r) => r.body.items).map((i) => [i.session.id, i.lines.map((l) => l.editedAt)])

  for (const [name, isOffline] of [['받아진 뒤 옆 세션이 새 값을 보냈으면', false], ['끊긴 사이 옆 세션이 새 값을 실었으면', true]]) {
    test(`${name} 옛 줄 값을 다시 보내지 않는다`, async (t) => {
      const server = await serve(t)
      const store = tempStore(t)
      const s1 = { id: 'S1', reportAt: 5 } // 레포를 몰라 들고 있게 된다
      await look(store, s1, { editedAt: 5 })
      if (!isOffline) await send(store, server.url)
      await look(store, { id: 'S2' }, { editedAt: 9 })
      await send(store, server.url)
      await store.update(() => store.outbox.add({ ...s1, activity: 'IDLE' }, { now: NOW + 50 }))
      await send(store, server.url)
      assert.deepEqual(sentLines(server), [['S1', [5]], ['S2', [9]], ['S1', []]])
    })
  }

  test('더 새 값이 없는 줄은 그대로 싣는다', async (t) => {
    const server = await serve(t, (body, nth) => ok(body, nth === 1 ? [REPO] : []))
    const store = tempStore(t)
    await look(store, { id: 'S1', reportAt: 5 }, { editedAt: 5 })
    await store.update(() => store.pause(REPO, NOW + 10))
    await send(store, server.url)
    await store.update(() => {
      store.unpause(REPO)
      store.outbox.add({ id: 'S1', reportAt: 5, repo: OTHER }, { now: NOW + 50 })
    })
    await send(store, server.url)
    assert.deepEqual(sentLines(server), [['S1', []], ['S1', [5]]], '레포가 풀려 이제야 나간다')
  })
})

describe('보내는 사이 바뀐 토막이 받아지면', { concurrency: 4 }, () => {
  const X = { checkout: 'c'.repeat(32), branch: 'main' }
  const Y = { checkout: 'd'.repeat(32), branch: 'main' }

  /** `session`이 `place`를 보고 그 값을 실었다. 보관함을 잡은 채 부른다. */
  function look(store, session, place, editedAt, opened) {
    const seen = { ...place, repo: REPO, session: session.id, editedAt, dirty: true, seq: store.nextSeq(NOW) }
    store.saveLine({ ...place, repo: REPO, files: {}, counted: [], seq: seen.seq })
    store.outbox.observe(session, [seen], { opened, now: NOW })
  }

  /** `place`의 값을 받은 순서대로: [세션, 수정 시각]. */
  const received = (server, place) => server.requests.flatMap((r) => r.body.items)
    .flatMap((i) => i.lines.filter((l) => l.checkout === place.checkout).map((l) => [i.session.id, l.editedAt]))

  function assertForward(server) {
    const last = new Map()
    for (const { checkout, seq } of server.requests.flatMap((r) => r.body.items).flatMap((i) => i.lines)) {
      assert.ok(seq >= (last.get(checkout) ?? 0), '같은 줄의 순번이 뒤로 갔다')
      last.set(checkout, seq)
    }
  }

  test('옆 세션의 새 값 뒤에 옛 줄 값을 다시 보내지 않는다', async (t) => {
    const store = tempStore(t)
    const s1 = { id: 'S1', repo: REPO, activity: 'WORKING', activityAt: 1 }
    const server = await serve(t, async (body, nth) => {
      if (nth === 1) await store.update(() => store.outbox.add({ ...s1, activity: 'ASKING', activityAt: 9 }, { now: NOW + 9 }))
      return ok(body)
    })
    await store.update(() => {
      look(store, s1, X, 5)
      look(store, { id: 'S2', repo: REPO }, X, 9)
    })
    await send(store, server.url)
    assertForward(server)
    assert.deepEqual(received(server, X), [['S1', 5], ['S2', 9]])
    assert.equal(server.requests.at(-1).body.items[0].session.activity, 'ASKING', '바뀐 값은 나간다')
    assert.deepEqual(store.outbox.list(), [])
  })

  test('한 세션이 저장소 둘을 써도 새 값 뒤에 옛 줄 값을 다시 보내지 않는다', async (t) => {
    const store = tempStore(t)
    const s1 = { id: 'S1', repo: REPO }
    let opened
    const server = await serve(t, async (body, nth) => {
      // 새 일 훅이 둘째 저장소를 이제야 다 보아 앞 토막에도 싣는다
      if (nth === 1) await store.update(() => look(store, s1, Y, 7, opened))
      return ok(body)
    })
    await store.update(() => {
      look(store, s1, X, 5)
      opened = store.outbox.add({ ...s1, newJobAt: 6 }, { opens: true, now: NOW })
      look(store, s1, X, 9)
    })
    await send(store, server.url)
    assertForward(server)
    assert.deepEqual(received(server, Y), [['S1', 7], ['S1', 7]], '그사이 실린 줄은 나간다')
    assert.deepEqual(store.outbox.list(), [])
  })

  test('RETRY를 처음 받은 때도 잊는다', async (t) => {
    const store = tempStore(t)
    const server = await serve(t, async (body, nth) => {
      if (nth === 2) await store.update(() => store.outbox.add({ id: 'S1', activity: 'IDLE', activityAt: 9 }, { now: NOW + 9 }))
      return codes(nth === 2 ? 'OK' : 'RETRY')(body)
    })
    await fill(store, 1)
    await send(store, server.url)
    await send(store, server.url, { now: NOW + DAY })
    assert.equal(server.requests.length, 3)
    assert.equal(store.outbox.list().length, 1, '새 값은 RETRY를 한 번 받았을 뿐이다')
  })
})

describe('post', { concurrency: 4 }, () => {
  const to = (serverUrl) => post({ format: 1, items: [] }, { serverUrl, token: TOKEN })

  test('https가 아니면 이 PC로만 보낸다', async () => {
    for (const url of ['http://symphony.example.com', 'http://192.0.2.1:8090', 'http://localhost.example.com', 'ftp://localhost', 'file:///c:/x', 'symphony', '']) {
      assert.deepEqual(await to(url), { status: 'bad-url', reply: null }, url)
    }
  })

  test('넘겨주기를 따라가지 않는다', async (t) => {
    const target = await serve(t)
    for (const status of [302, 307, 308]) {
      const server = await serve(t, () => ({ status, headers: { Location: `${target.url}/api/work-records/ingest/v1/snapshots` } }))
      assert.deepEqual(await to(server.url), { status: 'unreachable', reply: null })
    }
    assert.equal(target.requests.length, 0)
  })

  test('아무도 듣지 않으면 unreachable', async () => {
    const server = http.createServer()
    await new Promise((resolve) => { server.listen(0, '127.0.0.1', resolve) })
    const { port } = server.address()
    await new Promise((resolve) => { server.close(resolve) })
    assert.equal((await to(`http://127.0.0.1:${port}`)).status, 'unreachable')
  })

  for (const [name, answer] of Object.entries({
    '답이 없는': () => null,
    '본문에서 멈춘': (_, __, res) => { res.writeHead(200, { 'Content-Type': 'application/json' }).write('{"results":[') },
  })) {
    test(`${name} 서버에서 5초 안에 끝난다`, async (t) => {
      const server = await serve(t, answer)
      const started = performance.now()
      assert.deepEqual(await to(server.url), { status: 'timeout', reply: null })
      const took = performance.now() - started
      assert.ok(took > 4500 && took < 5500, `${took}ms`)
    })
  }
})
