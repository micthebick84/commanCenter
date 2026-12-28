'use strict'
// 이 PC의 보관함. 훅은 저마다 다른 프로세스이고 여럿이 겹쳐 돌며, 쓰는 도중 어디서든 죽을 수 있다.
// 그래서 쓰기는 모두 `update` 안에서만 한다: 잠금을 잡고, 그 안에서 다시 읽어 바꾸고, 바꿀 파일 전부를
// 저널 하나로 적은 뒤(여기서부터 적힌 것이다) 하나씩 옮긴다. 다음에 잠근 쪽이 남은 저널을 마저 옮긴다.
// 잠금 밖의 읽기는 무엇을 할지 고르는 데만 쓴다 — 저널을 옮기는 도중의 섞인 상태가 보일 수 있다.
const crypto = require('node:crypto')
const fs = require('node:fs')
const path = require('node:path')
const LIMITS = require('./limits')

const FOLDERS = ['lines', 'sessions', 'outbox']
/** 세션이 한 일. 서버는 앞서 처리한 시각보다 늦은 것만 새 일로 본다. */
const SIGNALS = ['interviewAt', 'planWrittenAt', 'planExecAt', 'designAt', 'planApprovedAt', 'reportAt', 'newJobAt']
const hasSignal = (session) => SIGNALS.some((field) => session[field])
const SECRET = /^[0-9a-f]{64}$/

const isObject = (v) => typeof v === 'object' && v !== null && !Array.isArray(v)
const shortHash = (text) => crypto.createHash('sha256').update(text, 'utf8').digest('hex').slice(0, 32)
const wait = (ms) => new Promise((resolve) => { setTimeout(resolve, ms) })
const pause = (ms) => Atomics.wait(new Int32Array(new SharedArrayBuffer(4)), 0, 0, ms)

/** Windows에서는 백신이나 읽는 중인 다른 훅 때문에 잠깐 거절된다. */
const isBusy = (error) => ['EPERM', 'EACCES', 'EBUSY'].includes(error.code)

function stubborn(work) {
  for (let left = 10; ; left--) {
    try {
      return work()
    } catch (error) {
      if (!isBusy(error) || left === 0) throw error
      pause(20)
    }
  }
}

/** 없으면 null. 그 밖의 오류는 던진다 — 못 읽은 것을 없는 것으로 보고 덮어쓰면 기록이 사라진다. */
function readText(file) {
  return stubborn(() => {
    try {
      return fs.readFileSync(file, 'utf8')
    } catch (error) {
      if (error.code === 'ENOENT') return null
      throw error
    }
  })
}

function unlink(file) {
  stubborn(() => {
    try {
      fs.unlinkSync(file)
    } catch (error) {
      if (error.code !== 'ENOENT') throw error
    }
  })
}

function parse(text, valid) {
  try {
    const value = JSON.parse(text)
    return isObject(value) && valid(value) ? value : null
  } catch {
    return null
  }
}

function writeWhole(file, text) {
  stubborn(() => fs.writeFileSync(`${file}.tmp`, text))
  stubborn(() => fs.renameSync(`${file}.tmp`, file))
}

function isAlive(pid) {
  try {
    process.kill(pid, 0)
    return true
  } catch (error) {
    return error.code !== 'ESRCH'
  }
}

/** 낡은 잠금이면 그 내용, 아니면 null. */
function staleToken(file) {
  try {
    const token = fs.readFileSync(file, 'utf8')
    const pid = Number(token.split('-')[0])
    if (Math.abs(Date.now() - fs.statSync(file).mtimeMs) > LIMITS.lockStaleMs) return token
    return pid > 0 && !isAlive(pid) ? token : null
  } catch {
    return null
  }
}

/** 낡은 잠금을 치웠으면 true. 둘이 함께 빼앗으면 하나가 남의 새 잠금을 지울 수 있어, 치우는 것도 하나만 한다. */
function clearStale(file) {
  const token = staleToken(file)
  if (token === null) return false
  const guard = `${file}.steal`
  try {
    fs.writeFileSync(guard, String(process.pid), { flag: 'wx' })
  } catch {
    if (staleToken(guard) !== null) unlink(guard)
    return false
  }
  try {
    if (staleToken(file) !== token) return false
    unlink(file)
    return true
  } finally {
    unlink(guard)
  }
}

