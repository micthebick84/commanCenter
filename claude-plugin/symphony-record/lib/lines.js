'use strict'
// 줄(폴더의 한 브랜치) 값을 셈하는 곳. git도 보관함도 부르지 않는다.
const { clean } = require('./mask')
const LIMITS = require('./limits')

const pick = (from, fields) => Object.fromEntries(fields.filter((f) => from[f] != null).map((f) => [f, from[f]]))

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

module.exports = { pick, newLine, later, addFiles, checkedAt, merge, isWorthSending, wireLine }
