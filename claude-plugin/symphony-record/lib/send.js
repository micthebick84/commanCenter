'use strict'
// 보관함의 토막을 만들어진 순서로 보내고 답을 처리한다. 서버에 닿는 곳은 `post` 하나다.
const crypto = require('node:crypto')
const { hasSignal } = require('./store')
const LIMITS = require('./limits')

const FORMAT = 1
const REPO = /^[0-9a-f]{64}$/

/** 보낼 주소. 토큰이 실리므로 https만 쓰고, http는 이 PC로만 허용한다. 틀리면 null. */
function endpoint(serverUrl) {
  let url
  try {
    url = new URL(serverUrl)
  } catch {
    return null
  }
  const isLocal = url.hostname === 'localhost' || url.hostname === '127.0.0.1'
  if (url.protocol !== 'https:' && !(url.protocol === 'http:' && isLocal)) return null
  return `${url.origin}${url.pathname.replace(/\/+$/, '')}/api/work-records/ingest/v1/snapshots`
}

function parse(text) {
  try {
    return JSON.parse(text)
  } catch {
    return null
  }
}

/**
 * 한 번 보내고 `{ status, reply }`를 준다. `status`는 HTTP 번호거나 `'bad-url'`·`'timeout'`·`'unreachable'`
 * (연결 거부, 끊김, 넘겨주기). 본문을 다 받는 데까지 5초다. 던지지 않는다.
 */