/** `waitMs` 안에 못 잡으면 null. */
async function lockFile(file, waitMs) {
  const token = `${process.pid}-${crypto.randomBytes(8).toString('hex')}`
  const deadline = performance.now() + waitMs
  for (;;) {
    try {
      fs.writeFileSync(file, token, { flag: 'wx' })
      break
    } catch (error) {
      if (error.code !== 'EEXIST' && !isBusy(error)) throw error
    }
    if (clearStale(file)) continue // 기다리지 않는 쪽도 죽은 훅의 잠금은 바로 이어받는다
    if (performance.now() >= deadline) return null
    await wait(5 + Math.random() * 20)
  }
  const mine = () => {
    try {
      return fs.readFileSync(file, 'utf8') === token
    } catch {
      return false
    }
  }
  return {
    mine,
    /** 오래 쥐는 쪽이 낡아 보이지 않게 한다. */
    touch() {
      if (!mine()) return false
      const now = new Date()
      fs.utimesSync(file, now, now)
      return true
    },
    release() {
      if (mine()) unlink(file)
    },
  }
}

/** 이 PC만 아는 임의값. 상태가 깨져도 같은 폴더가 같은 카드로 이어지게 따로 두고 한 번만 쓴다. */
function readSecret(dir) {
  const file = path.join(dir, 'id')
  for (let tries = 0; tries < 3; tries++) {
    const stored = readText(file)
    if (stored !== null && SECRET.test(stored)) return stored
    if (stored !== null) stubborn(() => fs.renameSync(file, `${file}.bad`))
    const fresh = `${file}.${process.pid}.tmp`
    fs.writeFileSync(fresh, crypto.randomBytes(32).toString('hex'))
    try {
      fs.linkSync(fresh, file) // 이미 있으면 실패한다. 내용까지 한 번에 생겨 반쯤 쓴 값이 보이지 않는다
    } catch (error) {
      if (error.code !== 'EEXIST') fs.copyFileSync(fresh, file, fs.constants.COPYFILE_EXCL)
    } finally {
      unlink(fresh)
    }
  }
  throw new Error('보관함의 id를 읽을 수 없다')
}

