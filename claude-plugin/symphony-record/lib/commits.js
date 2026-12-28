'use strict'
// 이 사람의 커밋 세기. 근거는 그 브랜치의 reflog뿐이다 — 거기에는 이 PC에서 그 브랜치를 움직인 일이 남는다.
const { git } = require('./git')
const { isAgentBranch, isProductFile, toGitPath } = require('./repo')
const LIMITS = require('./limits')

const COUNTED = new Set([
  'commit', 'commit (initial)', 'commit (amend)', 'commit (cherry-pick)', 'revert', 'cherry-pick',
])
const MERGE = /^merge ([^:]+): /
const RESOLVED_MERGE = /^commit \(merge\): Merge (?:branch ('[^']+')|branches ('[^']+'(?:, '[^']+')* and '[^']+'))(?: into \S+)?$/

const seconds = (ms) => Math.floor(ms / 1000)
const lines = (out) => out.split('\n').filter(Boolean)

/** 최근 것부터. `%gd`의 `@{…}` 안이 기록된 시각이다. */
async function reflog(root, ref, format) {
  const result = await git(root, [
    'reflog', 'show', '--date=unix', `--format=${format}`, '-n', String(LIMITS.reflogEntries), ref, '--',
  ])
  return result && result.code === 0 ? lines(result.out).map((line) => line.split('\0')) : null
}

const recordedAt = (selector) => Number(/@\{(\d+)/.exec(selector)[1])

async function localBranches(root, pattern) {
  const result = await git(root, ['for-each-ref', '--format=%(refname)', pattern])
  return result && result.code === 0 ? new Set(lines(result.out)) : null
}

/** `sinceMs` 뒤에 이 작업 폴더의 HEAD가 거쳐 간 로컬 브랜치. 최근 것부터 10개, 지금 브랜치는 뺀다. */
async function visitedBranches(root, sinceMs, current) {
  const entries = await reflog(root, 'HEAD', '%gd%x00%gs')
  const branches = entries && (await localBranches(root, 'refs/heads'))
  if (!branches) return []
  const found = new Set()
  for (const [selector, action] of entries) {
    if (recordedAt(selector) < seconds(sinceMs)) continue
    const moved = /^checkout: moving from (\S+) to (\S+)$/.exec(action)
    if (!moved) continue
    for (const name of [moved[2], moved[1]]) {
      if (name !== current && branches.has(`refs/heads/${name}`)) found.add(name)
    }
  }
  return [...found].slice(0, LIMITS.visitedBranches)
}

/** 하위 에이전트의 임시 브랜치만을 병합한 줄인가. 그 커밋은 이 세션이 시킨 일이다. */
function mergesAgents(action) {
  let names
  const merge = MERGE.exec(action)
  if (merge) {
    names = merge[1].split(' ')
  } else {
    const resolved = RESOLVED_MERGE.exec(action)
    if (!resolved) return false
    names = (resolved[1] ?? resolved[2]).match(/'[^']+'/g).map((quoted) => quoted.slice(1, -1))
  }
  return names.every((name) => isAgentBranch(name.replace(/^refs\/heads\//, '')))
}

const isRebaseFinish = (action) => /^(rebase|pull)/.test(action) && action.includes(' (finish): ')

/** 그 줄이 브랜치에 들여온 제품 파일. git이 실패하면 null. */
async function productFiles(root, entry, before) {
  const show = ['show', '--name-only', '--no-renames', '--format=', '-z']
  const args = before === undefined
    ? [...show, entry.sha, '--']
    : [...show, '-m', '--first-parent', `${before}..${entry.sha}`, '--']
  const result = await git(root, args)
  if (!result) return null
  if (result.code !== 0) return []
  return result.out.split('\0').map((p) => p.replace(/^\n+/, '')).filter((p) => p && isProductFile(p))
}

/** `log[i]`가 셀 커밋이면 `{ sha, at, title }`, 아니면 false, 알 수 없으면 null. */
async function counts(root, log, i, rule) {
  const entry = log[i]
  if (isRebaseFinish(entry.action)) return false
  const agent = mergesAgents(entry.action)
  if (!agent && !COUNTED.has(entry.action.slice(0, entry.action.indexOf(':')))) return false
  const inSession = seconds(entry.at) >= rule.sessionStart
  const afterCheck = rule.dirty.size > 0 && seconds(entry.at) >= rule.checked
  if (!inSession && !afterCheck) return false
  const before = agent ? log[i + 1]?.sha : undefined
  if (agent && before === undefined) return false
  const files = await productFiles(root, entry, before)
  if (!files) return null
  if (!(inSession ? files.length > 0 : files.some((p) => rule.dirty.has(p)))) return false
  let title = entry.title
  if (agent) {
    // 병합 커밋의 제목(Merge branch 'worktree-agent-…')은 쓸모가 없다 — 들어온 쪽의 제목을 쓴다.
    const merged = await git(root, ['show', '-s', '--format=%s', `${entry.sha}^2`, '--'])
    if (!merged) return null
    if (merged.code === 0) title = merged.out.replace(/\r?\n$/, '')
  }
  return { sha: entry.sha, at: entry.at, title }
}

/** 0 닿는다, 1 안 닿는다, null 알 수 없다. */
async function isAncestor(root, ancestor, descendant) {
  if (ancestor === descendant) return 0
  const result = await git(root, ['merge-base', '--is-ancestor', ancestor, descendant])
  return result && (result.code === 0 || result.code === 1) ? result.code : null
}

/** `git show`로 읽은 커밋들(범위면 위의 것부터). git이 실패하면 null. */
async function describe(root, revision, ...options) {
  const result = await git(root, ['show', '-s', ...options, '--format=%H%x00%P%x00%ae%x00%at%x00%s', revision, '--'])
  if (!result || result.code !== 0) return null
  return lines(result.out).map((line) => {
    const [sha, parents, mail, authored, title] = line.replace(/\r$/, '').split('\0')
    return { sha, merge: parents.includes(' '), mail, authored, title }
  })
}

/**
 * rebase가 옮긴 범위(`onto..end`)에서 `sha`의 짝. 작성자 메일과 작성 시각이 같은 것, 없으면 메일이 같고 이 rebase 동안
 * 새로 쓴 것(작성 시각이 `started`, 곧 브랜치의 바로 앞 기록보다 늦은 것)이다 — 충돌을 `git commit`으로 풀면 시각도
 * 제목도 바뀔 수 있다. 제목만 같은 것은 버린 것과 다른 커밋일 수 있어 보지 않는다. 여럿이면 제목이 같은 것, 아니면
 * 위의 것. 병합은 rebase하면 사라지므로 그 병합이 들여온 커밋의 짝을 찾는다.
 * 짝이 없으면 false, 알 수 없으면 null.
 */
async function mateOf(root, sha, onto, end, started) {
  const own = await describe(root, sha)
  const wanted = own && (own[0].merge ? await describe(root, `${sha}^1..${sha}`, '--no-merges') : own)
  const moved = wanted && (await describe(root, `${onto}..${end}`, '--no-merges'))
  if (!moved) return null
  const same = (key) => (c) => wanted.some((w) => c.mail === w.mail && c[key] === w[key])
  const written = (c) => wanted.some((w) => c.mail === w.mail) && Number(c.authored) > seconds(started)
  let found = moved.filter(same('authored'))
  if (!found.length) found = moved.filter(written)
  return found.find(same('title')) ?? found[0] ?? false
}

/**
 * 브랜치에서 닿지 않게 된 커밋의 번호가 바뀐 것인지 본다. 그 뒤의 기록을 오래된 것부터 따라간다.
 * - rebase 마침 줄: rebase하기 직전의 브랜치에 닿던 것만 따진다(reset으로 먼저 버린 것은 따라가지 않는다).
 *   끝 번호에서도 닿으면 그 rebase가 옮기지 않은 것이라 그대로 둔다 — 짝을 찾으면 새로 쓴 다른 커밋으로 바뀐다.
 *   끝 번호가 아니라 옮긴 커밋 가운데 짝을 따라간다 — 끝 번호를 쓰면 `rebase --skip`·`drop`으로 버린 일 대신
 *   남의 커밋이 내 것이 된다.
 * - amend 줄: 바로 앞 기록이 이 커밋이면 그것을 고쳐 쓴 것이다. 세션 밖의 amend는 따로 세지 않으니 여기서 따라간다.
 * 바뀌었으면 새 번호(시각은 원래 것), 버려졌으면 false, 알 수 없으면 null.
 */
async function followMoved(root, log, commit, ref) {
  const seen = log.findIndex((e) => e.sha === commit.sha)
  let { sha, title } = commit
  for (let i = (seen < 0 ? log.length : seen) - 1; i >= 0; i--) {
    const before = log[i + 1]?.sha
    if (before === undefined) continue
    if (isRebaseFinish(log[i].action)) {
      const onto = / onto ([0-9a-f]+)$/.exec(log[i].action)
      if (!onto) continue
      const carried = await isAncestor(root, sha, before)
      if (carried === null) return null
      if (carried !== 0) continue
      const stayed = await isAncestor(root, sha, log[i].sha)
      if (stayed === null) return null
      if (stayed === 0) continue
      const mate = await mateOf(root, sha, onto[1], log[i].sha, log[i + 1].at)
      if (mate === null) return null
      if (mate) ({ sha, title } = mate)
    } else if (log[i].action.startsWith('commit (amend):') && before === sha) {
      ({ sha, title } = log[i])
    }
  }
  if (sha === commit.sha) return false
  const reachable = await isAncestor(root, sha, ref)
  if (reachable === null) return null
  return reachable === 0 && { sha, at: commit.at, title }
}

const answer = (counted) => ({ counted, own: counted[0] ?? null })

/**
 * `branch`에서 이 사람이 한 커밋. 체크아웃돼 있지 않은 브랜치에도 답한다.
 * `prev`는 앞 결과의 `counted`다. 읽지 못했으면 null — 부르는 쪽은 앞 값을 그대로 둔다.
 */
async function ownCommits({ root, branch, prev, sessionStartedAt, hadDirtyFiles, dirtyCheckedAt }) {
  if (!branch) return null
  const kept = prev ?? []
  const ref = `refs/heads/${branch}`
  const found = await localBranches(root, ref)
  if (!found) return null
  if (!found.has(ref)) return answer(kept) // 지운 브랜치(또는 첫 커밋 전)
  const entries = await reflog(root, ref, '%H%x00%gd%x00%gs%x00%s')
  if (!entries) return null
  const log = entries.map(([sha, selector, action, title]) => ({ sha, at: recordedAt(selector) * 1000, action, title }))

  const rule = {
    sessionStart: seconds(sessionStartedAt),
    checked: seconds(dirtyCheckedAt),
    dirty: new Set((hadDirtyFiles ?? []).map(toGitPath)),
  }
  const candidates = new Map(kept.map((c) => [c.sha, c])) // 한 번 센 것은 다시 따지지 않는다
  for (let i = 0; i < log.length; i++) {
    if (candidates.has(log[i].sha)) continue
    const commit = await counts(root, log, i, rule)
    if (commit === null) return null
    if (commit) candidates.set(commit.sha, commit)
  }

  // 최근 것부터. 같은 초면 기록에서 뒤에 남은 것이 최근이다.
  const position = (c) => {
    const i = log.findIndex((e) => e.sha === c.sha)
    return i < 0 ? log.length : i
  }
  const sorted = [...candidates.values()].sort((a, b) => b.at - a.at || position(a) - position(b))

  const counted = new Map()
  let reached = false // 닿는 것을 하나 찾으면 더 오래된 것은 확인하지 않는다
  for (let commit of sorted) {
    if (!reached) {
      const state = await isAncestor(root, commit.sha, ref)
      if (state === 0) reached = true
      if (state === 1) {
        const moved = await followMoved(root, log, commit, ref)
        if (moved === false) continue
        if (moved) {
          commit = moved
          reached = true
        }
      }
    }
    if (!counted.has(commit.sha)) counted.set(commit.sha, commit)
  }
  return answer([...counted.values()].slice(0, LIMITS.countedCommits))
}

module.exports = { visitedBranches, ownCommits }