async function post(body, { serverUrl, token }) {
  const url = endpoint(serverUrl)
  if (!url) return { status: 'bad-url', reply: null }
  const abort = new AbortController()
  let timer
  const late = new Promise((resolve) => {
    timer = setTimeout(() => {
      resolve({ status: 'timeout', reply: null })
      abort.abort()
    }, LIMITS.sendTimeoutMs)
  })
  const exchange = async () => {
    try {
      const response = await fetch(url, {
        method: 'POST',
        redirect: 'error', // 토큰이 다른 곳으로 따라가면 안 된다
        signal: abort.signal,
        headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${token}` },
        body: JSON.stringify(body),
      })
      return { status: response.status, reply: parse(await response.text()) }
    } catch {
      return { status: 'unreachable', reply: null }
    }
  }
  try {
    return await Promise.race([late, exchange()])
  } finally {
    clearTimeout(timer)
  }
}

/** 이 레포로 보낼 수 있는가. 서버가 모른다고 한 레포는 하루 동안 아니다. */
const usable = (store, now) => {
  const paused = store.paused(now)
  return (repo) => Boolean(repo) && !paused[repo]
}

/** 레포를 몰라 들고 있는 토막은 레포를 찾거나 내용이 바뀌어야 다시 나간다. */
function sendable(store, now) {
  const isUsable = usable(store, now)
  return store.outbox.list().filter((item) => item.held !== item.seq || isUsable(item.session.repo))
}

function wireItem(store, { seq, session: { repo, ...session }, lines, held }, isUsable) {
  // 한 번 받아진 토막이 다시 나갈 때는, 뒤 토막이 같은 줄의 새 값을 먼저 전했을 수 있다. 받아진 뒤에 실린 값은 나간 적이 없다
  const isOld = (line) => line.seq <= held && store.line(line)?.seq > line.seq
  return {
    seq,
    session: isUsable(repo) ? { ...session, repo } : session,
    lines: lines.filter((line) => isUsable(line.repo) && !isOld(line)),
  }
}

/** 다음에 보낼 토막들. 못 읽었으면 null. 잠금 밖에서 읽으면 옮기는 도중의 섞인 토막을 보낼 수 있다. */
async function nextBatch(store, now, most) {
  let batch
  const isRead = await store.update(() => {
    const isUsable = usable(store, now)
    batch = []
    let bytes = 200 // 토막 밖의 칸
    for (const item of sendable(store, now)) {
      const wire = wireItem(store, item, isUsable)
      bytes += Buffer.byteLength(JSON.stringify(wire)) + 1
      if (batch.length && (batch.length >= most || bytes > LIMITS.postBytes)) break
      batch.push({ order: item.order, wire })
    }
  })
  return isRead ? batch : null
}

/** 답의 결과를 보관함에 적는다. 모두 처리됐으면 true, 서버가 멈춘 자리가 있으면 false. */
async function settle(store, batch, reply, now) {
  let isDone = false
  const codes = new Map(reply.results.map((result) => [result?.seq, result?.code]))
  const sent = new Set(batch.flatMap(({ wire }) => [wire.session.repo, ...wire.lines.map((line) => line.repo)]))
  const unknown = Array.isArray(reply.unknownRepos) ? reply.unknownRepos.filter((repo) => REPO.test(repo) && sent.has(repo)) : []
  const isWritten = await store.update(() => {
    isDone = false
    if (unknown.length) store.pause(unknown, now + LIMITS.pauseMs)
    const isUsable = usable(store, now)
    const items = new Map(store.outbox.list().map((item) => [item.order, item]))
    for (const { order, wire } of batch) {
      const code = codes.get(wire.seq)
      const item = items.get(order)
      const isSame = item?.seq === wire.seq // 아니면 보내는 사이 바뀌었다
      if (code === 'RETRY' && item) {
        item.retryAt ??= now
        if (isSame && now - item.retryAt >= LIMITS.retryMs) store.outbox.remove(item)
        else store.outbox.save(item)
      }
      if (code !== 'OK' && code !== 'BAD_ITEM') return // 뒤 토막을 먼저 보내지 않는다
      if (code === 'OK') {
        for (const { repo, checkout, branch } of wire.lines) {
          const line = isUsable(repo) && store.line({ checkout, branch })
          if (line) store.saveLine({ ...line, sentAt: now })
        }
      }
      if (!isSame) {
        // 받아진 값은 기억한다. 잊으면 뒤 토막의 새 값이 나간 다음에 옛 줄 값이 다시 나간다
        if (code === 'OK' && item) store.outbox.save({ ...item, held: wire.seq, retryAt: undefined })
        continue
      }
      const isHeld = code === 'OK' && hasSignal(item.session) && !isUsable(item.session.repo)
      if (isHeld) store.outbox.save({ ...item, held: item.seq, retryAt: undefined })
      else store.outbox.remove(item)
    }
    isDone = true
  })
  return isWritten && isDone
}

/** 보낼 것이 없을 때까지 보낸다. 다 보냈으면 `isDone`. */
async function drain(store, lock, { serverUrl, token, pluginVersion, now, always }) {
  let status = 'idle'
  let single = 0 // 한 건씩 보낼 남은 수
  for (let isFirst = true; ; isFirst = false) {
    const batch = await nextBatch(store, now, single > 0 ? 1 : LIMITS.itemsPerPost)
    if (!batch || !lock.touch()) return { status: 'busy' }
    if (!batch.length && !(always && isFirst)) return { status, isDone: true }
    const answer = await post({ format: FORMAT, plugin: pluginVersion, items: batch.map((b) => b.wire) }, { serverUrl, token })
    lock.touch()
    status = answer.status
    single--
    if (status === 200 && Array.isArray(answer.reply?.results)) {
      if (!(await settle(store, batch, answer.reply, now))) return { status }
    } else if ((status === 400 || status === 413) && batch.length > 1) {
      single = batch.length
    } else if ((status === 400 || status === 413) && batch.length === 1) {
      const [{ order, wire }] = batch
      await store.update(() => {
        const item = store.outbox.list().find((i) => i.order === order)
        if (item?.seq === wire.seq) store.outbox.remove(item)
      })
    } else {
      return { status }
    }
  }
}

const hashOf = (token) => crypto.createHash('sha256').update(token, 'utf8').digest('hex')

/**
 * 쌓인 토막을 보낸다. `always`면 보낼 것이 없어도 빈 목록을 보낸다(연결 확인).
 * `status`는 마지막 `post`의 것이거나 `'idle'`(보낼 것 없음)·`'busy'`(다른 프로세스가 보내는 중)·`'rejected'`(거절된 토큰).
 */
async function flush(store, { serverUrl, token, pluginVersion, now, always = false }) {
  const hash = hashOf(token)
  let status
  for (let isFirst = true; ; isFirst = false) {
    if (store.rejectedToken() === hash) return { status: status ?? 'rejected' }
    const lock = await store.lockSending()
    if (!lock) return { status: status ?? 'busy' }
    let result
    try {
      result = await drain(store, lock, { serverUrl, token, pluginVersion, now, always: always && isFirst })
      if (result.status === 401) await store.update(() => store.rejectToken(hash))
    } finally {
      await lock.release()
    }
    if (isFirst || result.status !== 'idle') status = result.status
    // 잠금을 놓기 직전에 적고 잠금을 못 잡아 돌아간 훅이 있을 수 있다
    if (!result.isDone || !sendable(store, now).length) return { status }
  }
}

module.exports = { post, flush }