function openStore(dir) {
  for (const folder of FOLDERS) fs.mkdirSync(path.join(dir, folder), { recursive: true, mode: 0o700 })
  const secret = readSecret(dir)
  const journal = path.join(dir, 'journal.json')
  let writes = null // `update` 안에서만 있다: 파일 이름 → 내용(지우면 null)

  function load(name, valid = () => true) {
    if (writes?.has(name)) return writes.get(name) === null ? null : JSON.parse(writes.get(name))
    const file = path.join(dir, name)
    if (!writes) {
      try {
        return parse(fs.readFileSync(file, 'utf8'), valid)
      } catch {
        return null
      }
    }
    const text = readText(file)
    if (text === null) return null
    const value = parse(text, valid)
    if (value === null) stubborn(() => fs.renameSync(file, `${file}.bad`))
    return value
  }

  function save(name, value) {
    if (!writes) throw new Error('보관함은 update 안에서만 바꾼다')
    writes.set(name, value === null ? null : JSON.stringify(value))
  }

  function names(folder, prefix = '') {
    const found = new Set(fs.readdirSync(path.join(dir, folder)).map((file) => `${folder}/${file}`))
    for (const [name, text] of writes ?? []) {
      if (text === null) found.delete(name)
      else if (name.startsWith(`${folder}/`)) found.add(name)
    }
    return [...found].filter((name) => name.endsWith('.json') && name.startsWith(`${folder}/${prefix}`)).sort()
  }

  const loadAll = (folder, valid, prefix) => names(folder, prefix).map((name) => load(name, valid)).filter(Boolean)

  /** 저널에 적힌 것을 옮긴다. 도중에 잠금을 빼앗겼으면 새로 잡은 쪽이 마저 옮긴다. */
  function apply(files, lock) {
    for (const [name, text] of Object.entries(files)) {
      if (!lock.mine()) return
      if (text === null) unlink(path.join(dir, name))
      else writeWhole(path.join(dir, name), text)
    }
    if (lock.mine()) unlink(journal)
  }

  function replay(lock) {
    const text = readText(journal)
    if (text === null) return
    const left = parse(text, (v) => isObject(v.files))
    if (left) apply(left.files, lock)
    else stubborn(() => fs.renameSync(journal, `${journal}.bad`))
  }

  /**
   * `work`(동기 함수)가 바꾼 것을 한꺼번에 적는다. 5초 안에 잠금을 못 잡으면 아무것도 하지 않고 false.
   * 잠금을 빼앗기면 `work`를 처음부터 다시 부르므로, 밖의 변수에는 결과를 넣기만 한다.
   */
  async function update(work) {
    const deadline = performance.now() + LIMITS.lockWaitMs
    for (;;) {
      const lock = await lockFile(path.join(dir, 'lock'), deadline - performance.now())
      if (!lock) return false
      try {
        replay(lock)
        writes = new Map()
        work()
        if (!lock.mine()) continue
        if (writes.size) {
          const files = Object.fromEntries(writes)
          writeWhole(journal, JSON.stringify({ files }))
          try {
            apply(files, lock)
          } catch (error) {
            if (!isBusy(error)) throw error // 저널에 남았으니 다음에 잠근 쪽이 마저 옮긴다
          }
        }
        return true
      } finally {
        writes = null
        lock.release()
      }
    }
  }

  // --- 상태

  const isState = (v) => Number.isSafeInteger(v.seq)
  const state = () => load('state.json', isState) ?? { seq: highestSeq() }
  const change = (part) => save('state.json', { ...state(), ...part })

  /** 상태 파일을 잃었을 때 이어 갈 순번. */
  function highestSeq() {
    const items = outbox.list()
    const all = [...items, ...items.flatMap((i) => i.lines), ...lines()].flatMap((v) => [v.seq, v.order])
    return all.reduce((max, v) => (Number.isSafeInteger(v) && v > max ? v : max), 0)
  }

  /** 모든 토막과 줄 값이 함께 쓰는 번호. 상태 파일을 잃어도 시계 덕에 앞보다 크다. */
  function nextSeq(now) {
    const seq = Math.max(state().seq + 1, now)
    change({ seq })
    return seq
  }

  function paused(now = Date.now()) {
    return Object.fromEntries(Object.entries(state().paused ?? {}).filter(([, until]) => until > now))
  }

  function unpause(repo) {
    const { [repo]: gone, ...rest } = state().paused ?? {}
    if (gone !== undefined) change({ paused: rest })
  }

  // --- 줄과 세션

  const isLine = (v) => typeof v.checkout === 'string' && typeof v.branch === 'string'
  const isSession = (v) => typeof v.id === 'string'
  const lineFile = ({ checkout, branch }) => `lines/${checkout}.${shortHash(branch)}.json`
  const lines = (checkout) => loadAll('lines', isLine, checkout && `${checkout}.`)
  const sessions = () => loadAll('sessions', isSession)

  /** 못 보낸 토막과 조용한 세션을 버린다. */
  function purge(now) {
    const old = (at) => !(now - at <= LIMITS.keepMs)
    for (const item of outbox.list()) if (old(item.changedAt)) outbox.remove(item)
    for (const session of sessions()) if (old(session.seenAt)) save(`sessions/${session.id}.json`, null)
  }

  // --- 보낼 토막. 처음 만들어진 순서(order)로 나가고, seq는 바뀔 때마다 새 번호다. 규칙은 contract/outbox.json이 정한다.

  const isItem = (v) => Number.isSafeInteger(v.order) && Number.isSafeInteger(v.seq) && isObject(v.session) &&
    typeof v.session.id === 'string' && Array.isArray(v.lines) && v.lines.every(isObject)
  const itemFile = (item) => `outbox/${String(item.order).padStart(16, '0')}.json`
  const samePlace = (a) => (b) => a.checkout === b.checkout && a.branch === b.branch

  const outbox = {
    list: () => loadAll('outbox', isItem),
    save: (item) => save(itemFile(item), item),
    remove: (item) => save(itemFile(item), null),
    ofSession: (id) => outbox.list().filter((item) => item.session.id === id),

    /** 토막이 바뀌었다. */
    touch(item, now) {
      item.seq = nextSeq(now)
      item.changedAt = now
      outbox.save(item)
    },

    /**
     * 세션의 지금 값을 그 세션의 마지막 토막에 적는다. `opens`면 새 토막에 적는다 — 앞일과 한 토막에 실리면
     * 서버가 어디까지가 앞일인지 가를 수 없다. 적은 토막의 차례 번호를 준다.
     */
    add(session, { opens = false, now }) {
      let item = opens ? undefined : outbox.ofSession(session.id).pop()
      if (!item) {
        const seq = nextSeq(now)
        item = { order: seq, seq, createdAt: now, changedAt: now, session, lines: [] }
        outbox.save(item)
        return item.order
      }
      item.session = session
      outbox.touch(item, now)
      return item.order
    },

    /**
     * git에서 본 줄을 싣는다. 새 일 신호가 연 토막(`opened`)이면 그 바로 앞 토막에도 싣는다 — 신호 앞에 한 커밋까지는
     * 앞일이다. 연 토막이 그사이 나갔으면 그 세션의 마지막 토막에, 그것도 없으면 `session`으로 새 토막을 연다.
     */
    observe(session, seen, { opened, now }) {
      const mine = outbox.ofSession(session.id)
      const at = mine.findIndex((item) => item.order === opened)
      if (at > 0) put(mine[at - 1], seen, now)
      let target = at >= 0 ? mine[at] : mine[mine.length - 1]
      if (!target) {
        const order = outbox.add(session, { now })
        target = outbox.ofSession(session.id).find((item) => item.order === order)
      }
      for (let rest = put(target, seen, now); rest.length; rest = put(target, rest, now)) {
        const order = outbox.add(target.session, { opens: true, now })
        target = outbox.ofSession(session.id).find((item) => item.order === order)
      }
    },

    /** 서버가 받지 못한 것만 센다. 받았지만 레포를 몰라 들고 있는 것은 뺀다. */
    summary() {
      const waiting = outbox.list().filter((item) => item.held !== item.seq)
      return { count: waiting.length, oldestAt: waiting.length ? Math.min(...waiting.map((i) => i.createdAt)) : null }
    },
  }

  /** 줄을 토막에 싣고, 자리가 없어 못 실은 줄을 돌려준다. */
  function put(item, seen, now) {
    const rest = []
    for (const line of seen) {
      const i = item.lines.findIndex(samePlace(line))
      if (i >= 0) item.lines[i] = line
      else if (item.lines.length < LIMITS.linesPerItem) item.lines.push(line)
      else rest.push(line)
    }
    outbox.touch(item, now)
    // 뒤에 나갈 토막의 옛 값이 새 값 다음에 닿으면 서버가 새 일로 본다. 토막은 남긴다 — 세션 신호가 있다.
    const placed = seen.filter((line) => !rest.includes(line))
    for (const later of outbox.list()) {
      if (later.order <= item.order) continue
      const kept = later.lines.filter((old) => !placed.some((line) => samePlace(line)(old) && old.seq < line.seq))
      if (kept.length < later.lines.length) outbox.save({ ...later, lines: kept })
    }
    return rest
  }

  return {
    dir,
    secret,
    update,
    nextSeq,
    paused,
    pause: (repo, until) => change({ paused: { ...state().paused, [repo]: until } }),
    unpause,
    rejectedToken: () => state().rejectedToken ?? null,
    rejectToken: (hash) => change({ rejectedToken: hash }),
    line: (place) => load(lineFile(place), isLine),
    lines,
    saveLine: (line) => save(lineFile(line), line),
    session: (id) => load(`sessions/${id}.json`, isSession),
    sessions,
    saveSession: (session) => save(`sessions/${session.id}.json`, session),
    purge,
    outbox,
    /** 보내는 프로세스는 하나다. 못 잡으면 null. */
    lockSending: () => lockFile(path.join(dir, 'send.lock'), 0),
  }
}

module.exports = { openStore, SIGNALS, hasSignal }
