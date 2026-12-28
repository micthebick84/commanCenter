'use strict'
// 훅 하나가 보관함의 무엇을 바꾸는가. claude가 끝나면 도는 훅도 함께 죽으므로, git 없이 아는 것(활동·신호)을 먼저 적고
// 그다음에 폴더를 본다. 폴더를 못 봤으면 확인 시각을 올리지 않는다 — 다음 훅이 앞 확인 시각부터 이어서 본다.
const fs = require('node:fs')
const path = require('node:path')
const {
  pick, newLine, later, addEdit, checkedAt, merge, close, until, isWorthSending, wireLine,
} = require('./lines')
const { clean } = require('./mask')
const { titleOf } = require('./plans')
const { isAgentBranch, isAgentFolder, isIgnored, isProductFile } = require('./repo')
const snapshot = require('./snapshot')
const { SIGNALS, OPENERS, hasSignal, openedAt } = require('./store')
const LIMITS = require('./limits')

const SESSION_ID = /^[A-Za-z0-9._-]{1,64}$/
const DOCUMENT = /^docs\/superpowers\/(?:specs|plans)\/[^/]+\.md$/
const REPORT_TOOL = 'mcp__plugin_symphony-record_record__report_work'

// --- 훅 입력이 뜻하는 것

/** `newWork` 앞일의 제목을 모두, `newPlan` 문서 제목만 비운다. */
const SKILLS = {
  brainstorming: { signals: ['interviewAt'], newWork: true },
  'writing-plans': { signals: ['planWrittenAt'], newPlan: true },
  'executing-plans': { signals: ['planExecAt'] },
  'subagent-driven-development': { signals: ['planExecAt'] },
}

function readSkill(name) {
  const skill = typeof name === 'string' && name.startsWith('superpowers:') && name.slice('superpowers:'.length)
  return skill && Object.hasOwn(SKILLS, skill) ? SKILLS[skill] : null
}

