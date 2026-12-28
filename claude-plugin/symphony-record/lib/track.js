'use strict'
// 훅 하나가 보관함의 무엇을 바꾸는가. claude가 끝나면 도는 훅도 함께 죽으므로, git 없이 아는 것(활동·신호)을 먼저 적고
// 그다음에 폴더를 본다. 폴더를 못 봤으면 확인 시각을 올리지 않는다 — 다음 훅이 앞 확인 시각부터 이어서 본다.
const fs = require('node:fs')
const path = require('node:path')
const { clean } = require('./mask')
const { titleOf } = require('./plans')
const { isAgentBranch, isAgentFolder, isIgnored, isProductFile } = require('./repo')
const snapshot = require('./snapshot')
const { SIGNALS, hasSignal } = require('./store')
const LIMITS = require('./limits')

const SESSION_ID = /^[A-Za-z0-9._-]{1,64}$/
const DOCUMENT = /^docs\/superpowers\/(?:specs|plans)\/[^/]+\.md$/
const REPORT_TOOL = 'mcp__plugin_symphony-record_record__report_work'

// --- 훅 입력이 뜻하는 것

/** `opens` 새 토막에 적는다. `newWork` 앞일의 제목을 비운다. */
const SKILLS = {
  brainstorming: { signals: ['interviewAt'], opens: true, newWork: true },
  'writing-plans': { signals: ['planWrittenAt'], newPlan: true },
  'executing-plans': { signals: ['planExecAt'], opens: true },
  'subagent-driven-development': { signals: ['planExecAt'], opens: true },
}

function readSkill(name) {
  const skill = typeof name === 'string' && name.startsWith('superpowers:') && name.slice('superpowers:'.length)
  return skill && Object.hasOwn(SKILLS, skill) ? SKILLS[skill] : null
}

function readReport({ title, summary, design, steps_done: done, steps_total: total, new_job: newJob }, now) {
  const isCounted = Number.isInteger(done) && Number.isInteger(total) && done >= 0 && done <= total && total >= 1 && total <= 999
  return {
    signals: ['reportAt', ...(design === true ? ['designAt'] : []), ...(newJob === true ? ['newJobAt'] : [])],
    opens: newJob === true,
    newWork: newJob === true,
    titles: { reportTitle: clean(title, LIMITS.titleChars), reportSummary: clean(summary, LIMITS.summaryChars) },
    steps: isCounted ? { done, total, at: now } : null,
  }
}

function readToolUse(tool, input, now) {
  switch (tool) {
    case 'Edit':
    case 'Write':
    case 'NotebookEdit':
      return { edited: input.file_path ?? input.notebook_path }
    case 'Skill':
      return readSkill(input.skill)
    case 'AskUserQuestion':
      return { activity: 'WORKING' }
    case 'ExitPlanMode':
      return { activity: 'WORKING', signals: ['planApprovedAt'] }
    case REPORT_TOOL:
      return readReport(input, now)
    default:
      return null
  }
}

/** 우리 일이 아니면 null. */
function read(event, now) {
  switch (event.hook_event_name) {
    case 'SessionStart':
      return { start: true }
    case 'UserPromptSubmit':
      return { activity: 'WORKING', turn: true }
    case 'UserPromptExpansion':
      return readSkill(event.command_name)
    case 'PreToolUse':
      return ['AskUserQuestion', 'ExitPlanMode'].includes(event.tool_name) ? { activity: 'ASKING' } : null
    case 'PostToolUse':
      return readToolUse(event.tool_name, event.tool_input ?? {}, now)
    case 'Stop':
    case 'StopFailure': {
      const tasks = Array.isArray(event.background_tasks) ? event.background_tasks : []
      const running = tasks.some((task) => task?.status === 'running')
      return { activity: running ? 'WORKING' : 'IDLE', stop: true, running }
    }
    case 'Interrupt':
      return { activity: 'IDLE', quiet: true }
    default:
      return null
  }
}

// --- 보내는 모양

const pick = (from, fields) => Object.fromEntries(fields.filter((f) => from[f] != null).map((f) => [f, from[f]]))

const wireSession = (s) =>
  pick(s, ['id', 'repo', 'activity', 'activityAt', ...SIGNALS, 'docTitle', 'reportTitle', 'reportSummary'])

function wireLine(line) {
  const own = line.counted[0]
  return pick({
    ...line,
    dirty: Object.keys(line.files).length > 0,
    ownSha: own?.sha,
    ownAt: own?.at,
    ownTitle: own && clean(own.title, LIMITS.titleChars),
    stepsDone: line.steps?.done,
    stepsTotal: line.steps?.total,
    stepsAt: line.steps?.at,
  }, ['seq', 'repo', 'checkout', 'branch', 'session', 'editedAt', 'dirty', 'ownSha', 'ownAt', 'ownTitle',
    'stepsDone', 'stepsTotal', 'stepsAt'])
}

/** 보낼 것이 있고 서버가 받을 수 있는 줄. 틀린 줄 하나면 토막 전체가 버려진다. */
const isWorthSending = (line) =>
  Boolean(line.repo && (line.editedAt || line.counted.length || line.queuedAt)) &&
  Array.from(line.branch).length <= 255 &&
  (!line.counted.length || /^[0-9a-f]{40}$/.test(line.counted[0].sha))

// --- 줄

const newLine = (checkout, { root, branch, repo }) => ({ checkout, branch, root, repo, files: {}, counted: [] })

const later = (a, b) => (a && b ? (b.at >= a.at ? b : a) : a ?? b)

function addFiles(line, files) {
  const merged = { ...line.files }
  for (const [rel, at] of files) merged[rel] = Math.max(Object.hasOwn(merged, rel) ? merged[rel] : 0, at)
  const newest = Object.entries(merged).sort((a, b) => b[1] - a[1]).slice(0, LIMITS.editedFiles)
  line.files = Object.fromEntries(newest)
}

/** 폴더의 앞 확인 시각. 시계가 뒤로 간 뒤의 앞날 값은 믿지 않는다. */
const checkedAt = (lines) =>
  lines.reduce((max, { checkedAt: at }) => (at > max && at <= Date.now() ? at : max), 0)

/**
 * 폴더에서 본 것(`seen`)을 저장된 줄에 합쳐, 바뀐 줄을 보낼 순서로 돌려준다. git이 도는 사이 다른 훅이 고친 파일은
 * 아직 커밋 안 된 것으로 둔다.
 */
function merge(stored, checkout, place, seen, session) {
  const lines = new Map(stored.map((line) => [line.branch, line]))
  const here = lines.get(place.branch) ?? newLine(checkout, place)
  const left = stored.find((line) => line.head && line !== here && seen.commits.has(line.branch))
  const remaining = (line) => Object.entries(line.files)
    .filter(([rel, at]) => seen.dirty.has(rel) || !seen.checked.has(rel) || at >= seen.dirtyAt)
  here.files = Object.fromEntries(remaining(here))

  const carried = left ? remaining(left) : []
  if (carried.length) {
    // 고친 파일을 들고 브랜치를 옮겼다. 앞 줄에 시각이 남으면 카드가 둘이 된다
    addFiles(here, carried)
    if (left.editedAt > (here.editedAt ?? 0)) Object.assign(here, { editedAt: left.editedAt, session: left.session })
    delete left.editedAt
    if (session.line?.checkout === checkout && session.line.branch === left.branch) session.line.branch = here.branch
  }

  // 수정 훅이 이미 본 파일은 줄의 시각이 파일의 시각보다 늦다
  const fresh = seen.edits.filter(([rel, at]) =>
    seen.dirty.has(rel) && (!Object.hasOwn(here.files, rel) || at > (here.editedAt ?? 0)))
  if (fresh.length) {
    addFiles(here, fresh)
    Object.assign(here, { editedAt: Math.max(here.editedAt ?? 0, ...fresh.map(([, at]) => at)), session: session.id })
    session.line = { checkout, branch: here.branch }
  }
  here.steps = later(here.steps, seen.steps)

  const changed = []
  for (const [branch, counted] of seen.commits) {
    const line = branch === here.branch ? here : lines.get(branch) ?? newLine(checkout, { ...place, branch })
    if (!lines.has(branch) && !line.editedAt && !counted.length) continue // 구경만 했거나 질문만 했다
    if (line !== here) line.files = {}
    Object.assign(line, { counted, root: place.root, repo: place.repo, checkedAt: place.at, head: line === here })
    line.session ??= session.id
    changed.push(line)
  }
  return changed
}