function readReport({ title, summary, design, steps_done: done, steps_total: total, new_job: newJob }, now) {
  const isCounted = Number.isInteger(done) && Number.isInteger(total) && done >= 0 && done <= total && total >= 1 && total <= 999
  return {
    signals: ['reportAt', ...(design === true ? ['designAt'] : []), ...(newJob === true ? ['newJobAt'] : [])],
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
      return event.tool_name === 'AskUserQuestion' ? { activity: 'ASKING' } : null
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

const wireSession = (s) =>
  pick(s, ['id', 'repo', 'activity', 'activityAt', ...SIGNALS, 'docTitle', 'reportTitle', 'reportSummary'])

// --- 훅 하나

/** 셸로 고친 파일을 언제부터 이 턴의 것으로 볼 것인가. */
const turnFrom = (s) => s.turnAt ?? s.stoppedAt ?? s.startedAt

class Hook {
  constructor(store, event, now, expired) {
    Object.assign(this, { store, event, now, expired, id: event.session_id })
    this.cwd = typeof event.cwd === 'string' ? event.cwd : null
    // 하위 에이전트의 현재 폴더는 이 세션이 일하는 폴더가 아니다
    this.root = event.agent_id ? null : snapshot.rootOf(this.cwd)
  }

  checkoutOf(root) {
    return snapshot.checkoutOf(this.store.secret, root)
  }

  // 아래는 `learnRepos` 앞까지 보관함의 update 안에서만 부른다.

  /** 세션을 읽어 바꾸고 적는다. 처음 보는 세션이면 어느 훅이든 만든다. */
  changeSession(work) {
    const { store, now, cwd, root } = this
    const s = store.session(this.id) ?? { id: this.id, startedAt: now, folders: [] }
    s.startedAt = Math.min(s.startedAt, now)
    s.seenAt = Math.max(s.seenAt ?? 0, now)
    if (cwd && !this.event.agent_id && now >= (s.cwdAt ?? 0)) {
      if (cwd !== s.cwd && now >= (s.work?.at ?? 0)) s.work = { path: cwd, at: now }
      Object.assign(s, { cwd, cwdAt: now })
    }
    if (root) s.visited = { ...s.visited, [root]: Math.max(s.visited?.[root] ?? 0, now) }
    work(s)
    store.saveSession(s)
  }

  setActivity(s, activity) {
    if (this.now > (s.activityAt ?? 0)) Object.assign(s, { activity, activityAt: this.now })
  }

  isUsable(repo) {
    return Boolean(repo) && !this.store.paused(this.now)[repo]
  }

  /** 신호의 레포를 알려 주는 폴더: 문서를 쓴 저장소, 현재 폴더의 저장소. */
  signalRoots(s) {
    return [s.docRoot, snapshot.rootOf(s.cwd)].filter(Boolean)
  }

  /**
   * 신호가 갈 레포. 두 폴더가 알려 주지 않으면 마지막으로 고친 저장소다 — 새 일을 연 뒤에 고친 것이 있을 때만.
   * null이면 첫 수정이나 물은 답을 기다린다. 앞 후보를 아직 묻지 않았으면 뒤 후보로 보내지 않는다.
   */
  signalRepo(s) {
    let unusable = null
    for (const root of this.signalRoots(s)) {
      const repo = s.repos?.[root]
      if (repo === undefined) return null
      if (this.isUsable(repo)) return repo
      unusable ??= repo
    }
    return s.line?.at > openedAt(s) && this.isUsable(s.line.repo) ? s.line.repo : unusable
  }

  /** 갈 레포를 몰라 들고 있던 이 세션의 신호에, 이제 알게 됐으면 채운다. */
  giveRepo(s) {
    if (!hasSignal(s)) return false
    if (!this.isUsable(s.repo)) s.repo = this.signalRepo(s) ?? s.repo
    const { repo } = s
    const waiting = !repo ? [] : this.store.outbox.ofSession(this.id)
      .filter(({ session }) => hasSignal(session) && session.repo !== repo && !this.isUsable(session.repo))
    for (const item of waiting) {
      item.session = { ...item.session, repo }
      this.store.outbox.touch(item, this.now)
    }
    return waiting.length > 0
  }

  /** 줄을 저장하고, 보낼 만한 것은 새 순번으로 토막에 싣는다. */
  emit(s, lines, opened) {
    const { store, now } = this
    this.giveRepo(s) // 레포를 모르던 신호를 방금 찾은 셸 수정이 알려 줄 수 있다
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

  /** 이 세션이 아는 폴더의 지금 브랜치. git을 부르지 않는다. */
  headsOf(s) {
    const roots = [...new Set([...s.folders, ...Object.keys(s.visited ?? {})])]
    return Object.fromEntries(roots.map((root) => [this.checkoutOf(root), snapshot.headBranch(root)]))
  }

  /** 새로 연 토막 가운데, 신호가 온 때까지의 이 폴더 값을 아직 싣지 않은 것. */
  openingOf(s, checkout, at) {
    const { opening } = s
    return opening && Math.abs(at - opening.at) < LIMITS.hookMs && !opening.folders.includes(checkout) ? opening : null
  }

  /** 보고한 진행 수는 이 세션이 마지막으로 고친 줄의 것이다. 새 값이면 true. */
  putSteps(s, steps) {
    const line = s.line && this.store.line(s.line)
    if (!line || later(line.steps, steps) !== steps) return false
    line.steps = steps
    // 신호 때까지의 값보다 먼저 나가면 안 된다. 적어 두면 그 폴더를 보는 훅이 싣는다
    if (this.openingOf(s, line.checkout, Date.now())) this.store.saveLine(line)
    else this.emit(s, [line])
    return true
  }

  // 신호의 레포

  /** 신호가 갈 레포를 모르면 git에 묻는다. `again`이면 원격이 없다고 답한 폴더도 다시 묻는다. */
  async learnRepos(again = false) {
    const s = this.store.session(this.id)
    if (!s || !hasSignal(s) || this.isUsable(s.repo)) return false
    const answers = {}
    for (const root of this.signalRoots(s)) {
      const known = s.repos?.[root]
      if (known === undefined || (known === null && again)) {
        const isGone = !fs.existsSync(path.join(root, '.git'))
        const place = isGone ? { repo: null } : await snapshot.placeOf(root)
        if (place) answers[root] = place.repo
      }
      if (this.isUsable(answers[root] ?? known)) break
    }
    if (!Object.keys(answers).length && !this.isUsable(this.signalRepo(s))) return false
    let isGiven = false
    await this.store.update(() => this.changeSession((s) => {
      s.repos = { ...s.repos, ...answers }
      isGiven = this.giveRepo(s)
    }))
    return isGiven
  }

  // 폴더 보기

  /** 폴더 하나를 보고 적는다. 끝까지 봤으면 true. `adds`면 세션 값도 토막에 싣는다. `isVisit` 이 세션이 일하지 않은 폴더. */
  async lookAt(root, { place: given, adds, isVisit = false, ...options }) {
    const { store, id, expired } = this
    const checkout = this.checkoutOf(root)
    for (let tries = 0; tries < 2; tries++) {
      if (expired()) return false
      const isThere = fs.existsSync(path.join(root, '.git'))
      const place = isThere ? (tries === 0 && given) || (await snapshot.placeOf(root)) : null
      if (isThere && (!place || place.branch === null)) return false // rebase 도중처럼 브랜치에 있지 않다
      const isSame = isThere && snapshot.folderKey(place.root) === snapshot.folderKey(root)
      if (isSame && isAgentBranch(place.branch)) return true

      const lines = store.lines(checkout)
      const startedAt = store.session(id)?.startedAt ?? this.now
      const rules = {
        lines, since: checkedAt(lines) || startedAt, sessionStartedAt: isVisit ? Infinity : startedAt, expired,
      }
      let seen
      let apply
      if (isSame) {
        seen = await snapshot.look(place, {
          ...options, ...rules,
          counted: (branch, counted) => store.update(() => {
            if (checkedAt(store.lines(checkout)) >= place.at) return
            store.saveLine({ ...(store.line({ checkout, branch }) ?? newLine(checkout, { ...place, branch })), counted })
          }),
        })
        apply = (stored, seen, s, branch = place.branch) => merge(stored, seen, checkout, { ...place, branch }, s)
      } else {
        const shared = lines.find((line) => line.shared)?.shared
        if (snapshot.isOutOfReach(root, shared)) return true
        seen = await snapshot.lookBack(shared, rules)
        apply = (stored, seen, s) => {
          s.folders = s.folders.filter((folder) => this.checkoutOf(folder) !== checkout)
          return close(stored, seen)
        }
      }
      if (!seen) return false
      if (await this.load(checkout, seen, apply, adds)) return true
    }
    return false
  }

  /**
   * 폴더에서 본 것을 적고 싣는다. `apply(줄들, 본 것, 세션, 브랜치)`가 바뀐 줄을 돌려준다. 못 적었거나, 그사이 다른 훅이 나중
   * 것을 봤거나 새 토막이 열렸으면 false.
   */
  async load(checkout, seen, apply, adds) {
    const { store, now } = this
    let isKept = false
    const isWritten = await store.update(() => this.changeSession((s) => {
      const opening = this.openingOf(s, checkout, seen.at)
      isKept = checkedAt(store.lines(checkout)) < seen.at && !(opening?.at > seen.at)
      if (!isKept) return
      if (adds) store.outbox.add(wireSession(s), { now })
      if (!opening) return this.emit(s, apply(store.lines(checkout), seen, s))

      // 신호 뒤에 이 폴더를 처음 봤다. 앞일의 값과 그사이 온 새 일의 수정을 한 값으로 내면 서버가 두 일을 합친다
      const stored = store.lines(checkout)
      const head = opening.heads[checkout]
      const earlier = apply(...until(opening.at, stored, seen), structuredClone(s), seen.commits.has(head) ? head : undefined)
      const added = earlier.filter(({ branch }) => !stored.some((line) => line.branch === branch))
      const lines = apply([...stored, ...structuredClone(added)], seen, s)
      opening.folders.push(checkout)
      const wired = (them) => JSON.stringify(them.map(wireLine))
      if (wired(earlier) === wired(lines)) return this.emit(s, lines, opening.order)
      this.emit(s, earlier, opening.order)
      for (const line of lines) line.queuedAt ??= earlier.find(({ branch }) => branch === line.branch)?.queuedAt
      this.emit(s, lines)
    }))
    return isWritten && isKept
  }

  /**
   * 다른 세션이 턴 도중인 폴더와 그 턴이 시작된 때. 답을 기다리는 것도 턴 도중이다. 그 뒤에 고친 파일은 누가 고쳤는지
   * 알 수 없고, 그 세션이 곧 자기 Stop에서 센다.
   */
  busyFolders() {
    const busy = new Map()
    for (const s of this.store.sessions()) {
      if (s.id === this.id || !['WORKING', 'ASKING'].includes(s.activity) || this.now - s.activityAt >= LIMITS.neighbourMs) continue
      const root = snapshot.rootOf(s.work?.path)
      const checkout = root && this.checkoutOf(root)
      if (root) busy.set(checkout, Math.min(busy.get(checkout) ?? Infinity, turnFrom(s)))
    }
    return busy
  }

  /**
   * 이 세션이 고친 폴더와 현재 폴더를 먼저, 이 턴에 거쳐 간 폴더를 나중에 본다. 시간이 모자라면 뒤의 것을 못 본다.
   * `complete`는 셸로 고친 것까지 모두 봤는가 — 거쳐 가기만 한 폴더는 따지지 않는다. `from`은 언제부터 고친 것을 봤는가.
   */
  async lookAround({ steps = false } = {}) {
    const s = this.store.session(this.id)
    const from = turnFrom(s)
    const byCheckout = (roots) =>
      new Map(roots.filter((root) => root && !isAgentFolder(root)).map((root) => [this.checkoutOf(root), root]))
    const held = byCheckout([...s.folders, snapshot.rootOf(s.cwd)])
    const visited = byCheckout(Object.keys(s.visited ?? {}))
    const busy = this.busyFolders()
    let complete = true
    for (const [checkout, root] of new Map([...held, ...visited])) {
      const isSeen = await this.lookAt(root, {
        editedFrom: from, editedUntil: busy.get(checkout), stepsFrom: steps ? from : undefined,
      })
      if (held.has(checkout) && (!isSeen || busy.has(checkout))) complete = false
    }
    return { complete, from }
  }

  /**
   * 최근에 보낸 줄을 다시 본다. 세션 사이에 손으로 커밋하거나 폴더를 지웠을 수 있다. 이 세션이 일하지 않은 폴더에서는
   * 남아 있던 수정을 커밋한 것만 센다.
   */
  async revisit() {
    const { folders, visited } = this.store.session(this.id)
    const mine = new Set([...folders, ...Object.keys(visited ?? {})].map((root) => this.checkoutOf(root)))
    const busy = this.busyFolders()
    const recent = this.store.lines()
      .filter((line) => line.sentAt > this.now - LIMITS.revisitMs && !busy.has(line.checkout))
      .sort((a, b) => b.sentAt - a.sentAt).slice(0, LIMITS.revisitLines)
    for (const checkout of new Set(recent.map((line) => line.checkout))) {
      const lines = recent.filter((line) => line.checkout === checkout)
      await this.lookAt(lines[0].root, { branches: lines.map((line) => line.branch), isVisit: !mine.has(checkout) })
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
    const root = isTemporary ? this.homeOf(near) : near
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
      addEdit(line, { rel: isTemporary ? undefined : rel, at: now, session: this.id })
      store.saveLine(line)
      if (!isTemporary) {
        if (now >= (s.work?.at ?? 0)) s.work = { path: place.root, at: now }
        if (!s.folders.includes(place.root)) s.folders.push(place.root)
      }
      if (now >= (s.line?.at ?? 0)) s.line = { checkout, branch: line.branch, repo: place.repo, at: now }
      isGiven = this.giveRepo(s)
    }))
    const isLearned = await this.learnRepos()
    const isSeen = !known && (await this.lookAt(root, { place, adds: true }))
    return isSeen || isGiven || isLearned
  }

  /** 하위 에이전트의 임시 폴더에서 한 일은 세션이 일하는 폴더의 것이다. 같은 저장소가 아니면 null. */
  homeOf(temporary) {
    const root = snapshot.rootOf(this.store.session(this.id)?.work?.path)
    if (!root || isAgentFolder(root) || isAgentBranch(snapshot.headBranch(root))) return null
    return snapshot.sameRepository(temporary, root) ? root : null
  }

  /** 스펙·계획 문서. 인터뷰나 계획 작성이 없던 세션이면 제목만 적어 둔다. */
  async wroteDocument(root, title) {
    const { store, now } = this
    let isNewRoot = false
    await store.update(() => this.changeSession((s) => {
      if (now < Math.max(s.docAt ?? 0, s.interviewAt ?? 0, s.newJobAt ?? 0)) return // 늦게 온 앞 훅
      isNewRoot = s.docRoot !== root
      Object.assign(s, { docAt: now, docRoot: root, docTitle: title ?? s.docTitle })
      if (!s.interviewAt && !s.planWrittenAt) return
      s.planWrittenAt = Math.max(s.planWrittenAt ?? 0, now)
      s.repo = this.signalRepo(s)
      store.outbox.add(wireSession(s), { now })
    }))
    if (isNewRoot) await this.learnRepos()
    return isNewRoot
  }

  // 그 밖의 훅

  /** git 없이 아는 것을 적는다. 새로 들은 것이 있으면 `isHeard`, 새 토막을 열었으면 `opens`. 못 적었으면 null. */
  async record(what) {
    const { store, now } = this
    let result
    const isWritten = await store.update(() => {
      if (what.start) store.purge(now)
      this.changeSession((s) => {
        if (what.turn && s.turnAt == null && now > (s.stoppedAt ?? 0)) s.turnAt = now
        if (what.activity) this.setActivity(s, what.activity)
        result = what.signals ? this.hear(s, what) : { isHeard: false, opens: false }
        if (what.activity || result.isHeard) {
          const order = store.outbox.add(wireSession(s), { opens: result.opens, now })
          if (result.opens) s.opening = { at: now, order, folders: [], heads: this.headsOf(s) }
        }
        if (what.steps && !result.opens && this.putSteps(s, what.steps)) result.isHeard = true
      })
    })
    return isWritten ? result : null
  }

  /**
   * 신호와 제목을 적는다. 거의 함께 온 두 보고는 거꾸로 적힐 수 있으므로 하나하나 제 시각끼리 견준다 — 먼저 시작한 것이
   * 늦게 적혀도 제 신호는 남기고, 나중에 시작한 것의 값은 덮지 않는다.
   */
  hear(s, { signals, newWork, newPlan, titles = {} }) {
    const { now } = this
    const isAfter = (...times) => now > Math.max(...times.map((at) => at ?? 0))
    const fresh = signals.filter((field) => isAfter(s[field]))
    // 새 일보다 먼저 시작한 보고의 제목은 앞일의 것이다
    const told = Object.keys(titles)
      .filter((field) => titles[field] != null && isAfter(s[`${field}At`], s.interviewAt, s.newJobAt))
    const opens = fresh.some((field) => OPENERS.includes(field))

    // 앞일의 제목이 새 카드에 붙지 않게 비운다. 안 보낸 토막이 있으면 그 문서 제목은 아직 서버에 없다
    if (newWork && opens) {
      for (const field of ['reportTitle', 'reportSummary']) if (isAfter(s[`${field}At`])) delete s[field]
    }
    const isNewPlan = newPlan && fresh.length > 0 && !this.store.outbox.ofSession(this.id).length
    if (((newWork && opens) || isNewPlan) && isAfter(s.docAt)) {
      delete s.docTitle
      delete s.docRoot
    }
    for (const field of fresh) s[field] = now
    for (const field of told) Object.assign(s, { [field]: titles[field], [`${field}At`]: now })
    const isHeard = fresh.length > 0 || told.length > 0
    if (isHeard) {
      s.repo = this.signalRepo(s)
      this.giveRepo(s)
    }
    return { isHeard, opens }
  }

  /** 턴이 끝났다. 셸로 고친 것까지 다 봤을 때만 턴을 닫는다 — 아니면 다음 Stop이 이 턴의 처음부터 다시 본다. */
  async settle({ running }) {
    const { complete, from } = await this.lookAround({ steps: true })
    await this.store.update(() => this.changeSession((s) => {
      if (s.turnAt > this.now || s.stoppedAt > this.now) return // 그사이 다음 턴이 시작됐거나 나중 Stop이 끝냈다
      if (!complete || running) {
        s.turnAt = from
        return
      }
      Object.assign(s, { turnAt: null, stoppedAt: Math.max(s.stoppedAt ?? 0, this.now) })
      s.visited = Object.fromEntries(Object.entries(s.visited ?? {}).filter(([, at]) => at > this.now))
    }))
  }

  /** 보낼 것이 생겼으면 true. */
  async run(what) {
    if ('edited' in what) return this.edited(what.edited)
    const recorded = await this.record(what)
    if (!recorded || what.quiet) return false
    const { isHeard, opens } = recorded
    if (what.start) await this.revisit()
    if (isHeard || what.stop) await this.learnRepos(isHeard)
    if (opens) {
      await this.lookAround()
      // 앞 토막에 실리면 앞 카드가 새 일의 수를 갖는다
      if (what.steps) await this.store.update(() => this.changeSession((s) => { this.putSteps(s, what.steps) }))
    }
    if (what.stop) await this.settle(what)
    return Boolean(what.start || what.activity || isHeard)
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