// --- 훅 하나

class Hook {
  constructor(store, event, now, expired) {
    Object.assign(this, { store, event, now, expired, id: event.session_id })
    this.cwd = typeof event.cwd === 'string' ? event.cwd : null
  }

  checkoutOf(root) {
    return snapshot.checkoutOf(this.store.secret, root)
  }

  // 아래 여섯은 보관함의 update 안에서만 부른다.

  /** 세션을 읽어 바꾸고 적는다. 처음 보는 세션이면 어느 훅이든 만든다. */
  changeSession(work) {
    const { store, now, cwd } = this
    const s = store.session(this.id) ?? { id: this.id, startedAt: now, folders: [] }
    s.startedAt = Math.min(s.startedAt, now)
    s.seenAt = Math.max(s.seenAt ?? 0, now)
    // 하위 에이전트의 현재 폴더는 이 세션이 일하는 폴더가 아니다
    if (cwd && !this.event.agent_id && now >= (s.cwdAt ?? 0)) {
      if (cwd !== s.cwd && now >= (s.work?.at ?? 0)) s.work = { path: cwd, at: now }
      Object.assign(s, { cwd, cwdAt: now })
    }
    work(s)
    store.saveSession(s)
  }

  setActivity(s, activity) {
    if (this.now > (s.activityAt ?? 0)) Object.assign(s, { activity, activityAt: this.now })
  }

  isUsable(repo) {
    return Boolean(repo) && !this.store.paused(this.now)[repo]
  }

  /** 신호가 갈 레포: 문서를 쓴 저장소, 없으면 현재 폴더의 저장소. 둘 다 못 쓰면 첫 수정 때 정한 것(새 일이면 다시 기다린다). */
  signalRepo(s, opens) {
    const here = s.cwdRepo?.cwd === s.cwd ? s.cwdRepo.repo : null
    return [s.docRepo, here, opens ? null : s.repo].find((repo) => this.isUsable(repo)) ?? s.docRepo ?? here ?? null
  }

  /** 레포를 몰라 들고 있던 이 세션의 신호를 그 레포로 바꾼다. */
  giveRepo(repo) {
    const waiting = this.store.outbox.ofSession(this.id)
      .filter((item) => item.session.repo !== repo && !this.isUsable(item.session.repo))
    for (const item of waiting) {
      item.session = { ...item.session, repo }
      this.store.outbox.touch(item, this.now)
    }
    return waiting.length > 0
  }

  /** 줄을 저장하고, 보낼 만한 것은 새 순번으로 토막에 싣는다. */
  emit(s, lines, opened) {
    const { store, now } = this
    const seen = []
    for (const line of lines) {
      if (isWorthSending(line)) {
        Object.assign(line, { seq: store.nextSeq(now), queuedAt: now })
        seen.push(wireLine(line))
      }
      store.saveLine(line)
    }
    if (seen.length) store.outbox.observe(wireSession(s), seen, { opened, now })
  }

  /** 보고한 진행 수는 이 세션이 마지막으로 고친 줄의 것이다. */
  putSteps(s, steps) {
    const line = s.line && this.store.line(s.line)
    if (line) this.emit(s, [{ ...line, steps: later(line.steps, steps) }])
  }

  // 폴더 보기

  /** 폴더 하나를 보고 적는다. 끝까지 봤으면 true. `adds`면 세션 값도 토막에 싣는다. */
  async lookAt(root, { place: given, opened, adds = false, ...options }) {
    const { store, id, expired } = this
    const checkout = this.checkoutOf(root)
    if (!fs.existsSync(path.join(root, '.git'))) return this.leave(checkout)
    for (let tries = 0; tries < 2; tries++) {
      if (expired()) return false
      const place = (tries === 0 && given) || (await snapshot.placeOf(root))
      if (!place || place.branch === null) return false // rebase 도중처럼 브랜치에 있지 않다
      if (snapshot.folderKey(place.root) !== snapshot.folderKey(root)) return this.leave(checkout)
      if (isAgentBranch(place.branch)) return true
      const lines = store.lines(checkout)
      const startedAt = store.session(id)?.startedAt ?? this.now
      const isLatest = () => checkedAt(store.lines(checkout)) < place.at
      const seen = await snapshot.look(place, {
        ...options, lines, since: checkedAt(lines) || startedAt, sessionStartedAt: startedAt, expired,
        counted: (branch, counted) => store.update(() => {
          if (!isLatest()) return
          store.saveLine({ ...(store.line({ checkout, branch }) ?? newLine(checkout, { ...place, branch })), counted })
        }),
      })
      if (!seen) return false
      let kept = false
      const written = await store.update(() => {
        kept = isLatest()
        if (!kept) return
        this.changeSession((s) => {
          if (adds) store.outbox.add(wireSession(s), { now: this.now })
          this.emit(s, merge(store.lines(checkout), checkout, place, seen, s), opened)
        })
      })
      if (!written) return false
      if (kept) return true // 아니면 그사이 다른 훅이 나중 것을 봤다
    }
    return false
  }

  /** 폴더가 없어졌거나 다른 저장소가 됐다. 남은 수정도 없어졌다고 한 번 알린다. */
  leave(checkout) {
    const { store } = this
    return store.update(() => this.changeSession((s) => {
      s.folders = s.folders.filter((root) => this.checkoutOf(root) !== checkout)
      const stale = store.lines(checkout).filter((line) => line.head || Object.keys(line.files).length)
      for (const line of stale) Object.assign(line, { files: {}, head: false })
      this.emit(s, stale.filter((line) => line.queuedAt))
    }))
  }

  /** 다른 세션이 작업 중인 폴더. 거기 파일은 누가 고쳤는지 알 수 없고, 그 세션이 곧 자기 Stop에서 센다. */
  busyFolders() {
    return new Set(this.store.sessions()
      .filter((s) => s.id !== this.id && s.activity === 'WORKING' && this.now - s.activityAt < LIMITS.neighbourMs)
      .map((s) => snapshot.rootOf(s.work?.path)).filter(Boolean).map((root) => this.checkoutOf(root)))
  }

  /** 현재 폴더와 이 세션이 고친 폴더를 본다. `complete`는 셸로 고친 것까지 모두 봤는가, `from`은 언제부터 고친 것을 봤는가. */
  async lookAround(options) {
    const s = this.store.session(this.id)
    const from = s.turnAt ?? s.stoppedAt ?? s.startedAt
    const roots = [...s.folders, snapshot.rootOf(s.cwd)].filter((root) => root && !isAgentFolder(root))
    const busy = this.busyFolders()
    let complete = true
    for (const [checkout, root] of new Map(roots.map((r) => [this.checkoutOf(r), r]))) {
      const isShared = busy.has(checkout)
      const isSeen = await this.lookAt(root, { ...options, editedFrom: isShared ? undefined : from })
      if (!isSeen || isShared) complete = false
    }
    return { complete, from }
  }

  /** 최근에 보낸 줄을 다시 본다. 세션 사이에 손으로 커밋하거나 폴더를 지웠을 수 있다. */
  async revisit() {
    const recent = this.store.lines().filter((line) => line.sentAt > this.now - LIMITS.revisitMs)
      .sort((a, b) => b.sentAt - a.sentAt).slice(0, LIMITS.revisitLines)
    for (const checkout of new Set(recent.map((line) => line.checkout))) {
      const lines = recent.filter((line) => line.checkout === checkout)
      await this.lookAt(lines[0].root, { branches: lines.map((line) => line.branch) })
    }
  }

  // 수정 훅

  async edited(given) {
    const { store, now } = this
    if (typeof given !== 'string') return false
    const file = path.resolve(this.cwd ?? '.', given)
    const near = snapshot.nearestRoot(path.dirname(file))
    if (!near) return false
    const rel = snapshot.relativeTo(near, file)
    if (DOCUMENT.test(rel)) return this.wroteDocument(near, titleOf(file))
    if (!isProductFile(rel) || rel.startsWith('.git/')) return false

    // 선택 질문을 띄워 둔 동안 뒤에서 고친 것이면 사용자가 답해야 하는 것은 그대로다
    const isWritten = await store.update(() => this.changeSession((s) => {
      if (s.activity !== 'ASKING') this.setActivity(s, 'WORKING')
    }))
    if (!isWritten) return false

    const isTemporary = isAgentFolder(near) || isAgentBranch(snapshot.headBranch(near))
    const root = isTemporary ? await this.homeOf(near) : near
    if (!root) return false
    const checkout = this.checkoutOf(root)
    const branch = snapshot.headBranch(root)
    // 방금 본 줄이고 브랜치도 그대로면 git을 부르지 않는다
    const known = store.lines(checkout)
      .find((line) => line.head && line.branch === branch && Math.abs(Date.now() - line.checkedAt) < LIMITS.lookEveryMs)
    const place = known ?? (await snapshot.placeOf(root))
    if (!place?.branch || isAgentBranch(place.branch)) return false
    if (snapshot.folderKey(place.root) !== snapshot.folderKey(root)) return false
    if (!(known && Object.hasOwn(known.files, rel)) && (await isIgnored(near, rel))) return false

    let isGiven = false
    await store.update(() => this.changeSession((s) => {
      const line = store.line({ checkout, branch: place.branch }) ?? newLine(checkout, place)
      if (!isTemporary) {
        addFiles(line, [[rel, now]])
        if (now >= (s.work?.at ?? 0)) s.work = { path: place.root, at: now }
        if (!s.folders.includes(place.root)) s.folders.push(place.root)
      }
      if (now >= (line.editedAt ?? 0)) Object.assign(line, { editedAt: now, session: this.id })
      store.saveLine(line)
      s.line = { checkout, branch: line.branch }
      if (hasSignal(s) && this.isUsable(place.repo) && !this.isUsable(s.repo)) {
        s.repo = place.repo
        isGiven = this.giveRepo(place.repo)
      }
    }))
    const isSeen = !known && (await this.lookAt(root, { place, adds: true }))
    return isSeen || isGiven
  }

  /** 하위 에이전트의 임시 폴더에서 한 일은 세션이 일하는 폴더의 것이다. 같은 저장소가 아니면 null. */
  async homeOf(temporary) {
    const root = snapshot.rootOf(this.store.session(this.id)?.work?.path)
    if (!root || isAgentFolder(root) || isAgentBranch(snapshot.headBranch(root))) return null
    return (await snapshot.sameRepository(temporary, root)) ? root : null
  }

  /** 스펙·계획 문서. 인터뷰나 계획 작성이 없던 세션이면 제목만 적어 둔다. */
  async wroteDocument(root, title) {
    const { store, now } = this
    const signal = (s) => {
      if (!s.interviewAt && !s.planWrittenAt) return
      s.planWrittenAt = Math.max(s.planWrittenAt ?? 0, now)
      s.repo = this.signalRepo(s, false)
      store.outbox.add(wireSession(s), { now })
    }
    let isNewRoot = false
    await store.update(() => this.changeSession((s) => {
      if (now < Math.max(s.docAt ?? 0, s.interviewAt ?? 0, s.newJobAt ?? 0)) return // 늦게 온 앞 훅
      isNewRoot = s.docRoot !== root
      if (isNewRoot) delete s.docRepo
      Object.assign(s, { docAt: now, docRoot: root, docTitle: title ?? s.docTitle })
      signal(s)
    }))
    const place = isNewRoot && (await snapshot.placeOf(root))
    if (!place?.repo) return false
    await store.update(() => this.changeSession((s) => {
      if (s.docRoot !== root) return
      s.docRepo = place.repo
      signal(s)
      if (hasSignal(s)) this.giveRepo(place.repo)
    }))
    return true
  }

  // 그 밖의 훅

  /** git 없이 아는 것을 적는다. 신호가 새것이면 `heard`, 새 토막을 열었으면 그 차례 번호가 `opened`. 못 적었으면 null. */
  async record(what) {
    const { store, id, now } = this
    let result
    const isWritten = await store.update(() => {
      if (what.start) store.purge(now)
      this.changeSession((s) => {
        if (what.turn && s.turnAt == null && now > (s.stoppedAt ?? 0)) s.turnAt = now
        if (what.activity) this.setActivity(s, what.activity)
        const heard = Boolean(what.signals) && now > (s[what.signals[0]] ?? 0)
        if (heard) this.hear(s, what)
        result = { heard }
        if (!what.activity && !heard) return
        const opens = heard && what.opens
        const order = store.outbox.add(wireSession(s), { opens, now })
        if (opens) result.opened = order
        else if (heard && what.steps) this.putSteps(s, what.steps)
      })
    })
    return isWritten ? result : null
  }

  hear(s, { signals, opens, newWork, newPlan, titles }) {
    // 앞일의 제목이 새 카드에 붙지 않게 비운다. 안 보낸 토막이 있으면 그 문서 제목은 아직 서버에 없다
    if (newWork) for (const field of ['reportTitle', 'reportSummary']) delete s[field]
    if (newWork || (newPlan && !this.store.outbox.ofSession(this.id).length)) {
      for (const field of ['docTitle', 'docRepo', 'docRoot']) delete s[field]
    }
    for (const field of signals) s[field] = this.now
    if (titles) Object.assign(s, pick(titles, ['reportTitle', 'reportSummary']))
    s.repo = this.signalRepo(s, opens)
  }

  /** 현재 폴더의 레포를 처음 알게 되면, 레포 없이 적어 둔 신호에 채운다. */
  async learnRepo() {
    const { cwd, cwdRepo, docRepo } = this.store.session(this.id) ?? {}
    if (docRepo || cwdRepo?.cwd === cwd || !snapshot.rootOf(cwd)) return
    const place = await snapshot.placeOf(cwd)
    if (!place?.repo) return
    await this.store.update(() => this.changeSession((s) => {
      if (s.cwd !== cwd) return
      s.cwdRepo = { cwd, repo: place.repo }
      if (s.repo) return
      s.repo = place.repo
      this.giveRepo(place.repo)
    }))
  }

  /** 턴이 끝났다. 셸로 고친 것까지 다 봤을 때만 턴을 닫는다 — 아니면 다음 Stop이 이 턴의 처음부터 다시 본다. */
  async settle({ running }) {
    const { complete, from } = await this.lookAround({ steps: true })
    await this.store.update(() => this.changeSession((s) => {
      if (s.turnAt > this.now || s.stoppedAt > this.now) return // 그사이 다음 턴이 시작됐거나 나중 Stop이 끝냈다
      if (complete && !running) Object.assign(s, { turnAt: null, stoppedAt: Math.max(s.stoppedAt ?? 0, this.now) })
      else s.turnAt = from
    }))
  }

  /** 보낼 것이 생겼으면 true. */
  async run(what) {
    if ('edited' in what) return this.edited(what.edited)
    const recorded = await this.record(what)
    if (!recorded || what.quiet) return false
    const { heard, opened } = recorded
    if (what.start) await this.revisit()
    if (heard) await this.learnRepo()
    if (opened !== undefined) {
      await this.lookAround({ opened })
      // 앞 토막에 실리면 앞 카드가 새 일의 수를 갖는다
      if (what.steps) await this.store.update(() => this.changeSession((s) => this.putSteps(s, what.steps)))
    }
    if (what.stop) await this.settle(what)
    return Boolean(what.start || what.activity || heard)
  }
}

/**
 * 훅 하나를 보관함에 적는다. `now`는 훅이 시작한 시각, `expired()`는 폴더를 더 볼 시간이 없는가.
 * 보낼 것이 생겼으면 `{ send: true }`.
 */
async function applyEvent(store, event, now, { expired = () => false } = {}) {
  const what = read(event, now)
  if (!what || typeof event.session_id !== 'string' || !SESSION_ID.test(event.session_id)) return { send: false }
  return { send: await new Hook(store, event, now, expired).run(what) }
}

module.exports = { applyEvent }
